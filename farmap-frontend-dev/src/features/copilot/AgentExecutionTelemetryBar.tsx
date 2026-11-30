import { useMemo, useState } from "react";
import {
  Check,
  ChevronDown,
  CircleAlert,
  Clock,
  Cpu,
  DatabaseZap,
  Globe,
  Layers,
  LoaderCircle,
  Sparkles,
  Wrench,
} from "lucide-react";
import type { ChatActivity } from "./chatActivity";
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
};

export type AgentTelemetryToolCall = {
  name: string;
  latencyMs?: number;
  status?: string;
  toolCallId?: string;
  startedAt?: number;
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
  status?: string;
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
  read_workflow_status: { label: "查询农事工作流与审批进度", category: "任务协同" },
  propose_task_draft: { label: "起草待确认农事工单", category: "任务协同" },

  // 18-19. 工作台导航与交互卡片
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
    return { label: "联网检索农技资料", category: "联网检索" };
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

function mapStatus(raw?: string, isError?: boolean): TelemetryStepStatus {
  if (isError) return "failed";
  const upper = (raw ?? "").toUpperCase();
  if (upper === "FAILED" || upper === "ERROR") return "failed";
  if (upper === "COMPLETED" || upper === "DONE" || upper === "SUCCESS") return "completed";
  if (upper === "SKIPPED" || upper === "CANCELLED") return "skipped";
  if (upper === "PENDING") return "pending";
  return "running";
}

/**
 * Pure reducer helper for `useCopilotStream.ts` / `CopilotDrawer.tsx`:
 * extracts live telemetry from `agent.runtime`, `telemetry`, `answer.source`,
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
            latencyMs: asNonNegativeNumber(row.latencyMs),
            status: typeof row.status === "string" ? row.status : undefined,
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

    if (type === "tool_execution_start" || type === "tool_execution_end") {
      const toolName = typeof payload.toolName === "string"
        ? payload.toolName
        : typeof payload.name === "string" ? payload.name : undefined;
      if (!toolName) return previous;
      const toolCallId = typeof payload.toolCallId === "string" ? payload.toolCallId : toolName;
      const list = [...(previous?.toolCalls ?? [])];
      const idx = list.findIndex((item) => (item.toolCallId ?? item.name) === toolCallId);

      if (type === "tool_execution_start") {
        if (idx === -1) {
          list.push({ name: toolName, toolCallId, status: "running", startedAt: nowMs });
        }
        return { ...previous, toolCalls: list };
      }

      const status = payload.isError === true ? "failed" : "completed";
      const explicitLatency = asNonNegativeNumber(payload.latencyMs) ?? asNonNegativeNumber(payload.durationMs);
      if (idx === -1) {
        list.push({ name: toolName, toolCallId, status, latencyMs: explicitLatency });
      } else {
        const existing = list[idx];
        const latencyMs = explicitLatency ?? (existing.startedAt !== undefined ? Math.max(0, nowMs - existing.startedAt) : existing.latencyMs);
        list[idx] = { ...existing, status, latencyMs };
      }
      return { ...previous, toolCalls: list };
    }
  }

  return previous;
}

export function normalizeExecutionSteps(params: {
  steps?: AgentExecutionStep[];
  activity?: ChatActivity;
  telemetry?: AgentTurnTelemetry;
  runtimeEvents?: RuntimeActivityEventLike[];
  pending?: boolean;
}): AgentExecutionStep[] {
  const { steps, activity, telemetry, runtimeEvents, pending = false } = params;
  if (steps && steps.length > 0) {
    return steps.map((step) => {
      const meta = step.toolName ? resolveAgronomyToolMeta(step.toolName, step.isWeb) : undefined;
      return {
        ...step,
        label: step.label || meta?.label || "执行步骤",
        category: step.category || meta?.category,
      };
    });
  }

  const merged: AgentExecutionStep[] = [];
  const byKey = new Map<string, number>();

  if (activity?.thinking || activity?.modelStarted) {
    merged.push({
      id: "agent-thinking",
      label: activity.thinking ? "农艺推理与方案组织" : "模型上下文处理",
      category: "推理",
      status: activity.thinking === "done" ? "completed" : pending ? "running" : "completed",
    });
  }

  if (telemetry?.toolCalls?.length) {
    telemetry.toolCalls.forEach((call, index) => {
      const key = call.toolCallId ?? `${call.name}#${index}`;
      const meta = resolveAgronomyToolMeta(call.name);
      byKey.set(call.toolCallId ?? call.name, merged.length);
      merged.push({
        id: key,
        toolName: call.name,
        label: meta.label,
        category: meta.category,
        status: mapStatus(call.status),
        durationMs: call.latencyMs,
        startedAt: call.startedAt,
      });
    });
  }

  if (activity?.tools?.length) {
    for (const tool of activity.tools) {
      const existingIdx = byKey.get(tool.key) ?? byKey.get(tool.name);
      const status = tool.status === "done" ? "completed" : tool.status === "failed" ? "failed" : pending ? "running" : "completed";
      if (existingIdx !== undefined) {
        merged[existingIdx] = {
          ...merged[existingIdx],
          status: merged[existingIdx].status === "failed" ? "failed" : status,
          isWeb: tool.web,
        };
      } else {
        const meta = resolveAgronomyToolMeta(tool.name, tool.web);
        byKey.set(tool.key, merged.length);
        merged.push({
          id: tool.key,
          toolName: tool.name,
          label: meta.label,
          category: meta.category,
          status,
          isWeb: tool.web,
        });
      }
    }
  }

  if (merged.length === 0 && runtimeEvents?.length) {
    const startMap = new Map<string, number>();
    for (const evt of runtimeEvents) {
      if (!evt.toolName) continue;
      const key = evt.toolCallId ?? evt.toolName;
      const ts = evt.at ? Date.parse(evt.at) : Number.NaN;
      if (evt.type === "tool.started" || evt.type === "tool_execution_start") {
        if (!Number.isNaN(ts)) startMap.set(key, ts);
        if (!byKey.has(key)) {
          const meta = resolveAgronomyToolMeta(evt.toolName);
          byKey.set(key, merged.length);
          merged.push({
            id: key,
            toolName: evt.toolName,
            label: meta.label,
            category: meta.category,
            status: pending ? "running" : "completed",
          });
        }
      } else if (evt.type === "tool.completed" || evt.type === "tool_execution_end" || evt.type === "tool.failed") {
        const startTs = startMap.get(key);
        const durationMs = startTs !== undefined && !Number.isNaN(ts) ? Math.max(0, ts - startTs) : undefined;
        const status = mapStatus(evt.status, evt.isError || evt.type === "tool.failed");
        const existingIdx = byKey.get(key);
        if (existingIdx !== undefined) {
          merged[existingIdx] = { ...merged[existingIdx], status, durationMs };
        } else {
          const meta = resolveAgronomyToolMeta(evt.toolName);
          byKey.set(key, merged.length);
          merged.push({
            id: key,
            toolName: evt.toolName,
            label: meta.label,
            category: meta.category,
            status,
            durationMs,
          });
        }
      }
    }
  }

  return merged;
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

function statusText(status: TelemetryStepStatus): string {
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
  statusMessage?: string;
  defaultExpanded?: boolean;
};

export function AgentExecutionTimeline({
  steps,
  pending = false,
  statusMessage,
  defaultExpanded = false,
}: AgentExecutionTimelineProps) {
  const [expanded, setExpanded] = useState(defaultExpanded);

  const runningStep = useMemo(
    () => [...steps].reverse().find((step) => step.status === "running"),
    [steps],
  );
  const completedCount = useMemo(
    () => steps.filter((step) => step.status === "completed").length,
    [steps],
  );
  const failedCount = useMemo(
    () => steps.filter((step) => step.status === "failed").length,
    [steps],
  );

  if (steps.length === 0 && !statusMessage) return null;

  const isRunning = pending || Boolean(runningStep);
  const hasFailure = failedCount > 0;
  const headerTitle = isRunning
    ? runningStep
      ? `正在${runningStep.label ?? "执行工具"}…`
      : statusMessage || "农业 Agent 正在执行…"
    : hasFailure
      ? `执行完成（${failedCount} 项工具调用异常）`
      : "执行与工具调用时间线";

  return (
    <div
      className={[
        "farmap-telemetry-timeline",
        isRunning ? "farmap-telemetry-timeline--running" : "",
        !isRunning && hasFailure ? "farmap-telemetry-timeline--failed" : "",
      ].filter(Boolean).join(" ")}
    >
      <button
        type="button"
        className="farmap-telemetry-timeline__toggle"
        aria-expanded={expanded}
        onClick={() => setExpanded((prev) => !prev)}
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
          {steps.length > 0 && (
            <span className="farmap-telemetry-timeline__count">
              {completedCount}/{steps.length} 步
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
          {statusMessage && isRunning && (
            <div className="farmap-telemetry-timeline__status-note" role="status">
              <Sparkles size={12} aria-hidden="true" />
              <span>{statusMessage}</span>
            </div>
          )}
          <ol className="farmap-telemetry-timeline__list">
            {steps.map((step) => {
              const durationLabel = formatDurationMs(step.durationMs);
              const Icon = step.isWeb ? Globe : step.toolName ? Wrench : Sparkles;
              return (
                <li
                  key={step.id}
                  className={`farmap-telemetry-step farmap-telemetry-step--${step.status}`}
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
                      className={`farmap-telemetry-step__badge farmap-telemetry-step__badge--${step.status}`}
                    >
                      {step.status === "running" && <LoaderCircle size={10} aria-hidden="true" />}
                      {step.status === "completed" && <Check size={10} aria-hidden="true" />}
                      {step.status === "failed" && <CircleAlert size={10} aria-hidden="true" />}
                      {statusText(step.status)}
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
  fallbackModel,
}: AgentTelemetryPillBarProps) {
  const modelName = telemetry?.selectedModel || telemetry?.modelsUsed?.[0] || fallbackModel;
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

  if (!modelName && !latencyLabel && totalTokens === undefined && cacheHitRate === undefined && !grounding) {
    return null;
  }

  const tokenTitle = inputTokens !== undefined || outputTokens !== undefined
    ? `输入 ${formatTokenCount(inputTokens ?? 0)} · 输出 ${formatTokenCount(outputTokens ?? 0)}${cacheReadTokens ? ` · 缓存读取 ${formatTokenCount(cacheReadTokens)}` : ""}`
    : undefined;

  const segments: Array<{ key: string; node: React.ReactNode }> = [];

  if (modelName) {
    segments.push({
      key: "model",
      node: (
        <span className="farmap-telemetry-pill" title={`模型：${modelName}`}>
          <span className="farmap-telemetry-pill__icon" aria-hidden="true">
            <Cpu size={12} />
          </span>
          <span className="farmap-telemetry-pill__value">{modelName}</span>
        </span>
      ),
    });
  }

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
  /** Structured steps (optional; auto-derived from `activity`, `telemetry.toolCalls`, or `runtimeEvents` when omitted). */
  steps?: AgentExecutionStep[];
  /** Existing `ChatActivity` from `useCopilotStream` / `CopilotMessage`. */
  activity?: ChatActivity;
  /** Live or persisted `CopilotTurnTelemetry` snapshot. */
  telemetry?: AgentTurnTelemetry;
  /** Optional saved `runtimeActivity.events` from `CopilotConversationView`. */
  runtimeEvents?: RuntimeActivityEventLike[];
  /** Whether the current turn is still streaming. */
  pending?: boolean;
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
  pending = false,
  statusMessage,
  startedAt,
  finishedAt,
  fallbackModel,
  showTimeline = true,
  showPillBar = true,
  defaultExpanded = false,
  compact = false,
  className,
}: AgentExecutionTelemetryBarProps) {
  const normalizedSteps = useMemo(
    () => normalizeExecutionSteps({ steps, activity, telemetry, runtimeEvents, pending }),
    [steps, activity, telemetry, runtimeEvents, pending],
  );

  const hasTimeline = showTimeline && (normalizedSteps.length > 0 || Boolean(statusMessage));
  const hasTelemetry = showPillBar && Boolean(
    telemetry?.selectedModel
    || telemetry?.modelsUsed?.length
    || telemetry?.totalLatencyMs !== undefined
    || telemetry?.inputTokens !== undefined
    || telemetry?.outputTokens !== undefined
    || telemetry?.cacheReadTokens !== undefined
    || telemetry?.groundingLayer
    || fallbackModel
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
          statusMessage={statusMessage}
          defaultExpanded={defaultExpanded}
        />
      )}
      {hasTelemetry && (
        <AgentTelemetryPillBar
          telemetry={telemetry}
          startedAt={startedAt}
          finishedAt={finishedAt}
          fallbackModel={fallbackModel}
        />
      )}
    </div>
  );
}

export default AgentExecutionTelemetryBar;
