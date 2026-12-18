import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useNavigate, useSearchParams } from "react-router";
import {
  AlertTriangle,
  ArrowRight,
  BookOpen,
  Camera,
  CheckCircle2,
  ClipboardList,
  CloudRain,
  Cpu,
  History,
  ImageOff,
  Loader2,
  MapPin,
  Search,
  ShieldAlert,
  Sparkles,
  ThermometerSun,
} from "lucide-react";
import {
  loadAgriculturalContext,
  type AgriculturalContext,
} from "@/features/agricultural/context";
import { getMaturityRuns, stageLabel, type MaturityReport } from "@/features/maturity/service";
import { OperationsTaskView } from "@/features/copilot/OperationsTaskViews";
import { useWorkspaceSession } from "@/layout/session";
import { useAIContextStore } from "@/store/aiContext";
import { useCopilotStore } from "@/store/copilot";
import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";
import type { CanonicalFarmMapData } from "@/features/farm/mapData";
import {
  GROWTH_TIMELINE_PREVIEW,
  computeDailyWorkWindows,
  detectWeatherTaskConflicts,
  extractFarmCoordinates,
  fetchMonitoringCenter,
  fetchOpenMeteoSevenDayForecast,
  formatAssignee,
  formatCropLabel,
  formatDiagnosisSummary,
  formatFieldLabel,
  formatPriority,
  formatTaskTitle,
  rescheduleOperationTask,
  type AccumulatedPoint,
  type MonitoringCenterData,
  type WindowLevel,
} from "./monitoring/monitoringCenterService";
import "./monitoring/monitoring-center.css";

type CenterTab = "overview" | "inbox" | "tasks";
type OpsSubView = "tasks" | "calendar" | "records";
type RiskFilter = "all" | "high" | "medium" | "maturity";
type TaskPriorityFilter = "all" | "high" | "medium" | "low";

const WINDOW_LABEL: Record<WindowLevel, string> = {
  optimal: "适宜",
  caution: "注意",
  avoid: "不宜",
};

/** Diagnoses below this confidence are shown as unconfirmed leads, not definite disease names. */
const LOW_CONFIDENCE_THRESHOLD = 0.7;

function isLowConfidence(confidence?: number): boolean {
  return typeof confidence === "number" && Number.isFinite(confidence) && confidence < LOW_CONFIDENCE_THRESHOLD;
}

function confidencePercent(confidence?: number): string {
  return typeof confidence === "number" && Number.isFinite(confidence)
    ? `${Math.round(confidence * 100)}%`
    : "—";
}

function taskStatusMeta(status?: string): { label: string; cls: string } {
  const st = (status || "").toUpperCase();
  if (st === "COMPLETED" || st === "DONE") return { label: "已完工", cls: "is-optimal" };
  if (st === "IN_PROGRESS" || st === "STARTED") return { label: "执行中", cls: "is-info" };
  if (st === "BLOCKED") return { label: "前置阻塞", cls: "is-caution" };
  if (st === "CANCELLED") return { label: "已取消", cls: "is-muted" };
  if (st === "ASSIGNED") return { label: "已分配", cls: "is-caution" };
  return { label: "待执行", cls: "is-caution" };
}

function todayShanghaiKey(): string {
  return new Intl.DateTimeFormat("sv-SE", {
    timeZone: "Asia/Shanghai",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).format(new Date());
}

function isOverdueTask(task: { status?: string; scheduledFor?: string }): boolean {
  const st = (task.status || "").toUpperCase();
  if (st === "COMPLETED" || st === "DONE" || st === "CANCELLED") return false;
  const scheduled = (task.scheduledFor || "").slice(0, 10);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(scheduled)) return false;
  return scheduled < todayShanghaiKey();
}

const SIGNAL_KEY_LABELS: Record<string, string> = {
  rainfall_24h: "24小时降雨",
  rainfall_14d: "14天累计降雨",
  rain_probability: "降雨概率",
  wind_speed: "风速",
  temperature_min: "最低气温",
  temperature_max: "最高气温",
  humidity: "空气湿度",
  spray_interval_days: "施药间隔期",
  phi_days: "采前安全间隔",
};

function riskBadge(risk?: string): { text: string; cls: string; tone: "danger" | "warning" | "success" } {
  const r = (risk || "").toLowerCase();
  if (r.includes("high") || r.includes("高") || r.includes("严重")) {
    return { text: "高风险", cls: "is-avoid", tone: "danger" };
  }
  if (r.includes("medium") || r.includes("中")) {
    return { text: "中风险", cls: "is-caution", tone: "warning" };
  }
  return { text: "低风险", cls: "is-optimal", tone: "success" };
}

function CompletionRing({ percent }: { percent: number }) {
  const safe = Math.max(0, Math.min(100, Math.round(percent)));
  const r = 19;
  const c = 2 * Math.PI * r;
  const offset = c - (safe / 100) * c;
  return (
    <div className="mc-ring" aria-label={`完工率 ${safe}%`}>
      <svg width="46" height="46" viewBox="0 0 46 46">
        <circle cx="23" cy="23" r={r} fill="none" stroke="var(--fm-border, #e6e2d8)" strokeWidth="4" />
        <circle
          cx="23"
          cy="23"
          r={r}
          fill="none"
          stroke="var(--fm-success, #3d7a52)"
          strokeWidth="4"
          strokeLinecap="round"
          strokeDasharray={c}
          strokeDashoffset={offset}
          transform="rotate(-90 23 23)"
        />
      </svg>
      <span>{safe}%</span>
    </div>
  );
}

function AccumulatedYoYChart({
  lastYear,
  currentYear,
  lastSeries,
  thisSeries,
  latestLast,
  latestThis,
}: {
  lastYear: number;
  currentYear: number;
  lastSeries: AccumulatedPoint[];
  thisSeries: AccumulatedPoint[];
  latestLast?: number | null;
  latestThis?: number | null;
}) {
  if (!lastSeries.length && !thisSeries.length) {
    return <p className="mc-card-sub">暂无脆李有效积温数据。</p>;
  }
  const allVals = [...lastSeries, ...thisSeries].map((p) => p.accTemp);
  const maxVal = Math.max(100, ...allVals);
  const dayOfYearRatio = (dateStr: string) => {
    const dt = new Date(dateStr);
    if (Number.isNaN(dt.getTime())) return 0.5;
    const start = new Date(dt.getFullYear(), 0, 1);
    const day = Math.max(0, Math.min(365, Math.floor((dt.getTime() - start.getTime()) / 86400000)));
    return day / 365;
  };
  const toPoints = (pts: AccumulatedPoint[]) =>
    pts.map((p) => ({
      x: 42 + dayOfYearRatio(p.date) * 496,
      y: 158 - (p.accTemp / maxVal) * 132,
    }));
  const thisPts = toPoints(thisSeries);
  const lastPts = toPoints(lastSeries);
  const toPath = (pts: Array<{ x: number; y: number }>) =>
    pts.map((p) => `${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(" ");
  const delta =
    typeof latestThis === "number" && typeof latestLast === "number"
      ? latestThis - latestLast
      : undefined;

  return (
    <div className="mc-yoy-wrap">
      <div className="mc-yoy-legend">
        <span>
          <i className="mc-yoy-dot" style={{ background: "#3d7a52" }} />
          {currentYear} 年累计：<strong>{latestThis != null ? `${latestThis.toFixed(1)} °C·d` : "—"}</strong>
        </span>
        <span>
          <i className="mc-yoy-dot is-dashed" style={{ background: "#d49b42" }} />
          {lastYear} 年同期：<strong>{latestLast != null ? `${latestLast.toFixed(1)} °C·d` : "—"}</strong>
        </span>
        {delta !== undefined && (
          <span className="mc-pill is-info">
            同比 {delta >= 0 ? "+" : ""}{delta.toFixed(1)} °C·d
          </span>
        )}
      </div>
      <svg className="mc-yoy-svg" viewBox="0 0 560 186" role="img" aria-label="脆李有效积温同比曲线">
        <defs>
          <linearGradient id="mcYoYFillGold" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stopColor="#d49b42" stopOpacity="0.18" />
            <stop offset="100%" stopColor="#d49b42" stopOpacity="0.01" />
          </linearGradient>
          <linearGradient id="mcYoYFillGreen" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stopColor="#3d7a52" stopOpacity="0.18" />
            <stop offset="100%" stopColor="#3d7a52" stopOpacity="0.01" />
          </linearGradient>
        </defs>
        {[0, 0.25, 0.5, 0.75, 1].map((r) => {
          const y = 158 - r * 132;
          return (
            <g key={r}>
              <line x1="42" y1={y} x2="538" y2={y} stroke="#efece4" strokeWidth="1" />
              <text x="36" y={y + 4} textAnchor="end" fontSize="10" fill="#7d7a72">
                {Math.round(maxVal * r)}
              </text>
            </g>
          );
        })}
        {lastPts.length > 1 && (
          <>
            <polygon
              fill="url(#mcYoYFillGold)"
              points={`${lastPts[0].x.toFixed(1)},158 ${toPath(lastPts)} ${lastPts[lastPts.length - 1].x.toFixed(1)},158`}
            />
            <polyline fill="none" stroke="#d49b42" strokeWidth="2.1" strokeDasharray="5 4" points={toPath(lastPts)} />
          </>
        )}
        {thisPts.length > 1 && (
          <>
            <polygon
              fill="url(#mcYoYFillGreen)"
              points={`${thisPts[0].x.toFixed(1)},158 ${toPath(thisPts)} ${thisPts[thisPts.length - 1].x.toFixed(1)},158`}
            />
            <polyline fill="none" stroke="#3d7a52" strokeWidth="2.6" points={toPath(thisPts)} />
            <circle
              cx={thisPts[thisPts.length - 1].x}
              cy={thisPts[thisPts.length - 1].y}
              r="4"
              fill="#3d7a52"
              stroke="#fcfbf8"
              strokeWidth="2"
            />
          </>
        )}
        {["1月", "3月", "5月", "7月", "9月", "11月"].map((m, i) => (
          <text key={m} x={42 + i * 99} y="177" textAnchor="middle" fontSize="10.5" fill="#7d7a72">
            {m}
          </text>
        ))}
      </svg>
    </div>
  );
}

export default function MonitoringWorkspace() {
  const farm = useAIContextStore((s) => s.context.currentFarm);
  const fieldId = useAIContextStore((s) => s.context.currentField?.id);
  const contextWeather = useAIContextStore((s) => s.context.currentWeather);
  const setContext = useAIContextStore((s) => s.setContext);
  const openCopilot = useCopilotStore((s) => s.open);
  const setDraft = useCopilotStore((s) => s.setDraft);
  const { role } = useWorkspaceSession();
  const navigate = useNavigate();
  const [params, setParams] = useSearchParams();

  const rawView = params.get("view");
  const tab: CenterTab =
    rawView === "images" || rawView === "inbox"
      ? "inbox"
      : rawView === "tasks" || rawView === "devices"
        ? "tasks"
        : "overview";

  const setTab = (next: CenterTab) => {
    const updated = new URLSearchParams(params);
    if (next === "overview") updated.delete("view");
    else updated.set("view", next);
    setParams(updated, { replace: true });
  };

  const [opsSubView, setOpsSubView] = useState<OpsSubView>("tasks");
  const [opsScope, setOpsScope] = useState<"all" | "farm">("all");
  const [riskFilter, setRiskFilter] = useState<RiskFilter>("all");
  const [selectedDayIndex, setSelectedDayIndex] = useState(0);
  const [selectedDiagnosisId, setSelectedDiagnosisId] = useState<string>();
  const [taskSearch, setTaskSearch] = useState("");
  const [taskPriorityFilter, setTaskPriorityFilter] = useState<TaskPriorityFilter>("all");
  const [showAllRules, setShowAllRules] = useState(false);

  const [agriculture, setAgriculture] = useState<AgriculturalContext>();
  const [centerData, setCenterData] = useState<MonitoringCenterData>();
  const [maturityRuns, setMaturityRuns] = useState<MaturityReport[]>([]);
  const [loading, setLoading] = useState(true);
  const [reschedulingId, setReschedulingId] = useState<string>();
  const [toastMsg, setToastMsg] = useState<string>();
  const loadedFarmRef = useRef<number>();

  const effectiveFarmId = farm.id > 0 ? farm.id : 7;

  const loadAll = useCallback(async () => {
    // Drop stale farm data immediately when switching farms so old content never lingers.
    if (loadedFarmRef.current !== undefined && loadedFarmRef.current !== effectiveFarmId) {
      setCenterData(undefined);
      setAgriculture(undefined);
      setMaturityRuns([]);
      setSelectedDiagnosisId(undefined);
      setSelectedDayIndex(0);
      setRiskFilter("all");
      setTaskSearch("");
      setTaskPriorityFilter("all");
    }
    loadedFarmRef.current = effectiveFarmId;
    setLoading(true);
    try {
      const authHeader = { Authorization: `Bearer ${permanence.token.useToken()}` };
      const [agRes, mcRes, matRes, mapRes] = await Promise.allSettled([
        loadAgriculturalContext(effectiveFarmId),
        fetchMonitoringCenter(effectiveFarmId),
        getMaturityRuns(effectiveFarmId),
        req.get<{ data?: CanonicalFarmMapData }>(`/api/farms/${effectiveFarmId}/map-data`, authHeader),
      ]);
      let nextAgriculture = agRes.status === "fulfilled" ? agRes.value : undefined;
      if (mcRes.status === "fulfilled") setCenterData(mcRes.value);
      if (matRes.status === "fulfilled" && Array.isArray(matRes.value)) setMaturityRuns(matRes.value);

      // Enrich with real 7-day meteorological forecast from Open-Meteo using the
      // farm's real GPS coordinates whenever the backend snapshot has < 7 days.
      const existingForecast = nextAgriculture?.currentWeather?.forecast ?? [];
      if (existingForecast.length < 7) {
        const coords =
          mapRes.status === "fulfilled"
            ? extractFarmCoordinates(mapRes.value?.data)
            : undefined;
        if (coords) {
          const openMeteoDays = await fetchOpenMeteoSevenDayForecast(coords[0], coords[1]);
          if (openMeteoDays.length > 0) {
            const byDate = new Map(openMeteoDays.map((d) => [d.date, d]));
            for (const day of existingForecast) {
              if (day.date) {
                const base = byDate.get(day.date);
                byDate.set(day.date, {
                  ...base,
                  ...day,
                  precipitationMm: day.precipitationMm ?? base?.precipitationMm,
                  precipitationProbability: day.precipitationProbability ?? base?.precipitationProbability,
                  temperatureMax: day.temperatureMax ?? base?.temperatureMax,
                  temperatureMin: day.temperatureMin ?? base?.temperatureMin,
                });
              }
            }
            const mergedForecast = Array.from(byDate.values())
              .sort((a, b) => a.date.localeCompare(b.date))
              .slice(0, 7);
            if (nextAgriculture) {
              nextAgriculture = {
                ...nextAgriculture,
                currentWeather: {
                  ...nextAgriculture.currentWeather,
                  forecast: mergedForecast,
                  rainfallForecastDays: mergedForecast.length,
                },
              };
            } else {
              nextAgriculture = {
                farmId: effectiveFarmId,
                currentWeather: {
                  farmId: effectiveFarmId,
                  status: "READY",
                  provider: "OPEN_METEO",
                  forecast: mergedForecast,
                  rainfallForecastDays: mergedForecast.length,
                },
              } as AgriculturalContext;
            }
          }
        }
      }

      if (nextAgriculture) setAgriculture(nextAgriculture);
    } finally {
      setLoading(false);
    }
  }, [effectiveFarmId]);

  useEffect(() => {
    setContext({ currentPage: "/monitoring", pageKey: "/monitoring" });
  }, [setContext]);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  const workWindows = useMemo(
    () =>
      computeDailyWorkWindows(agriculture?.currentWeather, {
        temperature: contextWeather?.temperature,
        condition: contextWeather?.condition,
        humidity: contextWeather?.humidity,
      }),
    [agriculture?.currentWeather, contextWeather],
  );
  const todayWindow = workWindows[0];
  const selectedDayWindow = workWindows[selectedDayIndex] ?? todayWindow;
  const weatherConflicts = useMemo(
    () => detectWeatherTaskConflicts(workWindows, centerData?.tasks ?? []),
    [workWindows, centerData?.tasks],
  );

  const highRiskCount = useMemo(
    () =>
      (centerData?.diagnoses ?? []).filter((d) => {
        const r = (d.riskLevel || "").toLowerCase();
        return r.includes("high") || r.includes("高") || r.includes("严重");
      }).length,
    [centerData?.diagnoses],
  );

  const mediumRiskCount = useMemo(
    () =>
      (centerData?.diagnoses ?? []).filter((d) => /medium|中/i.test(d.riskLevel || "")).length,
    [centerData?.diagnoses],
  );

  const filteredDiagnoses = useMemo(() => {
    const list = centerData?.diagnoses ?? [];
    if (riskFilter === "high") {
      return list.filter((d) => /high|高|严重/i.test(d.riskLevel || ""));
    }
    if (riskFilter === "medium") {
      return list.filter((d) => /medium|中/i.test(d.riskLevel || ""));
    }
    return list;
  }, [centerData?.diagnoses, riskFilter]);

  const activeDiagnosis = useMemo(() => {
    if (!filteredDiagnoses.length) return undefined;
    return (
      filteredDiagnoses.find((d) => d.diagnosisId === selectedDiagnosisId) ??
      filteredDiagnoses[0]
    );
  }, [filteredDiagnoses, selectedDiagnosisId]);

  const filteredAllTasks = useMemo(() => {
    const list = centerData?.tasks ?? [];
    const q = taskSearch.trim().toLowerCase();
    return list.filter((t) => {
      if (taskPriorityFilter !== "all") {
        const p = (t.priority || "").toLowerCase();
        if (taskPriorityFilter === "high" && !/high|高|urgent|紧急/.test(p)) return false;
        if (taskPriorityFilter === "medium" && !/medium|中|normal/.test(p)) return false;
        if (taskPriorityFilter === "low" && !/low|低|routine/.test(p)) return false;
      }
      if (!q) return true;
      const hay = [
        formatTaskTitle(t.title),
        formatFieldLabel(t.fieldId),
        formatAssignee(t.assignee),
        t.goal || "",
      ]
        .join(" ")
        .toLowerCase();
      return hay.includes(q);
    });
  }, [centerData?.tasks, taskSearch, taskPriorityFilter]);

  const handleReschedule = async (taskId: string, suggestedDate: string) => {
    setReschedulingId(taskId);
    try {
      await rescheduleOperationTask(taskId, suggestedDate);
      setToastMsg(`已将工单顺延至 ${suggestedDate}（适宜作业窗口）`);
      await loadAll();
      window.setTimeout(() => setToastMsg(undefined), 3500);
    } finally {
      setReschedulingId(undefined);
    }
  };

  const askWithPrompt = (prompt: string) => {
    setContext({ currentPage: "/workspace", pageKey: "/workspace" });
    setDraft(prompt);
    openCopilot();
    navigate("/workspace");
  };

  const farmLabel = farm.id > 0 && farm.name !== "未选择农场" ? farm.name : "巫山脆李基地";
  const taskCounts = useMemo(() => {
    let open = 0, inProgress = 0, blocked = 0, completed = 0, cancelled = 0;
    for (const task of centerData?.tasks ?? []) {
      const st = (task.status || "").toUpperCase();
      if (st === "COMPLETED" || st === "DONE") completed++;
      else if (st === "CANCELLED") cancelled++;
      else if (st === "BLOCKED") blocked++;
      else if (st === "IN_PROGRESS" || st === "STARTED") inProgress++;
      else open++;
    }
    return { open, inProgress, blocked, completed, cancelled, total: open + inProgress + blocked + completed + cancelled };
  }, [centerData?.tasks]);
  const openTasksCount = taskCounts.open + taskCounts.inProgress + taskCounts.blocked;
  const completedTasksCount = taskCounts.completed;
  const cancelledTasksCount = taskCounts.cancelled;
  const totalTasksCount = taskCounts.total;
  const completionPct = totalTasksCount > 0 ? Math.round((completedTasksCount / totalTasksCount) * 100) : 0;
  const signalRules = centerData?.signalRules ?? [];
  const visibleRules = showAllRules ? signalRules : signalRules.slice(0, 5);

  return (
    <main className="mc-page">
      {/* Shared Top Sub-Tab Navigation Bar */}
      <header className="mc-topbar">
        <nav className="mc-tabs" role="tablist" aria-label="农情与农事视图">
          <button
            type="button"
            role="tab"
            aria-selected={tab === "overview"}
            className={`mc-tab${tab === "overview" ? " is-active" : ""}`}
            onClick={() => setTab("overview")}
          >
            <CloudRain size={15} />
            <span>农情与作业窗口</span>
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={tab === "inbox"}
            className={`mc-tab${tab === "inbox" ? " is-active" : ""}`}
            onClick={() => setTab("inbox")}
          >
            <Camera size={15} />
            <span>视觉异常收件箱</span>
            {highRiskCount > 0 && <span className="mc-tab-badge is-danger">{highRiskCount}</span>}
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={tab === "tasks"}
            className={`mc-tab${tab === "tasks" ? " is-active" : ""}`}
            onClick={() => setTab("tasks")}
          >
            <ClipboardList size={15} />
            <span>农事任务与日历</span>
            {openTasksCount > 0 && <span className="mc-tab-badge">{openTasksCount}</span>}
          </button>
        </nav>

        <div className="mc-topbar-meta">
          <span className="mc-farm-badge">{farmLabel}</span>
        </div>
      </header>

      {toastMsg && (
        <div className="mc-toast-banner" role="status">
          <CheckCircle2 size={16} />
          <strong>{toastMsg}</strong>
        </div>
      )}

      {loading && !centerData ? (
        <section className="mc-card mc-loading-card">
          <Loader2 size={18} className="kc-spin" />
          <span>正在汇总农情预警、有效积温与农事工单数据…</span>
        </section>
      ) : tab === "overview" ? (
        <>
          {/* AI Morning Action Brief */}
          <section className="mc-brief-bar" aria-label="今日农情行动简报">
            <div className="mc-brief-content">
              <Sparkles size={16} />
              <span>
                <strong>今日行动建议：</strong>
                {todayWindow
                  ? `今日气象 ${todayWindow.condition}（${todayWindow.tempRange}），打药窗口「${WINDOW_LABEL[todayWindow.spray]}」；`
                  : "已同步最新气象与农情规则；"}
                当前有 <strong>{highRiskCount}</strong> 条高风险视觉诊断待复核、<strong>{openTasksCount}</strong> 项未完成农事工单（共 {totalTasksCount} 条台账）。
              </span>
            </div>
            <div className="mc-brief-actions">
              <button
                type="button"
                className="mc-brief-btn mc-brief-btn--ghost"
                onClick={() => setTab("inbox")}
              >
                去分诊异常 <ArrowRight size={13} />
              </button>
              <button
                type="button"
                className="mc-brief-btn mc-brief-btn--solid"
                onClick={() =>
                  askWithPrompt(
                    `请结合${farmLabel}今日气象（${todayWindow?.condition ?? "实况"}，打药窗口：${todayWindow ? WINDOW_LABEL[todayWindow.spray] : "待评估"}）与当前 ${openTasksCount} 项待办工单，给出今天优先执行的农事安排。`,
                  )
                }
              >
                让 AI 生成今日调度单 <ArrowRight size={13} />
              </button>
            </div>
          </section>

          {/* 4 Real KPI Summary Cards */}
          <section className="mc-kpi-grid" aria-label="核心农情指标">
            <article className="mc-kpi-card">
              <div className="mc-kpi-top">
                <span className="mc-kpi-label">今日打药作业窗口</span>
                {todayWindow ? (
                  <span className={`mc-pill is-${todayWindow.spray}`}>
                    {WINDOW_LABEL[todayWindow.spray]} · {todayWindow.condition}
                  </span>
                ) : (
                  <ThermometerSun size={14} className="mc-kpi-icon" />
                )}
              </div>
              <div className="mc-kpi-value">
                {todayWindow
                  ? todayWindow.tempRange
                  : agriculture?.currentWeather?.temperature
                    ? `${agriculture.currentWeather.temperature}°C`
                    : "待更新"}
              </div>
              <span className="mc-kpi-sub">
                {todayWindow
                  ? `降水概率 ${todayWindow.rainProb}% · ${todayWindow.note}`
                  : `14 天累计降雨 ${agriculture?.currentWeather?.rainfall14d ?? 0} mm`}
              </span>
            </article>

            <article className="mc-kpi-card">
              <div className="mc-kpi-top">
                <span className="mc-kpi-label">农情规则预警引擎</span>
                <span className="mc-pill is-avoid">{signalRules.length} 条规则生效</span>
              </div>
              <div className="mc-kpi-value">{signalRules.length} 条规则监控中</div>
              <span className="mc-kpi-sub">覆盖高温、连阴雨、黄化与病斑阈值</span>
            </article>

            <button
              type="button"
              className="mc-kpi-card mc-kpi-card--interactive"
              onClick={() => {
                setRiskFilter(highRiskCount > 0 ? "high" : "all");
                setTab("inbox");
              }}
            >
              <div className="mc-kpi-top">
                <span className="mc-kpi-label">视觉异常待分诊</span>
                <span className="mc-pill is-caution">
                  {highRiskCount} 条高风险 / 共 {centerData?.diagnoses.length ?? 0} 条
                </span>
              </div>
              <div className="mc-kpi-value">
                去分诊异常 <ArrowRight size={15} />
              </div>
              <span className="mc-kpi-sub">含 {maturityRuns.length} 次巡检批次 · 联动图鉴复核</span>
            </button>

            <button
              type="button"
              className="mc-kpi-card mc-kpi-card--interactive mc-kpi-card--ring"
              onClick={() => setTab("tasks")}
            >
              <div className="mc-kpi-ring-copy">
                <span className="mc-kpi-label">农事工单闭环进度</span>
                <div className="mc-kpi-value">
                  {openTasksCount} 未完成 · {completedTasksCount} 已完工
                </div>
                <span className="mc-kpi-sub">
                  共 {totalTasksCount} 条台账（待执行 {taskCounts.open} · 执行中 {taskCounts.inProgress} · 阻塞 {taskCounts.blocked}
                  {cancelledTasksCount > 0 ? ` · 已取消 ${cancelledTasksCount}` : ""}）
                </span>
              </div>
              <CompletionRing percent={completionPct} />
            </button>
          </section>

          {/* Weather x Task Conflict Auto-Check */}
          {weatherConflicts.map((cf) => (
            <div key={cf.taskId} className="mc-conflict-banner">
              <div className="mc-conflict-left">
                <AlertTriangle size={16} />
                <span>
                  <strong>气象排期冲突：</strong>
                  {cf.reason}。建议顺延至 <strong>{cf.suggestedDate}</strong>。
                </span>
              </div>
              <button
                type="button"
                className="mc-conflict-btn"
                disabled={reschedulingId === cf.taskId}
                onClick={() => void handleReschedule(cf.taskId, cf.suggestedDate)}
              >
                {reschedulingId === cf.taskId ? "顺延中…" : `一键顺延至 ${cf.suggestedDate}`}
              </button>
            </div>
          ))}

          <div className="mc-bento">
            <div className="mc-col">
              {/* 7-Day Spray / Fertilize / Harvest Window Matrix */}
              <section className="mc-card">
                <div className="mc-card-head">
                  <h2><CloudRain size={16} /> 未来 7 日农事作业窗口矩阵</h2>
                  <span className="mc-card-sub">实时天气预报动态测算 · 点击日期查看详情</span>
                </div>
                {workWindows.length > 0 ? (
                  <>
                    <div className="mc-matrix-scroller">
                      <div className="mc-matrix-grid">
                        <div className="mc-matrix-row-labels" aria-hidden="true">
                          <span className="mc-matrix-spacer" />
                          <span>打药</span>
                          <span>施肥</span>
                          <span>采收</span>
                        </div>
                        {workWindows.map((w, idx) => {
                          const isGolden = w.spray === "optimal" && !/雨|雪|雷/.test(w.condition);
                          const isSelected = idx === selectedDayIndex;
                          return (
                            <button
                              type="button"
                              key={w.date}
                              className={`mc-matrix-day${isGolden ? " is-golden" : ""}${isSelected ? " is-selected" : ""}`}
                              onClick={() => setSelectedDayIndex(idx)}
                            >
                              <div className="mc-matrix-day__head">
                                <strong>{w.shortDate}</strong>
                                <span className="mc-matrix-day__cond">{w.condition}</span>
                                <small>{w.tempRange}</small>
                              </div>
                              <span className={`mc-pill is-${w.spray}`}>
                                {isGolden ? "黄金窗口" : WINDOW_LABEL[w.spray]}
                              </span>
                              <span className={`mc-pill is-${w.fertilize}`}>{WINDOW_LABEL[w.fertilize]}</span>
                              <span className={`mc-pill is-${w.harvest}`}>{WINDOW_LABEL[w.harvest]}</span>
                            </button>
                          );
                        })}
                      </div>
                    </div>
                    {selectedDayWindow && (
                      <div className="mc-matrix-detail">
                        <div>
                          <strong>{selectedDayWindow.shortDate} 作业建议</strong>
                          <span>
                            {selectedDayWindow.condition} · 气温 {selectedDayWindow.tempRange} · 降水概率{" "}
                            {selectedDayWindow.rainProb}% · {selectedDayWindow.note}
                          </span>
                        </div>
                        <button
                          type="button"
                          className="mc-action-btn"
                          onClick={() =>
                            askWithPrompt(
                              `请结合 ${farmLabel} ${selectedDayWindow.shortDate}（${selectedDayWindow.condition}，${selectedDayWindow.tempRange}，打药：${WINDOW_LABEL[selectedDayWindow.spray]}）的农事作业窗口，安排当日农事执行计划。`,
                            )
                          }
                        >
                          安排该日农事 <ArrowRight size={12} />
                        </button>
                      </div>
                    )}
                  </>
                ) : (
                  <p className="mc-card-sub">当前暂无未来 7 日逐日预报，已保留实况监测与规则预警。</p>
                )}
              </section>

              {/* Real Crisp Plum YoY Accumulated Temperature */}
              <section className="mc-card">
                <div className="mc-card-head">
                  <h2><ThermometerSun size={16} /> 脆李有效积温同比曲线</h2>
                  <span className="mc-card-sub">
                    {centerData?.accumulatedYoY.cropLabel ?? "脆李有效积温（≥10°C 基准）"}
                  </span>
                </div>
                <AccumulatedYoYChart
                  lastYear={centerData?.accumulatedYoY.lastYear ?? 2025}
                  currentYear={centerData?.accumulatedYoY.currentYear ?? 2026}
                  lastSeries={centerData?.accumulatedYoY.lastYearSeries ?? []}
                  thisSeries={centerData?.accumulatedYoY.thisYear ?? []}
                  latestLast={centerData?.accumulatedYoY.latestLastYear}
                  latestThis={centerData?.accumulatedYoY.latestThisYear}
                />
              </section>
            </div>

            <div className="mc-col">
              {/* Real Signal Rules */}
              <section className="mc-card">
                <div className="mc-card-head">
                  <h2><ShieldAlert size={16} /> 农情预警规则库</h2>
                  <span className="mc-card-sub">当前作物生效 {signalRules.length} 条</span>
                </div>
                <div className="mc-rule-list">
                  {visibleRules.map((rule) => {
                    const keyLabel = SIGNAL_KEY_LABELS[rule.signalKey ?? ""] ?? rule.signalKey;
                    const pillCls = rule.priority >= 80 ? "is-avoid" : rule.priority >= 50 ? "is-caution" : "is-optimal";
                    return (
                      <article key={rule.ruleId} className="mc-rule-item">
                        <div className="mc-rule-head">
                          <span>{rule.judgement}</span>
                          <span className={`mc-pill ${pillCls}`}>
                            {keyLabel} {rule.operator ?? ""} {rule.thresholdValue ?? ""} {rule.unit ?? ""}
                          </span>
                        </div>
                        {rule.recommendation && <p>{rule.recommendation}</p>}
                      </article>
                    );
                  })}
                </div>
                {signalRules.length > 5 && (
                  <button
                    type="button"
                    className="mc-rules-more"
                    onClick={() => setShowAllRules((prev) => !prev)}
                  >
                    {showAllRules ? "收起规则列表" : `查看全部 ${signalRules.length} 条规则`}
                    <ArrowRight size={13} />
                  </button>
                )}
              </section>

              {/* Reserved Hardware Extension Slots */}
              <section className="mc-card">
                <div className="mc-card-head">
                  <h2><Cpu size={16} /> 物联感知扩展接口</h2>
                  <span className="mc-pill is-info">即插即用</span>
                </div>
                <div className="mc-iot-reserve">
                  <div className="mc-iot-slot">
                    <strong>土壤墒情与 EC/pH</strong>
                    <span>预留物联协议位，接入后自动替换水肥经验阈值</span>
                  </div>
                  <div className="mc-iot-slot">
                    <strong>智能虫情测报灯</strong>
                    <span>接入后自动触发食心虫/蚜虫诱捕计数预警</span>
                  </div>
                  <div className="mc-iot-slot">
                    <strong>果园小气候站</strong>
                    <span>接入后升级为地块级微气候打药窗口精度</span>
                  </div>
                </div>
              </section>
            </div>
          </div>
        </>
      ) : tab === "inbox" ? (
        <div className="mc-col">
          {/* Tab 2: Visual Exception & Diagnosis Master-Detail Triage Studio */}
          <section className="mc-inbox-toolbar">
            <div className="mc-filter-pills">
              {(
                [
                  ["all", `全部诊断 (${centerData?.diagnoses.length ?? 0})`],
                  ["high", `高风险 (${highRiskCount})`],
                  ["medium", `中风险 (${mediumRiskCount})`],
                  ["maturity", `巡检批次 (${maturityRuns.length})`],
                ] as [RiskFilter, string][]
              ).map(([k, label]) => (
                <button
                  key={k}
                  type="button"
                  className={`mc-filter-pill${k === "high" ? " is-danger-chip" : ""}${riskFilter === k ? " is-active" : ""}`}
                  onClick={() => setRiskFilter(k)}
                >
                  {label}
                </button>
              ))}
            </div>
            <span className="mc-card-sub">点击异常卡片可在右侧展开精检依据与派工入口</span>
          </section>

          {riskFilter === "maturity" ? (
            <section className="mc-card">
              <div className="mc-card-head">
                <h2><Camera size={16} /> 成熟度巡检批次记录</h2>
                <span className="mc-card-sub">共 {maturityRuns.length} 次历史巡检批次</span>
              </div>
              {maturityRuns.length === 0 ? (
                <p className="mc-empty-hint">暂无成熟度巡检批次，可前往「地块空间」发起片区成熟度评估。</p>
              ) : (
                <div className="mc-inbox-grid">
                  {maturityRuns.slice(0, 8).map((run, idx) => (
                    <article key={run.runId ?? idx} className="mc-inbox-card">
                      <div className="mc-inbox-top">
                        <strong>巡检批次 · {(run.createdAt || "").slice(0, 16) || `#${idx + 1}`}</strong>
                        <span className="mc-pill is-info">{stageLabel(run.farmStage)}</span>
                      </div>
                      <p className="mc-inbox-summary">
                        {run.summary || `本轮共评估 ${run.validCameraCount ?? 0} 路有效画面，建议结合日间抓拍复核果实转色进度。`}
                      </p>
                      <div className="mc-inbox-actions">
                        <button type="button" className="mc-action-btn" onClick={() => navigate("/fields")}>
                          <MapPin size={12} /> 地图查看片区
                        </button>
                        <button
                          type="button"
                          className="mc-action-btn is-primary"
                          onClick={() =>
                            askWithPrompt(`请复盘最新成熟度巡检批次（${run.runId ?? ""}），生成采收或管护农事任务草稿。`)
                          }
                        >
                          <ClipboardList size={12} /> 转农事工单
                        </button>
                      </div>
                    </article>
                  ))}
                </div>
              )}
            </section>
          ) : (
            <div className="mc-triage-layout">
              <section className="mc-triage-list">
                {filteredDiagnoses.length === 0 ? (
                  <div className="mc-card mc-empty-box">
                    <p>当前筛选条件下暂无待分诊视觉异常。</p>
                    <button type="button" className="mc-action-btn" onClick={() => navigate("/fields")}>
                      前往地块空间发起实时巡检 <ArrowRight size={13} />
                    </button>
                  </div>
                ) : (
                  <div className="mc-inbox-grid">
                    {filteredDiagnoses.slice(0, 24).map((item) => {
                      const badge = riskBadge(item.riskLevel);
                      const isSelected = activeDiagnosis?.diagnosisId === item.diagnosisId;
                      const lowConfidence = isLowConfidence(item.confidence);
                      return (
                        <article
                          key={item.diagnosisId}
                          className={`mc-inbox-card mc-inbox-card--selectable is-${badge.tone}${isSelected ? " is-selected" : ""}${lowConfidence ? " is-low-confidence" : ""}`}
                          onClick={() => setSelectedDiagnosisId(item.diagnosisId)}
                        >
                          <div className="mc-inbox-top">
                            <strong>{formatFieldLabel(item.fieldId)} · {formatCropLabel(item.crop)}</strong>
                            <div className="mc-inbox-badges">
                              <span className={`mc-pill ${badge.cls}`}>{badge.text}</span>
                              {typeof item.confidence === "number" && (
                                <span className="mc-conf-pill">置信度 {confidencePercent(item.confidence)}</span>
                              )}
                              {lowConfidence && <span className="mc-pill is-caution">低置信度 · 待复核</span>}
                            </div>
                          </div>
                          {item.title && (
                            <p className="mc-inbox-title">
                              {lowConfidence ? "待确认方向：" : "初步结论："}{formatDiagnosisSummary(item.title)}
                            </p>
                          )}
                          {item.imageUrl && (
                            <div className="mc-inbox-thumb">
                              <img src={item.imageUrl} alt={`${formatFieldLabel(item.fieldId)} 现场原图`} loading="lazy" />
                              <span className="mc-inbox-thumb__tag">现场原图</span>
                            </div>
                          )}
                          <p className="mc-inbox-summary">{formatDiagnosisSummary(item.summary)}</p>
                          <div className="mc-inbox-footer">
                            <span className="mc-inbox-time">{(item.createdAt || "").slice(0, 16) || "近期"}</span>
                            <div className="mc-inbox-inline-links" onClick={(e) => e.stopPropagation()}>
                              <button
                                type="button"
                                onClick={() =>
                                  navigate(
                                    `/knowledge?q=${encodeURIComponent((item.summary || item.crop || "脆李病害").slice(0, 16))}`,
                                  )
                                }
                              >
                                图鉴复核
                              </button>
                              <span>·</span>
                              <button type="button" onClick={() => navigate("/fields")}>
                                地图定位
                              </button>
                              <span>·</span>
                              <button
                                type="button"
                                className="is-accent"
                                onClick={() =>
                                  askWithPrompt(
                                    `基于诊断记录 ${item.diagnosisId}（${item.fieldId || farmLabel}，风险：${badge.text}，结论：${(item.summary || "").slice(0, 80)}），请生成一条可执行的农事防治工单并推荐适宜打药窗口。`,
                                  )
                                }
                              >
                                转工单
                              </button>
                            </div>
                          </div>
                        </article>
                      );
                    })}
                  </div>
                )}
              </section>

              {activeDiagnosis && (() => {
                const badge = riskBadge(activeDiagnosis.riskLevel);
                const lowConfidence = isLowConfidence(activeDiagnosis.confidence);
                const gallery = (activeDiagnosis.imageUrls?.length
                  ? activeDiagnosis.imageUrls
                  : activeDiagnosis.imageUrl
                    ? [activeDiagnosis.imageUrl]
                    : []).filter(Boolean);
                const confidenceText = confidencePercent(activeDiagnosis.confidence);
                const knownTitle = activeDiagnosis.title ? formatDiagnosisSummary(activeDiagnosis.title) : "";
                return (
                  <aside className="mc-card mc-triage-detail" aria-label="视觉诊断精检详情">
                    <div className="mc-triage-detail__head">
                      <div>
                        <h3>
                          {formatFieldLabel(activeDiagnosis.fieldId)} · {formatCropLabel(activeDiagnosis.crop)}
                        </h3>
                        {knownTitle && (
                          <p className="mc-triage-detail__title">
                            {lowConfidence ? "待确认方向：" : "初步结论："}{knownTitle}
                          </p>
                        )}
                        <small>
                          检测时间：{(activeDiagnosis.createdAt || "").slice(0, 16) || "近期"}
                          {typeof activeDiagnosis.confidence === "number"
                            ? ` · 置信度 ${confidenceText}`
                            : ""}
                        </small>
                      </div>
                      <span className={`mc-pill ${badge.cls}`}>{badge.text}</span>
                    </div>

                    {lowConfidence && (
                      <div className="mc-low-conf-banner" role="note">
                        <AlertTriangle size={16} />
                        <div>
                          <strong>低置信度诊断（{confidenceText}），尚不能作为确诊病名</strong>
                          <span>
                            该结论低于 {Math.round(LOW_CONFIDENCE_THRESHOLD * 100)}% 复核阈值。请先对照现场原图核验，再由专家复核后决定是否处置。
                          </span>
                        </div>
                      </div>
                    )}

                    {gallery.length > 0 ? (
                      <div className={`mc-triage-detail__media${gallery.length > 1 ? " is-multi" : ""}`}>
                        <div className="mc-triage-detail__gallery">
                          {gallery.slice(0, 4).map((url, index) => (
                            <img
                              key={`${url}-${index}`}
                              src={url}
                              alt={`${formatFieldLabel(activeDiagnosis.fieldId)} 现场原图 ${index + 1}`}
                              loading="lazy"
                            />
                          ))}
                        </div>
                        <span className="mc-triage-detail__media-caption">现场原图核验 · 共 {gallery.length} 张</span>
                      </div>
                    ) : (
                      <div className="mc-triage-detail__placeholder">
                        <ImageOff size={20} />
                        <span>该诊断记录未附带现场原图，无法完成原图核验；请现场补拍后再复核。</span>
                      </div>
                    )}

                    <div className="mc-triage-detail__evidence">
                      <strong><BookOpen size={14} /> 诊断摘要与处置依据</strong>
                      <p>{formatDiagnosisSummary(activeDiagnosis.summary)}</p>
                    </div>

                    <div className="mc-triage-detail__actions">
                      <button
                        type="button"
                        className="mc-btn-primary-full"
                        onClick={() => {
                          if (lowConfidence) {
                            navigate(`/diagnosis/${encodeURIComponent(activeDiagnosis.diagnosisId)}`);
                            return;
                          }
                          askWithPrompt(
                            `基于诊断记录 ${activeDiagnosis.diagnosisId}（${activeDiagnosis.fieldId || farmLabel}，风险：${badge.text}，结论：${(activeDiagnosis.summary || "").slice(0, 80)}），请生成一条可执行的农事防治工单并推荐适宜打药窗口。`,
                          );
                        }}
                      >
                        <ClipboardList size={15} /> {lowConfidence ? "查看原图并提交专家复核" : "一键转为农事处置工单"}
                      </button>
                      <div className="mc-triage-detail__sub-actions">
                        <button
                          type="button"
                          className="mc-btn-outline"
                          onClick={() => navigate(`/diagnosis/${encodeURIComponent(activeDiagnosis.diagnosisId)}`)}
                        >
                          <BookOpen size={13} /> 查看诊断详情与原图
                        </button>
                        <button
                          type="button"
                          className="mc-btn-outline"
                          onClick={() =>
                            navigate(
                              `/knowledge?q=${encodeURIComponent((activeDiagnosis.summary || activeDiagnosis.crop || "脆李病害").slice(0, 16))}`,
                            )
                          }
                        >
                          <BookOpen size={13} /> 知识图鉴复核
                        </button>
                        <button type="button" className="mc-btn-outline" onClick={() => navigate("/fields")}>
                          <MapPin size={13} /> 地图定位片区
                        </button>
                      </div>
                    </div>
                  </aside>
                );
              })()}
            </div>
          )}

          {/* Phase 2 Preview: Cross-Day Same-Camera Growth Timeline */}
          <section className="mc-card">
            <div className="mc-card-head">
              <h2><History size={16} /> 同机位跨日生长对比轴</h2>
              <span className="mc-pill is-caution">二期演示预览 · 接入日间定时抓拍后自动沉淀</span>
            </div>
            <div className="mc-growth-grid">
              {GROWTH_TIMELINE_PREVIEW.map((frame) => (
                <article key={frame.id} className="mc-growth-card">
                  <img src={frame.imageUrl} alt={frame.stageLabel} loading="lazy" />
                  <div className="mc-growth-body">
                    <strong>{frame.stageLabel} · {frame.dateLabel}</strong>
                    <small>{frame.cameraLabel}</small>
                    <small>{frame.metrics}</small>
                  </div>
                </article>
              ))}
            </div>
          </section>
        </div>
      ) : (
        /* Tab 3: Full Operations Task Ledger, Calendar & Execution Archive */
        <div className="mc-col">
          <div className="mc-ops-subbar">
            <div className="mc-ops-subtabs">
              <button
                type="button"
                className={`mc-filter-pill${opsScope === "all" && opsSubView === "tasks" ? " is-active" : ""}`}
                onClick={() => { setOpsScope("all"); setOpsSubView("tasks"); }}
              >
                本场全部工单 ({totalTasksCount})
              </button>
              {(
                [
                  ["tasks", "当前农场台账"],
                  ["calendar", "任务日历"],
                  ["records", "执行档案"],
                ] as [OpsSubView, string][]
              ).map(([k, label]) => (
                <button
                  key={k}
                  type="button"
                  className={`mc-filter-pill${opsScope === "farm" && opsSubView === k ? " is-active" : ""}`}
                  onClick={() => { setOpsScope("farm"); setOpsSubView(k); }}
                >
                  {label}
                </button>
              ))}
            </div>
            <button
              type="button"
              className="mc-action-btn is-primary"
              onClick={() =>
                askWithPrompt(`请帮我为 ${farmLabel} 新建一条农事工单草稿，并自动校验近 7 日施药气象窗口与安全红线。`)
              }
            >
              + 发起 AI 工单草案
            </button>
          </div>

          <section className="mc-card">
            {opsScope === "all" && opsSubView === "tasks" ? (
              <>
                <div className="mc-ledger-head">
                  <div className="mc-ledger-title">
                    <h2>农事任务台账</h2>
                    <span className="mc-pill is-info">{openTasksCount} 项未完成 / 共 {totalTasksCount} 项</span>
                  </div>
                  <div className="mc-ledger-tools">
                    <label className="mc-search-input">
                      <Search size={14} />
                      <input
                        type="search"
                        value={taskSearch}
                        onChange={(e) => setTaskSearch(e.target.value)}
                        placeholder="搜索工单、负责人、地块…"
                        aria-label="搜索农事工单"
                      />
                    </label>
                    <div className="mc-priority-chips" role="group" aria-label="按优先级筛选">
                      {(
                        [
                          ["all", "全部"],
                          ["high", "高优先"],
                          ["medium", "中优先"],
                          ["low", "常规"],
                        ] as [TaskPriorityFilter, string][]
                      ).map(([k, label]) => (
                        <button
                          key={k}
                          type="button"
                          className={`mc-chip-mini${taskPriorityFilter === k ? " is-active" : ""}`}
                          onClick={() => setTaskPriorityFilter(k)}
                        >
                          {label}
                        </button>
                      ))}
                    </div>
                  </div>
                </div>

                <div className="mc-table-wrap">
                  <table className="mc-window-table mc-ledger-table">
                    <thead>
                      <tr>
                        <th>工单名称</th>
                        <th>归属地块</th>
                        <th>状态</th>
                        <th>优先级</th>
                        <th>计划日期 / 负责人</th>
                        <th style={{ textAlign: "right" }}>操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {filteredAllTasks.length === 0 ? (
                        <tr>
                          <td colSpan={6} className="mc-card-sub" style={{ textAlign: "center", padding: "26px 0" }}>
                            暂无匹配的农事工单记录
                          </td>
                        </tr>
                      ) : (
                        filteredAllTasks.map((t) => {
                          const statusMeta = taskStatusMeta(t.status);
                          const overdue = isOverdueTask(t);
                          const pr = formatPriority(t.priority);
                          return (
                            <tr key={t.taskId}>
                              <td>
                                <strong className="mc-task-title">{formatTaskTitle(t.title)}</strong>
                                {t.goal && <div className="mc-task-goal">{t.goal}</div>}
                              </td>
                              <td>{formatFieldLabel(t.fieldId)}</td>
                              <td>
                                <span className="mc-task-status-cell">
                                  <span className={`mc-pill ${statusMeta.cls}`}>{statusMeta.label}</span>
                                  {overdue && <span className="mc-pill is-avoid">已逾期</span>}
                                </span>
                              </td>
                              <td>
                                <span className={`mc-priority-dot ${pr.cls}`}>
                                  <i aria-hidden="true" />
                                  {pr.text}
                                </span>
                              </td>
                              <td className="mc-card-sub mc-tabular">
                                {(t.scheduledFor || t.createdAt || "").slice(0, 10) || "待排期"} / {formatAssignee(t.assignee)}
                              </td>
                              <td style={{ textAlign: "right" }}>
                                <button
                                  type="button"
                                  className="mc-row-link"
                                  onClick={() =>
                                    askWithPrompt(`查看工单 ${t.taskId}（${t.title || "农事工单"}）的执行详情、排期建议与完工反馈。`)
                                  }
                                >
                                  查看与调度 →
                                </button>
                              </td>
                            </tr>
                          );
                        })
                      )}
                    </tbody>
                  </table>
                </div>
                <div className="mc-ledger-foot">
                  {filteredAllTasks.length === totalTasksCount
                    ? `共 ${totalTasksCount} 条记录`
                    : `当前显示 ${filteredAllTasks.length} 条 / 共 ${totalTasksCount} 条记录`}
                </div>
              </>
            ) : (
              <OperationsTaskView
                key={`${effectiveFarmId}:${fieldId ?? ""}:${opsSubView}`}
                farmId={effectiveFarmId}
                fieldId={fieldId}
                view={opsSubView}
                professional
                allowBatch={role === "admin" && opsSubView === "tasks"}
                onOpenTask={(taskId) => {
                  useAIContextStore.getState().setContext({ taskId });
                  const copilot = useCopilotStore.getState();
                  copilot.closeAnalysis();
                  copilot.setContext(undefined);
                  copilot.setDraft(`查看任务 ${taskId} 的详情和执行反馈。`);
                  navigate("/workspace");
                }}
              />
            )}
          </section>
        </div>
      )}
    </main>
  );
}
