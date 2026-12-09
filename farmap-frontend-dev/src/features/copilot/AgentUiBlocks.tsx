import { lazy, Suspense, useEffect, useState, type FormEvent, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { AlertTriangle, ArrowUpRight, BookOpen, CalendarDays, Camera, ChartNoAxesCombined, ChevronDown, CloudSun, Leaf, ListChecks, Map, Maximize2, Network, Sprout } from "lucide-react";
import { Modal } from "antd";
import type { AgentRun } from "@/features/agent/contract";
import { approveAgentAction, getAgentRun, rejectAgentAction } from "@/features/agent/service";
import { InlineEditableApprovalCard, approvalItemsFromAgentRun, approvalItemsFromAgentRuns, type ApprovalWorkOrderItem, type EditableApprovalParams } from "./InlineEditableApprovalCard";
import { getMaturityRun } from "@/features/maturity/service";
import { OperationTaskFeedback, PlanFromAnalysis } from "./OperationsChatArtifacts";
import { WeatherPresentationCard } from "./WeatherPresentationCard";
import { OperationsTaskView } from "./OperationsTaskViews";
import { prepareCopilotTaskBatch } from "./service";
import { PlumPhenologyTimeline } from "./blocks/PlumPhenologyTimeline";
import { SprayWeatherWindowCard } from "./blocks/SprayWeatherWindowCard";
import { PestComparisonCard } from "./blocks/PestComparisonCard";
import { ComparisonMatrixCard } from "./blocks/ComparisonMatrixCard";
import { ActionChecklistCard } from "./blocks/ActionChecklistCard";
import { MemoryProposalCard } from "./blocks/MemoryProposalCard";
import { AgronomyOntologyGraphCard } from "./blocks/AgronomyOntologyGraphCard";
import { CameraMonitorCard } from "./blocks/CameraMonitorCard";
import { operationsViews } from "@/routes/navigation";
import PlanningRecommendations from "@/features/pro-workspaces/PlanningRecommendations";
import { detailRoute, parseUiBlock, uiId, workspaceNavigationTitles, type AgentUiAction, type AgentUiBlock, type BlockComponentType, type BlockData, type BlockItem, type DraftTaskPayload, type MaturityStage } from "./uiBlocks";
import "./agent-ui-blocks.css";

type BlockActions = {
  onPrompt: (message: string) => void;
  onSelectField?: (id: string) => void;
  onOpenDetail?: (route: string) => void;
  onOpenAnalysis?: (runId: string, farmId?: number, fieldId?: string) => void;
  onDraftTask?: (payload: DraftTaskPayload) => void;
  onOpenEvidence?: (evidenceId: string) => void;
  busy?: boolean;
};
type ContentProps = BlockActions & { block: AgentUiBlock; onDraftBatch?: (tasks: DraftTaskPayload[]) => void };

const LazyEChartsAnalyticsCard = lazy(() => import("./blocks/EChartsAnalyticsCard")
  .then((module) => ({ default: module.EChartsAnalyticsCard })));
const LazyEvidenceTrendChart = lazy(() => import("./blocks/EvidenceTrendChart")
  .then((module) => ({ default: module.EvidenceTrendChart })));
const LazyEmbeddedSpatialMapCard = lazy(() => import("./blocks/EmbeddedSpatialMapCard")
  .then((module) => ({ default: module.EmbeddedSpatialMapCard })));

const blockStatus = { ready: "已获取", loading: "读取中", unavailable: "暂无数据", "needs-input": "待补充", completed: "已完成", failed: "暂不可用" };
const runStatus: Record<AgentRun["status"], string> = {
  CREATED: "等待准备草稿", PLANNING: "正在制定计划", WAITING_FOR_APPROVAL: "等待确认", RUNNING: "工作流正在处理",
  COMPLETED: "工作流已完成", FAILED: "工作流失败", CANCELLED: "已中止",
};
const stepStatus = { PENDING: "等待执行", RUNNING: "进行中", COMPLETED: "已完成", FAILED: "失败", SKIPPED: "已跳过" };
const observationQualityLabels: Record<string, string> = { USABLE: "可判读", INSUFFICIENT: "证据不足", UNKNOWN: "未确认" };

function showValue(item: BlockItem) {
  if (item.value === undefined) return "";
  return [item.value, item.unit].filter((value) => value !== undefined && value !== "").join(" ");
}

function DataRows({ block }: ContentProps) {
  const metrics = block.data?.metrics ?? [];
  const items = block.data?.items ?? [];
  return <>
    {metrics.length > 0 && <dl className="farmap-block__metrics">{metrics.map((item, index) => <div key={index}>
      <dt>{item.label}</dt><dd>{showValue(item) || "—"}</dd>
    </div>)}</dl>}
    {items.length > 0 && <dl className="farmap-block__rows">{items.map((item, index) => <div key={index}>
      <dt>{item.label}</dt>{(item.value !== undefined || item.status) && <dd>{showValue(item)}{item.status && <span className="farmap-block__tag">{item.status}</span>}</dd>}
    </div>)}</dl>}
    {!metrics.length && !items.length && block.status === "unavailable" && !block.summary && <p>当前没有可展示的数据。</p>}
  </>;
}

function WorkspaceNavigation({ block }: ContentProps) {
  const route = block.data?.route;
  const destination = route ? workspaceNavigationTitles[route] : undefined;
  const hasOpenAction = block.actions.some((action) => action.type === "open-detail" && action.value === route);
  return <section className="farmap-workspace-navigation">
    {destination && hasOpenAction
      ? <p><Map size={16} aria-hidden="true" /> 可前往 <strong>{destination}</strong></p>
      : <p>该页面入口未通过安全校验，请明确要打开的工作台页面。</p>}
  </section>;
}

function MemoryPreferences({ block, ...actions }: ContentProps) {
  const items = block.data?.items ?? [];
  if (items.length) return <DataRows block={block} {...actions} />;
  return <p>{block.status === "completed" ? "长期偏好已更新，右侧记忆列表已同步。" : "当前没有已保存的长期偏好。"}</p>;
}

function hasNumericSeries(block: AgentUiBlock) {
  const series = block.data?.series ?? [];
  return series.length > 0 && series.every((line) => line.points.length > 0
    && line.points.every((point) => Number.isFinite(point.value)));
}

function ChartLoading({ block }: { block: AgentUiBlock }) {
  const series = block.data?.series ?? [];
  const points = series.reduce((total, line) => total + line.points.length, 0);
  return <div className="farmap-chart-loading" role="status" aria-live="polite">
    <ChartNoAxesCombined size={18} aria-hidden="true" />
    <span>图表加载中…</span>
    {series.length > 0 && <small>{series.length} 组数据 · {points} 个时点</small>}
  </div>;
}

function ChartDataFallback({ block, ...actions }: ContentProps) {
  const hasRows = Boolean(block.data?.metrics?.length || block.data?.items?.length);
  return <>
    <DataRows block={block} {...actions} />
    {!hasRows && !block.summary && block.status !== "unavailable" && <p>暂无可绘制的核验数据。</p>}
  </>;
}

function AnalyticsFrontCard({ block, ...actions }: ContentProps) {
  if (!hasNumericSeries(block)) return <ChartDataFallback block={block} {...actions} />;
  return <Suspense fallback={<ChartLoading block={block} />}>
    <LazyEChartsAnalyticsCard block={block} />
  </Suspense>;
}

function EvidenceTrendFrontCard({ block, ...actions }: ContentProps) {
  if (!block.data?.series?.length) return <ChartDataFallback block={block} {...actions} />;
  return <Suspense fallback={<ChartLoading block={block} />}>
    <LazyEvidenceTrendChart block={block} />
  </Suspense>;
}

function MapOverview({ block, onSelectField, onOpenDetail, ...actions }: ContentProps) {
  const locations = block.data?.locations ?? [];
  const boundary = block.data?.boundary ?? [];
  const cameras = block.data?.cameras ?? [];
  if (!locations.length && !boundary.length && !cameras.length) {
    return <DataRows block={block} onSelectField={onSelectField} onOpenDetail={onOpenDetail} {...actions} />;
  }
  const useInteractiveMap =
    boundary.length >= 3 ||
    cameras.length > 0 ||
    block.componentType === "SpatialMapCard" ||
    Boolean(import.meta.env.VITE_GAODE_API_KEY);
  if (useInteractiveMap) {
    return <Suspense fallback={<div className="farmap-chart-loading" role="status" aria-live="polite"><span>空间地图加载中…</span></div>}>
      <LazyEmbeddedSpatialMapCard block={block} onSelectField={onSelectField} onOpenDetail={onOpenDetail} />
    </Suspense>;
  }
  const west = Math.min(...locations.map(({ longitude }) => longitude));
  const east = Math.max(...locations.map(({ longitude }) => longitude));
  const south = Math.min(...locations.map(({ latitude }) => latitude));
  const north = Math.max(...locations.map(({ latitude }) => latitude));
  return <>
    <figure className="farmap-block__plot">
      <svg viewBox="0 0 640 175" role="img" aria-label="地块相对位置示意，北向上">
        {[30, 65, 100, 135].map((y) => <line key={y} x1="30" x2="610" y1={y} y2={y} stroke="#e1e9df" />)}
        {[80, 200, 320, 440, 560].map((x) => <line key={x} x1={x} x2={x} y1="30" y2="135" stroke="#e1e9df" />)}
        <text x="608" y="22" fill="#536c59" fontSize="11" textAnchor="end">北 ↑</text>
        {locations.map(({ id, latitude, longitude, label }, index) => {
          const x = west === east ? 320 : 44 + 552 * (longitude - west) / (east - west);
          const y = south === north ? 85 : 132 - 92 * (latitude - south) / (north - south);
          return <g key={id}><circle cx={x} cy={y} r="9" fill="#176b4d" /><text x={x} y={y + 3} textAnchor="middle" fontSize="9" fill="#fff">{index + 1}</text><title>{label}</title></g>;
        })}
      </svg>
      <figcaption>地块相对位置</figcaption>
    </figure>
    <div className="farmap-block__actions">{locations.map(({ id, label }, index) =>
      <button key={id} type="button" onClick={() => onSelectField?.(id)} disabled={!onSelectField}>{index + 1}. {label}</button>)}</div>
  </>;
}

const maturityStages: Record<MaturityStage, { label: string; color: string }> = {
  UNRIPE: { label: "未成熟", color: "#3c8a5b" }, TURNING: { label: "转色期", color: "#bf8b19" },
  RIPE: { label: "外观成熟", color: "#ba5140" }, OVER_RIPE: { label: "过熟风险", color: "#812e35" }, MIXED: { label: "混合", color: "#845ba3" }, UNKNOWN: { label: "未知", color: "#73817a" },
};

function MaturityOverview({ block, onOpenAnalysis }: ContentProps) {
  const [report, setReport] = useState<{ id: string; data?: BlockData }>();
  const reportId = block.data?.runId;
  const hasInlineObservations = Boolean(block.data?.parcels?.length || block.data?.watchEndsAt);
  useEffect(() => {
    if (!reportId || hasInlineObservations) return;
    let active = true;
    void getMaturityRun(reportId).then((result) => {
      if (active) setReport({ id: reportId, data: parseUiBlock({ ...block, data: result })?.data });
    }).catch(() => {
      if (active) setReport({ id: reportId });
    });
    return () => { active = false; };
  }, [block, reportId, hasInlineObservations]);
  const currentReport = report?.id === reportId ? report : undefined;
  const data = currentReport?.data ?? block.data;
  const parcels = data?.parcels ?? [];
  if (reportId && data?.mode === "FARM" && data.kind !== "MATURITY") {
    const observations = parcels.flatMap((parcel) => parcel.observations);
    const valid = observations.filter((item) => item.status === "SUCCESS").length;
    const samples = observations.filter((item) => item.imageUrl).slice(0, 3);
    return <section className="farmap-maturity">
      {data.farmName && <strong>{data.farmName}</strong>}
      {currentReport?.data && <div className="farmap-inspection__metrics">
        <span>监测画面 <b>{observations.length}</b></span>
        <span>有效识别 <b>{valid}</b></span>
        <span>待复核 <b>{observations.length - valid}</b></span>
      </div>}
      <p>查看区域分布、观测覆盖与摄像头证据。</p>
      {samples.length > 0 && <details>
        <summary>查看摄像头样本画面</summary>
        <div className="farmap-inspection__samples">{samples.map((sample, index) => <figure key={`${sample.cameraId ?? "image"}-${index}`}>
          <img src={sample.imageUrl} alt={`${sample.cameraName}观测画面`} loading="lazy" referrerPolicy="no-referrer" />
          <figcaption>{sample.cameraName}</figcaption>
        </figure>)}</div>
      </details>}
      {onOpenAnalysis && <div className="farmap-block__actions"><button type="button" onClick={() => onOpenAnalysis(reportId, data.farmId)}>打开空间分析 <ArrowUpRight size={14} /></button></div>}
    </section>;
  }
  if (data?.mode === "CAMERA" || data?.mode === "FIELD" || data?.mode === "IMAGE") {
    return <section className="farmap-maturity" aria-label="图像分析结果">
      {!parcels.length && reportId && <p role="status">{currentReport ? "暂时无法读取分析记录。" : "正在载入分析记录…"}</p>}
      {parcels.map((parcel, index) => <div key={parcel.fieldId ?? index} className="farmap-maturity__image-result">
        <strong>{parcel.name}</strong>
        {parcel.reason && <p>{parcel.reason}</p>}
        {parcel.observations.map((observation, i) => <div key={observation.cameraId ?? i} className="farmap-maturity__single-observation">
          {observation.imageUrl && <img src={observation.imageUrl} alt={`${observation.cameraName}观测画面`} loading="lazy" referrerPolicy="no-referrer" />}
          <div><strong>{observation.cameraName} · {observation.status === "OFFLINE" ? "离线" : data.kind === "MATURITY" || observation.label === "UNKNOWN" ? maturityStages[observation.stage].label : observation.label ?? maturityStages[observation.stage].label}</strong>
            {observation.quality && <small>画面质量 · {observationQualityLabels[observation.quality] ?? observation.quality}</small>}
            {observation.capturedAt && <small>{new Date(observation.capturedAt).toLocaleString("zh-CN", { timeZone: "Asia/Shanghai" })}</small>}
            {observation.reason && <p>{observation.reason}</p>}
          </div>
        </div>)}
      </div>)}
      {reportId && onOpenAnalysis && <div className="farmap-block__actions"><button type="button" onClick={() => onOpenAnalysis(reportId, data.farmId, data.fieldId ?? parcels[0]?.fieldId)}>{data.mode === "IMAGE" ? "打开分析记录" : "查看所属区域"} <ArrowUpRight size={14} /></button></div>}
    </section>;
  }
  const mapped = parcels.filter((parcel) => parcel.latitude !== undefined && parcel.longitude !== undefined);
  const observed = parcels.filter((parcel) => parcel.observations.some((observation) => observation.capturedAt || observation.imageUrl)).length;
  const west = Math.min(...mapped.map((parcel) => parcel.longitude!));
  const east = Math.max(...mapped.map((parcel) => parcel.longitude!));
  const south = Math.min(...mapped.map((parcel) => parcel.latitude!));
  const north = Math.max(...mapped.map((parcel) => parcel.latitude!));
  const displayTime = (value: string) => new Date(value).toLocaleTimeString("zh-CN", { timeZone: "Asia/Shanghai" });
  return <section className="farmap-maturity" aria-label="成熟度观测分布">
    <div><strong>{data?.farmName || "农场"}</strong>{data?.observedAt && <span> · 观测时间 {displayTime(data.observedAt)}</span>}</div>
    {data?.watchRound && <div role="status" className="farmap-inspection__metrics">
      <span>{block.status === "loading" ? "实时观测中" : "实时观测结束"} · 第 {data.watchRound} 轮</span>
      {block.status === "loading" && data.watchEndsAt && <span>预计 {displayTime(data.watchEndsAt)} 结束</span>}
      {data.inspection && <span>已处理 {data.inspection.processed} / {data.inspection.total} · 有效识别 {data.inspection.valid}</span>}
    </div>}
    <p>已列出 {parcels.length} 个地块或未绑定摄像头点位，其中 {observed} 个取得画面，{mapped.length} 个有位置坐标。</p>
    <p className="farmap-maturity__note">成熟度基于相机观测，仅反映画面中的情况，不能代表整个地块或作为准确采收依据。</p>
    {mapped.length > 0 && <figure className="farmap-block__plot">
      <svg viewBox="0 0 640 175" role="img" aria-label="有坐标的地块相对位置示意，北向上；具体状态见下方列表">
        {[30, 65, 100, 135].map((y) => <line key={y} x1="30" x2="610" y1={y} y2={y} stroke="#e1e9df" />)}
        {[80, 200, 320, 440, 560].map((x) => <line key={x} x1={x} x2={x} y1="30" y2="135" stroke="#e1e9df" />)}
        <text x="608" y="22" fill="#536c59" fontSize="11" textAnchor="end">北 ↑</text>
        {mapped.map((parcel, index) => {
          const x = west === east ? 320 : 44 + 552 * (parcel.longitude! - west) / (east - west);
          const y = south === north ? 85 : 132 - 92 * (parcel.latitude! - south) / (north - south);
          return <g key={parcel.fieldId ?? parcel.cameraId ?? index}><circle cx={x} cy={y} r="11" fill={maturityStages[parcel.stage].color} stroke="#fff" strokeWidth="2" /><text x={x} y={y + 3} textAnchor="middle" fontSize="9" fill="#fff">{index + 1}</text><title>{parcel.name}：{maturityStages[parcel.stage].label}</title></g>;
        })}
      </svg><figcaption>有坐标的地块相对位置示意（非地块边界）</figcaption>
    </figure>}
    <div className="farmap-maturity__legend" aria-label="成熟度图例">{Object.entries(maturityStages).map(([stage, value]) => <span key={stage}><i style={{ background: value.color }} />{value.label}</span>)}</div>
    {!parcels.length ? <p>{block.status === "loading" ? "正在获取地块和摄像头画面…" : "暂无地块或相机观测数据。"}</p> : <ul className="farmap-maturity__parcels">{parcels.map((parcel, index) => <li key={parcel.fieldId ?? parcel.cameraId ?? `${parcel.name}-${index}`}>
      <div className="farmap-maturity__parcel-heading"><strong>{mapped.includes(parcel) ? `${mapped.indexOf(parcel) + 1}. ` : ""}{parcel.name}</strong><span style={{ color: maturityStages[parcel.stage].color }}>{maturityStages[parcel.stage].label}</span></div>
      {!parcel.fieldId && <small>未关联地块</small>}{parcel.latitude === undefined || parcel.longitude === undefined ? <small>无位置坐标</small> : null}
      {parcel.reason && <p>{parcel.reason}</p>}
      {parcel.observations.length ? <details><summary>相机观测（{parcel.observations.length}）</summary><ul className="farmap-maturity__observations">{parcel.observations.map((observation, i) => <li key={`${observation.cameraId ?? observation.cameraName}-${i}`}>
        <strong>{observation.cameraName}</strong> · {maturityStages[observation.stage].label}
        {observation.source === "BROWSER_CAMERA_FRAME" && <> · 上传的监控截图</>}
        {observation.source === "HIKVISION_REMOTE_CAPTURE" && <> · 云端抓拍</>}
        {observation.source === "HIKVISION_PREVIEW_FRAME" && <> · 实时预览取帧</>}
        {observation.capturedAt && <> · {displayTime(observation.capturedAt)}</>}
        {observation.reason && <p>{observation.reason}</p>}
        {observation.imageUrl && <img src={observation.imageUrl} alt={`${observation.cameraName}的观测图像`} loading="lazy" referrerPolicy="no-referrer" />}
      </li>)}</ul></details> : <small>暂无相机观测</small>}
    </li>)}</ul>}
    {reportId && onOpenAnalysis && <div className="farmap-block__actions"><button type="button" onClick={() => onOpenAnalysis(reportId, data?.farmId)}>打开空间分析 <ArrowUpRight size={14} /></button></div>}
  </section>;
}

function InspectionProgress({ block }: ContentProps) {
  const counts = block.data?.inspection;
  const samples = block.data?.samples ?? [];
  if (!counts) return <p role="status">{block.status === "failed" ? "巡检未完成" : "正在核对可观测范围…"}</p>;
  return <div className="farmap-inspection" aria-label="巡检统计">
    {counts.total > 0 ? <progress aria-label="已处理画面来源" value={counts.processed} max={counts.total} /> : <p>当前范围暂无可用画面来源。</p>}
    <div className="farmap-inspection__metrics">
      <span>已处理 <b>{counts.processed} / {counts.total}</b></span>
      <span>取得画面 <b>{counts.captured}</b></span>
      <span>有效识别 <b>{counts.valid}</b></span>
    </div>
    {samples.length > 0 && <div className="farmap-inspection__samples" aria-label="已采集摄像头画面">
      {samples.map((sample, index) => <figure key={`${sample.cameraId ?? sample.cameraName}-${index}`}>
        {sample.imageUrl && <img src={sample.imageUrl} alt={`${sample.cameraName}采集画面`} loading="lazy" referrerPolicy="no-referrer" />}
        <figcaption>
          {sample.cameraName}
          {sample.stage && sample.stage !== "UNKNOWN" ? ` · ${maturityStages[sample.stage].label}` : ""}
          {typeof sample.confidence === "number" ? ` · 置信度 ${Math.round(sample.confidence * 100)}%` : ""}
          {typeof sample.qualityScore === "number" ? ` · 画质 ${Math.round(sample.qualityScore * 100)}%` : ""}
        </figcaption>
      </figure>)}
    </div>}
  </div>;
}

function Recommendation({ block }: ContentProps) {
  return block.data?.analysisRunId ? <PlanFromAnalysis analysisRunId={block.data.analysisRunId} fieldId={block.data.fieldId} /> : null;
}

function TaskFeedback({ block }: ContentProps) {
  return block.data?.taskId ? <OperationTaskFeedback taskId={block.data.taskId} /> : null;
}

function FarmDirectory({ block }: ContentProps) {
  const farms = block.data?.farms ?? [];
  return farms.length ? <ul className="farmap-farm-directory">
    {farms.map((farm) => <li key={farm.id}><Map size={16} aria-hidden="true" /><strong>{farm.name}</strong></li>)}
  </ul> : null;
}

function ParcelOverview({ block, ...actions }: ContentProps) {
  const fields = block.data?.items ?? [];
  const name = fields.find((item) => item.label === "地块");
  const attributes = fields.filter((item) => item !== name && item.value !== undefined && item.value !== "");
  if (!name) return <DataRows block={block} {...actions} />;
  return <div className="farmap-parcel-overview">
    <strong>{showValue(name)}</strong>
    {attributes.length > 0 && <dl>{attributes.map((item, index) => <div key={`${item.label}-${index}`}><dt>{item.label}</dt><dd>{showValue(item)}</dd></div>)}</dl>}
  </div>;
}

const actionCards = new Set<BlockComponentType>(["FarmPlanCard", "FertilizerPlanCard", "IrrigationPlanCard",
  "ClarificationForm", "ConfirmationCard", "ApprovalCard", "TaskProgressCard", "FeedbackCard", "ActionChecklistCard",
  "MemoryProposalCard", "WorkspaceNavigationCard"]);
const analysisCards = new Set<BlockComponentType>(["CropGrowthChart", "WeatherTrendChart", "SoilTrendChart", "ParcelCompareChart", "FarmAnalyticsCard",
  "DiagnosisCard", "PestDiagnosisCard", "RiskAlertCard", "DiagnosisEvidenceCard", "EvidenceCard", "ExpertReviewCard", "FarmMapCard", "SpatialMapCard", "FarmMaturityCard", "FarmAdviceCard",
  "PlumPhenologyTimeline", "SprayWeatherWindowCard", "PestComparisonCard", "EChartsAnalyticsCard", "ComparisonMatrixCard", "OperationsQueryCard", "FarmRecommendationCard", "OperationTaskCard", "FarmCalendarCard", "FarmTaskList",
  "AgronomyOntologyGraphCard", "CameraMonitorCard"]);
const expandableCards = new Set<BlockComponentType>([
  "PlumPhenologyTimeline", "SprayWeatherWindowCard", "OperationsQueryCard", "ComparisonMatrixCard",
  "SpatialMapCard", "FarmMapCard", "FarmMaturityCard", "EChartsAnalyticsCard", "FarmPlanCard", "ActionChecklistCard",
  "AgronomyOntologyGraphCard", "CameraMonitorCard",
]);

function TaskQuery({ block, onOpenDetail }: ContentProps) {
  const scope = block.data;
  if (!scope?.taskView || !scope.farmId) return null;
  const fullView = operationsViews[scope.taskView];
  const range = new URLSearchParams({ farmId: String(scope.farmId) });
  if (scope.fieldId) range.set("fieldId", scope.fieldId);
  if (scope.from) range.set("from", scope.from);
  if (scope.to) range.set("to", scope.to);
  if (scope.taskFilter) range.set("filter", scope.taskFilter);
  return <>
    <OperationsTaskView farmId={scope.farmId} fieldId={scope.fieldId} from={scope.from} to={scope.to} filter={scope.taskFilter} view={scope.taskView} embedded />
    {onOpenDetail && <div className="farmap-block__actions"><button type="button" onClick={() => onOpenDetail(`${fullView.path}&${range.toString()}`)}>
      打开{fullView.label} <ArrowUpRight size={14} />
    </button></div>}
  </>;
}

function FarmAdvice({ block }: ContentProps) {
  return block.data?.farmId ? <PlanningRecommendations farmId={block.data.farmId} scopeFieldId={block.data.fieldId ?? null} compact /> : null;
}

function Clarification({ block, onPrompt, onSelectField, busy }: ContentProps) {
  const fields = block.data?.fields ?? [];
  const [submitted, setSubmitted] = useState(false);
  if (submitted) return <p role="status">已提交补充信息。</p>;
  if (!fields.length) return null;
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    const values = new FormData(event.currentTarget);
    const fieldId = values.get("fieldId");
    if (typeof fieldId === "string" && fieldId && fields.find((field) => field.id === "fieldId")?.options?.some((option) => option.value === fieldId)) {
      onSelectField?.(fieldId);
    }
    const response = fields.flatMap((field) => {
      const value = String(values.get(field.id) ?? "").trim();
      const label = field.options?.find((option) => option.value === value)?.label ?? value;
      return label ? [`${field.label}：${label}`] : [];
    }).join("\n");
    if (!response) return;
    onPrompt(`${block.data?.originalRequest ? `继续处理：${block.data.originalRequest}\n` : ""}补充信息：\n${response}`);
    setSubmitted(true);
  }
  return <form className="farmap-block__form" onSubmit={submit}>
    {fields.map((field) => <label key={field.id}>{field.label}
      {field.options?.length ? <select name={field.id} aria-label={field.label} defaultValue="" required={field.required}>
        <option value="">请选择</option>{field.options.map(({ label, value }) => <option key={value} value={value}>{label}</option>)}
      </select> : <input name={field.id} aria-label={field.label} required={field.required} maxLength={400} />}
    </label>)}
    <button type="submit" className="farmap-block__primary" disabled={busy}>提交并继续</button>
  </form>;
}

function Workflow({ block, onOpenDetail }: ContentProps) {
  const runId = block.data?.runId;
  const [run, setRun] = useState<AgentRun>();
  const [error, setError] = useState("");
  const [pending, setPending] = useState(false);
  const refreshable = !!runId;
  useEffect(() => {
    if (!runId) return;
    let active = true;
    let timer: number | undefined;
    const refresh = async () => {
      try {
        const current = await getAgentRun(runId);
        if (!active) return;
        setRun(current);
        setError("");
        if (!["COMPLETED", "FAILED", "CANCELLED"].includes(current.status)) timer = window.setTimeout(refresh, 3000);
      } catch {
        if (!active) return;
        setError("暂时无法读取任务状态，正在重试。");
        timer = window.setTimeout(refresh, 12_000);
      }
    };
    void refresh();
    return () => { active = false; window.clearTimeout(timer); };
  }, [runId]);
  async function approveItem(item: ApprovalWorkOrderItem, edited: EditableApprovalParams): Promise<AgentRun | undefined> {
    if (!runId || pending) return undefined;
    setPending(true);
    try {
      const next = await approveAgentAction(item.runId || runId, item.actionId, edited);
      setRun(next);
      setError("");
      return next;
    } catch (err) {
      setError("未能提交操作，请刷新状态后再试。");
      throw err;
    } finally { setPending(false); }
  }
  async function rejectItem(item: ApprovalWorkOrderItem): Promise<void> {
    if (!runId || pending) return;
    setPending(true);
    try {
      const next = await rejectAgentAction(item.runId || runId, item.actionId);
      setRun(next);
      setError("");
    } catch (err) {
      setError("未能提交操作，请刷新状态后再试。");
      throw err;
    } finally { setPending(false); }
  }
  const task = run?.output?.task;
  const taskId = task && typeof task === "object" && "taskId" in task ? uiId(task.taskId) : undefined;
  const approvalItems = run?.status === "WAITING_FOR_APPROVAL" ? approvalItemsFromAgentRun(run) : [];
  return <div className="farmap-block__workflow">
    {refreshable && <p aria-live="polite">{run ? runStatus[run.status] : error ? "状态暂不可用" : "正在读取任务状态…"}</p>}
    {run?.steps?.length ? <ol aria-label="执行进度">{run.steps.map((step) => <li key={step.id}><span>{step.title}</span><small>{stepStatus[step.status]}</small></li>)}</ol> : null}
    {approvalItems.length > 0 && (
      <InlineEditableApprovalCard
        items={approvalItems}
        onApprove={approveItem}
        onReject={rejectItem}
        disabled={pending}
      />
    )}
    {run?.failureMessage && <p role="alert">{run.failureMessage}</p>}
    {error && <p role="status">{error}</p>}
    {taskId ? <OperationTaskFeedback taskId={taskId} /> : run?.status === "COMPLETED" && onOpenDetail && <button type="button" onClick={() => onOpenDetail("/operations/tasks")}>查看历史任务 <ArrowUpRight size={13} /></button>}
  </div>;
}

// Each entry selects a renderer, never interprets markup or actions supplied by the model.
const registry: Record<BlockComponentType, { content: (props: ContentProps) => ReactNode; icon: typeof Sprout }> = {
  FarmDirectoryCard: { content: FarmDirectory, icon: Map },
  ParcelOverviewCard: { content: ParcelOverview, icon: Map }, WeatherCard: { content: WeatherPresentationCard, icon: CloudSun },
  EnvironmentCard: { content: DataRows, icon: Leaf }, CropInfoCard: { content: DataRows, icon: Sprout },
  FarmHistoryCard: { content: DataRows, icon: CalendarDays }, CropGrowthChart: { content: AnalyticsFrontCard, icon: ChartNoAxesCombined },
  WeatherTrendChart: { content: EvidenceTrendFrontCard, icon: CloudSun }, SoilTrendChart: { content: AnalyticsFrontCard, icon: ChartNoAxesCombined },
  ParcelCompareChart: { content: EvidenceTrendFrontCard, icon: ChartNoAxesCombined }, FarmAnalyticsCard: { content: AnalyticsFrontCard, icon: ChartNoAxesCombined },
  DiagnosisCard: { content: DataRows, icon: Leaf }, PestDiagnosisCard: { content: DataRows, icon: Leaf },
  RiskAlertCard: { content: DataRows, icon: AlertTriangle }, DiagnosisEvidenceCard: { content: DataRows, icon: BookOpen },
  FarmPlanCard: { content: Workflow, icon: CalendarDays }, FertilizerPlanCard: { content: Workflow, icon: Sprout },
  IrrigationPlanCard: { content: Workflow, icon: Leaf }, FarmCalendarCard: { content: DataRows, icon: CalendarDays },
  FarmTaskList: { content: DataRows, icon: ListChecks }, ClarificationForm: { content: Clarification, icon: ListChecks },
  ConfirmationCard: { content: Workflow, icon: ListChecks }, ApprovalCard: { content: Workflow, icon: ListChecks },
  TaskProgressCard: { content: Workflow, icon: ListChecks }, FeedbackCard: { content: Clarification, icon: ListChecks },
  EvidenceCard: { content: DataRows, icon: BookOpen }, KnowledgeSourceCard: { content: DataRows, icon: BookOpen },
  ExpertReviewCard: { content: DataRows, icon: BookOpen }, FarmMapCard: { content: MapOverview, icon: Map }, SpatialMapCard: { content: MapOverview, icon: Map }, FarmMaturityCard: { content: MaturityOverview, icon: Map },
  FarmInspectionProgress: { content: InspectionProgress, icon: ListChecks },
  FarmRecommendationCard: { content: Recommendation, icon: Sprout },
  FarmAdviceCard: { content: FarmAdvice, icon: Sprout },
  OperationTaskCard: { content: TaskFeedback, icon: ListChecks },
  OperationsQueryCard: { content: TaskQuery, icon: ListChecks },
  PlumPhenologyTimeline: { content: PlumPhenologyTimeline, icon: Sprout },
  SprayWeatherWindowCard: { content: SprayWeatherWindowCard, icon: CloudSun },
  PestComparisonCard: { content: PestComparisonCard, icon: BookOpen },
  EChartsAnalyticsCard: { content: AnalyticsFrontCard, icon: ChartNoAxesCombined },
  ComparisonMatrixCard: { content: ComparisonMatrixCard, icon: ChartNoAxesCombined },
  ActionChecklistCard: { content: ActionChecklistCard, icon: ListChecks },
  MemoryProposalCard: { content: MemoryProposalCard, icon: BookOpen },
  WorkspaceNavigationCard: { content: WorkspaceNavigation, icon: Map },
  MemoryPreferenceCard: { content: MemoryPreferences, icon: BookOpen },
  FarmOperationChecklist: { content: DataRows, icon: ListChecks },
  AgronomyOntologyGraphCard: { content: AgronomyOntologyGraphCard, icon: Network },
  CameraMonitorCard: { content: CameraMonitorCard, icon: Camera },
};

function degradedBlockFallbackSummary(block: AgentUiBlock): string | undefined {
  if (block.componentType === "SprayWeatherWindowCard" && !block.data?.sprayWeather) {
    return "暂无可用于评估的逐小时预报";
  }
  if (block.componentType === "WeatherCard" && (block.status === "unavailable" || block.status === "failed")) {
    return "天气数据暂不可用";
  }
  return undefined;
}

function AgentUiCard({ block, defaultExpanded = true, ...actions }: ContentProps & { defaultExpanded?: boolean }) {
  const collapsedInlineSummary = block.summary || degradedBlockFallbackSummary(block);
  const [expanded, setExpanded] = useState(defaultExpanded);
  const [large, setLarge] = useState(false);
  const [sourcesOpen, setSourcesOpen] = useState(false);
  const [batchPending, setBatchPending] = useState(false);
  const [batchError, setBatchError] = useState("");
  const [batchRuns, setBatchRuns] = useState<AgentRun[]>([]);
  const { content: Content, icon: Icon } = registry[block.componentType];
  if (block.componentType === "FarmInspectionProgress") {
    return <article className="farmap-block farmap-block--progress" data-block-type={block.componentType} aria-label={block.title}>
      <p><ListChecks size={15} aria-hidden="true" /><strong>{block.title}</strong><span>{block.summary}</span></p>
      <Content block={block} {...actions} />
    </article>;
  }
  const level = actionCards.has(block.componentType) ? "action" : analysisCards.has(block.componentType) ? "analysis" : "info";
  const simpleActions = block.actions.filter((action) => action.type !== "confirm-memory" && (action.type !== "expand" || !large));
  async function draftBatch(tasks: DraftTaskPayload[]) {
    if (batchPending) return;
    setBatchPending(true);
    setBatchError("");
    try {
      const runs = await prepareCopilotTaskBatch(tasks);
      setBatchRuns((previous) => [...previous, ...runs]);
    } catch (error) {
      setBatchError(error instanceof Error ? error.message : "农事任务草稿暂未创建，请重试。");
    } finally {
      setBatchPending(false);
    }
  }
  function dispatch(action: AgentUiAction) {
    if (action.type === "expand") setLarge(true);
    if (action.type === "prompt" && action.value) actions.onPrompt(action.value);
    if (action.type === "select-field" && action.value) actions.onSelectField?.(action.value);
    if (action.type === "open-detail" && action.value) {
      const route = detailRoute(action.value);
      if (route) actions.onOpenDetail?.(route);
    }
    if (action.type === "draft-task" && action.draftTask) actions.onDraftTask?.(action.draftTask);
    if (action.type === "open-evidence-drawer" && action.evidenceId) actions.onOpenEvidence?.(action.evidenceId);
  }
  const content = <div className="farmap-block__body">
    {block.summary && <p className="farmap-block__summary">{block.summary}</p>}
    <Content block={block} {...actions} onDraftBatch={actions.onDraftTask && !batchPending ? (tasks) => void draftBatch(tasks) : undefined} />
    {batchPending && <p role="status">正在准备待审批任务草稿…</p>}
    {batchError && <p role="alert">{batchError}</p>}
    {batchRuns.length > 0 && <section aria-label="待审批农事任务草稿">
      <InlineEditableApprovalCard
        items={approvalItemsFromAgentRuns(batchRuns)}
        heading="待审批农事工单草案"
        onApprove={async (item, edited) => {
          const next = await approveAgentAction(item.runId, item.actionId, edited);
          setBatchRuns((prev) => prev.map((r) => (r.runId === next.runId ? next : r)));
          return next;
        }}
        onReject={async (item) => {
          const next = await rejectAgentAction(item.runId, item.actionId);
          setBatchRuns((prev) => prev.map((r) => (r.runId === next.runId ? next : r)));
        }}
      />
    </section>}
    {sourcesOpen && (block.evidenceIds.length > 0 || (block.componentType !== "WeatherCard" && block.provenance.length > 0)) && (
      <div className="farmap-block__sources-popover" role="region" aria-label="数据依据与来源">
        {block.evidenceIds.length > 0 && (
          <div className="farmap-block__evidence-chips">
            {block.evidenceIds.map((evidenceId, idx) => (
              <button key={evidenceId} type="button" disabled={!actions.onOpenEvidence}
                onClick={() => actions.onOpenEvidence?.(evidenceId)}>依据 #{idx + 1}</button>
            ))}
          </div>
        )}
        {block.componentType !== "WeatherCard" && block.provenance.length > 0 && (
          <ul>{block.provenance.map((source, index) => <li key={index}>{source.label}</li>)}</ul>
        )}
      </div>
    )}
    {simpleActions.length > 0 && <div className="farmap-block__actions">
      {simpleActions.map((action, index) => (
        <button key={index} type="button" onClick={() => dispatch(action)}
          disabled={action.type === "draft-task" ? !actions.onDraftTask
            : action.type === "open-evidence-drawer" && !actions.onOpenEvidence}>
          {action.label}{action.type === "open-detail" && <ArrowUpRight size={13} aria-hidden="true" />}
        </button>
      ))}
    </div>}
  </div>;
  const totalSources = block.evidenceIds.length + (block.componentType !== "WeatherCard" ? block.provenance.length : 0);
  const canExpandSide = expandableCards.has(block.componentType)
    || !!block.data?.series?.length
    || !!block.data?.locations?.length
    || !!block.data?.boundary?.length
    || block.actions.some((action) => action.type === "expand");

  useEffect(() => {
    if (!large) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") setLarge(false);
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [large]);

  return <>
    <article
      className={`farmap-block farmap-block--${level} ${!expanded ? "is-collapsed" : ""}`}
      data-status={block.status}
      data-block-type={block.componentType}
    >
      <header className="farmap-block__heading">
        <button
          type="button"
          className="farmap-block__title-trigger"
          aria-expanded={expanded}
          onClick={() => setExpanded((prev) => !prev)}
        >
          <span className="farmap-block__icon" aria-hidden="true"><Icon size={16} /></span>
          <span className="farmap-block__title-wrap">
            <h3>{block.title}</h3>
            {!expanded && collapsedInlineSummary && <span className="farmap-block__inline-summary">{collapsedInlineSummary}</span>}
          </span>
        </button>
        {block.status !== "ready" && <span className="farmap-block__tag">{blockStatus[block.status]}</span>}
        {totalSources > 0 && (
          <button
            type="button"
            className={`farmap-block__source-pill ${sourcesOpen ? "is-open" : ""}`}
            aria-label={`查看 ${totalSources} 条依据来源`}
            onClick={() => {
              if (!expanded) setExpanded(true);
              setSourcesOpen((prev) => !prev);
            }}
          >
            <span className="farmap-source-stack" aria-hidden="true">
              <i /><i />
            </span>
            <span>{totalSources} 条依据</span>
          </button>
        )}
        {canExpandSide && (
          <button
            type="button"
            className={`farmap-block__icon-button ${large ? "is-active" : ""}`}
            aria-label="右侧分栏预览"
            title="右侧分栏预览"
            onClick={() => setLarge((prev) => !prev)}
          >
            <Maximize2 size={14} aria-hidden="true" />
          </button>
        )}
        <button
          type="button"
          className={`farmap-block__icon-button farmap-block__chevron ${expanded ? "is-expanded" : ""}`}
          aria-expanded={expanded}
          aria-label={expanded ? "收起组件" : "展开组件"}
          onClick={() => setExpanded((prev) => !prev)}
        >
          <ChevronDown size={15} aria-hidden="true" />
        </button>
      </header>
      {expanded && content}
    </article>
    {large && typeof document !== "undefined" && createPortal(
      <div className="farmap-side-preview-backdrop" role="presentation" onClick={() => setLarge(false)}>
        <aside
          className="farmap-side-preview"
          role="complementary"
          aria-label={`分栏预览：${block.title}`}
          onClick={(event) => event.stopPropagation()}
        >
          <div className="farmap-side-preview__header">
            <div className="farmap-side-preview__title">
              <span className="farmap-block__icon" aria-hidden="true"><Icon size={16} /></span>
              <strong>{block.title}</strong>
            </div>
            <button type="button" className="farmap-side-preview__close" onClick={() => setLarge(false)} aria-label="关闭分栏预览">关闭 ✕</button>
          </div>
          <div className="farmap-side-preview__body farmap-block--large">
            {content}
          </div>
        </aside>
      </div>,
      document.body,
    )}
  </>;
}

export function AgentUiBlocks({ blocks, ...actions }: BlockActions & { blocks: AgentUiBlock[] }) {
  if (!blocks.length) return null;
  let firstRichEvidenceExpanded = false;
  return (
    <div className="farmap-blocks">
      {blocks.map((block) => {
        const isHitl = actionCards.has(block.componentType);
        const isDegraded = Boolean(degradedBlockFallbackSummary(block));
        let defaultExpanded = isHitl;
        if (!isHitl && !isDegraded && !firstRichEvidenceExpanded) {
          defaultExpanded = true;
          firstRichEvidenceExpanded = true;
        }
        return <AgentUiCard key={block.blockId} block={block} defaultExpanded={defaultExpanded} {...actions} />;
      })}
    </div>
  );
}
