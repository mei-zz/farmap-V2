param(
    [switch]$SkipDocker,
    [switch]$SkipMysql,
    [switch]$SkipLocalAi,
    [switch]$SkipVision,
    [switch]$SkipBackend,
    [switch]$SkipFrontend,
    [switch]$Wait,
    [switch]$KeepAlive
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$runtimeDir = Join-Path $repoRoot ".runtime\local-services"
$milvusCompose = Join-Path $repoRoot "zhgy\zhgy\docker-compose-milvus.yml"

New-Item -ItemType Directory -Force -Path $runtimeDir | Out-Null

function Import-EnvFile([string]$path) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { return }
    foreach ($line in Get-Content -LiteralPath $path) {
        if ($line -match '^\s*#' -or $line -notmatch '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') { continue }
        $name = $matches[1]
        $value = $matches[2].Trim()
        if (($value.StartsWith('"') -and $value.EndsWith('"')) -or ($value.StartsWith("'") -and $value.EndsWith("'"))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($name, "Process"))) {
            [Environment]::SetEnvironmentVariable($name, $value, "Process")
        }
    }
}

Import-EnvFile (Join-Path $repoRoot ".env")
Import-EnvFile (Join-Path $repoRoot "deployment\.env")
if (-not $env:API_KEYS) {
    $keys = @($env:MODEL_API_KEY, $env:APIKEY) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Unique
    if ($keys.Count -gt 0) { $env:API_KEYS = ($keys -join ",") }
}
$python = @($env:FARMAP_LOCAL_AI_PYTHON, "E:\anaconda\envs\llm\python.exe", "D:\anaconda\envs\llm\python.exe") |
    Where-Object { $_ -and (Test-Path -LiteralPath $_ -PathType Leaf) } | Select-Object -First 1
# The local launcher uses the host-side vision process. The packaged Docker
# compose defaults (tree-analyzer:5000) are only valid inside the compose
# network, so set the local endpoints before spawning the backend child.
if (-not $env:MODEL_API_URL) { $env:MODEL_API_URL = "http://127.0.0.1:5000/analyze" }
if (-not $env:MODEL_API_V1_URL) { $env:MODEL_API_V1_URL = "http://127.0.0.1:5000/v1/vision/analyze" }
# Local defense/demo profile: fixtures are idempotent and carry explicit
# SYNTHETIC_PRESENTATION provenance in the database and technical details.
if (-not $env:FARMAP_PRESENTATION_DATA_ENABLED) { $env:FARMAP_PRESENTATION_DATA_ENABLED = "true" }

function Test-Port([int]$port) {
    return $null -ne (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue)
}

# A fresh local stack shares one ephemeral credential without writing it to disk.
if (-not $env:FARMAP_INTELLIGENCE_SERVICE_TOKEN -and -not $SkipLocalAi -and -not $SkipBackend -and
        -not (Test-Port 8001) -and -not (Test-Port 8080)) {
    $bytes = New-Object byte[] 32
    $random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $random.GetBytes($bytes) } finally { $random.Dispose() }
    $env:FARMAP_INTELLIGENCE_SERVICE_TOKEN = [Convert]::ToBase64String($bytes)
}

function Start-PowershellService([string]$name, [string]$scriptPath, [int]$port, [object[]]$arguments = @()) {
    $stdout = Join-Path $runtimeDir ($name + ".out.log")
    $stderr = Join-Path $runtimeDir ($name + ".err.log")
    if (Test-Port $port) {
        return [ordered]@{ name = $name; status = "ALREADY_LISTENING"; port = $port; log = $stdout }
    }
    $extraArgs = @($arguments | Where-Object { $null -ne $_ -and -not [string]::IsNullOrEmpty([string]$_) })
    $argumentList = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $scriptPath) + $extraArgs
    $process = Start-Process -FilePath "powershell.exe" -WorkingDirectory $repoRoot -WindowStyle Hidden -PassThru `
        -ArgumentList $argumentList -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    return [ordered]@{ name = $name; status = "STARTED"; pid = $process.Id; port = $port; log = $stdout }
}

function Start-PythonService([string]$name, [string]$workingDirectory, [string[]]$arguments, [int]$port) {
    $stdout = Join-Path $runtimeDir ($name + ".out.log")
    $stderr = Join-Path $runtimeDir ($name + ".err.log")
    if (Test-Port $port) {
        return [ordered]@{ name = $name; status = "ALREADY_LISTENING"; port = $port; log = $stdout }
    }
    if (-not $python) { throw "Local AI Python was not found. Set FARMAP_LOCAL_AI_PYTHON to a Python executable with local-ai dependencies." }
    $process = Start-Process -FilePath $python -WorkingDirectory $workingDirectory -WindowStyle Hidden -PassThru `
        -ArgumentList $arguments -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    return [ordered]@{ name = $name; status = "STARTED"; pid = $process.Id; port = $port; log = $stdout }
}

$services = [System.Collections.Generic.List[object]]::new()

if (-not $SkipDocker) {
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) { throw "Docker CLI was not found on PATH." }
    if (-not (Test-Path -LiteralPath $milvusCompose -PathType Leaf)) { throw "Milvus compose file not found: $milvusCompose" }
    if (Test-Port 19530) {
        $dockerStatus = "MILVUS_ALREADY_LISTENING"
    } else {
        & docker compose -f $milvusCompose up -d
        if ($LASTEXITCODE -ne 0) { throw "Milvus Docker services failed to start." }
        $dockerStatus = "MILVUS_COMPOSE_UP"
    }
} else {
    $dockerStatus = "SKIPPED"
}

if (-not $SkipMysql) {
    if (Test-Port 3306) {
        $mysqlStatus = "MYSQL_ALREADY_LISTENING"
    } else {
        $mysqlBase = "E:\mysql-8.0.36-winx64\mysql-8.0.36-winx64"
        $mysqld = Join-Path $mysqlBase "bin\mysqld.exe"
        if (Test-Path -LiteralPath $mysqld -PathType Leaf) {
            $mysqlArgs = @("--defaults-file=$(Join-Path $mysqlBase 'my.ini')", "--basedir=$mysqlBase", "--datadir=$(Join-Path $mysqlBase 'data')")
            Start-Process -FilePath $mysqld -WindowStyle Hidden -ArgumentList $mysqlArgs | Out-Null
            for ($i = 0; $i -lt 20; $i++) {
                if (Test-Port 3306) { break }
                Start-Sleep -Milliseconds 500
            }
            $mysqlStatus = if (Test-Port 3306) { "MYSQL_STARTED" } else { "MYSQL_START_TIMEOUT" }
        } else {
            $mysqlStatus = "MYSQL_BINARY_NOT_FOUND"
        }
    }
} else {
    $mysqlStatus = "SKIPPED"
}

if (-not $SkipLocalAi) {
    $services.Add((Start-PowershellService "local-ai" (Join-Path $repoRoot "scripts\run-local-ai.ps1") 8001 @("-Port", "8001")))
}
if (-not $SkipVision) {
    $env:PORT = "5000"
    $services.Add((Start-PythonService "vision" (Join-Path $repoRoot "zhgy") @("app.py") 5000))
}
if (-not $SkipBackend) {
    $backendJar = Join-Path $repoRoot "zhgy\zhgy\target\zhgy-0.0.1-SNAPSHOT.jar"
    $backendArgs = if (Test-Path -LiteralPath $backendJar -PathType Leaf) { @("-PackagedJar") } else { @() }
    $services.Add((Start-PowershellService "backend" (Join-Path $repoRoot "scripts\run-backend-local.ps1") 8080 $backendArgs))
}
if (-not $SkipFrontend) {
    $services.Add((Start-PowershellService "frontend" (Join-Path $repoRoot "scripts\run-frontend-local.ps1") 5173 @("-RagMode", "real", "-AgentMode", "real")))
}

if ($Wait) {
    $deadline = (Get-Date).AddSeconds(60)
    do {
        $requiredPorts = @()
        if (-not $SkipLocalAi) { $requiredPorts += 8001 }
        if (-not $SkipVision) { $requiredPorts += 5000 }
        if (-not $SkipBackend) { $requiredPorts += 8080 }
        if (-not $SkipFrontend) { $requiredPorts += 5173 }
        if (($requiredPorts | Where-Object { -not (Test-Port $_) }).Count -eq 0) { break }
        Start-Sleep -Seconds 2
    } while ((Get-Date) -lt $deadline)
}

$summary = [ordered]@{
    docker = $dockerStatus
    mysql = $mysqlStatus
    services = @($services)
    urls = [ordered]@{
        frontend = "http://127.0.0.1:5173/farmap/"
        backendHealth = "http://127.0.0.1:8080/api/runtime/health"
        localAiHealth = "http://127.0.0.1:8001/health"
        visionHealth = "http://127.0.0.1:5000/health"
    }
    logs = $runtimeDir
}
$summary | ConvertTo-Json -Depth 5
if ($KeepAlive) {
    Write-Output "FAR_MAP_STACK_READY"
    while ($true) {
        Start-Sleep -Seconds 30
    }
}
