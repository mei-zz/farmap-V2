import { useEffect, useMemo, useRef, useState } from "react";
import {
  Check,
  ChevronDown,
  CircleAlert,
  Clock,
  DatabaseZap,
  Globe,
  Layers,
  LoaderCircle,
  Sparkles,
  Wrench,
} from "lucide-react";
import type { ChatActivity } from "./chatActivity";
import type { MessagePart, MessageToolCallPart } from "./messageParts";
import "./agent-telemetry-approval.css";

export type TelemetryStepStatus = "running" | "completed" | "failed" | "skipped" | "pending";

export type AgentExecutionStep = {
  id: string;
  toolName?: string;
  label?: string;
  category?: string;
  detail?: string;
  status: TelemetryStepStatus;
  durationMs?: number;
  startedAt?: number;
  finishedAt?: number;
  isWeb?: boolean;
  empty?: boolean;
  hitCount?: number;
};

export type AgentTelemetryToolCall = {
  name: string;
  latencyMs?: number;
  status?: string;
  toolCallId?: string;
  startedAt?: number;
  summary?: string;
  empty?: boolean;
  hitCount?: number;
};

/**
 * Mirrors backend `CopilotTurnTelemetry.snapshot()` plus live SSE `agent.runtime`
 * (`message_end` / `tool_execution_*`) fields.
 */
export type AgentTurnTelemetry = {
  traceId?: string;
  executionMode?: string;
  selectedModel?: string | null;
  modelsUsed?: string[];
  ttftMs?: number | null;
  totalLatencyMs?: number | null;
  inputTokens?: number | null;
  outputTokens?: number | null;
  cacheReadTokens?: number | null;
  toolCalls?: AgentTelemetryToolCall[];
  emittedBlocks?: string[];
  groundingLayer?: string | null;
};

export type RuntimeActivityEventLike = {
  type: string;
  runId?: string;
  toolName?: string;
  toolCallId?: string;
  isError?: boolean;
  empty?: boolean;
  hitCount?: number;
  status?: string;
  latencyMs?: number;
  durationMs?: number;
  summary?: string;
  at?: string;
};

export type AgronomyToolMeta = {
  label: string;
  category: string;
};

/**
 * Full 22-tool agronomist-friendly Chinese label map covering all registered
 * backend tools in `AgriculturalToolRegistry.java` (including harness aliases
 * and the 3 newly added ontology / multimodal RAG / policy evaluation tools).
 */
export const AGRONOMY_TOOL_META: Readonly<Record<string, AgronomyToolMeta>> = {
  // 1-3. 农场与地块档案
  read_farm_directory: { label: "读取名下农场目录", category: "农场档案" },
  list_farm_fields: { label: "查询农场地块与空间坐标", category: "农场档案" },
  read_field_context: { label: "核对地块档案与当前物候", category: "农场档案" },

  // 4-5. 气象与月度指导
  read_current_weather: { label: "查询实时气象与农事作业窗口", category: "气象监测" },
  read_monthly_guidance: { label: "查阅当月标准农事指导", category: "农事指导" },

  // 6-8. 果园画像与长期偏好（含 harness 别名）
  read_orchard_memory: { label: "读取果园画像与农事偏好", category: "果园记忆" },
  read_user_preferences: { label: "读取果园画像与农事偏好", category: "果园记忆" },
  manage_user_preference: { label: "更新用户长期农事偏好", category: "果园记忆" },
  propose_memory_update: { label: "提议更新果园档案资料", category: "果园记忆" },

  // 9-11. 历史分析、病例与图鉴
  read_previous_analysis: { label: "调取历史诊断与分析报告", category: "历史记录" },
  read_previous_visual_analysis: { label: "查阅历史视觉巡检报告", category: "视觉分析" },
  search_historical_cases: { label: "检索专家复核历史病例", category: "历史记录" },
  lookup_reference_atlas: { label: "比对病虫害与物候标准图鉴", category: "诊断图鉴" },

  // 12-14. 视觉诊断与摄像头成熟度监测
  analyze_uploaded_images: { label: "识别现场作物图片特征", category: "视觉分析" },
  inspect_camera_maturity: { label: "巡检田间摄像头果实成熟度", category: "视觉分析" },
  monitor_farm_maturity: { label: "持续监测全园成熟度变化", category: "视觉分析" },

  // 15-17. 农事工单与工作流协同
  query_operations_tasks: { label: "查询农事任务排期与反馈", category: "任务协同" },
  create_operations_task: { label: "新增农事日历计划", category: "任务协同" },
  update_operations_task: { label: "更新农事计划与状态", category: "任务协同" },
  delete_operations_task: { label: "删除农事计划", category: "任务协同" },
  read_workflow_status: { label: "查询农事工作流与审批进度", category: "任务协同" },
  propose_task_draft: { label: "起草待确认农事工单", category: "任务协同" },

  // 18-19. 工作台导航与摄像头视图
  view_farm_cameras: { label: "调取田间实时监控摄像头", category: "视频监控" },
  navigate_workspace: { label: "生成工作台页面入口", category: "工作台" },
  render_ui_block: { label: "整理可交互农事分析卡片", category: "交互呈现" },

  // 20. 基础农业知识检索（含 harness 别名）
  read_agricultural_knowledge: { label: "检索标准农业知识库", category: "知识检索" },
  search_agricultural_knowledge: { label: "检索标准农业知识库", category: "知识检索" },

  // 21-22 (+新增 3 项核心农艺引擎工具)
  query_agronomy_ontology: { label: "查询农艺本体知识图谱", category: "知识图谱" },
  search_multimodal_knowledge: { label: "多模态知识检索与安全冲突校验", category: "知识检索" },
  evaluate_agronomy_policy: { label: "评估农情预警规则与打药窗口", category: "规则预警" },
};

const WEB_SEARCH_PATTERN = /^(web[_./-]?search|search[_./-]?(the[_./-]?)?web|internet[_./-]?search|browse[_./-]?web)(?:$|[_./-])/i;

export function resolveAgronomyToolMeta(toolName?: string, isWeb?: boolean): AgronomyToolMeta {
  const normalized = (toolName ?? "").trim();
  if (isWeb || (normalized && WEB_SEARCH_PATTERN.test(normalized))) {
    return { label: "联网检索公开资料", category: "联网搜索" };
  }
  if (normalized && AGRONOMY_TOOL_META[normalized]) {
    return AGRONOMY_TOOL_META[normalized];
  }
  if (/ontology|graph/i.test(normalized)) return { label: "查询农艺本体知识图谱", category: "知识图谱" };
  if (/policy|rule|alert|window/i.test(normalized)) return { label: "评估农情预警规则与作业窗口", category: "规则预警" };
  if (/multimodal|knowledge|(?:^|[_.-])rag(?:$|[_.-])/i.test(normalized)) return { label: "检索多模态农业知识库", category: "知识检索" };
  if (/weather|spray/i.test(normalized)) return { label: "查询实时气象与农事窗口", category: "气象监测" };
  if (/maturity|camera/i.test(normalized)) return { label: "巡检果园成熟度画面", category: "视觉分析" };
  if (/historical|case/i.test(normalized)) return { label: "检索历史病例", category: "历史记录" };
  if (/field|parcel|farm/i.test(normalized)) return { label: "读取农场与地块档案", category: "农场档案" };
  if (/task|workflow|draft/i.test(normalized)) return { label: "处理农事任务工作流", category: "任务协同" };
  if (/diagnos|image|vision/i.test(normalized)) return { label: "分析作物现场图像", category: "视觉分析" };
  return { label: normalized || "执行农艺工具", category: "农艺工具" };
}

function asRecord(value: unknown): Record<string, unknown> | undefined {
  return value && typeof value === "object" && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : undefined;
}

function asNonNegativeNumber(value: unknown): number | undefined {
  return typeof value === "number" && Number.isFinite(value) && value >= 0 ? value : undefined;
}

function mapStatus(
  raw?: string,
  isError?: boolean,
  defaultStatus: TelemetryStepStatus = "running",
): TelemetryStepStatus {
  if (isError) return "failed";
  const upper = (raw ?? "").trim().toUpperCase();
  if (upper === "FAILED" || upper === "ERROR" || upper === "TIMEOUT") return "failed";
  if (
    upper === "COMPLETED"
    || upper === "DONE"
    || upper === "SUCCESS"
    || upper === "SUCCEEDED"
    || upper === "OK"
    || upper === "FINISHED"
  ) {
    return "completed";
  }
  if (
    upper === "SKIPPED"
    || upper === "CANCELLED"
    || upper === "CANCELED"
    || upper === "ABORTED"
    || upper === "INCOMPLETE"
    || upper === "INTERRUPTED"
  ) {
    return "skipped";
  }
  if (upper === "PENDING" || upper === "QUEUED") return "pending";
  if (upper === "RUNNING" || upper === "IN_PROGRESS" || upper === "STARTED") return "running";
  return defaultStatus;
}

const TOOL_START_TYPES = new Set(["tool_execution_start", "tool.started", "web.search.started"]);
const TOOL_END_TYPES = new Set([
  "tool_execution_end",
  "tool.completed",
  "tool.failed",
  "web.search.completed",
  "web.search.failed",
]);
const RUN_TERMINAL_TYPES = new Set([
  "run.completed",
  "run.failed",
  "run.aborted",
  "run.cancelled",
  "run.canceled",
  "done",
  "error",
]);

function upsertTelemetryToolCall(
  previous: AgentTurnTelemetry | undefined,
  eventType: string,
  payload: Record<string, unknown>,
  nowMs: number,
): AgentTurnTelemetry | undefined {
  const toolName = typeof payload.toolName === "string"
    ? payload.toolName
    : typeof payload.name === "string" ? payload.name : undefined;
  if (!toolName) return previous;
  const toolCallId = typeof payload.toolCallId === "string" && payload.toolCallId.trim()
    ? payload.toolCallId.trim()
    : undefined;
  const list = [...(previous?.toolCalls ?? [])];
  const idx = list.findIndex((item) =>
    toolCallId
      ? (item.toolCallId === toolCallId || (!item.toolCallId && item.name === toolName && item.status === "running"))
      : (item.name === toolName && (TOOL_START_TYPES.has(eventType) ? true : item.status === "running")),
  );
  const fallbackIdx = idx === -1 && !toolCallId
    ? list.findIndex((item) => item.name === toolName)
    : idx;

  const summary = typeof payload.summary === "string" && payload.summary.trim()
    ? payload.summary.trim()
    : undefined;

  if (TOOL_START_TYPES.has(eventType)) {
    if (fallbackIdx === -1) {
      list.push({ name: toolName, toolCallId: toolCallId ?? toolName, status: "running", startedAt: nowMs, summary });
    } else {
      list[fallbackIdx] = {
        ...list[fallbackIdx],
        toolCallId: toolCallId ?? list[fallbackIdx].toolCallId,
        summary: summary ?? list[fallbackIdx].summary,
      };
    }
    return { ...previous, toolCalls: list };
  }

  const isEmpty = payload.empty === true;
  const hitCount = asNonNegativeNumber(payload.hitCount);
  const hasHardError = typeof payload.errorCode === "string" && payload.errorCode.trim().length > 0;
  const isFailed = (payload.isError === true && (!isEmpty || hasHardError))
    || eventType === "tool.failed"
    || eventType === "web.search.failed"
    || /^(FAILED|ERROR)$/i.test(String(payload.status ?? ""));
  const status: TelemetryStepStatus = isFailed ? "failed" : "completed";
  const explicitLatency = asNonNegativeNumber(payload.latencyMs) ?? asNonNegativeNumber(payload.durationMs);
  if (fallbackIdx === -1) {
    list.push({
      name: toolName,
      toolCallId: toolCallId ?? toolName,
      status,
      latencyMs: explicitLatency,
      summary,
      ...(isEmpty ? { empty: true } : {}),
      ...(hitCount !== undefined ? { hitCount } : {}),
    });
  } else {
    const existing = list[fallbackIdx];
    const latencyMs = explicitLatency
      ?? (existing.startedAt !== undefined ? Math.max(0, nowMs - existing.startedAt) : existing.latencyMs);
    list[fallbackIdx] = {
      ...existing,
      toolCallId: toolCallId ?? existing.toolCallId,
      status,
      latencyMs,
      summary: summary ?? existing.summary,
      empty: isEmpty ? true : existing.empty,
      hitCount: hitCount !== undefined ? hitCount : existing.hitCount,
    };
  }
  return { ...previous, toolCalls: list };
}

/**
 * Pure reducer helper for `useCopilotStream.ts` / `CopilotDrawer.tsx`:
 * extracts live telemetry from `agent.runtime`, `tool.*`, `telemetry`, `answer.source`,
 * and `done` SSE events without mutating previous state.
 */
export function applyTelemetrySseEvent(
  previous: AgentTurnTelemetry | undefined,
  eventName: string,
  data: unknown,
  nowMs: number = Date.now(),
): AgentTurnTelemetry | undefined {
  const payload = asRecord(data);
  if (!payload) return previous;

  if (eventName === "telemetry") {
    const incomingTools = Array.isArray(payload.toolCalls)
      ? payload.toolCalls.flatMap((item): AgentTelemetryToolCall[] => {
          const row = asRecord(item);
          if (!row || typeof row.name !== "string") return [];
          return [{
            name: row.name,
            toolCallId: typeof row.toolCallId === "string" ? row.toolCallId : undefined,
            latencyMs: asNonNegativeNumber(row.latencyMs),
            status: typeof row.status === "string" ? row.status : undefined,
            summary: typeof row.summary === "string" && row.summary.trim() ? row.summary.trim() : undefined,
            empty: row.empty === true ? true : undefined,
            hitCount: asNonNegativeNumber(row.hitCount),
          }];
        })
      : undefined;

    return {
      ...previous,
      traceId: typeof payload.traceId === "string" ? payload.traceId : previous?.traceId,
      executionMode: typeof payload.executionMode === "string" ? payload.executionMode : previous?.executionMode,
      selectedModel: typeof payload.selectedModel === "string" ? payload.selectedModel : previous?.selectedModel,
      ttftMs: asNonNegativeNumber(payload.ttftMs) ?? previous?.ttftMs,
      totalLatencyMs: asNonNegativeNumber(payload.totalLatencyMs) ?? previous?.totalLatencyMs,
      inputTokens: asNonNegativeNumber(payload.inputTokens) ?? previous?.inputTokens,
      outputTokens: asNonNegativeNumber(payload.outputTokens) ?? previous?.outputTokens,
      cacheReadTokens: asNonNegativeNumber(payload.cacheReadTokens) ?? previous?.cacheReadTokens,
      groundingLayer: typeof payload.groundingLayer === "string" ? payload.groundingLayer : previous?.groundingLayer,
      toolCalls: incomingTools?.length ? incomingTools : previous?.toolCalls,
    };
  }

  if (eventName === "answer.source" && typeof payload.layer === "string") {
    return { ...previous, groundingLayer: payload.layer };
  }

  if (TOOL_START_TYPES.has(eventName) || TOOL_END_TYPES.has(eventName)) {
    return upsertTelemetryToolCall(previous, eventName, payload, nowMs);
  }

  if (eventName === "agent.runtime") {
    const type = typeof payload.type === "string" ? payload.type : "";
    if (type === "message_end") {
      const usage = asRecord(payload.usage);
      const selectedModel = typeof payload.selectedModel === "string" && payload.selectedModel.trim()
        ? payload.selectedModel.trim()
        : previous?.selectedModel;
      const inputTokens = asNonNegativeNumber(usage?.inputTokens);
      const outputTokens = asNonNegativeNumber(usage?.outputTokens);
      const cacheReadTokens = asNonNegativeNumber(usage?.cacheReadTokens);
      return {
        ...previous,
        selectedModel,
        inputTokens: inputTokens !== undefined ? (previous?.inputTokens ?? 0) + inputTokens : previous?.inputTokens,
        outputTokens: outputTokens !== undefined ? (previous?.outputTokens ?? 0) + outputTokens : previous?.outputTokens,
        cacheReadTokens: cacheReadTokens !== undefined ? (previous?.cacheReadTokens ?? 0) + cacheReadTokens : previous?.cacheReadTokens,
      };
    }

    if (TOOL_START_TYPES.has(type) || TOOL_END_TYPES.has(type)) {
      return upsertTelemetryToolCall(previous, type, payload, nowMs);
    }
  }

  return previous;
}

function scopeLatestRunEvents(runtimeEvents: RuntimeActivityEventLike[]): {
  events: RuntimeActivityEventLike[];
  runEnded: boolean;
  runFailed: boolean;
} {
  if (!runtimeEvents.length) return { events: [], runEnded: false, runFailed: false };
  let latestRunId: string | undefined;
  for (let i = runtimeEvents.length - 1; i >= 0; i -= 1) {
    const rid = runtimeEvents[i].runId;
    if (rid && rid.trim()) {
      latestRunId = rid.trim();
      break;
    }
  }
  const scoped = latestRunId
    ? runtimeEvents.filter((evt) => !evt.runId || evt.runId.trim() === latestRunId)
    : runtimeEvents;
  const terminalEvent = [...scoped].reverse().find((evt) => RUN_TERMINAL_TYPES.has(evt.type));
  const runEnded = Boolean(terminalEvent);
  const runFailed = Boolean(
    terminalEvent
    && (terminalEvent.type === "run.failed"
      || terminalEvent.type === "error"
      || /^(FAILED|ERROR)$/i.test(String(terminalEvent.status ?? ""))),
  );
  return { events: scoped, runEnded, runFailed };
}

function canonicalToolCallId(id?: string): string | undefined {
  const trimmed = (id ?? "").trim();
  if (!trimmed) return undefined;
  const marker = trimmed.indexOf("-tool-");
  return marker >= 0 ? trimmed.slice(marker + "-tool-".length) : trimmed;
}

function humanFriendlyStepLabel(toolName: string | undefined, rawLabel: string | undefined, isWeb?: boolean): string {
  const normalizedName = (toolName ?? "").trim();
  const meta = resolveAgronomyToolMeta(normalizedName, isWeb);
  if (normalizedName && AGRONOMY_TOOL_META[normalizedName]) {
    return AGRONOMY_TOOL_META[normalizedName].label;
  }
  const candidate = (rawLabel ?? "").trim();
  // Prefer localized Chinese label when rawLabel is empty or just an internal ASCII identifier (e.g. query_agronomy_ontology).
  if (!candidate || candidate === normalizedName || /^[a-z0-9_.:-]+$/i.test(candidate)) {
    return meta.label;
  }
  return candidate;
}

export function normalizeExecutionSteps(params: {
  steps?: AgentExecutionStep[];
  activity?: ChatActivity;
  telemetry?: AgentTurnTelemetry;
  runtimeEvents?: RuntimeActivityEventLike[];
  parts?: MessagePart[];
  pending?: boolean;
}): AgentExecutionStep[] {
  const { steps, activity, telemetry, runtimeEvents, parts, pending = false } = params;
  const scopedRuntime = scopeLatestRunEvents(runtimeEvents ?? []);
  const settled = !pending || scopedRuntime.runEnded;

  const finalizeSteps = (items: AgentExecutionStep[]): AgentExecutionStep[] => {
    if (!settled) return items;
    return items.map((step) => {
      if (step.status !== "running" && step.status !== "pending") return step;
      const finishedCleanly =
        step.durationMs !== undefined
        || step.finishedAt !== undefined
        || (scopedRuntime.runEnded && !scopedRuntime.runFailed)
        || !pending;
      return {
        ...step,
        status: finishedCleanly ? "completed" : "skipped",
      };
    });
  };

  const isWebTool = (toolName?: string, explicit?: boolean): boolean =>
    Boolean(explicit || (toolName && WEB_SEARCH_PATTERN.test(toolName.trim())));

  if (steps && steps.length > 0) {
    return finalizeSteps(
      steps.map((step) => {
        const isWeb = isWebTool(step.toolName, step.isWeb);
        const meta = step.toolName ? resolveAgronomyToolMeta(step.toolName, isWeb) : undefined;
        return {
          ...step,
          isWeb,
          label: step.label || meta?.label || "执行步骤",
          category: step.category || meta?.category,
        };
      }),
    );
  }

  const merged: AgentExecutionStep[] = [];
  const byCallId = new Map<string, number>();
  // Legacy fallback: tracks indices registered without a distinct toolCallId, per toolName.
  const unboundByToolName = new Map<string, number[]>();

  const registerStep = (
    key: string,
    callId: string | undefined,
    toolName: string | undefined,
    step: AgentExecutionStep,
  ) => {
    const idx = merged.length;
    merged.push(step);
    byCallId.set(key, idx);
    if (callId && callId !== toolName) {
      byCallId.set(callId, idx);
    } else if (toolName) {
      const bucket = unboundByToolName.get(toolName) ?? [];
      bucket.push(idx);
      unboundByToolName.set(toolName, bucket);
    }
  };

  const findExistingStepIndex = (
    canonicalId: string | undefined,
    rawId: string | undefined,
    toolName: string | undefined,
  ): number | undefined => {
    const hasDistinctId = Boolean(canonicalId && canonicalId !== toolName);
    if (canonicalId && byCallId.has(canonicalId)) return byCallId.get(canonicalId);
    if (rawId && rawId !== toolName && byCallId.has(rawId)) return byCallId.get(rawId);
    if (toolName) {
      const unbound = unboundByToolName.get(toolName);
      if (unbound && unbound.length > 0) {
        // Bind the first unbound legacy entry (from telemetry without toolCallId) to this callId.
        const idx = hasDistinctId ? unbound.shift()! : unbound[0];
        if (hasDistinctId && canonicalId) {
          byCallId.set(canonicalId, idx);
        }
        return idx;
      }
      // Only fall back to matching any existing step of the same toolName when the incoming event has NO distinct callId.
      if (!hasDistinctId) {
        const idx = merged.findIndex((item) => item.toolName === toolName);
        if (idx >= 0) return idx;
      }
    }
    return undefined;
  };

  if (telemetry?.toolCalls?.length) {
    telemetry.toolCalls.forEach((call, index) => {
      const canonicalId = canonicalToolCallId(call.toolCallId);
      const distinctId = canonicalId && canonicalId !== call.name ? canonicalId : undefined;
      const key = distinctId ?? `${call.name}#${index}`;
      const isWeb = isWebTool(call.name);
      const meta = resolveAgronomyToolMeta(call.name, isWeb);
      const defaultSt: TelemetryStepStatus =
        call.latencyMs !== undefined || settled ? "completed" : "running";
      registerStep(key, distinctId, call.name, {
        id: key,
        toolName: call.name,
        label: meta.label,
        category: meta.category,
        detail: call.summary,
        status: mapStatus(call.status, false, defaultSt),
        durationMs: call.latencyMs,
        startedAt: call.startedAt,
        isWeb,
        empty: call.empty,
        hitCount: call.hitCount,
      });
    });
  }

  const toolParts = (parts ?? []).filter((part): part is MessageToolCallPart => part.type === "tool_call");
  if (toolParts.length) {
    for (const part of toolParts) {
      const canonicalId = canonicalToolCallId(part.callId) ?? part.callId;
      const distinctId = canonicalId && canonicalId !== part.toolName ? canonicalId : undefined;
      const existingIdx = findExistingStepIndex(canonicalId, part.callId, part.toolName);
      const partStatus: TelemetryStepStatus =
        part.status === "done" ? "completed" : part.status === "failed" ? "failed" : settled ? "completed" : "running";
      const isWeb = isWebTool(part.toolName);
      const meta = resolveAgronomyToolMeta(part.toolName, isWeb);
      const label = humanFriendlyStepLabel(part.toolName, part.label, isWeb);
      if (existingIdx !== undefined) {
        const existing = merged[existingIdx];
        const nextIsWeb = existing.isWeb || isWeb;
        merged[existingIdx] = {
          ...existing,
          isWeb: nextIsWeb,
          label: humanFriendlyStepLabel(existing.toolName ?? part.toolName, existing.label || part.label, nextIsWeb),
          detail: existing.detail || part.summary,
          empty: existing.empty || part.empty,
          hitCount: existing.hitCount ?? part.hitCount,
          status: existing.status === "failed" || partStatus === "failed"
            ? "failed"
            : existing.status === "completed" || partStatus === "completed"
              ? "completed"
              : partStatus,
        };
        if (distinctId) byCallId.set(distinctId, existingIdx);
        if (part.callId && part.callId !== part.toolName) byCallId.set(part.callId, existingIdx);
      } else {
        registerStep(canonicalId, distinctId, part.toolName, {
          id: canonicalId,
          toolName: part.toolName,
          label,
          category: meta.category,
          detail: part.summary,
          status: partStatus,
          isWeb,
          empty: part.empty,
          hitCount: part.hitCount,
        });
      }
    }
  }

  if (activity?.tools?.length) {
    for (const tool of activity.tools) {
      const canonicalId = canonicalToolCallId(tool.key) ?? tool.key;
      const distinctId = canonicalId && canonicalId !== tool.name ? canonicalId : undefined;
      const existingIdx = findExistingStepIndex(canonicalId, tool.key, tool.name);
      const status: TelemetryStepStatus =
        tool.status === "done" ? "completed" : tool.status === "failed" ? "failed" : settled ? "completed" : "running";
      const isWeb = isWebTool(tool.name, tool.web);
      if (existingIdx !== undefined) {
        const existing = merged[existingIdx];
        merged[existingIdx] = {
          ...existing,
          status: existing.status === "failed" || status === "failed"
            ? "failed"
            : existing.status === "completed" || status === "completed"
              ? "completed"
              : status,
          isWeb: existing.isWeb || isWeb,
        };
      } else {
        const meta = resolveAgronomyToolMeta(tool.name, isWeb);
        registerStep(canonicalId, distinctId, tool.name, {
          id: canonicalId,
          toolName: tool.name,
          label: meta.label,
          category: meta.category,
          status,
          isWeb,
        });
      }
    }
  }

  if (scopedRuntime.events.length) {
    const startMap = new Map<string, number>();
    for (const evt of scopedRuntime.events) {
      if (!evt.toolName) continue;
      const canonicalId = canonicalToolCallId(evt.toolCallId);
      const distinctId = canonicalId && canonicalId !== evt.toolName ? canonicalId : undefined;
      const key = distinctId ?? evt.toolName;
      const isWeb = isWebTool(evt.toolName, evt.type.startsWith("web."));
      const ts = evt.at ? Date.parse(evt.at) : Number.NaN;
      if (TOOL_START_TYPES.has(evt.type)) {
        if (!Number.isNaN(ts)) startMap.set(key, ts);
        const existingIdx = findExistingStepIndex(canonicalId, evt.toolCallId, evt.toolName);
        if (existingIdx === undefined) {
          const meta = resolveAgronomyToolMeta(evt.toolName, isWeb);
          registerStep(key, distinctId, evt.toolName, {
            id: key,
            toolName: evt.toolName,
            label: meta.label,
            category: meta.category,
            detail: evt.summary,
            status: settled ? "completed" : "running",
            startedAt: Number.isNaN(ts) ? undefined : ts,
            isWeb,
          });
        } else if (evt.summary && !merged[existingIdx].detail) {
          merged[existingIdx] = { ...merged[existingIdx], detail: evt.summary };
        }
      } else if (TOOL_END_TYPES.has(evt.type)) {
        const startTs = startMap.get(key);
        const explicitDuration = asNonNegativeNumber(evt.durationMs) ?? asNonNegativeNumber(evt.latencyMs);
        const durationMs = explicitDuration
          ?? (startTs !== undefined && !Number.isNaN(ts) ? Math.max(0, ts - startTs) : undefined);
        const isErr = evt.isError === true || evt.type === "tool.failed" || evt.type === "web.search.failed";
        const status = mapStatus(evt.status, isErr, "completed");
        const existingIdx = findExistingStepIndex(canonicalId, evt.toolCallId, evt.toolName);
        if (existingIdx !== undefined) {
          const existing = merged[existingIdx];
          merged[existingIdx] = {
            ...existing,
            isWeb: existing.isWeb || isWeb,
            detail: evt.summary || existing.detail,
            status: existing.status === "failed" || status === "failed" ? "failed" : status,
            durationMs: existing.durationMs ?? durationMs,
            finishedAt: Number.isNaN(ts) ? existing.finishedAt : ts,
          };
        } else {
          const meta = resolveAgronomyToolMeta(evt.toolName, isWeb);
          registerStep(key, distinctId, evt.toolName, {
            id: key,
            toolName: evt.toolName,
            label: meta.label,
            category: meta.category,
            detail: evt.summary,
            status,
            durationMs,
            finishedAt: Number.isNaN(ts) ? undefined : ts,
            isWeb,
          });
        }
      }
    }
  }

  // Only include a standalone thinking row when there are no concrete tool steps
  // (avoids cluttering a 4-tool timeline with an extra generic "模型上下文处理" row).
  if (merged.length === 0 && (activity?.thinking || activity?.modelStarted)) {
    merged.push({
      id: "agent-thinking",
      label: activity.thinking ? "农艺推理与方案组织" : "模型上下文处理",
      category: "推理",
      status: activity.thinking === "done" || settled ? "completed" : "running",
    });
  }

  return finalizeSteps(merged);
}

export function formatDurationMs(ms?: number | null): string | undefined {
  if (ms === undefined || ms === null || !Number.isFinite(ms) || ms < 0) return undefined;
  if (ms < 1000) return `${Math.round(ms)}ms`;
  if (ms < 10_000) return `${(ms / 1000).toFixed(2)}s`;
  return `${(ms / 1000).toFixed(1)}s`;
}

export function formatLatencySeconds(ms?: number | null): string | undefined {
  if (ms === undefined || ms === null || !Number.isFinite(ms) || ms < 0) return undefined;
  const seconds = ms / 1000;
  return seconds < 10 ? `${seconds.toFixed(2)}s` : `${seconds.toFixed(1)}s`;
}

export function formatTokenCount(count: number): string {
  if (count >= 10_000) return `${(count / 1000).toFixed(1)}k`;
  return count.toLocaleString("zh-CN");
}

export function computePromptCacheHitRate(
  inputTokens?: number | null,
  cacheReadTokens?: number | null,
): number | undefined {
  const cached = asNonNegativeNumber(cacheReadTokens);
  if (!cached || cached <= 0) return undefined;
  const input = asNonNegativeNumber(inputTokens) ?? 0;
  const denominator = input >= cached && input > 0 ? input : input + cached;
  if (denominator <= 0) return undefined;
  return Math.min(100, Math.round((cached / denominator) * 100));
}

function groundingLabel(layer?: string | null): string | undefined {
  if (layer === "L1_FIELD_PRIVATE") return "L1 地块实测";
  if (layer === "L2_PUBLIC_AGRICULTURE") return "L2 农技知识";
  if (layer === "L3_MODEL_GENERAL") return "L3 通用推理";
  return undefined;
}

const RETRIEVAL_OR_OPTIONAL_TOOLS = new Set([
  "search_session_document",
  "search_multimodal_knowledge",
  "search_agricultural_knowledge",
  "read_agricultural_knowledge",
  "search_historical_cases",
  "lookup_reference_atlas",
  "query_agronomy_ontology",
  "inspect_document_media",
  "propose_memory_update",
]);

function isBenignNoMatchStep(step: AgentExecutionStep): boolean {
  if (step.empty === true || step.hitCount === 0) {
    return true;
  }
  const detail = step.detail ?? "";
  if (/(?:未命中|命中\s*0\s*条|无匹配|未找到匹配|暂未写入|暂无|需先从检索结果获取)/.test(detail)) {
    return true;
  }
  return step.status === "skipped" && Boolean(step.toolName && RETRIEVAL_OR_OPTIONAL_TOOLS.has(step.toolName));
}

function statusText(status: TelemetryStepStatus, benignNoMatch = false): string {
  if (benignNoMatch) return "未命中";
  switch (status) {
    case "running":
      return "执行中";
    case "completed":
      return "已完成";
    case "failed":
      return "失败";
    case "skipped":
      return "已跳过";
    case "pending":
      return "等待中";
  }
}

export type AgentExecutionTimelineProps = {
  steps: AgentExecutionStep[];
  pending?: boolean;
  answering?: boolean;
  statusMessage?: string;
  startedAt?: number;
  finishedAt?: number;
  defaultExpanded?: boolean;
};

export function AgentExecutionTimeline({
  steps,
  pending = false,
  answering = false,
  statusMessage,
  startedAt,
  finishedAt,
  defaultExpanded = false,
}: AgentExecutionTimelineProps) {
  const [expanded, setExpanded] = useState(defaultExpanded || pending);
  const userToggledRef = useRef(false);
  const prevPendingRef = useRef(pending);
  const [nowMs, setNowMs] = useState(() => Date.now());

  const runningStep = useMemo(
    () => [...steps].reverse().find((step) => step.status === "running"),
    [steps],
  );
  const completedCount = useMemo(
    () => steps.filter((step) => step.status === "completed" && !isBenignNoMatchStep(step)).length,
    [steps],
  );
  const noMatchCount = useMemo(
    () => steps.filter((step) => step.status !== "running" && isBenignNoMatchStep(step)).length,
    [steps],
  );
  const failedCount = useMemo(
    () => steps.filter((step) => step.status === "failed" && !isBenignNoMatchStep(step)).length,
    [steps],
  );
  const skippedCount = useMemo(
    () => steps.filter((step) => step.status === "skipped" && !isBenignNoMatchStep(step)).length,
    [steps],
  );

  const isRunning = pending || Boolean(runningStep);
  const settledCount = completedCount + noMatchCount + failedCount + skippedCount;
  const allStepsSettled = steps.length > 0 && settledCount >= steps.length;
  const isSynthesizing = pending && allStepsSettled && !runningStep;

  useEffect(() => {
    const wasPending = prevPendingRef.current;
    prevPendingRef.current = pending;
    if (!wasPending && pending) {
      userToggledRef.current = false;
      setExpanded(true);
    } else if (wasPending && !pending && !userToggledRef.current) {
      setExpanded(false);
    }
  }, [pending]);

  useEffect(() => {
    if (!isRunning || startedAt === undefined) return undefined;
    setNowMs(Date.now());
    const timer = window.setInterval(() => setNowMs(Date.now()), 250);
    return () => window.clearInterval(timer);
  }, [isRunning, startedAt]);

  const totalToolDurationLabel = useMemo(() => {
    const timedSteps = steps.filter((s) => typeof s.durationMs === "number" && Number.isFinite(s.durationMs));
    if (!timedSteps.length) {
      if (startedAt !== undefined && finishedAt !== undefined && finishedAt >= startedAt) {
        return formatLatencySeconds(finishedAt - startedAt);
      }
      return undefined;
    }
    const starts = timedSteps.map((s) => s.startedAt).filter((v): v is number => typeof v === "number");
    const ends = timedSteps.map((s) => s.finishedAt).filter((v): v is number => typeof v === "number");
    if (starts.length === timedSteps.length && ends.length === timedSteps.length) {
      const span = Math.max(...ends) - Math.min(...starts);
      if (span >= 0) return formatDurationMs(span);
    }
    // Parallel tools often overlap; max duration reflects wall time when timestamps aren't recorded.
    const maxSingle = Math.max(...timedSteps.map((s) => s.durationMs ?? 0));
    return formatDurationMs(maxSingle);
  }, [steps, startedAt, finishedAt]);

  if (steps.length === 0 && !statusMessage) return null;

  const hasFailure = failedCount > 0;
  const liveElapsedLabel = isRunning && startedAt !== undefined
    ? formatLatencySeconds(Math.max(0, nowMs - startedAt))
    : undefined;
  const progressPct = steps.length > 0
    ? Math.max(8, Math.min(100, Math.round((settledCount / steps.length) * 100)))
    : 18;

  const headerTitle = isRunning
    ? runningStep
      ? `正在${runningStep.label ?? "核验农情"}…`
      : isSynthesizing
        ? answering
          ? "农情核验完成，正在输出回答…"
          : "农情核验完成，正在综合生成方案…"
        : statusMessage || "农业 Agent 正在核验农情…"
    : hasFailure
      ? `已完成 ${completedCount + noMatchCount}/${steps.length} 项农情核验（${failedCount} 项异常）`
      : noMatchCount > 0 && completedCount === 0
        ? `已完成核验 · 未命中匹配文档${totalToolDurationLabel ? ` · 耗时 ${totalToolDurationLabel}` : ""}`
        : noMatchCount > 0
          ? `已完成 ${completedCount} 项农情核验（${noMatchCount} 项未命中）${totalToolDurationLabel ? ` · 工具耗时 ${totalToolDurationLabel}` : ""}`
          : steps.length > 0
            ? `已完成 ${completedCount} 项农情核验${totalToolDurationLabel ? ` · 工具耗时 ${totalToolDurationLabel}` : ""}`
            : "农情核验完成";

  return (
    <div
      className={[
        "farmap-telemetry-timeline",
        isRunning ? "farmap-telemetry-timeline--running" : "farmap-telemetry-timeline--done",
        !isRunning && hasFailure ? "farmap-telemetry-timeline--failed" : "",
      ].filter(Boolean).join(" ")}
    >
      {isRunning && (
        <div className="farmap-telemetry-timeline__progress" aria-hidden="true">
          <div
            className={[
              "farmap-telemetry-timeline__progress-fill",
              isSynthesizing ? "farmap-telemetry-timeline__progress-fill--synthesizing" : "",
            ].filter(Boolean).join(" ")}
            style={{ width: `${isSynthesizing ? 100 : progressPct}%` }}
          />
        </div>
      )}
      <button
        type="button"
        className="farmap-telemetry-timeline__toggle"
        aria-expanded={expanded}
        onClick={() => {
          userToggledRef.current = true;
          setExpanded((prev) => !prev);
        }}
      >
        <span className="farmap-telemetry-timeline__toggle-main">
          <span
            className={[
              "farmap-telemetry-timeline__lead-icon",
              isRunning ? "farmap-telemetry-timeline__lead-icon--running" : "",
              !isRunning && hasFailure ? "farmap-telemetry-timeline__lead-icon--failed" : "",
            ].filter(Boolean).join(" ")}
            aria-hidden="true"
          >
            {isRunning ? (
              <LoaderCircle size={14} />
            ) : hasFailure ? (
              <CircleAlert size={14} />
            ) : (
              <Check size={14} />
            )}
          </span>
          <span className="farmap-telemetry-timeline__title">{headerTitle}</span>
        </span>
        <span className="farmap-telemetry-timeline__meta">
          {liveElapsedLabel && (
            <span className="farmap-telemetry-timeline__elapsed">已用时 {liveElapsedLabel}</span>
          )}
          {steps.length > 0 && (
            <span className="farmap-telemetry-timeline__count">
              {completedCount + noMatchCount}/{steps.length} 步
            </span>
          )}
          <span
            className={[
              "farmap-telemetry-timeline__chevron",
              expanded ? "farmap-telemetry-timeline__chevron--open" : "",
            ].filter(Boolean).join(" ")}
            aria-hidden="true"
          >
            <ChevronDown size={14} />
          </span>
        </span>
      </button>

      {expanded && (
        <div className="farmap-telemetry-timeline__body">
          {(statusMessage || isSynthesizing) && isRunning && (
            <div className="farmap-telemetry-timeline__status-note" role="status">
              <Sparkles size={12} aria-hidden="true" />
              <span>
                {isSynthesizing
                  ? (answering ? "所有农情工具已完成调用，正在实时生成农艺建议…" : "所有农情工具已完成调用，模型正在综合分析证据…")
                  : statusMessage}
              </span>
            </div>
          )}
          <ol className="farmap-telemetry-timeline__list">
            {steps.map((step) => {
              const durationLabel = formatDurationMs(step.durationMs);
              const benignNoMatch = step.status !== "running" && isBenignNoMatchStep(step);
              const displayStatus: TelemetryStepStatus = benignNoMatch ? "skipped" : step.status;
              const Icon = step.isWeb ? Globe : step.toolName ? Wrench : Sparkles;
              return (
                <li
                  key={step.id}
                  className={`farmap-telemetry-step farmap-telemetry-step--${displayStatus}`}
                >
                  <span className="farmap-telemetry-step__dot" aria-hidden="true" />
                  <div className="farmap-telemetry-step__main">
                    <div className="farmap-telemetry-step__heading">
                      <Icon size={12} aria-hidden="true" />
                      <span className="farmap-telemetry-step__label">{step.label}</span>
                      {step.category && (
                        <span className="farmap-telemetry-step__category">{step.category}</span>
                      )}
                    </div>
                    {step.detail && (
                      <span className="farmap-telemetry-step__detail">{step.detail}</span>
                    )}
                  </div>
                  <div className="farmap-telemetry-step__side">
                    {durationLabel && (
                      <span className="farmap-telemetry-step__duration">{durationLabel}</span>
                    )}
                    <span
                      className={`farmap-telemetry-step__badge farmap-telemetry-step__badge--${displayStatus}`}
                    >
                      {displayStatus === "running" && <LoaderCircle size={10} aria-hidden="true" />}
                      {displayStatus === "completed" && <Check size={10} aria-hidden="true" />}
                      {displayStatus === "failed" && <CircleAlert size={10} aria-hidden="true" />}
                      {statusText(step.status, benignNoMatch)}
                    </span>
                  </div>
                </li>
              );
            })}
          </ol>
        </div>
      )}
    </div>
  );
}

export type AgentTelemetryPillBarProps = {
  telemetry?: AgentTurnTelemetry;
  startedAt?: number;
  finishedAt?: number;
  fallbackModel?: string;
};

export function AgentTelemetryPillBar({
  telemetry,
  startedAt,
  finishedAt,
}: AgentTelemetryPillBarProps) {
  const totalLatencyMs = telemetry?.totalLatencyMs
    ?? (startedAt !== undefined && finishedAt !== undefined && finishedAt >= startedAt
      ? finishedAt - startedAt
      : undefined);
  const latencyLabel = formatLatencySeconds(totalLatencyMs);
  const ttftLabel = formatDurationMs(telemetry?.ttftMs);

  const inputTokens = asNonNegativeNumber(telemetry?.inputTokens);
  const outputTokens = asNonNegativeNumber(telemetry?.outputTokens);
  const cacheReadTokens = asNonNegativeNumber(telemetry?.cacheReadTokens);
  const totalTokens = inputTokens !== undefined || outputTokens !== undefined
    ? (inputTokens ?? 0) + (outputTokens ?? 0)
    : undefined;
  const cacheHitRate = computePromptCacheHitRate(inputTokens, cacheReadTokens);
  const grounding = groundingLabel(telemetry?.groundingLayer);

  if (!latencyLabel && totalTokens === undefined && cacheHitRate === undefined && !grounding) {
    return null;
  }

  const tokenTitle = inputTokens !== undefined || outputTokens !== undefined
    ? `输入 ${formatTokenCount(inputTokens ?? 0)} · 输出 ${formatTokenCount(outputTokens ?? 0)}${cacheReadTokens ? ` · 缓存读取 ${formatTokenCount(cacheReadTokens)}` : ""}`
    : undefined;

  const segments: Array<{ key: string; node: React.ReactNode }> = [];

  if (latencyLabel) {
    segments.push({
      key: "latency",
      node: (
        <span
          className="farmap-telemetry-pill"
          title={ttftLabel ? `总耗时 ${latencyLabel} · 首字延迟 ${ttftLabel}` : `总耗时 ${latencyLabel}`}
        >
          <span className="farmap-telemetry-pill__icon" aria-hidden="true">
            <Clock size={12} />
          </span>
          <span>耗时</span>
          <span className="farmap-telemetry-pill__value">{latencyLabel}</span>
        </span>
      ),
    });
  }

  if (totalTokens !== undefined) {
    segments.push({
      key: "tokens",
      node: (
        <span className="farmap-telemetry-pill" title={tokenTitle}>
          <span className="farmap-telemetry-pill__icon" aria-hidden="true">
            <Layers size={12} />
          </span>
          <span className="farmap-telemetry-pill__value">{formatTokenCount(totalTokens)}</span>
          <span>tok</span>
        </span>
      ),
    });
  }

  if (cacheHitRate !== undefined) {
    segments.push({
      key: "cache",
      node: (
        <span
          className="farmap-telemetry-pill farmap-telemetry-pill--cache"
          title={`Prompt Cache 命中 ${formatTokenCount(cacheReadTokens ?? 0)} tokens`}
        >
          <span className="farmap-telemetry-pill__icon" aria-hidden="true">
            <DatabaseZap size={12} />
          </span>
          <span>缓存命中</span>
          <span className="farmap-telemetry-pill__value">{cacheHitRate}%</span>
        </span>
      ),
    });
  }

  if (grounding) {
    segments.push({
      key: "grounding",
      node: (
        <span className="farmap-telemetry-pill farmap-telemetry-pill--grounding">
          <span>{grounding}</span>
        </span>
      ),
    });
  }

  return (
    <div className="farmap-telemetry-pill-bar" aria-label="本次回答执行遥测">
      {segments.map((segment, index) => (
        <span key={segment.key} style={{ display: "inline-flex", alignItems: "center", gap: 6 }}>
          {index > 0 && <span className="farmap-telemetry-pill__sep" aria-hidden="true" />}
          {segment.node}
        </span>
      ))}
    </div>
  );
}

export type AgentExecutionTelemetryBarProps = {
  /** Structured steps (optional; auto-derived from `activity`, `telemetry.toolCalls`, `parts`, or `runtimeEvents` when omitted). */
  steps?: AgentExecutionStep[];
  /** Existing `ChatActivity` from `useCopilotStream` / `CopilotMessage`. */
  activity?: ChatActivity;
  /** Live or persisted `CopilotTurnTelemetry` snapshot. */
  telemetry?: AgentTurnTelemetry;
  /** Optional saved `runtimeActivity.events` from `CopilotConversationView`. */
  runtimeEvents?: RuntimeActivityEventLike[];
  /** Ordered message parts (merges `tool_call` parts into the unified timeline). */
  parts?: MessagePart[];
  /** Whether the current turn is still streaming. */
  pending?: boolean;
  /** Whether text answer content has started streaming. */
  answering?: boolean;
  /** Live status message from SSE `status` event. */
  statusMessage?: string;
  /** Client-side stream start/end timestamps (ms) as latency fallback. */
  startedAt?: number;
  finishedAt?: number;
  /** Fallback model name when `telemetry.selectedModel` is absent. */
  fallbackModel?: string;
  /** Control visibility of the two sub-sections (useful when placing timeline above answer and pill bar below answer). */
  showTimeline?: boolean;
  showPillBar?: boolean;
  defaultExpanded?: boolean;
  compact?: boolean;
  className?: string;
};

export function AgentExecutionTelemetryBar({
  steps,
  activity,
  telemetry,
  runtimeEvents,
  parts,
  pending = false,
  answering = false,
  statusMessage,
  startedAt,
  finishedAt,
  showTimeline = true,
  showPillBar = true,
  defaultExpanded = false,
  compact = false,
  className,
}: AgentExecutionTelemetryBarProps) {
  const normalizedSteps = useMemo(
    () => normalizeExecutionSteps({ steps, activity, telemetry, runtimeEvents, parts, pending }),
    [steps, activity, telemetry, runtimeEvents, parts, pending],
  );

  const hasTimeline = showTimeline && (normalizedSteps.length > 0 || Boolean(statusMessage));
  const hasTelemetry = showPillBar && Boolean(
    telemetry?.totalLatencyMs !== undefined
    || telemetry?.inputTokens !== undefined
    || telemetry?.outputTokens !== undefined
    || telemetry?.cacheReadTokens !== undefined
    || telemetry?.groundingLayer
    || (startedAt !== undefined && finishedAt !== undefined),
  );

  if (!hasTimeline && !hasTelemetry) return null;

  return (
    <div
      className={[
        "farmap-telemetry-bar",
        compact ? "farmap-telemetry-bar--compact" : "",
        className ?? "",
      ].filter(Boolean).join(" ")}
    >
      {hasTimeline && (
        <AgentExecutionTimeline
          steps={normalizedSteps}
          pending={pending}
          answering={answering}
          statusMessage={statusMessage}
          startedAt={startedAt}
          finishedAt={finishedAt}
          defaultExpanded={defaultExpanded}
        />
      )}
      {hasTelemetry && (
        <AgentTelemetryPillBar
          telemetry={telemetry}
          startedAt={startedAt}
          finishedAt={finishedAt}
        />
      )}
    </div>
  );
}

export default AgentExecutionTelemetryBar;
