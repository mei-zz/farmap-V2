import { useEffect, useId, useMemo, useState, type CSSProperties } from "react";
import {
  CalendarDays,
  Check,
  CheckSquare,
  CloudSun,
  GitBranch,
  Leaf,
  Lock,
  Pencil,
  RotateCcw,
  ShieldCheck,
  Sparkles,
  Square,
  X,
} from "lucide-react";
import type { AgentAction, AgentApprovalState, AgentRun } from "@/features/agent/contract";
import type { OperationsPriority } from "@/types/operations";
import { permanence } from "@/utils/permanence";
import {
  scheduleOperationTask,
  type PlanDraftPriority,
} from "./operationsChatArtifactsService";
import type { DagPlanApprovalOverride } from "./service";
import "./agent-telemetry-approval.css";

export type ApprovalPriority = PlanDraftPriority;

export type EditableApprovalParams = {
  title: string;
  scheduledFor: string;
  priority: ApprovalPriority;
  detail: string;
};

export type ApprovalWorkOrderItem = {
  /** 审批项唯一键（通常为 `${runId}:${actionId}` 或 `action.id`） */
  key: string;
  runId: string;
  actionId: string;
  title: string;
  detail: string;
  scheduledFor?: string | null;
  priority?: ApprovalPriority | OperationsPriority;
  fieldName?: string;
  approvalState: AgentApprovalState;
  /** 原始动作负载，供父组件透传扩展信息 */
  payload?: Record<string, unknown>;
  /** 可选：所属 DAG 农事规划 ID */
  planId?: string;
  /** 可选：DAG 节点唯一键 */
  nodeKey?: string;
  /** 可选：前置依赖展示名称列表 */
  dependsOnLabels?: string[];
  /** 可选：前置依赖节点键列表（用于上游改期联动推算下游日期） */
  dependsOnKeys?: string[];
  /** 可选：相对前置节点的最小间隔天数 */
  minDelayDays?: number;
  /** 可选：批准后的预期落库门控状态 */
  initialGateStatus?: "READY" | "BLOCKED";
  /** 可选：门控条件标签列表（如 气象门控、物候门控） */
  gateLabels?: string[];
};

export type ApprovalExecutionResult = {
  taskId?: string;
  version?: number;
};

export type InlineEditableApprovalCardProps = {
  /** 待审批或已处理的农事工单列表；2 条及以上待审批时自动开启批量勾选与一键批量批准 */
  items: ApprovalWorkOrderItem[];
  /** 卡片主标题，默认「农事工单审批」 */
  heading?: string;
  /** 卡片副标题说明 */
  subtitle?: string;
  /** 单条确认下发回调；若返回 AgentRun 或含 taskId 的结果，日期变更后可自动联动排期接口 */
  onApprove: (
    item: ApprovalWorkOrderItem,
    edited: EditableApprovalParams,
  ) => Promise<AgentRun | ApprovalExecutionResult | void> | AgentRun | ApprovalExecutionResult | void;
  /** 单条驳回回调 */
  onReject: (item: ApprovalWorkOrderItem) => Promise<void> | void;
  /** 可选：自定义排期同步回调；未提供且 enableAutoSchedule=true 时，自动调用服务端排期接口 */
  onScheduleTask?: (
    taskId: string,
    scheduledFor: string,
    version: number,
  ) => Promise<unknown> | unknown;
  /** 可选：自定义批量批准回调；未提供时按勾选顺序逐条执行 onApprove 并联动排期 */
  onBatchApprove?: (
    entries: Array<{ item: ApprovalWorkOrderItem; edited: EditableApprovalParams }>,
  ) => Promise<void> | void;
  /** 可选：DAG 整图审批回调；当存在共享 planId 时一键提交整图审批与参数覆写 */
  onApprovePlan?: (
    planId: string,
    overrides: DagPlanApprovalOverride[],
  ) => Promise<unknown> | unknown;
  /** 是否在计划日期变更且批准返回任务编号后自动联动排期更新，默认 true */
  enableAutoSchedule?: boolean;
  /** 外部全局禁用态（例如父级正在同步状态） */
  disabled?: boolean;
  /** 附加样式类名 */
  className?: string;
};

const PRIORITY_LABELS: Record<ApprovalPriority, string> = {
  HIGH: "高",
  MEDIUM: "中",
  LOW: "低",
};

const PRIORITY_FULL_LABELS: Record<ApprovalPriority, string> = {
  HIGH: "高优先级",
  MEDIUM: "中优先级",
  LOW: "低优先级",
};

const APPROVAL_STATE_LABELS: Record<AgentApprovalState, string> = {
  NONE: "无需审批",
  REQUIRED: "待审批",
  APPROVED: "已批准",
  REJECTED: "已驳回",
};

function normalizeDateInput(value?: string | null): string {
  if (!value) return "";
  return value.match(/^\d{4}-\d{2}-\d{2}/u)?.[0] ?? "";
}

function addDaysToIsoDate(isoDate: string, days: number): string {
  const match = isoDate.match(/^(\d{4})-(\d{2})-(\d{2})$/u);
  if (!match) return "";
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  if (!year || !month || !day || !Number.isFinite(days)) return "";
  const date = new Date(Date.UTC(year, month - 1, day + Math.trunc(days)));
  if (Number.isNaN(date.getTime())) return "";
  const y = date.getUTCFullYear();
  const m = String(date.getUTCMonth() + 1).padStart(2, "0");
  const d = String(date.getUTCDate()).padStart(2, "0");
  return `${y}-${m}-${d}`;
}

function formatChineseDate(value?: string | null): string {
  const key = normalizeDateInput(value);
  if (!key) return "暂未排期";
  const [year, month, day] = key.split("-").map(Number);
  if (!year || !month || !day) return key;
  return `${year}年${month}月${day}日`;
}

function normalizePriority(value?: unknown): ApprovalPriority {
  if (typeof value === "string") {
    const upper = value.trim().toUpperCase();
    if (upper === "HIGH" || upper === "高") return "HIGH";
    if (upper === "LOW" || upper === "低") return "LOW";
    if (upper === "MEDIUM" || upper === "中") return "MEDIUM";
  }
  return "MEDIUM";
}

function extractPriorityFromAction(action: AgentAction): ApprovalPriority {
  const payload = action.payload;
  if (payload && typeof payload === "object") {
    if ("priority" in payload) return normalizePriority(payload.priority);
    if ("urgency" in payload) return normalizePriority(payload.urgency);
  }
  return "MEDIUM";
}

function extractFieldNameFromAction(action: AgentAction, fallback?: string): string | undefined {
  const payload = action.payload;
  if (payload && typeof payload === "object" && typeof payload.fieldName === "string" && payload.fieldName.trim()) {
    return payload.fieldName.trim();
  }
  return fallback?.trim() || undefined;
}

function extractStringArray(value: unknown): string[] | undefined {
  if (!Array.isArray(value)) return undefined;
  const list = value
    .map((entry) => (typeof entry === "string" ? entry.trim() : ""))
    .filter(Boolean);
  return list.length > 0 ? list : undefined;
}

function extractDagMetaFromAction(action: AgentAction): Partial<ApprovalWorkOrderItem> {
  const payload = action.payload;
  if (!payload || typeof payload !== "object") return {};
  const planId = typeof payload.planId === "string" && payload.planId.trim() ? payload.planId.trim() : undefined;
  const nodeKey = typeof payload.nodeKey === "string" && payload.nodeKey.trim() ? payload.nodeKey.trim() : undefined;
  const dependsOnKeys = extractStringArray(payload.dependsOnKeys);
  const dependsOnLabels = extractStringArray(payload.dependsOnLabels);
  const gateLabels = extractStringArray(payload.gateLabels);
  const rawDelay = payload.minDelayDays;
  const minDelayDays = typeof rawDelay === "number" && Number.isFinite(rawDelay) && rawDelay >= 0
    ? Math.trunc(rawDelay)
    : undefined;
  const rawGateStatus = typeof payload.initialGateStatus === "string"
    ? payload.initialGateStatus.trim().toUpperCase()
    : undefined;
  const initialGateStatus = rawGateStatus === "READY" || rawGateStatus === "BLOCKED"
    ? rawGateStatus
    : undefined;
  return {
    ...(planId ? { planId } : {}),
    ...(nodeKey ? { nodeKey } : {}),
    ...(dependsOnKeys ? { dependsOnKeys } : {}),
    ...(dependsOnLabels ? { dependsOnLabels } : {}),
    ...(minDelayDays !== undefined ? { minDelayDays } : {}),
    ...(initialGateStatus ? { initialGateStatus } : {}),
    ...(gateLabels ? { gateLabels } : {}),
  };
}

/** 将单个运行记录中的待审批动作转换为审批卡数据项 */
export function approvalItemsFromAgentRun(run: AgentRun): ApprovalWorkOrderItem[] {
  const fieldName = run.context?.fieldName;
  return (run.actions ?? [])
    .filter((action) => action.approvalRequired)
    .map((action) => ({
      key: `${run.runId}:${action.id}`,
      runId: run.runId,
      actionId: action.id,
      title: action.title || "未命名农事工单",
      detail: action.detail || "",
      scheduledFor: action.scheduledFor ?? undefined,
      priority: extractPriorityFromAction(action),
      fieldName: extractFieldNameFromAction(action, fieldName),
      approvalState: action.approvalState,
      payload: action.payload,
      ...extractDagMetaFromAction(action),
    }));
}

/** 将多条并发草稿运行记录合并为批量审批卡数据项 */
export function approvalItemsFromAgentRuns(runs: AgentRun[]): ApprovalWorkOrderItem[] {
  return runs.flatMap((run) => approvalItemsFromAgentRun(run));
}

function buildInitialParams(item: ApprovalWorkOrderItem): EditableApprovalParams {
  return {
    title: item.title,
    scheduledFor: normalizeDateInput(item.scheduledFor),
    priority: normalizePriority(item.priority),
    detail: item.detail,
  };
}

function isParamsModified(item: ApprovalWorkOrderItem, current: EditableApprovalParams): boolean {
  const baseline = buildInitialParams(item);
  return (
    current.title.trim() !== baseline.title.trim()
    || current.scheduledFor !== baseline.scheduledFor
    || current.priority !== baseline.priority
    || current.detail.trim() !== baseline.detail.trim()
  );
}

function validateParams(params: EditableApprovalParams): string | null {
  if (!params.title.trim()) return "请填写工单标题。";
  if (params.title.trim().length > 120) return "工单标题请控制在 120 字以内。";
  if (!params.detail.trim()) return "请填写执行说明。";
  if (params.detail.trim().length > 1200) return "执行说明请控制在 1200 字以内。";
  if (params.scheduledFor && !/^\d{4}-\d{2}-\d{2}$/u.test(params.scheduledFor)) {
    return "计划日期格式不正确，请重新选择日期。";
  }
  return null;
}

function extractTaskRef(result: AgentRun | ApprovalExecutionResult | void): ApprovalExecutionResult {
  if (!result || typeof result !== "object") return {};
  if ("taskId" in result && typeof result.taskId === "string" && result.taskId.trim()) {
    return {
      taskId: result.taskId.trim(),
      version: typeof result.version === "number" && Number.isSafeInteger(result.version) ? result.version : 0,
    };
  }
  if ("output" in result && result.output && typeof result.output === "object") {
    const output = result.output as Record<string, unknown>;
    const task = output.task;
    if (task && typeof task === "object" && !Array.isArray(task)) {
      const taskRecord = task as Record<string, unknown>;
      const taskId = typeof taskRecord.taskId === "string" && taskRecord.taskId.trim()
        ? taskRecord.taskId.trim()
        : undefined;
      const version = typeof taskRecord.version === "number" && Number.isSafeInteger(taskRecord.version)
        ? taskRecord.version
        : 0;
      if (taskId) return { taskId, version };
    }
  }
  return {};
}

function friendlyError(error: unknown, fallback: string): string {
  if (error instanceof Error && error.message.trim()) {
    // 避免将英文底层异常原文直接透出到界面
    const text = error.message.trim();
    if (/[\u4e00-\u9fa5]/u.test(text)) return text;
  }
  return fallback;
}

function classifyGateLabel(label: string): "weather" | "phenology" | "default" {
  const lower = label.toLowerCase();
  if (lower.includes("气象") || lower.includes("天气") || lower.includes("雨") || lower.includes("风") || lower.includes("weather")) {
    return "weather";
  }
  if (lower.includes("物候") || lower.includes("生育期") || lower.includes("花期") || lower.includes("萌芽") || lower.includes("phenology")) {
    return "phenology";
  }
  return "default";
}

function propagateDownstreamDates(
  changedItem: ApprovalWorkOrderItem,
  newDate: string,
  allItems: ApprovalWorkOrderItem[],
  nextDrafts: Record<string, EditableApprovalParams>,
): Record<string, string> {
  const shiftedHints: Record<string, string> = {};
  const changedNodeKey = changedItem.nodeKey?.trim();
  if (!changedNodeKey || !/^\d{4}-\d{2}-\d{2}$/u.test(newDate)) return shiftedHints;

  const itemByNodeKey = new Map<string, ApprovalWorkOrderItem>();
  for (const item of allItems) {
    if (item.nodeKey?.trim()) itemByNodeKey.set(item.nodeKey.trim(), item);
  }

  const queue: string[] = [changedNodeKey];
  const visitedEdges = new Set<string>();
  let guard = 0;

  while (queue.length > 0 && guard < 128) {
    guard += 1;
    const upstreamKey = queue.shift()!;
    for (const candidate of allItems) {
      if (candidate.approvalState !== "REQUIRED") continue;
      const depKeys = candidate.dependsOnKeys ?? [];
      if (!depKeys.includes(upstreamKey)) continue;
      if (typeof candidate.minDelayDays !== "number" || !Number.isFinite(candidate.minDelayDays) || candidate.minDelayDays < 0) {
        continue;
      }
      const edgeId = `${upstreamKey}->${candidate.key}`;
      if (visitedEdges.has(edgeId)) continue;
      visitedEdges.add(edgeId);

      // 以所有已排期上游节点中「上游日期 + minDelayDays」的最晚值作为下游建议日期
      let latestDate = "";
      for (const depKey of depKeys) {
        const depItem = itemByNodeKey.get(depKey);
        if (!depItem) continue;
        const depDate = nextDrafts[depItem.key]?.scheduledFor ?? normalizeDateInput(depItem.scheduledFor);
        if (!depDate || !/^\d{4}-\d{2}-\d{2}$/u.test(depDate)) continue;
        const projected = addDaysToIsoDate(depDate, candidate.minDelayDays);
        if (projected && (!latestDate || projected > latestDate)) {
          latestDate = projected;
        }
      }

      if (latestDate) {
        const currentDraft = nextDrafts[candidate.key] ?? buildInitialParams(candidate);
        if (currentDraft.scheduledFor !== latestDate) {
          nextDrafts[candidate.key] = {
            ...currentDraft,
            scheduledFor: latestDate,
          };
          shiftedHints[candidate.key] = `已按前置联动 +${candidate.minDelayDays}天推算`;
          if (candidate.nodeKey?.trim()) {
            queue.push(candidate.nodeKey.trim());
          }
        }
      }
    }
  }

  return shiftedHints;
}

/* 轻量内联布局兜底样式：兼容外部 .at-* 样式表（agent-telemetry-approval.css），无外部样式时亦保持清晰可读 */
const styles = {
  container: {
    display: "grid",
    gap: 10,
    padding: 12,
    border: "1px solid #d9e5dc",
    borderRadius: 12,
    background: "#ffffff",
    color: "#1c2923",
    fontSize: 13,
    lineHeight: 1.55,
  } satisfies CSSProperties,
  header: {
    display: "flex",
    alignItems: "flex-start",
    justifyContent: "space-between",
    gap: 10,
    flexWrap: "wrap",
  } satisfies CSSProperties,
  headerTitleWrap: {
    display: "flex",
    alignItems: "center",
    gap: 8,
    minWidth: 0,
  } satisfies CSSProperties,
  headerIcon: {
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    width: 28,
    height: 28,
    borderRadius: 8,
    background: "#eaf5ee",
    color: "#176b4d",
    flexShrink: 0,
  } satisfies CSSProperties,
  heading: {
    margin: 0,
    fontSize: 14,
    fontWeight: 650,
    color: "#1d3b2c",
  } satisfies CSSProperties,
  subtitle: {
    margin: "2px 0 0",
    fontSize: 12,
    color: "#5d6f64",
  } satisfies CSSProperties,
  countBadge: {
    display: "inline-flex",
    alignItems: "center",
    padding: "2px 9px",
    borderRadius: 999,
    fontSize: 11,
    fontWeight: 600,
    background: "#fcf1da",
    color: "#855918",
    whiteSpace: "nowrap",
  } satisfies CSSProperties,
  batchBar: {
    display: "flex",
    alignItems: "center",
    justifyContent: "space-between",
    flexWrap: "wrap",
    gap: 8,
    padding: "8px 10px",
    borderRadius: 9,
    background: "#f4f8f5",
    border: "1px solid #dce8df",
  } satisfies CSSProperties,
  selectAllBtn: {
    display: "inline-flex",
    alignItems: "center",
    gap: 6,
    padding: "4px 6px",
    border: "none",
    background: "transparent",
    color: "#224634",
    fontSize: 12,
    fontWeight: 600,
    cursor: "pointer",
  } satisfies CSSProperties,
  list: {
    display: "grid",
    gap: 10,
  } satisfies CSSProperties,
  item: {
    display: "grid",
    gap: 8,
    padding: 10,
    borderRadius: 10,
    border: "1px solid #e1eae3",
    background: "#fbfdfb",
  } satisfies CSSProperties,
  itemSelected: {
    borderColor: "#78b397",
    background: "#f5fbf7",
  } satisfies CSSProperties,
  itemTop: {
    display: "flex",
    alignItems: "flex-start",
    justifyContent: "space-between",
    gap: 8,
  } satisfies CSSProperties,
  itemTitleRow: {
    display: "flex",
    alignItems: "flex-start",
    gap: 8,
    minWidth: 0,
    flex: 1,
  } satisfies CSSProperties,
  checkboxBtn: {
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    padding: 2,
    marginTop: 1,
    border: "none",
    background: "transparent",
    color: "#176b4d",
    cursor: "pointer",
    flexShrink: 0,
  } satisfies CSSProperties,
  itemTitle: {
    margin: 0,
    fontSize: 13.5,
    fontWeight: 650,
    color: "#1c2923",
    overflowWrap: "anywhere",
  } satisfies CSSProperties,
  metaRow: {
    display: "flex",
    flexWrap: "wrap",
    alignItems: "center",
    gap: 6,
    marginTop: 4,
  } satisfies CSSProperties,
  chip: {
    display: "inline-flex",
    alignItems: "center",
    gap: 4,
    padding: "1px 8px",
    borderRadius: 999,
    fontSize: 11,
    background: "#eef4f0",
    color: "#385645",
  } satisfies CSSProperties,
  detailText: {
    margin: 0,
    fontSize: 12.5,
    color: "#43554a",
    whiteSpace: "pre-wrap",
    overflowWrap: "anywhere",
  } satisfies CSSProperties,
  editorGrid: {
    display: "grid",
    gap: 8,
    padding: 10,
    borderRadius: 8,
    border: "1px solid #d7e5da",
    background: "#ffffff",
  } satisfies CSSProperties,
  editorRowTwo: {
    display: "grid",
    gridTemplateColumns: "repeat(auto-fit, minmax(150px, 1fr))",
    gap: 8,
  } satisfies CSSProperties,
  fieldLabel: {
    display: "grid",
    gap: 4,
    fontSize: 11.5,
    fontWeight: 600,
    color: "#375243",
  } satisfies CSSProperties,
  input: {
    width: "100%",
    boxSizing: "border-box",
    minHeight: 32,
    padding: "6px 8px",
    border: "1px solid #cedcd1",
    borderRadius: 7,
    background: "#ffffff",
    color: "#1c2923",
    font: "inherit",
    fontSize: 12.5,
  } satisfies CSSProperties,
  textarea: {
    width: "100%",
    boxSizing: "border-box",
    padding: "6px 8px",
    border: "1px solid #cedcd1",
    borderRadius: 7,
    background: "#ffffff",
    color: "#1c2923",
    font: "inherit",
    fontSize: 12.5,
    resize: "vertical",
  } satisfies CSSProperties,
  actionsRow: {
    display: "flex",
    flexWrap: "wrap",
    alignItems: "center",
    justifyContent: "space-between",
    gap: 8,
    paddingTop: 2,
  } satisfies CSSProperties,
  actionGroup: {
    display: "flex",
    flexWrap: "wrap",
    alignItems: "center",
    gap: 6,
  } satisfies CSSProperties,
  btnBase: {
    display: "inline-flex",
    alignItems: "center",
    justifyContent: "center",
    gap: 5,
    minHeight: 30,
    padding: "4px 10px",
    borderRadius: 7,
    border: "1px solid #cfdcd2",
    background: "#ffffff",
    color: "#224232",
    fontSize: 12,
    fontWeight: 600,
    cursor: "pointer",
  } satisfies CSSProperties,
  btnPrimary: {
    background: "#176b4d",
    borderColor: "#176b4d",
    color: "#ffffff",
  } satisfies CSSProperties,
  btnDanger: {
    background: "#fff6f5",
    borderColor: "#ebc4bf",
    color: "#a1322b",
  } satisfies CSSProperties,
  btnGhost: {
    background: "transparent",
    borderColor: "transparent",
    color: "#335c47",
    padding: "4px 7px",
  } satisfies CSSProperties,
  alertError: {
    margin: 0,
    padding: "7px 10px",
    borderRadius: 8,
    background: "#fdf2f1",
    border: "1px solid #f0cbc7",
    color: "#982d27",
    fontSize: 12,
  } satisfies CSSProperties,
  alertNotice: {
    margin: 0,
    padding: "7px 10px",
    borderRadius: 8,
    background: "#edf7f1",
    border: "1px solid #cde4d5",
    color: "#1b5e43",
    fontSize: 12,
  } satisfies CSSProperties,
};

function priorityBadgeStyle(priority: ApprovalPriority): CSSProperties {
  if (priority === "HIGH") {
    return { ...styles.chip, background: "#fdeceb", color: "#9c2f29", fontWeight: 600 };
  }
  if (priority === "LOW") {
    return { ...styles.chip, background: "#eef4f0", color: "#4a6354", fontWeight: 600 };
  }
  return { ...styles.chip, background: "#fcf2dd", color: "#8a5a14", fontWeight: 600 };
}

function stateBadgeStyle(state: AgentApprovalState): CSSProperties {
  if (state === "APPROVED") return { ...styles.chip, background: "#e5f4eb", color: "#176b4d", fontWeight: 600 };
  if (state === "REJECTED") return { ...styles.chip, background: "#f3f4f3", color: "#606a64", fontWeight: 600 };
  return { ...styles.chip, background: "#fcf1da", color: "#855918", fontWeight: 600 };
}

export function InlineEditableApprovalCard({
  items,
  heading = "农事工单审批",
  subtitle = "确认下发前可直接修改标题、计划日期、优先级与执行说明。",
  onApprove,
  onReject,
  onScheduleTask,
  onBatchApprove,
  onApprovePlan,
  enableAutoSchedule = true,
  disabled = false,
  className,
}: InlineEditableApprovalCardProps) {
  const baseId = useId();
  const [draftsByKey, setDraftsByKey] = useState<Record<string, EditableApprovalParams>>({});
  const [autoShiftedHints, setAutoShiftedHints] = useState<Record<string, string>>({});
  const [editingKeys, setEditingKeys] = useState<Record<string, boolean>>({});
  const [selectedKeys, setSelectedKeys] = useState<Record<string, boolean>>({});
  const [pendingKeys, setPendingKeys] = useState<Record<string, "approve" | "reject">>({});
  const [batchSubmitting, setBatchSubmitting] = useState(false);
  const [itemErrors, setItemErrors] = useState<Record<string, string>>({});
  const [globalError, setGlobalError] = useState("");
  const [globalNotice, setGlobalNotice] = useState("");

  const pendingItems = useMemo(
    () => items.filter((item) => item.approvalState === "REQUIRED"),
    [items],
  );
  const isBatchMode = pendingItems.length >= 2;

  const dagInfo = useMemo(() => {
    const titleByNodeKey = new Map<string, string>();
    let readyCount = 0;
    let blockedCount = 0;
    const planIds = new Set<string>();
    let hasDagMeta = false;

    for (const item of items) {
      if (item.nodeKey?.trim()) titleByNodeKey.set(item.nodeKey.trim(), item.title);
      if (item.planId?.trim()) planIds.add(item.planId.trim());
      if (item.initialGateStatus === "READY") readyCount += 1;
      if (item.initialGateStatus === "BLOCKED") blockedCount += 1;
      if (
        item.planId
        || item.nodeKey
        || item.dependsOnKeys?.length
        || item.dependsOnLabels?.length
        || item.initialGateStatus
        || item.gateLabels?.length
        || (typeof item.minDelayDays === "number" && item.minDelayDays > 0)
      ) {
        hasDagMeta = true;
      }
    }

    const sharedPlanId = planIds.size === 1 ? [...planIds][0] : undefined;
    return { hasDagMeta, sharedPlanId, readyCount, blockedCount, titleByNodeKey };
  }, [items]);

  // 当新审批项到达时，初始化本地编辑参数与默认勾选状态（保留用户已修改的内容）
  useEffect(() => {
    setDraftsByKey((previous) => {
      const next: Record<string, EditableApprovalParams> = {};
      for (const item of items) {
        next[item.key] = previous[item.key] ?? buildInitialParams(item);
      }
      return next;
    });
    setSelectedKeys((previous) => {
      const next: Record<string, boolean> = {};
      for (const item of items) {
        if (item.approvalState === "REQUIRED") {
          next[item.key] = previous[item.key] ?? true;
        }
      }
      return next;
    });
  }, [items]);

  const selectedPendingItems = useMemo(
    () => pendingItems.filter((item) => Boolean(selectedKeys[item.key])),
    [pendingItems, selectedKeys],
  );
  const allPendingSelected = pendingItems.length > 0 && selectedPendingItems.length === pendingItems.length;
  const anyPending = batchSubmitting || Object.keys(pendingKeys).length > 0;

  if (!items.length) return null;

  function getParams(item: ApprovalWorkOrderItem): EditableApprovalParams {
    return draftsByKey[item.key] ?? buildInitialParams(item);
  }

  function updateParam<K extends keyof EditableApprovalParams>(
    item: ApprovalWorkOrderItem,
    field: K,
    value: EditableApprovalParams[K],
  ) {
    let cascadedHints: Record<string, string> = {};
    setDraftsByKey((previous) => {
      const next: Record<string, EditableApprovalParams> = {
        ...previous,
        [item.key]: {
          ...(previous[item.key] ?? buildInitialParams(item)),
          [field]: value,
        },
      };
      if (field === "scheduledFor" && typeof value === "string") {
        cascadedHints = propagateDownstreamDates(item, value, items, next);
      }
      return next;
    });

    if (field === "scheduledFor") {
      setAutoShiftedHints((previous) => {
        const next = { ...previous };
        // 当前被手动修改的节点清除自动推算标记，保留用户手动覆盖能力
        delete next[item.key];
        for (const [k, hint] of Object.entries(cascadedHints)) {
          next[k] = hint;
        }
        return next;
      });
      const shiftedCount = Object.keys(cascadedHints).length;
      if (shiftedCount > 0) {
        setGlobalNotice(`已根据「${item.title}」的新计划日期，自动推算 ${shiftedCount} 项下游节点的建议日期（可继续手动微调）。`);
      }
    }

    setItemErrors((previous) => {
      if (!previous[item.key]) return previous;
      const copy = { ...previous };
      delete copy[item.key];
      return copy;
    });
  }

  function resetParams(item: ApprovalWorkOrderItem) {
    setDraftsByKey((previous) => ({
      ...previous,
      [item.key]: buildInitialParams(item),
    }));
    setAutoShiftedHints((previous) => {
      if (!previous[item.key]) return previous;
      const copy = { ...previous };
      delete copy[item.key];
      return copy;
    });
    setItemErrors((previous) => {
      if (!previous[item.key]) return previous;
      const copy = { ...previous };
      delete copy[item.key];
      return copy;
    });
  }

  function toggleEditing(item: ApprovalWorkOrderItem) {
    const currentlyEditing = Boolean(editingKeys[item.key]);
    if (currentlyEditing) {
      const validationError = validateParams(getParams(item));
      if (validationError) {
        setItemErrors((previous) => ({ ...previous, [item.key]: validationError }));
        return;
      }
    }
    setEditingKeys((previous) => ({ ...previous, [item.key]: !currentlyEditing }));
  }

  function toggleSelect(key: string) {
    setSelectedKeys((previous) => ({ ...previous, [key]: !previous[key] }));
  }

  function toggleSelectAll() {
    const nextValue = !allPendingSelected;
    setSelectedKeys(() => {
      const next: Record<string, boolean> = {};
      for (const item of pendingItems) {
        next[item.key] = nextValue;
      }
      return next;
    });
  }

  async function syncScheduleIfNeeded(
    item: ApprovalWorkOrderItem,
    edited: EditableApprovalParams,
    result: AgentRun | ApprovalExecutionResult | void,
  ): Promise<string | null> {
    const originalDate = normalizeDateInput(item.scheduledFor);
    if (!edited.scheduledFor || edited.scheduledFor === originalDate) return null;
    const taskRef = extractTaskRef(result);
    if (!taskRef.taskId) return null;

    if (onScheduleTask) {
      try {
        await onScheduleTask(taskRef.taskId, edited.scheduledFor, taskRef.version ?? 0);
        return null;
      } catch (error: unknown) {
        return friendlyError(error, "工单已批准，但新的计划日期暂未同步，请在任务卡片中手动调整排期。");
      }
    }

    if (!enableAutoSchedule) return null;
    const token = permanence.token.useToken();
    if (!token) return null;
    try {
      await scheduleOperationTask(taskRef.taskId, edited.scheduledFor, taskRef.version ?? 0, token);
      return null;
    } catch (error: unknown) {
      return friendlyError(error, "工单已批准，但新的计划日期暂未同步，请在任务卡片中手动调整排期。");
    }
  }

  async function handleApproveSingle(item: ApprovalWorkOrderItem) {
    if (disabled || batchSubmitting || pendingKeys[item.key]) return;
    const current = getParams(item);
    const trimmed: EditableApprovalParams = {
      title: current.title.trim(),
      scheduledFor: current.scheduledFor.trim(),
      priority: current.priority,
      detail: current.detail.trim(),
    };
    const validationError = validateParams(trimmed);
    if (validationError) {
      setEditingKeys((previous) => ({ ...previous, [item.key]: true }));
      setItemErrors((previous) => ({ ...previous, [item.key]: validationError }));
      return;
    }

    setGlobalError("");
    setGlobalNotice("");
    setItemErrors((previous) => {
      if (!previous[item.key]) return previous;
      const copy = { ...previous };
      delete copy[item.key];
      return copy;
    });
    setPendingKeys((previous) => ({ ...previous, [item.key]: "approve" }));

    try {
      const result = await onApprove(item, trimmed);
      setEditingKeys((previous) => ({ ...previous, [item.key]: false }));
      const scheduleWarning = await syncScheduleIfNeeded(item, trimmed, result);
      if (scheduleWarning) {
        setGlobalNotice(scheduleWarning);
      } else {
        setGlobalNotice(`已确认下发工单「${trimmed.title}」。`);
      }
    } catch (error: unknown) {
      setItemErrors((previous) => ({
        ...previous,
        [item.key]: friendlyError(error, "下发审批失败，请稍后重试。"),
      }));
    } finally {
      setPendingKeys((previous) => {
        const copy = { ...previous };
        delete copy[item.key];
        return copy;
      });
    }
  }

  async function handleRejectSingle(item: ApprovalWorkOrderItem) {
    if (disabled || batchSubmitting || pendingKeys[item.key]) return;
    setGlobalError("");
    setGlobalNotice("");
    setItemErrors((previous) => {
      if (!previous[item.key]) return previous;
      const copy = { ...previous };
      delete copy[item.key];
      return copy;
    });
    setPendingKeys((previous) => ({ ...previous, [item.key]: "reject" }));

    try {
      await onReject(item);
      setEditingKeys((previous) => ({ ...previous, [item.key]: false }));
      setGlobalNotice(`已驳回工单「${getParams(item).title.trim() || item.title}」。`);
    } catch (error: unknown) {
      setItemErrors((previous) => ({
        ...previous,
        [item.key]: friendlyError(error, "驳回操作失败，请稍后重试。"),
      }));
    } finally {
      setPendingKeys((previous) => {
        const copy = { ...previous };
        delete copy[item.key];
        return copy;
      });
    }
  }

  async function handleBatchApprove() {
    if (disabled || anyPending || !selectedPendingItems.length) return;
    setGlobalError("");
    setGlobalNotice("");

    const entries: Array<{ item: ApprovalWorkOrderItem; edited: EditableApprovalParams }> = [];
    const nextErrors: Record<string, string> = {};
    for (const item of selectedPendingItems) {
      const current = getParams(item);
      const trimmed: EditableApprovalParams = {
        title: current.title.trim(),
        scheduledFor: current.scheduledFor.trim(),
        priority: current.priority,
        detail: current.detail.trim(),
      };
      const validationError = validateParams(trimmed);
      if (validationError) {
        nextErrors[item.key] = validationError;
      } else {
        entries.push({ item, edited: trimmed });
      }
    }

    if (Object.keys(nextErrors).length > 0) {
      setItemErrors((previous) => ({ ...previous, ...nextErrors }));
      setEditingKeys((previous) => {
        const next = { ...previous };
        for (const key of Object.keys(nextErrors)) next[key] = true;
        return next;
      });
      setGlobalError("有已勾选工单的参数未填写完整，请先修正后再批量批准。");
      return;
    }

    setBatchSubmitting(true);
    try {
      if (onApprovePlan && dagInfo.sharedPlanId) {
        const selectedKeySet = new Set(entries.map((entry) => entry.item.key));
        const overrides: DagPlanApprovalOverride[] = pendingItems.map((item) => {
          const matched = entries.find((entry) => entry.item.key === item.key);
          const nodeKey = item.nodeKey || item.actionId || item.key;
          if (!selectedKeySet.has(item.key) || !matched) {
            return { nodeKey, skipped: true };
          }
          return {
            nodeKey,
            title: matched.edited.title,
            detail: matched.edited.detail,
            priority: matched.edited.priority,
            ...(matched.edited.scheduledFor ? { scheduledFor: matched.edited.scheduledFor } : {}),
          };
        });
        await onApprovePlan(dagInfo.sharedPlanId, overrides);
        setEditingKeys({});
        setAutoShiftedHints({});
        setGlobalNotice(`已整图批准 ${entries.length} 项农事 DAG 工单并按门控状态落库。`);
        return;
      }

      if (onBatchApprove) {
        await onBatchApprove(entries);
        setEditingKeys({});
        setGlobalNotice(`已批量批准 ${entries.length} 条农事工单。`);
        return;
      }

      let successCount = 0;
      let scheduleWarningCount = 0;
      const failedErrors: Record<string, string> = {};

      for (const entry of entries) {
        setPendingKeys((previous) => ({ ...previous, [entry.item.key]: "approve" }));
        try {
          const result = await onApprove(entry.item, entry.edited);
          successCount += 1;
          setEditingKeys((previous) => ({ ...previous, [entry.item.key]: false }));
          const warning = await syncScheduleIfNeeded(entry.item, entry.edited, result);
          if (warning) scheduleWarningCount += 1;
        } catch (error: unknown) {
          failedErrors[entry.item.key] = friendlyError(error, "该条工单批准失败，请单独重试。");
        } finally {
          setPendingKeys((previous) => {
            const copy = { ...previous };
            delete copy[entry.item.key];
            return copy;
          });
        }
      }

      const failCount = Object.keys(failedErrors).length;
      if (failCount > 0) {
        setItemErrors((previous) => ({ ...previous, ...failedErrors }));
        setGlobalError(`本次成功批准 ${successCount} 条，另有 ${failCount} 条未能完成，请查看对应工单提示。`);
      } else if (scheduleWarningCount > 0) {
        setGlobalNotice(`已批量批准 ${successCount} 条农事工单，其中 ${scheduleWarningCount} 条新排期未自动同步，请在任务卡片中核对日期。`);
      } else {
        setGlobalNotice(`已批量批准 ${successCount} 条农事工单并完成下发。`);
      }
    } catch (error: unknown) {
      setGlobalError(friendlyError(error, "批量批准失败，请稍后重试。"));
    } finally {
      setBatchSubmitting(false);
    }
  }

  return (
    <section
      className={`at-approval-card${dagInfo.hasDagMeta ? " at-approval-card--dag" : ""}${className ? ` ${className}` : ""}`}
      style={styles.container}
      aria-label={heading}
      aria-busy={anyPending}
    >
      <header className="at-approval-card__header" style={styles.header}>
        <div className="at-approval-card__title-wrap" style={styles.headerTitleWrap}>
          <span className="at-approval-card__icon" style={styles.headerIcon} aria-hidden="true">
            <ShieldCheck size={16} />
          </span>
          <div>
            <h4 className="at-approval-card__heading" style={styles.heading}>{heading}</h4>
            <p className="at-approval-card__subtitle" style={styles.subtitle}>{subtitle}</p>
          </div>
        </div>
        <span className="at-badge at-badge--pending" style={styles.countBadge}>
          {pendingItems.length > 0 ? `待审批 ${pendingItems.length} 项` : "已全部处理"}
        </span>
      </header>

      {dagInfo.hasDagMeta && (dagInfo.readyCount > 0 || dagInfo.blockedCount > 0) && (
        <div className="at-dag-summary" role="note" aria-label="农事 DAG 审批落库概览">
          <span className="at-dag-summary__title">
            <GitBranch size={13} aria-hidden="true" />
            <span>农事阶段依赖整图</span>
          </span>
          <div className="at-dag-summary__counts">
            {dagInfo.readyCount > 0 && (
              <span className="at-dag-gate-badge at-dag-gate-badge--ready">
                立即待办 {dagInfo.readyCount} 项
              </span>
            )}
            {dagInfo.blockedCount > 0 && (
              <span className="at-dag-gate-badge at-dag-gate-badge--blocked">
                待前置解锁 {dagInfo.blockedCount} 项
              </span>
            )}
          </div>
        </div>
      )}

      {isBatchMode && (
        <div className="at-approval-card__batch-bar" style={styles.batchBar}>
          <button
            type="button"
            className="at-btn at-btn--ghost"
            style={styles.selectAllBtn}
            disabled={disabled || anyPending}
            aria-pressed={allPendingSelected}
            onClick={toggleSelectAll}
          >
            {allPendingSelected ? <CheckSquare size={15} aria-hidden="true" /> : <Square size={15} aria-hidden="true" />}
            <span>{allPendingSelected ? "取消全选" : "全选待审批"}</span>
            <span>（已选 {selectedPendingItems.length}/{pendingItems.length}）</span>
          </button>
          <button
            type="button"
            className="at-btn at-btn--primary"
            style={{
              ...styles.btnBase,
              ...styles.btnPrimary,
              opacity: disabled || anyPending || selectedPendingItems.length === 0 ? 0.55 : 1,
            }}
            disabled={disabled || anyPending || selectedPendingItems.length === 0}
            onClick={() => void handleBatchApprove()}
          >
            <Check size={14} aria-hidden="true" />
            <span>
              {batchSubmitting
                ? (onApprovePlan && dagInfo.sharedPlanId ? "正在整图批准…" : "正在批量批准…")
                : (onApprovePlan && dagInfo.sharedPlanId
                  ? `整图批准已选 (${selectedPendingItems.length})`
                  : `批量批准已选 (${selectedPendingItems.length})`)}
            </span>
          </button>
        </div>
      )}

      {globalError && (
        <p className="at-approval-card__alert at-approval-card__alert--error" style={styles.alertError} role="alert">
          {globalError}
        </p>
      )}
      {globalNotice && (
        <p className="at-approval-card__alert at-approval-card__alert--notice" style={styles.alertNotice} role="status">
          {globalNotice}
        </p>
      )}

      <div className="at-approval-card__list" style={styles.list}>
        {items.map((item, index) => {
          const params = getParams(item);
          const isPendingState = item.approvalState === "REQUIRED";
          const isEditing = isPendingState && Boolean(editingKeys[item.key]);
          const isSelected = isPendingState && Boolean(selectedKeys[item.key]);
          const modified = isParamsModified(item, params);
          const itemPending = pendingKeys[item.key];
          const itemDisabled = disabled || batchSubmitting || Boolean(itemPending);
          const itemError = itemErrors[item.key];
          const autoShiftedHint = autoShiftedHints[item.key];

          const resolvedDepLabels = item.dependsOnLabels?.length
            ? item.dependsOnLabels
            : (item.dependsOnKeys ?? []).map((depKey) => dagInfo.titleByNodeKey.get(depKey) ?? depKey);
          const hasDelay = typeof item.minDelayDays === "number" && item.minDelayDays > 0;
          const gateLabels = item.gateLabels ?? [];
          const hasDagBadges = Boolean(item.initialGateStatus)
            || resolvedDepLabels.length > 0
            || hasDelay
            || gateLabels.length > 0;

          const titleInputId = `${baseId}-title-${index}`;
          const dateInputId = `${baseId}-date-${index}`;
          const priorityInputId = `${baseId}-priority-${index}`;
          const detailInputId = `${baseId}-detail-${index}`;

          return (
            <article
              key={item.key}
              className={`at-approval-card__item${isSelected && isBatchMode ? " is-selected" : ""}${isEditing ? " is-editing" : ""}${item.initialGateStatus === "BLOCKED" ? " is-dag-blocked" : ""}`}
              style={{
                ...styles.item,
                ...(isSelected && isBatchMode ? styles.itemSelected : {}),
              }}
              data-approval-state={item.approvalState}
              data-gate-status={item.initialGateStatus ?? undefined}
            >
              <div className="at-approval-card__item-top" style={styles.itemTop}>
                <div className="at-approval-card__item-title-row" style={styles.itemTitleRow}>
                  {isBatchMode && isPendingState && (
                    <button
                      type="button"
                      className="at-approval-card__checkbox"
                      style={styles.checkboxBtn}
                      disabled={itemDisabled}
                      aria-label={isSelected ? `取消勾选工单「${params.title || item.title}」` : `勾选工单「${params.title || item.title}」`}
                      aria-pressed={isSelected}
                      onClick={() => toggleSelect(item.key)}
                    >
                      {isSelected ? <CheckSquare size={16} aria-hidden="true" /> : <Square size={16} aria-hidden="true" />}
                    </button>
                  )}
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <h5 className="at-approval-card__item-title" style={styles.itemTitle}>
                      {params.title || item.title}
                    </h5>
                    <div className="at-approval-card__meta" style={styles.metaRow}>
                      <span
                        className={`at-badge at-badge--priority-${params.priority.toLowerCase()}`}
                        style={priorityBadgeStyle(params.priority)}
                      >
                        优先级：{PRIORITY_LABELS[params.priority]}
                      </span>
                      <span className="at-badge at-badge--date" style={styles.chip}>
                        <CalendarDays size={12} aria-hidden="true" />
                        <span>{formatChineseDate(params.scheduledFor)}</span>
                      </span>
                      {item.fieldName && (
                        <span className="at-badge at-badge--field" style={styles.chip}>
                          地块：{item.fieldName}
                        </span>
                      )}
                      {modified && isPendingState && (
                        <span className="at-badge at-badge--modified" style={{ ...styles.chip, background: "#e8f3ff", color: "#1d5fa7" }}>
                          已修改参数
                        </span>
                      )}
                      {autoShiftedHint && isPendingState && (
                        <span className="at-badge at-dag-shifted-badge">
                          <Sparkles size={11} aria-hidden="true" />
                          <span>{autoShiftedHint}</span>
                        </span>
                      )}
                    </div>

                    {hasDagBadges && (
                      <div className="at-dag-badges" aria-label="阶段门控与依赖约束">
                        {item.initialGateStatus === "READY" && (
                          <span className="at-dag-gate-badge at-dag-gate-badge--ready">
                            <Check size={11} aria-hidden="true" />
                            <span>批准后立即待办</span>
                          </span>
                        )}
                        {item.initialGateStatus === "BLOCKED" && (
                          <span className="at-dag-gate-badge at-dag-gate-badge--blocked">
                            <Lock size={11} aria-hidden="true" />
                            <span>批准后锁定 · 待前置解锁</span>
                          </span>
                        )}
                        {resolvedDepLabels.map((depLabel, depIdx) => (
                          <span key={`dep-${depIdx}`} className="at-dag-chip at-dag-chip--dep">
                            <GitBranch size={11} aria-hidden="true" />
                            <span>
                              前置：{depLabel}
                              {hasDelay ? ` +${item.minDelayDays}天` : ""}
                            </span>
                          </span>
                        ))}
                        {!resolvedDepLabels.length && hasDelay && (
                          <span className="at-dag-chip at-dag-chip--dep">
                            <GitBranch size={11} aria-hidden="true" />
                            <span>间隔 +{item.minDelayDays}天</span>
                          </span>
                        )}
                        {gateLabels.map((gateLabel, gateIdx) => {
                          const kind = classifyGateLabel(gateLabel);
                          return (
                            <span key={`gate-${gateIdx}`} className={`at-dag-chip at-dag-chip--${kind}`}>
                              {kind === "weather" ? (
                                <CloudSun size={11} aria-hidden="true" />
                              ) : kind === "phenology" ? (
                                <Leaf size={11} aria-hidden="true" />
                              ) : (
                                <Lock size={11} aria-hidden="true" />
                              )}
                              <span>{gateLabel}</span>
                            </span>
                          );
                        })}
                      </div>
                    )}
                  </div>
                </div>
                <span
                  className={`at-badge at-badge--state-${item.approvalState.toLowerCase()}`}
                  style={stateBadgeStyle(item.approvalState)}
                >
                  {APPROVAL_STATE_LABELS[item.approvalState]}
                </span>
              </div>

              {!isEditing && (
                <p className="at-approval-card__detail" style={styles.detailText}>
                  {params.detail || "暂无补充执行说明。"}
                </p>
              )}

              {isEditing && (
                <div className="at-approval-card__editor" style={styles.editorGrid}>
                  <label htmlFor={titleInputId} className="at-approval-card__field" style={styles.fieldLabel}>
                    <span>工单标题</span>
                    <input
                      id={titleInputId}
                      type="text"
                      maxLength={120}
                      value={params.title}
                      disabled={itemDisabled}
                      style={styles.input}
                      placeholder="请输入农事工单标题"
                      onChange={(event) => updateParam(item, "title", event.target.value)}
                    />
                  </label>

                  <div className="at-approval-card__editor-row" style={styles.editorRowTwo}>
                    <label htmlFor={dateInputId} className="at-approval-card__field" style={styles.fieldLabel}>
                      <span>计划日期</span>
                      <input
                        id={dateInputId}
                        type="date"
                        value={params.scheduledFor}
                        disabled={itemDisabled}
                        style={styles.input}
                        onChange={(event) => updateParam(item, "scheduledFor", event.target.value)}
                      />
                    </label>

                    <label htmlFor={priorityInputId} className="at-approval-card__field" style={styles.fieldLabel}>
                      <span>优先级</span>
                      <select
                        id={priorityInputId}
                        value={params.priority}
                        disabled={itemDisabled}
                        style={styles.input}
                        onChange={(event) => updateParam(item, "priority", normalizePriority(event.target.value))}
                      >
                        <option value="HIGH">{PRIORITY_FULL_LABELS.HIGH}</option>
                        <option value="MEDIUM">{PRIORITY_FULL_LABELS.MEDIUM}</option>
                        <option value="LOW">{PRIORITY_FULL_LABELS.LOW}</option>
                      </select>
                    </label>
                  </div>

                  <label htmlFor={detailInputId} className="at-approval-card__field" style={styles.fieldLabel}>
                    <span>执行说明</span>
                    <textarea
                      id={detailInputId}
                      rows={3}
                      maxLength={1200}
                      value={params.detail}
                      disabled={itemDisabled}
                      style={styles.textarea}
                      placeholder="请输入具体作业要点、农资配比或现场核验要求"
                      onChange={(event) => updateParam(item, "detail", event.target.value)}
                    />
                  </label>
                </div>
              )}

              {itemError && (
                <p className="at-approval-card__item-error" style={styles.alertError} role="alert">
                  {itemError}
                </p>
              )}

              {isPendingState && (
                <div className="at-approval-card__actions" style={styles.actionsRow}>
                  <div className="at-approval-card__edit-tools" style={styles.actionGroup}>
                    <button
                      type="button"
                      className="at-btn at-btn--ghost"
                      style={{ ...styles.btnBase, ...styles.btnGhost }}
                      disabled={itemDisabled}
                      aria-expanded={isEditing}
                      onClick={() => toggleEditing(item)}
                    >
                      <Pencil size={13} aria-hidden="true" />
                      <span>{isEditing ? "完成编辑" : "编辑参数"}</span>
                    </button>
                    {modified && (
                      <button
                        type="button"
                        className="at-btn at-btn--ghost"
                        style={{ ...styles.btnBase, ...styles.btnGhost }}
                        disabled={itemDisabled}
                        onClick={() => resetParams(item)}
                      >
                        <RotateCcw size={13} aria-hidden="true" />
                        <span>恢复原值</span>
                      </button>
                    )}
                  </div>

                  <div className="at-approval-card__decision-tools" style={styles.actionGroup}>
                    <button
                      type="button"
                      className="at-btn at-btn--danger"
                      style={{
                        ...styles.btnBase,
                        ...styles.btnDanger,
                        opacity: itemDisabled ? 0.55 : 1,
                      }}
                      disabled={itemDisabled}
                      onClick={() => void handleRejectSingle(item)}
                    >
                      <X size={13} aria-hidden="true" />
                      <span>{itemPending === "reject" ? "正在驳回…" : "驳回"}</span>
                    </button>
                    <button
                      type="button"
                      className="at-btn at-btn--primary"
                      style={{
                        ...styles.btnBase,
                        ...styles.btnPrimary,
                        opacity: itemDisabled ? 0.55 : 1,
                      }}
                      disabled={itemDisabled}
                      onClick={() => void handleApproveSingle(item)}
                    >
                      <Check size={13} aria-hidden="true" />
                      <span>{itemPending === "approve" ? "正在下发…" : "确认下发"}</span>
                    </button>
                  </div>
                </div>
              )}
            </article>
          );
        })}
      </div>
    </section>
  );
}

export default InlineEditableApprovalCard;
