import { useCallback, useEffect, useMemo, useState } from "react";
import { useNavigate, useSearchParams } from "react-router";
import {
  AlertTriangle,
  ArrowRight,
  BookOpen,
  CalendarClock,
  Camera,
  CheckCircle2,
  ClipboardList,
  CloudRain,
  Cpu,
  History,
  Loader2,
  MapPin,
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
import {
  GROWTH_TIMELINE_PREVIEW,
  computeDailyWorkWindows,
  detectWeatherTaskConflicts,
  fetchMonitoringCenter,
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

const WINDOW_LABEL: Record<WindowLevel, string> = {
  optimal: "适宜",
  caution: "注意",
  avoid: "不宜",
};

function riskBadge(risk?: string): { text: string; cls: string } {
  const r = (risk || "").toLowerCase();
  if (r.includes("high") || r.includes("高") || r.includes("严重")) return { text: "高风险", cls: "is-avoid" };
  if (r.includes("medium") || r.includes("中")) return { text: "中风险", cls: "is-caution" };
  return { text: "低风险", cls: "is-optimal" };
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
  const toPath = (pts: AccumulatedPoint[]) =>
    pts
      .map((p) => {
        const x = 38 + dayOfYearRatio(p.date) * 500;
        const y = 160 - (p.accTemp / maxVal) * 135;
        return `${x.toFixed(1)},${y.toFixed(1)}`;
      })
      .join(" ");

  return (
    <div className="mc-yoy-wrap">
      <div className="mc-yoy-legend">
        <span>
          <i className="mc-yoy-dot" style={{ background: "#143328" }} />
          {currentYear} 年累计：{latestThis != null ? `${latestThis.toFixed(1)} °C·d` : "—"}
        </span>
        <span>
          <i className="mc-yoy-dot" style={{ background: "#60a5fa" }} />
          {lastYear} 年同期：{latestLast != null ? `${latestLast.toFixed(1)} °C·d` : "—"}
        </span>
        <span className="mc-pill is-info">≥10°C 脆李有效积温</span>
      </div>
      <svg className="mc-yoy-svg" viewBox="0 0 560 185" role="img" aria-label="脆李有效积温同比曲线">
        {[0, 0.25, 0.5, 0.75, 1].map((r) => {
          const y = 160 - r * 135;
          return (
            <g key={r}>
              <line x1="38" y1={y} x2="538" y2={y} stroke="#edf2ef" strokeWidth="1" />
              <text x="32" y={y + 4} textAnchor="end" fontSize="10" fill="#7c9186">
                {Math.round(maxVal * r)}
              </text>
            </g>
          );
        })}
        {lastSeries.length > 1 && (
          <polyline fill="none" stroke="#60a5fa" strokeWidth="2.2" strokeDasharray="5 4" points={toPath(lastSeries)} />
        )}
        {thisSeries.length > 1 && (
          <polyline fill="none" stroke="#143328" strokeWidth="2.6" points={toPath(thisSeries)} />
        )}
        {["1月", "3月", "5月", "7月", "9月", "11月"].map((m, i) => (
          <text key={m} x={38 + i * 100} y="178" textAnchor="middle" fontSize="10.5" fill="#687d72">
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
  const referenceDate = useAIContextStore((s) => s.context.referenceDate)?.slice(0, 10);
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
  const [agriculture, setAgriculture] = useState<AgriculturalContext>();
  const [centerData, setCenterData] = useState<MonitoringCenterData>();
  const [maturityRuns, setMaturityRuns] = useState<MaturityReport[]>([]);
  const [loading, setLoading] = useState(true);
  const [reschedulingId, setReschedulingId] = useState<string>();
  const [toastMsg, setToastMsg] = useState<string>();

  const effectiveFarmId = farm.id > 0 ? farm.id : 7;

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [agRes, mcRes, matRes] = await Promise.allSettled([
        loadAgriculturalContext(effectiveFarmId, referenceDate),
        fetchMonitoringCenter(effectiveFarmId),
        getMaturityRuns(effectiveFarmId),
      ]);
      if (agRes.status === "fulfilled") setAgriculture(agRes.value);
      if (mcRes.status === "fulfilled") setCenterData(mcRes.value);
      if (matRes.status === "fulfilled" && Array.isArray(matRes.value)) setMaturityRuns(matRes.value);
    } finally {
      setLoading(false);
    }
  }, [effectiveFarmId, referenceDate]);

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
  const openTasksCount = (centerData?.taskStats.open ?? 0) + (centerData?.taskStats.inProgress ?? 0);

  return (
    <main className="mc-page">
      <header className="mc-header">
        <div className="mc-header-left">
          <span className="mc-eyebrow">农情预警与农事执行中枢</span>
          <div className="mc-title-row">
            <h1>农情预警与农事执行中心</h1>
            <span className="mc-farm-badge">{farmLabel}</span>
          </div>
        </div>

        <nav className="mc-tabs" role="tablist" aria-label="农情与农事视图">
          <button
            type="button"
            role="tab"
            aria-selected={tab === "overview"}
            className={`mc-tab${tab === "overview" ? " is-active" : ""}`}
            onClick={() => setTab("overview")}
          >
            <CloudRain size={14} /> 农情与作业窗口
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={tab === "inbox"}
            className={`mc-tab${tab === "inbox" ? " is-active" : ""}`}
            onClick={() => setTab("inbox")}
          >
            <Camera size={14} /> 视觉异常收件箱
            {highRiskCount > 0 && <span className="mc-tab-badge">{highRiskCount}</span>}
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={tab === "tasks"}
            className={`mc-tab${tab === "tasks" ? " is-active" : ""}`}
            onClick={() => setTab("tasks")}
          >
            <ClipboardList size={14} /> 农事任务与日历
            {openTasksCount > 0 && <span className="mc-tab-badge">{openTasksCount}</span>}
          </button>
        </nav>
      </header>

      {/* AI Morning Action Brief */}
      <section className="mc-brief-bar" aria-label="今日农情行动简报">
        <div className="mc-brief-content">
          <Sparkles size={17} />
          <span>
            <strong>今日行动建议：</strong>
            {todayWindow
              ? `今日气象 ${todayWindow.condition}（${todayWindow.tempRange}），打药窗口「${WINDOW_LABEL[todayWindow.spray]}」；`
              : "已同步最新气象与农情规则；"}
            当前有 <strong>{highRiskCount}</strong> 条高风险视觉诊断待复核、<strong>{openTasksCount}</strong> 项待办农事工单。
          </span>
        </div>
        <div className="mc-brief-actions">
          <button type="button" className="mc-brief-btn" onClick={() => setTab("inbox")}>
            去分诊异常 <ArrowRight size={13} />
          </button>
          <button
            type="button"
            className="mc-brief-btn"
            onClick={() =>
              askWithPrompt(
                `请结合${farmLabel}今日气象（${todayWindow?.condition ?? "实况"}，打药窗口：${todayWindow ? WINDOW_LABEL[todayWindow.spray] : "待评估"}）与当前 ${openTasksCount} 项待办工单，给出今天优先执行的农事安排。`,
              )
            }
          >
            让 AI 生成今日调度单
          </button>
        </div>
      </section>

      {toastMsg && (
        <div className="mc-conflict-banner" style={{ background: "#ecfdf5", borderColor: "#a7f3d0", color: "#065f46" }}>
          <div className="mc-conflict-left">
            <CheckCircle2 size={16} />
            <strong>{toastMsg}</strong>
          </div>
        </div>
      )}

      {/* 4 Real KPI Summary Cards */}
      <section className="mc-kpi-grid" aria-label="核心农情指标">
        <article className="mc-kpi-card">
          <span className="mc-kpi-label">
            今日打药作业窗口 <ThermometerSun size={14} />
          </span>
          <div className="mc-kpi-value">
            {todayWindow ? (
              <span className={`mc-pill is-${todayWindow.spray}`}>
                {WINDOW_LABEL[todayWindow.spray]} · {todayWindow.condition}
              </span>
            ) : (
              <span>{agriculture?.currentWeather?.temperature ? `${agriculture.currentWeather.temperature}°C` : "加载中"}</span>
            )}
          </div>
          <span className="mc-kpi-sub">
            {todayWindow
              ? `气温 ${todayWindow.tempRange} · 降水概率 ${todayWindow.rainProb}%`
              : `14 天累计降雨 ${agriculture?.currentWeather?.rainfall14d ?? 0} mm`}
          </span>
        </article>

        <article className="mc-kpi-card">
          <span className="mc-kpi-label">
            农情规则预警引擎 <ShieldAlert size={14} />
          </span>
          <div className="mc-kpi-value">{centerData?.signalRules.length ?? 0} 条规则生效</div>
          <span className="mc-kpi-sub">覆盖高温、连阴雨、黄化与病斑阈值</span>
        </article>

        <article className="mc-kpi-card">
          <span className="mc-kpi-label">
            视觉异常待分诊 <Camera size={14} />
          </span>
          <div className="mc-kpi-value">
            {highRiskCount} 条高风险
            <span className="mc-pill is-info">共 {centerData?.diagnoses.length ?? 0} 条</span>
          </div>
          <span className="mc-kpi-sub">联动 24 路巡园球机 · 含 {maturityRuns.length} 次巡检批次</span>
        </article>

        <article className="mc-kpi-card">
          <span className="mc-kpi-label">
            农事工单闭环进度 <CalendarClock size={14} />
          </span>
          <div className="mc-kpi-value">
            {openTasksCount} 待办 / {centerData?.taskStats.completed ?? 0} 已完工
          </div>
          <span className="mc-kpi-sub">共 {centerData?.taskStats.total ?? 0} 条全生命周期台账</span>
        </article>
      </section>

      {loading && !centerData ? (
        <section className="mc-card" style={{ display: "flex", alignItems: "center", gap: 10 }}>
          <Loader2 size={18} className="kc-spin" /> 正在汇总农情预警、有效积温与农事工单数据…
        </section>
      ) : tab === "overview" ? (
        <>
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
                  <span className="mc-card-sub">实时天气预报动态测算</span>
                </div>
                {workWindows.length > 0 ? (
                  <table className="mc-window-table">
                    <thead>
                      <tr>
                        <th>日期</th>
                        <th>天气 / 气温</th>
                        <th>打药</th>
                        <th>施肥</th>
                        <th>采收</th>
                        <th>建议</th>
                      </tr>
                    </thead>
                    <tbody>
                      {workWindows.map((w) => (
                        <tr key={w.date}>
                          <td><strong>{w.shortDate}</strong></td>
                          <td>{w.condition} · {w.tempRange}</td>
                          <td><span className={`mc-pill is-${w.spray}`}>{WINDOW_LABEL[w.spray]}</span></td>
                          <td><span className={`mc-pill is-${w.fertilize}`}>{WINDOW_LABEL[w.fertilize]}</span></td>
                          <td><span className={`mc-pill is-${w.harvest}`}>{WINDOW_LABEL[w.harvest]}</span></td>
                          <td className="mc-card-sub">{w.note}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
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
                  <span className="mc-card-sub">实时生效 · {centerData?.signalRules.length ?? 0} 条</span>
                </div>
                <div className="mc-rule-list">
                  {(centerData?.signalRules ?? []).slice(0, 6).map((rule) => (
                    <div key={rule.ruleId} className="mc-rule-item">
                      <div className="mc-rule-head">
                        <span>{rule.judgement}</span>
                        <span className="mc-pill is-caution">
                          {({
                            rainfall_24h: "24小时降雨",
                            rainfall_14d: "14天累计降雨",
                            rain_probability: "降雨概率",
                            wind_speed: "风速",
                            temperature_min: "最低气温",
                            temperature_max: "最高气温",
                            humidity: "空气湿度",
                            spray_interval_days: "施药间隔期",
                            phi_days: "采前安全间隔",
                          } as Record<string, string>)[rule.signalKey ?? ""] ?? rule.signalKey} {rule.operator ?? ""} {rule.thresholdValue ?? ""} {rule.unit ?? ""}
                        </span>
                      </div>
                      {rule.recommendation && <p>{rule.recommendation}</p>}
                    </div>
                  ))}
                </div>
              </section>

              {/* Reserved Hardware Extension Slots */}
              <section className="mc-card">
                <div className="mc-card-head">
                  <h2><Cpu size={16} /> 物联感知扩展接口</h2>
                  <span className="mc-pill is-info">支持即插即用</span>
                </div>
                <div className="mc-iot-reserve">
                  <div className="mc-iot-slot">
                    <strong>土壤墒情与 EC/pH</strong>
                    <span>已预留物联协议位，接入后自动替换水肥经验阈值</span>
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
          {/* Real Visual Exception & Diagnosis Triage Inbox */}
          <section className="mc-card">
            <div className="mc-filter-row">
              <div className="mc-card-head" style={{ marginBottom: 0 }}>
                <h2><Camera size={16} /> 视觉异常与风险诊断收件箱</h2>
                <span className="mc-card-sub">一键联动知识图鉴复核、地图定位与派工</span>
              </div>
              <div className="mc-filter-pills">
                {(
                  [
                    ["all", `全部诊断 (${centerData?.diagnoses.length ?? 0})`],
                    ["high", `高风险 (${highRiskCount})`],
                    ["medium", "中风险"],
                    ["maturity", `巡检批次 (${maturityRuns.length})`],
                  ] as [RiskFilter, string][]
                ).map(([k, label]) => (
                  <button
                    key={k}
                    type="button"
                    className={`mc-filter-pill${riskFilter === k ? " is-active" : ""}`}
                    onClick={() => setRiskFilter(k)}
                  >
                    {label}
                  </button>
                ))}
              </div>
            </div>

            {riskFilter === "maturity" ? (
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
            ) : (
              <div className="mc-inbox-grid">
                {filteredDiagnoses.slice(0, 10).map((item) => {
                  const badge = riskBadge(item.riskLevel);
                  return (
                    <article key={item.diagnosisId} className="mc-inbox-card">
                      <div className="mc-inbox-top">
                        <strong>{formatCropLabel(item.crop)} · {formatFieldLabel(item.fieldId)}</strong>
                        <span className={`mc-pill ${badge.cls}`}>{badge.text}</span>
                      </div>
                      <p className="mc-inbox-summary">
                        {formatDiagnosisSummary(item.summary)}
                      </p>
                      <div className="mc-inbox-meta">
                        <span>时间：{(item.createdAt || "").slice(0, 16) || "近期"}</span>
                        {typeof item.confidence === "number" && (
                          <span>置信度：{Math.round(item.confidence * 100)}%</span>
                        )}
                      </div>
                      <div className="mc-inbox-actions">
                        <button
                          type="button"
                          className="mc-action-btn"
                          onClick={() => navigate(`/knowledge?q=${encodeURIComponent((item.summary || item.crop || "脆李病害").slice(0, 16))}`)}
                        >
                          <BookOpen size={12} /> 图鉴复核
                        </button>
                        <button type="button" className="mc-action-btn" onClick={() => navigate("/fields")}>
                          <MapPin size={12} /> 地图定位
                        </button>
                        <button
                          type="button"
                          className="mc-action-btn is-primary"
                          onClick={() =>
                            askWithPrompt(
                              `基于诊断记录 ${item.diagnosisId}（${item.fieldId || farmLabel}，风险：${badge.text}，结论：${(item.summary || "").slice(0, 80)}），请生成一条可执行的农事防治工单并推荐适宜打药窗口。`,
                            )
                          }
                        >
                          <ClipboardList size={12} /> 转工单
                        </button>
                      </div>
                    </article>
                  );
                })}
              </div>
            )}
          </section>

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
        <section className="mc-card">
          <div className="mc-filter-row">
            <div className="mc-card-head" style={{ marginBottom: 0 }}>
              <h2><ClipboardList size={16} /> 农事任务排期与执行闭环</h2>
              <span className="mc-card-sub">全生命周期农事工单、日历排期与完工留痕台账</span>
            </div>
            <div className="mc-ops-subtabs">
              <button
                type="button"
                className={`mc-filter-pill${opsScope === "all" && opsSubView === "tasks" ? " is-active" : ""}`}
                onClick={() => { setOpsScope("all"); setOpsSubView("tasks"); }}
              >
                全基地工单 ({centerData?.taskStats.total ?? 0})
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
          </div>

          {opsScope === "all" && opsSubView === "tasks" ? (
            <table className="mc-window-table">
              <thead>
                <tr>
                  <th>工单名称</th>
                  <th>归属地块</th>
                  <th>状态</th>
                  <th>优先级</th>
                  <th>计划日期 / 负责人</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {(centerData?.tasks ?? []).length === 0 ? (
                  <tr><td colSpan={6} className="mc-card-sub" style={{ textAlign: "center", padding: "20px 0" }}>暂无农事工单记录</td></tr>
                ) : (centerData?.tasks ?? []).slice(0, 14).map((t) => {
                  const stCls =
                    t.status === "COMPLETED" ? "is-optimal" : t.status === "IN_PROGRESS" ? "is-info" : t.status === "CANCELLED" ? "is-avoid" : "is-caution";
                  const stLabel =
                    t.status === "COMPLETED" ? "已完工" : t.status === "IN_PROGRESS" ? "执行中" : t.status === "CANCELLED" ? "已取消" : "待执行";
                  return (
                    <tr key={t.taskId}>
                      <td>
                        <strong>{formatTaskTitle(t.title)}</strong>
                        {t.goal && <div className="mc-card-sub" style={{ maxWidth: 340, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>{t.goal}</div>}
                      </td>
                      <td>{formatFieldLabel(t.fieldId)}</td>
                      <td><span className={`mc-pill ${stCls}`}>{stLabel}</span></td>
                      <td>{(() => { const pr = formatPriority(t.priority); return <span className={`mc-pill ${pr.cls}`}>{pr.text}</span>; })()}</td>
                      <td className="mc-card-sub">{(t.scheduledFor || t.createdAt || "").slice(0, 10) || "待排期"} · {formatAssignee(t.assignee)}</td>
                      <td>
                        <button
                          type="button"
                          className="mc-action-btn"
                          onClick={() => askWithPrompt(`查看工单 ${t.taskId}（${t.title || "农事工单"}）的执行详情、排期建议与完工反馈。`)}
                        >
                          查看与调度
                        </button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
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
      )}
    </main>
  );
}
