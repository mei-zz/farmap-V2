import { permanence } from "@/utils/permanence";
import { HttpRequestError, req } from "@/utils/reqeust";
import { readServerSentEvents, requestUrl, type ServerSentEvent } from "@/utils/sse";
import { toCopilotContext, type AIContext } from "@/store/aiContext";
import { useCopilotStore } from "@/store/copilot";
import type { AgentRun } from "@/features/agent/contract";
import type { OverviewCopilotContext } from "@/features/overview/copilot/context";
import type { CopilotChatRequest, CopilotConversationListItem, CopilotConversationView, CopilotMemoryProposalView, CopilotMemoryView, CopilotPageContext, CopilotRouteRequest, CopilotRouteResult } from "./contract";
import type { DraftTaskPayload } from "./uiBlocks";

const auth = () => ({ Authorization: `Bearer ${permanence.token.useToken()}` });
const sessionKey = "farmap.copilot.session-id";
const conversationKey = "farmap.copilot.conversation-id";
const versionKey = "farmap.copilot.context-version";
const continuationKey = "farmap.copilot.use-conversation-context";

function getSessionId(): string {
  if (typeof window === "undefined") return "copilot-browser-session";
  const existing = window.sessionStorage.getItem(sessionKey);
  if (existing) return existing;
  const created = typeof crypto.randomUUID === "function" ? crypto.randomUUID() : `copilot-${Date.now()}`;
  window.sessionStorage.setItem(sessionKey, created);
  return created;
}

export function getCopilotConversationId(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return window.sessionStorage.getItem(conversationKey) || undefined;
}

function getContextVersion(): number | undefined {
  if (typeof window === "undefined") return undefined;
  const value = window.sessionStorage.getItem(versionKey);
  return value ? Number(value) : undefined;
}

function hasSavedConversationContext(): boolean {
  return typeof window !== "undefined" && window.sessionStorage.getItem(continuationKey) === "true";
}

function setUseSavedConversationContext(value: boolean): void {
  if (typeof window === "undefined") return;
  if (value) window.sessionStorage.setItem(continuationKey, "true");
  else window.sessionStorage.removeItem(continuationKey);
}

function rememberConversation(result: { conversationId?: string; contextVersion?: number }): void {
  if (typeof window === "undefined") return;
  if (result.conversationId) window.sessionStorage.setItem(conversationKey, result.conversationId);
  if (result.contextVersion !== undefined) window.sessionStorage.setItem(versionKey, String(result.contextVersion));
}

function positiveFarmId(value: number | undefined): string | undefined {
  return value !== undefined && value > 0 ? String(value) : undefined;
}

/** Sends only stable page IDs. Weather, evidence, titles and client state never become routing authority. */
export function toCopilotPageContext(context: AIContext, discussion?: OverviewCopilotContext): CopilotPageContext {
  const canonical = toCopilotContext(context);
  const analysis = useCopilotStore.getState().analysis;
  return {
    route: canonical.pageKey,
    referenceDate: context.referenceDate?.slice(0, 10),
    farmId: positiveFarmId(canonical.farmId),
    fieldId: canonical.fieldId,
    cameraId: context.selectedDevice?.farmId === canonical.farmId ? context.selectedDevice.id : undefined,
    analysisRunId: analysis?.farmId === canonical.farmId ? analysis.runId : undefined,
    diagnosisId: canonical.diagnosisId || discussion?.diagnosis?.id,
    recommendationId: context.selectedDiagnosis?.sourceRecommendationId || discussion?.recommendation?.id,
    taskId: canonical.taskId || discussion?.operation?.taskId,
    runId: canonical.agentRunId || discussion?.agent?.runId,
  };
}

export function createCopilotRequest(message: string, context: AIContext, discussion?: OverviewCopilotContext): CopilotChatRequest {
  const useConversationContext = hasSavedConversationContext();
  return {
    message,
    sessionId: getSessionId(),
    conversationId: getCopilotConversationId(),
    clientMessageId: typeof crypto.randomUUID === "function" ? crypto.randomUUID() : `client-${Date.now()}`,
    contextVersion: getContextVersion(),
    ...(useConversationContext ? { useConversationContext } : {}),
    pageContext: toCopilotPageContext(context, discussion),
  };
}

export async function routeCopilot(message: string, context: AIContext, discussion?: OverviewCopilotContext): Promise<CopilotRouteResult> {
  const createBody = (): CopilotRouteRequest => createCopilotRequest(message, context, discussion);
  try {
    const result = await req.post<CopilotRouteRequest, CopilotRouteResult>("/api/copilot/route", createBody(), auth());
    rememberConversation(result);
    return result;
  } catch (error: unknown) {
    // Browser tabs can outlive the server-side short-term conversation or
    // carry an older context version. Recover once with a clean context.
    if (!(error instanceof HttpRequestError) || ![404, 409].includes(error.status)) throw error;
    clearCopilotConversation();
    const result = await req.post<CopilotRouteRequest, CopilotRouteResult>("/api/copilot/route", createBody(), auth());
    rememberConversation(result);
    return result;
  }
}

export async function streamCopilotChat(
  request: CopilotChatRequest,
  onEvent: (event: ServerSentEvent) => void,
  signal?: AbortSignal,
): Promise<void> {
  const response = await fetch(requestUrl("/api/copilot/chat"), {
    method: "POST",
    headers: { "Content-Type": "application/json", Accept: "text/event-stream", ...auth() },
    body: JSON.stringify(request),
    signal,
  });
  if (!response.ok) {
    let message = `Copilot 对话连接失败（${response.status}）。`;
    try {
      const body = await response.json() as { message?: string; msg?: string };
      message = body.message || body.msg || message;
    } catch { /* retain status message */ }
    throw new Error(message);
  }
  await readServerSentEvents(response, (event) => {
    if (event.event === "route" && event.data && typeof event.data === "object") {
      rememberConversation(event.data as { conversationId?: string; contextVersion?: number });
    }
    onEvent(event);
  });
}

/** Best-effort cancellation is scoped to the route of the active stream. */
export async function abortCopilotAgent(conversationId: string, contextVersion: number): Promise<void> {
  return controlCopilotAgent(conversationId, contextVersion, "abort");
}

export async function controlCopilotAgent(
  conversationId: string,
  contextVersion: number,
  operation: "abort" | "continue" | "steer" | "followUp",
  onEvent?: (event: ServerSentEvent) => void,
  message?: string,
  signal?: AbortSignal,
): Promise<void> {
  const response = await fetch(requestUrl(`/api/copilot/conversations/${encodeURIComponent(conversationId)}/agent-control`), {
    method: "POST",
    headers: { "Content-Type": "application/json", Accept: "text/event-stream", ...auth() },
    body: JSON.stringify({ operation, contextVersion, ...(message ? { message } : {}) }),
    signal,
  });
  if (!response.ok) throw new Error(`无法控制本次对话（${response.status}）。`);
  await readServerSentEvents(response, (event) => onEvent?.(event));
}

export async function loadCopilotConversation(): Promise<CopilotConversationView | undefined> {
  const conversationId = getCopilotConversationId();
  if (!conversationId) return undefined;
  try {
    const view = await req.get<CopilotConversationView>(`/api/copilot/conversations/${encodeURIComponent(conversationId)}`, auth());
    rememberConversation(view);
    return view;
  } catch (error: unknown) {
    if (error instanceof HttpRequestError && [404, 409].includes(error.status)) {
      clearCopilotConversation();
      return undefined;
    }
    throw error;
  }
}

export async function createCopilotConversation(): Promise<CopilotConversationView> {
  const view = await req.post<Record<string, never>, CopilotConversationView>("/api/copilot/conversations", {}, auth());
  rememberConversation(view);
  setUseSavedConversationContext(false);
  return view;
}

/** The API always scopes this list by the authenticated user ID. */
export async function listCopilotConversations(limit = 24): Promise<CopilotConversationListItem[]> {
  return req.get<CopilotConversationListItem[]>(`/api/copilot/conversations?limit=${Math.max(1, Math.min(limit, 50))}`, auth());
}

/** Restores bounded turns and renews the conversation's inactive window. */
export async function resumeCopilotConversation(conversationId: string): Promise<CopilotConversationView> {
  const view = await req.post<Record<string, never>, CopilotConversationView>(`/api/copilot/conversations/${encodeURIComponent(conversationId)}/resume`, {}, auth());
  rememberConversation(view);
  setUseSavedConversationContext(true);
  return view;
}

export function clearCopilotConversation(): void {
  if (typeof window === "undefined") return;
  window.sessionStorage.removeItem(conversationKey);
  window.sessionStorage.removeItem(versionKey);
  window.sessionStorage.removeItem(continuationKey);
}

export async function listCopilotMemories(farmId: number, fieldId?: string): Promise<CopilotMemoryView[]> {
  const query = new URLSearchParams();
  if (farmId > 0) query.set("farmId", String(farmId));
  if (fieldId) query.set("fieldId", fieldId);
  return req.get<CopilotMemoryView[]>(`/api/copilot/memories${query.toString() ? `?${query.toString()}` : ""}`, auth());
}

export async function revokeCopilotMemory(memoryId: string): Promise<CopilotMemoryView> {
  return req.post<Record<string, never>, CopilotMemoryView>(`/api/copilot/memories/${encodeURIComponent(memoryId)}/revoke`, {}, auth());
}

export async function listPendingMemoryProposals(): Promise<CopilotMemoryProposalView[]> {
  const result = await req.get<CopilotMemoryProposalView[]>("/api/copilot/memory-proposals", auth());
  return Array.isArray(result) ? result : [];
}

export async function confirmMemoryProposal(proposalId: string, editedValue?: string): Promise<void> {
  const trimmed = editedValue?.trim();
  const payload = trimmed ? { editedValue: trimmed } : {};
  const result = await req.post<{ editedValue?: string }, { status?: string; proposal?: { status?: string } } | undefined>(
    `/api/copilot/memory-proposals/${encodeURIComponent(proposalId)}/confirm`,
    payload,
    auth(),
  );
  const status = result?.proposal?.status ?? result?.status;
  if (status && status !== "CONFIRMED") throw new Error("Memory proposal was not confirmed");
}

export async function ignoreMemoryProposal(proposalId: string): Promise<void> {
  const result = await req.post<Record<string, never>, { status?: string; proposal?: { status?: string } } | undefined>(
    `/api/copilot/memory-proposals/${encodeURIComponent(proposalId)}/ignore`,
    {},
    auth(),
  );
  const status = result?.proposal?.status ?? result?.status;
  if (status && status !== "IGNORED") throw new Error("Memory proposal was not ignored");
}

export async function confirmCopilotMemoryProposal(proposalId: string, editedValue?: string): Promise<void> {
  return confirmMemoryProposal(proposalId, editedValue);
}

export async function readCopilotMemoryProposalStatus(proposalId: string): Promise<"CONFIRMED" | "IGNORED" | "PENDING"> {
  const result = await req.get<{ status?: string }>(
    `/api/copilot/memories/proposals/${encodeURIComponent(proposalId)}`, auth());
  return result.status === "CONFIRMED" || result.status === "IGNORED" ? result.status : "PENDING";
}

export async function ignoreCopilotMemoryProposal(proposalId: string): Promise<void> {
  return ignoreMemoryProposal(proposalId);
}

export async function calibrateCopilotPhenology(fieldId: string, expectedRegisteredStage: string | undefined,
                                                targetStage: string): Promise<void> {
  await req.post<{ expectedRegisteredStage?: string; targetStage: string }, unknown>(
    `/api/copilot/fields/${encodeURIComponent(fieldId)}/phenology/calibrate`, { expectedRegisteredStage, targetStage }, auth());
}

export async function prepareCopilotTaskBatch(tasks: DraftTaskPayload[]): Promise<AgentRun[]> {
  const runs = await req.post<{tasks: DraftTaskPayload[]}, AgentRun[]>("/api/copilot/task-drafts/batch", { tasks }, auth());
  if (!Array.isArray(runs) || runs.length !== tasks.length || runs.some((run) => !run.runId)) {
    throw new Error("草稿审批记录未完整返回。");
  }
  return runs;
}

export async function renameCopilotConversation(conversationId: string, title: string): Promise<void> {
  await req.post<{ title: string }, unknown>(
    `/api/copilot/conversations/${encodeURIComponent(conversationId)}/rename`,
    { title },
    auth(),
  );
}

export async function pinCopilotConversation(conversationId: string, pinned: boolean): Promise<void> {
  await req.post<{ pinned: boolean }, unknown>(
    `/api/copilot/conversations/${encodeURIComponent(conversationId)}/pin`,
    { pinned },
    auth(),
  );
}

export async function deleteCopilotConversation(conversationId: string): Promise<void> {
  const response = await fetch(
    requestUrl(`/api/copilot/conversations/${encodeURIComponent(conversationId)}`),
    { method: "DELETE", headers: auth() },
  );
  if (!response.ok) throw new Error("删除会话失败");
}
export type DagPlanGateType = "WEATHER" | "PHENOLOGY" | "DELAY" | "DEPENDENCY" | "CUSTOM" | string;

export type DagPlanGateSpec = {
  type: DagPlanGateType;
  label?: string;
  condition?: string;
  params?: Record<string, unknown>;
};

export type DagPlanGateStatus = "READY" | "BLOCKED";

export type DagPlanNodeInput = {
  nodeKey: string;
  fieldId?: string;
  title: string;
  detail?: string;
  priority?: "HIGH" | "MEDIUM" | "LOW" | string;
  scheduledFor?: string;
  dependsOnKeys?: string[];
  minDelayDays?: number;
  gates?: Array<string | DagPlanGateSpec>;
};

export type CreateCopilotPlanDraftInput = {
  title?: string;
  summary?: string;
  farmId?: number | string;
  fieldId?: string;
  conversationId?: string;
  nodes: DagPlanNodeInput[];
};

export type DagPlanNodeView = {
  nodeKey: string;
  taskId?: string;
  runId?: string;
  actionId?: string;
  fieldId?: string;
  fieldName?: string;
  title: string;
  detail?: string;
  priority?: "HIGH" | "MEDIUM" | "LOW" | string;
  scheduledFor?: string;
  dependsOnKeys?: string[];
  dependsOnLabels?: string[];
  minDelayDays?: number;
  initialGateStatus?: DagPlanGateStatus;
  gateStatus?: DagPlanGateStatus | "UNLOCKED" | "SATISFIED" | string;
  gateLabels?: string[];
  gates?: Array<string | DagPlanGateSpec>;
  status?: string;
  stage?: number;
};

export type DagPlanDraftResponse = {
  planId: string;
  title?: string;
  summary?: string;
  farmId?: number | string;
  fieldId?: string;
  status: string;
  nodes: DagPlanNodeView[];
  createdAt?: string;
  updatedAt?: string;
};

export type DagPlanApprovalOverride = {
  nodeKey: string;
  title?: string;
  detail?: string;
  priority?: "HIGH" | "MEDIUM" | "LOW";
  scheduledFor?: string;
  skipped?: boolean;
};

export type OperationDagPlanView = {
  planId: string;
  title?: string;
  summary?: string;
  farmId?: number | string;
  fieldId?: string;
  fieldName?: string;
  status: string;
  nodes: DagPlanNodeView[];
  readyCount?: number;
  blockedCount?: number;
  completedCount?: number;
  createdAt?: string;
  updatedAt?: string;
  approvedAt?: string;
};

type DagApiEnvelope<T> = {
  code?: number;
  msg?: string;
  message?: string;
  data?: T;
};

function unwrapDagPayload<T>(raw: T | DagApiEnvelope<T>, fallbackError: string): T {
  if (raw && typeof raw === "object" && !Array.isArray(raw)) {
    const envelope = raw as DagApiEnvelope<T>;
    if ("code" in envelope || "data" in envelope) {
      if (typeof envelope.code === "number" && envelope.code !== 1 && envelope.code !== 200 && envelope.code !== 0) {
        throw new Error(envelope.msg || envelope.message || fallbackError);
      }
      if (envelope.data !== undefined && envelope.data !== null) {
        return envelope.data;
      }
    }
  }
  if (raw === undefined || raw === null) {
    throw new Error(fallbackError);
  }
  return raw as T;
}

export async function createCopilotPlanDraft(
  input: CreateCopilotPlanDraftInput | DagPlanNodeInput[],
): Promise<DagPlanDraftResponse> {
  const payload: CreateCopilotPlanDraftInput = Array.isArray(input) ? { nodes: input } : input;
  const response = await req.post<CreateCopilotPlanDraftInput, DagPlanDraftResponse | DagApiEnvelope<DagPlanDraftResponse>>(
    "/api/copilot/plan-drafts",
    payload,
    auth(),
  );
  return unwrapDagPayload(response, "生成农事 DAG 规划草案失败。");
}

export async function approveOperationPlan(
  planId: string,
  overrides: DagPlanApprovalOverride[] = [],
): Promise<OperationDagPlanView> {
  const safePlanId = planId.trim();
  if (!safePlanId) throw new Error("缺少有效的农事规划编号。");
  const response = await req.post<
    { overrides: DagPlanApprovalOverride[] },
    OperationDagPlanView | DagApiEnvelope<OperationDagPlanView>
  >(
    `/api/operations/plans/${encodeURIComponent(safePlanId)}/approve`,
    { overrides },
    auth(),
  );
  return unwrapDagPayload(response, "整图审批农事规划失败。");
}

export async function listOperationPlans(params?: {
  farmId?: number | string;
  fieldId?: string;
  status?: string;
}): Promise<OperationDagPlanView[]> {
  const query = new URLSearchParams();
  if (params?.farmId !== undefined && String(params.farmId).trim()) {
    query.set("farmId", String(params.farmId).trim());
  }
  if (params?.fieldId?.trim()) {
    query.set("fieldId", params.fieldId.trim());
  }
  if (params?.status?.trim()) {
    query.set("status", params.status.trim());
  }
  const qs = query.toString();
  const response = await req.get<OperationDagPlanView[] | DagApiEnvelope<OperationDagPlanView[]>>(
    `/api/operations/plans${qs ? `?${qs}` : ""}`,
    auth(),
  );
  const result = unwrapDagPayload(response, "读取农事 DAG 规划列表失败。");
  return Array.isArray(result) ? result : [];
}

export async function reevaluatePlanGates(planId: string): Promise<OperationDagPlanView> {
  const safePlanId = planId.trim();
  if (!safePlanId) throw new Error("缺少有效的农事规划编号。");
  const response = await req.post<
    Record<string, never>,
    OperationDagPlanView | DagApiEnvelope<OperationDagPlanView>
  >(
    `/api/operations/plans/${encodeURIComponent(safePlanId)}/reevaluate-gates`,
    {},
    auth(),
  );
  return unwrapDagPayload(response, "重算规划门控状态失败。");
}

export type WeatherRescheduleSuggestRequest = {
  forceRainDate?: string;
  shiftDays?: number;
};

export type WeatherRescheduleSuggestionItem = {
  taskId: string;
  planNodeKey?: string;
  title: string;
  status: string;
  currentScheduledFor: string;
  suggestedScheduledFor: string;
  deltaDays: number;
  impactType: "DIRECT_RAIN" | "CASCADE_DELAY" | string;
  reason: string;
};

export type WeatherRescheduleSuggestionResponse = {
  planId: string;
  planTitle?: string;
  rainAffected: boolean;
  triggerSource: "SIMULATED_RAIN" | "LIVE_POLICY_ENGINE" | "NONE" | string;
  rainDate?: string | null;
  rainWindowEnd?: string | null;
  shiftDays: number;
  todaySprayWindow?: string;
  sprayWindowReason?: string;
  affectedCount: number;
  suggestions: WeatherRescheduleSuggestionItem[];
  checkedAt?: string;
};

export type ApplyWeatherRescheduleItem = {
  taskId: string;
  scheduledFor: string;
  reason?: string;
};

export type ApplyWeatherRescheduleResponse = {
  planId: string;
  updatedCount: number;
  updatedTasks: Array<{
    taskId: string;
    planNodeKey?: string;
    title: string;
    status: string;
    previousScheduledFor?: string | null;
    scheduledFor: string;
    unlockEarliestAt?: string | null;
    reason?: string;
  }>;
  appliedAt: string;
};

export async function suggestPlanWeatherReschedule(
  planId: string,
  options?: WeatherRescheduleSuggestRequest,
): Promise<WeatherRescheduleSuggestionResponse> {
  const safePlanId = planId.trim();
  if (!safePlanId) throw new Error("缺少有效的农事规划编号。");
  const response = await req.post<
    WeatherRescheduleSuggestRequest,
    WeatherRescheduleSuggestionResponse | DagApiEnvelope<WeatherRescheduleSuggestionResponse>
  >(
    `/api/operations/plans/${encodeURIComponent(safePlanId)}/suggest-weather-reschedule`,
    options ?? {},
    auth(),
  );
  return unwrapDagPayload(response, "获取气象预警顺延重排建议失败。");
}

export async function applyPlanWeatherReschedule(
  planId: string,
  updates: ApplyWeatherRescheduleItem[],
): Promise<ApplyWeatherRescheduleResponse> {
  const safePlanId = planId.trim();
  if (!safePlanId) throw new Error("缺少有效的农事规划编号。");
  const response = await req.post<
    { updates: ApplyWeatherRescheduleItem[] },
    ApplyWeatherRescheduleResponse | DagApiEnvelope<ApplyWeatherRescheduleResponse>
  >(
    `/api/operations/plans/${encodeURIComponent(safePlanId)}/apply-reschedule`,
    { updates },
    auth(),
  );
  return unwrapDagPayload(response, "应用气象顺延重排失败。");
}
