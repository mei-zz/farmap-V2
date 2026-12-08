param([int]$Port = 8001)
$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$python = @($env:FARMAP_LOCAL_AI_PYTHON, "E:\anaconda\envs\llm\python.exe", "D:\anaconda\envs\llm\python.exe") |
    Where-Object { $_ -and (Test-Path -LiteralPath $_ -PathType Leaf) } | Select-Object -First 1
if (-not $python) { throw "Local AI Python was not found. Set FARMAP_LOCAL_AI_PYTHON to a Python executable with local-ai dependencies." }
Push-Location $repoRoot
try {
    & $python -m uvicorn app:app --app-dir local-ai --host 127.0.0.1 --port $Port
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally { Pop-Location }
