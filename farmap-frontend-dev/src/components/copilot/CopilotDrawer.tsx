import { useEffect, useMemo, useRef, useState } from "react";
import { Map, CalendarDays, CloudSun, ArrowDown, ArrowUp, CornerDownRight, BookMarked, History, ImagePlus, Mic, Monitor, Moon, Plus, ShieldAlert, Square, Sun, Volume2, VolumeX, Workflow } from "lucide-react";
import { useWorkspaceTheme } from "@/features/copilot/themeMode";
import { applyChatActivity } from "@/features/copilot/chatActivity";
import { farmMaturityPrompt } from "@/features/farm/cameras";
import MaturityWorkspace from "@/features/maturity/MaturityWorkspace";
import { isExecutionBlock, parsePresentation } from "@/features/copilot/presentation";
import { detailRoute, parseUiBlocks, uiId, type AgentUiBlock } from "@/features/copilot/uiBlocks";
import { messagePartCitations, parseMessageParts } from "@/features/copilot/messageParts";
import { isKnowledgeEvidenceBlock, useCopilotStream, type CopilotStreamSnapshot } from "@/features/copilot/useCopilotStream";
import { routeMemoryMutation, type CopilotMemoryMutation } from "@/features/copilot/memoryEvents";
import { CopilotEvidenceDrawer, type EvidenceSelection } from "./CopilotEvidenceDrawer";
import { CopilotLegacyCommandPanel, type CommandBarResult } from "./CopilotLegacyCommandPanel";
import { CopilotMessageStream } from "./CopilotMessageStream";
import {
  CopilotDocumentCapsules,
  CopilotDocumentUploadTrigger,
  MAX_BATCH_UPLOAD_FILES,
  type ActiveDocUploadItem,
} from "./CopilotDocumentBar";
import { HistoryAndMemoryDrawer, type FarmOption } from "./HistoryAndMemoryDrawer";
import {
  listUserDocuments,
  subscribeUserDocumentEvents,
  uploadUserDocument,
  validateUserDocFile,
  type UserDocumentItem,
} from "@/features/copilot/documentUploadService";
import "./CopilotWorkspace.css";
import type { AgentTurnTelemetry, RuntimeActivityEventLike } from "@/features/copilot/AgentExecutionTelemetryBar";
import { InlineEditableApprovalCard, approvalItemsFromAgentRun, type ApprovalWorkOrderItem, type EditableApprovalParams } from "@/features/copilot/InlineEditableApprovalCard";
import { Alert, Button, Card, Divider, Drawer, Flex, Image, Input, Space, Tag, Typography, Upload } from "antd";
import { AppstoreOutlined, AudioOutlined, CalendarOutlined, CameraOutlined, CloseOutlined, DeleteOutlined, DownOutlined, FileImageOutlined, FundOutlined, HistoryOutlined, MessageOutlined, PlusOutlined, ReadOutlined, RobotOutlined, SendOutlined, StopOutlined, UpOutlined } from "@ant-design/icons";
import { useAIContextStore } from "@/store/aiContext";
import { useCopilotStore } from "@/store/copilot";
import { req } from "@/utils/reqeust";
import { permanence } from "@/utils/permanence";
import { Link, useNavigate } from "react-router";
import { operationsViews } from "@/routes/navigation";
import { AgentRuntimeUnavailableError, agentMode, approveAgentAction, cancelAgentRun, createAgentRun, getAgentRun, pollAgentRun, rejectAgentAction, streamAgentEvents } from "@/features/agent/service";
import type { AgentRun } from "@/features/agent/contract";
import { toAgentContext } from "@/features/agent/adapter";
import { createDiagnosisJob, pollDiagnosisJob, DiagnosisApiError, uploadDiagnosisImages } from "@/features/diagnosis/service";
import {
  loadCopilotDiagnosis,
  loadCopilotFarmStatus,
  loadCopilotFieldStatus,
  loadCopilotPriorities,
  generateCopilotAnswer,
  searchCopilotKnowledge,
  searchHistoricalCases,
} from "@/features/copilot/commandService";
import { getOverviewCopilotContextLabel } from "@/features/overview/copilot/context";
import { confirmMemoryProposal, createCopilotConversation, createCopilotRequest, deleteCopilotConversation, getCopilotConversationId, ignoreMemoryProposal, listCopilotConversations, listCopilotMemories, listPendingMemoryProposals, loadCopilotConversation, pinCopilotConversation, renameCopilotConversation, resumeCopilotConversation, revokeCopilotMemory, routeCopilot } from "@/features/copilot/service";
import { consumePendingConversationId, OPEN_CONVERSATION_EVENT } from "@/features/copilot/proactiveNotificationService";
import type { CopilotConversationListItem, CopilotConversationView, CopilotMemoryProposalView, CopilotMemoryView, CopilotResponseMetadata, CopilotResponseMode } from "@/features/copilot/contract";
import type { CopilotRouteResult } from "@/features/copilot/contract";
import { toCopilotContext, type AIContext } from "@/store/aiContext";
import { cropDisplayName, growthStageDisplayName } from "@/features/farm/labels";
import type { CopilotMessage } from "@/store/copilot";

const { Text } = Typography;

type BrowserSpeechRecognitionEvent = {
  results: {
    length: number;
    [index: number]: { [index: number]: { transcript: string } };
  };
};

type BrowserSpeechRecognitionErrorEvent = {
  error?: string;
};

type BrowserSpeechRecognition = {
  lang: string;
  continuous: boolean;
  interimResults: boolean;
  onresult: ((event: BrowserSpeechRecognitionEvent) => void) | null;
  onerror: ((event: BrowserSpeechRecognitionErrorEvent) => void) | null;
  onend: (() => void) | null;
  start: () => void;
  stop: () => void;
};

type BrowserSpeechRecognitionConstructor = new () => BrowserSpeechRecognition;
type BrowserSpeechWindow = {
  SpeechRecognition?: BrowserSpeechRecognitionConstructor;
  webkitSpeechRecognition?: BrowserSpeechRecognitionConstructor;
};

type CopilotResponsePresentation = {
  mode: CopilotResponseMode;
  label: string;
  description?: string;
};

type CopilotWorkbenchMode = "CONSULT" | "DIAGNOSIS" | "PLAN" | "ANALYTICS" | "KNOWLEDGE";

type DiagnosisProposalStatus = "READY" | "CREATING_DIAGNOSIS" | "RUNNING_DIAGNOSIS" | "CREATING_AGENT" | "FAILED";

type DiagnosisProposal = {
  farmId: number;
  farmName: string;
  fieldId: string;
  fieldName: string;
  crop?: string;
  growthStage?: string;
  goal: string;
  imageUrls: string[];
  diagnosisId?: string;
  recommendationId?: string;
  jobId?: string;
  progressMessage?: string;
  status: DiagnosisProposalStatus;
  error?: string;
};

type CopilotAgentProgress = {
  runId: string;
  diagnosisId?: string;
  farmName: string;
  fieldName: string;
  crop?: string;
  run?: AgentRun;
  error?: string;
};

type CopilotActivityStepStatus = "PENDING" | "RUNNING" | "COMPLETED" | "FAILED" | "SKIPPED";

type CopilotActivityStep = {
  id: string;
  label: string;
  detail: string;
  status: CopilotActivityStepStatus;
  durationMs?: number;
};

type CopilotActivity = {
  requestId: string;
  query: string;
  status: "RUNNING" | "COMPLETED" | "FAILED" | "CANCELLED";
  startedAt: number;
  intent?: string;
  model?: string;
  steps: CopilotActivityStep[];
};

type RuntimeActivity = {
  events?: Array<{ type: string; runId?: string; toolName?: string; isError?: boolean; status?: string; at?: string }>;
  pendingInputs?: Array<{ type: "input"; requestId: string; operation: "steer" | "followUp"; message: string; status: "requested" | "delivered" | "uncertain"; at?: string }>;
};

const COPILOT_ROUTE_TIMEOUT_MS = 12000;
const COPILOT_COMMAND_TIMEOUT_MS = 15000;
const COPILOT_MODEL_TIMEOUT_MS = 9000;
const COPILOT_CHAT_TIMEOUT_MS = 90000;
const INSPECTION_IDLE_TIMEOUT_MS = 120_000;
const ACTIVE_DIAGNOSIS_KEY = "farmap.copilot.active-diagnosis";
function withTimeout<T>(promise: Promise<T>, timeoutMs: number, message: string): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    const timer = window.setTimeout(() => reject(new Error(message)), timeoutMs);
    promise.then((value) => {
      window.clearTimeout(timer);
      resolve(value);
    }).catch((error) => {
      window.clearTimeout(timer);
      reject(error);
    });
  });
}

function diagnosisErrorMessage(error: unknown): string {
  if (error instanceof DiagnosisApiError || error instanceof AgentRuntimeUnavailableError) return error.message;
  return error instanceof Error ? error.message : "AI 调查未完成，请稍后重试。";
}

function weatherInput(context: AIContext) {
  if (!context.currentWeather) return undefined;
  return {
    summary: context.currentWeather.summary,
    temperature: context.currentWeather.temperature,
    observedAt: context.currentWeather.updatedAt,
    rainfall14d: context.currentWeather.rainfall14d,
  };
}

function buildDiagnosisProposal(result: CopilotRouteResult, context: AIContext, goal: string): DiagnosisProposal | undefined {
  const farmId = Number(result.resolvedContext?.farmId ?? context.currentFarm.id);
  const fieldId = result.resolvedContext?.fieldId ?? context.currentField?.id;
  if (!Number.isFinite(farmId) || farmId <= 0 || !fieldId) return undefined;
  return {
    farmId,
    farmName: context.currentFarm.name,
    fieldId,
    fieldName: context.currentField?.id === fieldId ? context.currentField.name : fieldId,
    crop: context.currentField?.id === fieldId ? context.currentCrop?.name ?? context.currentField.crop : undefined,
    growthStage: context.currentField?.id === fieldId ? context.currentCrop?.growthStage ?? context.currentPhenology?.stage : undefined,
    goal,
    imageUrls: context.selectedImages.map((image) => image.url).filter((url): url is string => Boolean(url)),
    status: "READY",
  };
}

function agentStatusLabel(status?: AgentRun["status"]): string {
  if (status === "COMPLETED") return "调查完成";
  if (status === "FAILED") return "调查失败";
  if (status === "CANCELLED") return "调查已取消";
  if (status === "WAITING_FOR_APPROVAL") return "等待人工确认";
  if (status === "RUNNING") return "正在调查";
  return "正在启动";
}

function agentStepGlyph(status: string): string {
  if (status === "COMPLETED") return "✓";
  if (status === "FAILED") return "!";
  if (status === "RUNNING") return "●";
  return "○";
}

function cropLabel(crop?: string): string | undefined {
  return crop ? cropDisplayName(crop) : undefined;
}

function evidenceModalityLabel(modality?: string): string {
  const value = (modality ?? "").toLowerCase();
  if (value.includes("image") || value.includes("camera") || value.includes("vision")) return "现场图像";
  if (value.includes("weather")) return "天气";
  if (value.includes("historical") || value.includes("case")) return "历史案例";
  if (value.includes("knowledge") || value.includes("rag")) return "农业知识 RAG";
  if (value.includes("soil")) return "土壤";
  if (value.includes("spatial") || value.includes("field") || value.includes("gis")) return "地块空间";
  return modality || "农业证据";
}

function normalizeKnowledgeQuery(query: string, crop?: string, growthStage?: string): string {
  let normalized = query
    .replace(/\bplum\b/gi, "脆李")
    .replace(/\bcitrus\b/gi, "柑橘")
    .replace(/\brice\b/gi, "水稻")
    .replace(/\borange\b/gi, "柑橘");
  const localizedCrop = cropLabel(crop);
  if (localizedCrop && !normalized.includes(localizedCrop)) normalized = `${localizedCrop}${growthStage || ""}：${normalized}`;
  return normalized;
}

function responsePresentation(result: CopilotRouteResult, hasImages = false): CopilotResponsePresentation {
  if (result.requiresClarification || result.resolutionStatus !== "RESOLVED") {
    return { mode: "CLARIFICATION", label: "需要补充信息" };
  }
  if (result.intent === "ACTION_REQUEST") {
    return { mode: "AGENT", label: "Agent 任务工作流", description: "涉及执行的操作仍需人工确认。" };
  }
  if (result.intent === "DIAGNOSIS_REQUEST") {
    return {
      mode: "AGENT",
      label: hasImages ? "多模态拍照诊断" : "多模态调查",
      description: hasImages ? "将结合现场图片、地块、天气和农业知识分析。" : "将结合地块、天气和农业知识分析。",
    };
  }
  if (result.intent === "KNOWLEDGE_QUERY") {
    return { mode: "KNOWLEDGE", label: "知识问答", description: "优先使用当前农业知识库回答。" };
  }
  if (result.intent === "OPERATIONS_STATUS_QUERY") return { mode: "SIMPLE", label: "任务查询" };
  if (result.intent === "OUTCOME_QUERY") return { mode: "SIMPLE", label: "执行反馈" };
  if (result.intent === "FARM_STATUS_QUERY") return { mode: "SIMPLE", label: "农场查询" };
  if (["FIELD_STATUS_QUERY", "PRIORITIES_QUERY", "DIAGNOSIS_QUERY", "RECOMMENDATION_QUERY"].includes(result.intent)) {
    return { mode: "GUIDED", label: "结构化农事建议", description: "基于当前业务数据与农业知识整理。" };
  }
  return { mode: "SIMPLE", label: "农事咨询" };
}

function responsePresentationFromMetadata(metadata: CopilotResponseMetadata): CopilotResponsePresentation {
  const labels: Record<CopilotResponseMode, string> = {
    SIMPLE: "农事咨询",
    KNOWLEDGE: "知识问答",
    GUIDED: "结构化农事建议",
    AGENT: "Agent 工作流",
    CLARIFICATION: "需要补充信息",
  };
  return { mode: metadata.responseType, label: labels[metadata.responseType] ?? "农事咨询" };
}

function shouldShowRouteAcknowledgement(result: CopilotRouteResult): boolean {
  return result.requiresClarification
    || result.resolutionStatus !== "RESOLVED"
    || ["MEMORY_WRITE_REQUEST", "MEMORY_QUERY", "MEMORY_FORGET_REQUEST", "NAVIGATION_REQUEST"].includes(result.intent);
}

function messagesFromConversation(view: CopilotConversationView): CopilotMessage[] {
  const mapped: CopilotMessage[] = (view.historyTurns ?? view.recentTurns ?? [])
    .filter((turn) => turn.role !== "SYSTEM_EVENT" && !isLegacyRoutingStatus(turn.role, turn.message))
    .map((turn) => {
      const persisted = turn.responseMetadata;
      const referenceImages = persisted?.referenceImages?.filter((image) => Boolean(image.refId && image.label && image.imageUrl));
      const blocks = parseUiBlocks(persisted?.uiBlocks);
      const restoredParts = parseMessageParts(persisted?.messageParts);
      const parts = restoredParts.filter((part) => part.type !== "ui_block" || !isKnowledgeEvidenceBlock(part.block));
      const ordered = parsePresentation(persisted?.presentation);
      const knowledgePart = restoredParts.find((part) => part.type === "ui_block" && isKnowledgeEvidenceBlock(part.block));
      const count = persisted?.knowledgeCount ?? blocks.find(isKnowledgeEvidenceBlock)?.data?.items?.length
        ?? (knowledgePart?.type === "ui_block" ? knowledgePart.block.data?.items?.length : undefined);
      return {
        id: turn.turnId,
        role: turn.role.toLowerCase() as "user" | "assistant",
        content: ordered?.summary ?? turn.message,
        presentation: ordered,
        ...(parts.length ? { parts } : {}),
        ...(referenceImages?.length ? { referenceImages } : {}),
        ...(persisted?.referenceImageNotice ? { referenceImageNotice: persisted.referenceImageNotice } : {}),
        activity: applyChatActivity(undefined, "knowledge", { count, status: persisted?.knowledgeStatus }),
        ...(persisted?.telemetry ? { telemetry: persisted.telemetry as AgentTurnTelemetry } : {}),
        uiBlocks: blocks.filter((block) => !isKnowledgeEvidenceBlock(block)),
      };
    });

  const runtimeEvents = (view.runtimeActivity as { events?: RuntimeActivityEventLike[] } | undefined)?.events;
  if (runtimeEvents?.length) {
    for (let i = mapped.length - 1; i >= 0; i -= 1) {
      if (mapped[i].role === "assistant") {
        mapped[i] = { ...mapped[i], runtimeEvents };
        break;
      }
    }
  }
  return mapped;
}

const legacyRoutingStatusMessages = new Set([
  "已识别为普通问答，正在读取当前页面上下文并调用快速回答模型。",
  "动作请求已解析；下一步仍需人工批准，未直接创建 Operations 任务。",
  "已识别为今日优先事项查询，正在读取农场诊断、天气与 Operations 数据。",
  "已识别为农场状态查询，正在汇总地块、天气、诊断和待处理任务。",
  "已识别为地块状态查询，正在读取地块、天气和近期农情。",
  "已识别为农业知识检索，正在查询当前知识库并返回来源。",
  "已识别为历史病例检索，将基于现场图片和专家确认索引返回相似案例。",
  "已识别为诊断查询，正在读取已保存 Diagnosis 与 Evidence。",
  "已准备 AI 调查入口；创建 Diagnosis 和 Agent Run 前仍需确认地块。",
  "请求已完成上下文解析，正在准备可验证的数据结果。",
]);

function isLegacyRoutingStatus(role: string, message: string): boolean {
  return role === "ASSISTANT" && legacyRoutingStatusMessages.has(message);
}

function formatConversationUpdatedAt(value?: string): string {
  if (!value) return "刚刚";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return "最近更新";
  const differenceMinutes = Math.max(0, Math.round((Date.now() - date.getTime()) / 60000));
  if (differenceMinutes < 1) return "刚刚";
  if (differenceMinutes < 60) return `${differenceMinutes} 分钟前`;
  if (differenceMinutes < 24 * 60) return `${Math.floor(differenceMinutes / 60)} 小时前`;
  return `${date.getMonth() + 1}月${date.getDate()}日`;
}

export default function CopilotDrawer({ variant = "drawer" }: { variant?: "drawer" | "workspace" }) {
  const context = useAIContextStore((state) => state.context);
  const setContext = useAIContextStore((state) => state.setContext);
  const storeIsOpen = useCopilotStore((state) => state.isOpen);
  const isOpen = variant === "workspace" || storeIsOpen;
  const analysisSelection = useCopilotStore((state) => state.analysis);
  const currentFarmId = useAIContextStore((state) => state.context.currentFarm.id);
  const [chatCollapsed, setChatCollapsed] = useState(false);
  const [pendingAnalysis, setPendingAnalysis] = useState(false);
  const workspaceChat = useRef<HTMLDivElement>(null);
  const activeAnalysis = analysisSelection?.farmId === currentFarmId ? analysisSelection : undefined;

  useEffect(() => {
    if (analysisSelection && currentFarmId > 0 && analysisSelection.farmId !== currentFarmId) useCopilotStore.getState().closeAnalysis();
  }, [analysisSelection, currentFarmId]);
  const close = useCopilotStore((state) => state.close);
  const draft = useCopilotStore((state) => state.draft);
  const copilotContext = useCopilotStore((state) => state.context);
  const setDraft = useCopilotStore((state) => state.setDraft);
  const messages = useCopilotStore((state) => state.messages);
  const addMessage = useCopilotStore((state) => state.addMessage);
  const upsertMessage = useCopilotStore((state) => state.upsertMessage);
  const setMessages = useCopilotStore((state) => state.setMessages);
  const clearMessages = useCopilotStore((state) => state.clearMessages);
  const navigate = useNavigate();
  const [sending, setSending] = useState(false);
  const [diagnosisProposal, setDiagnosisProposal] = useState<DiagnosisProposal>();
  const [diagnosisPageGoal, setDiagnosisPageGoal] = useState<string>();
  const [agentProgress, setAgentProgress] = useState<CopilotAgentProgress>();
  const [agentProgressRunId, setAgentProgressRunId] = useState<string>();
  const [commandBarResult, setCommandBarResult] = useState<CommandBarResult>();
  const [commandBarLoading, setCommandBarLoading] = useState<CommandBarResult["type"]>();
  const [activity, setActivity] = useState<CopilotActivity>();
  const [runtimeActivity, setRuntimeActivity] = useState<RuntimeActivity>();
  const [queueing, setQueueing] = useState(false);
  const [queueNotice, setQueueNotice] = useState("");
  const [memories, setMemories] = useState<CopilotMemoryView[]>([]);
  const [pendingProposals, setPendingProposals] = useState<CopilotMemoryProposalView[]>([]);
  const [memoryLoading, setMemoryLoading] = useState(false);
  const [memoryRevision, setMemoryRevision] = useState(0);
  const handledMemoryMutations = useRef(new Set<string>());
  const [imageUploading, setImageUploading] = useState(false);
  const [imageUploadError, setImageUploadError] = useState("");
  const [sessionDocuments, setSessionDocuments] = useState<UserDocumentItem[]>([]);
  const [activeDocUploads, setActiveDocUploads] = useState<ActiveDocUploadItem[]>([]);
  const [composerDragActive, setComposerDragActive] = useState(false);
  const [activeDocSessionId, setActiveDocSessionId] = useState<string | undefined>(() => getCopilotConversationId());
  const [voiceListening, setVoiceListening] = useState(false);
  const [voiceOutputEnabled, setVoiceOutputEnabled] = useState(false);
  const lastSpokenMessageIdRef = useRef<string>("");
  const { themeMode, setThemeMode, resolvedTheme } = useWorkspaceTheme();
  const [voiceError, setVoiceError] = useState("");
  useEffect(() => {
    if (typeof window === "undefined" || !("speechSynthesis" in window)) return;
    if (!voiceOutputEnabled) {
      window.speechSynthesis.cancel();
      return;
    }
    if (sending) return;
    const latest = [...messages].reverse().find((m) => m.role === "assistant" && m.id !== "welcome" && m.content?.trim());
    if (!latest || latest.id === lastSpokenMessageIdRef.current) return;
    lastSpokenMessageIdRef.current = latest.id;
    try {
      window.speechSynthesis.cancel();
      const plain = latest.content.replace(/[#*`>\[\]]+/g, " ").replace(/\s+/g, " ").trim().slice(0, 600);
      if (!plain) return;
      const utter = new SpeechSynthesisUtterance(plain);
      utter.lang = "zh-CN";
      utter.rate = 1.04;
      window.speechSynthesis.speak(utter);
    } catch {
      // ignore browser speech synthesis restriction
    }
  }, [voiceOutputEnabled, sending, messages]);
  const [workbenchMode, setWorkbenchMode] = useState<CopilotWorkbenchMode>("CONSULT");
  const [conversationHistoryOpen, setConversationHistoryOpen] = useState(false);
  const [drawerInitialTab, setDrawerInitialTab] = useState<"history" | "memory">("history");
  const userFarms = useMemo<FarmOption[]>(() => {
    try {
      const raw = window.localStorage.getItem("user");
      if (!raw) return [];
      const parsed = JSON.parse(raw) as { farms?: Array<{ id?: number; name?: string }> };
      return (parsed.farms ?? [])
        .filter((f): f is { id: number; name: string } => typeof f.id === "number" && typeof f.name === "string");
    } catch {
      return [];
    }
  }, []);
  const [conversationHistory, setConversationHistory] = useState<CopilotConversationListItem[]>([]);
  const [conversationHistoryLoading, setConversationHistoryLoading] = useState(false);
  const [conversationHistoryError, setConversationHistoryError] = useState("");
  const [switchingConversationId, setSwitchingConversationId] = useState<string>();
  const [contextHeaderExpanded, setContextHeaderExpanded] = useState(false);
  const [quickActionsOpen, setQuickActionsOpen] = useState(false);
  const [contextToast, setContextToast] = useState("");
  const [draftingTask, setDraftingTask] = useState(false);
  const [evidenceDrawer, setEvidenceDrawer] = useState<EvidenceSelection>();
  const requestSequence = useRef(0);
  const conversationSequence = useRef(0);
  const activeRequestId = useRef<string | undefined>(undefined);
  const activeDiagnosisJobId = useRef<string | undefined>(undefined);
  const activeStreamController = useRef<AbortController | undefined>(undefined);
  const activeChatRoute = useRef<{ requestId: string; conversationId: string; contextVersion: number } | undefined>(undefined);
  const [stoppedRoute, setStoppedRoute] = useState<{ conversationId: string; contextVersion: number }>();
  const [queuedInputs, setQueuedInputs] = useState<Array<{ id: string; message: string; mode: "followUp" | "steer"; status: "queued" | "steered" | "failed" }>>([]);
  const { start: startCopilotStream, stop: stopCopilotStream, reset: resetCopilotStream, enqueue } = useCopilotStream();
  const abortActiveChat = () => {
    const route = activeChatRoute.current;
    activeChatRoute.current = undefined;
    stopCopilotStream(route);
  };
  const messagesContainerRef = useRef<HTMLDivElement | null>(null);
  const followMessagesRef = useRef(true);
  const [showLatest, setShowLatest] = useState(false);
  const [agentStreamNonce, setAgentStreamNonce] = useState(0);
  const speechRecognitionRef = useRef<BrowserSpeechRecognition | null>(null);
  const speechBaseDraftRef = useRef("");
  const contextToastTimerRef = useRef<number | undefined>(undefined);
  const previousContextKeyRef = useRef("");

  function trackMessageScroll() {
    const node = messagesContainerRef.current;
    if (!node) return;
    followMessagesRef.current = node.scrollHeight - node.scrollTop - node.clientHeight < 48;
    setShowLatest(!followMessagesRef.current);
  }

  function scrollToLatest() {
    followMessagesRef.current = true;
    setShowLatest(false);
    const node = messagesContainerRef.current;
    if (node) node.scrollTop = node.scrollHeight;
  }

  useEffect(() => {
    const node = messagesContainerRef.current;
    if (!node || !followMessagesRef.current) return;
    node.scrollTop = node.scrollHeight;
  }, [messages, sending, activeAnalysis, pendingAnalysis, chatCollapsed, isOpen]);

  const updateActivity = (requestId: string, updater: (current: CopilotActivity) => CopilotActivity) => {
    setActivity((current) => current?.requestId === requestId ? updater(current) : current);
  };

  const updateActivityStep = (requestId: string, stepId: string, patch: Partial<CopilotActivityStep>) => {
    updateActivity(requestId, (current) => ({
      ...current,
      steps: current.steps.map((step) => step.id === stepId ? { ...step, ...patch } : step),
    }));
  };

  const refreshConversationHistory = async () => {
    setConversationHistoryLoading(true);
    setConversationHistoryError("");
    try {
      setConversationHistory(await listCopilotConversations());
    } catch (error: unknown) {
      setConversationHistoryError(error instanceof Error ? error.message : "历史会话暂不可用，请稍后重试。");
    } finally {
      setConversationHistoryLoading(false);
    }
  };

  const refreshSessionDocuments = async (conversationId?: string) => {
    const sid = conversationId ?? getCopilotConversationId();
    setActiveDocSessionId(sid);
    if (!sid) {
      setSessionDocuments([]);
      return;
    }
    try {
      const items = await listUserDocuments({ sessionId: sid });
      setSessionDocuments(items.filter((d) => d.status !== "DELETED"));
    } catch {
      // keep existing UI state on transient failure
    }
  };

  const ensureConversationIdForUpload = async (): Promise<string | undefined> => {
    const existing = getCopilotConversationId();
    if (existing) {
      setActiveDocSessionId(existing);
      return existing;
    }
    try {
      const created = await createCopilotConversation();
      const id = created?.conversationId ?? getCopilotConversationId();
      setActiveDocSessionId(id);
      return id;
    } catch {
      return getCopilotConversationId();
    }
  };

  useEffect(() => {
    if (!isOpen && variant !== "workspace") return;
    const controller = new AbortController();
    void subscribeUserDocumentEvents((eventName, payload) => {
      if (!payload.docId) return;
      const currentSid = getCopilotConversationId();
      setSessionDocuments((prev) => {
        if (eventName === "DELETED" || payload.status === "DELETED") {
          return prev.filter((d) => d.docId !== payload.docId);
        }
        const exists = prev.some((d) => d.docId === payload.docId);
        if (payload.document) {
          if (exists) {
            return prev.map((d) => (d.docId === payload.docId ? { ...d, ...payload.document } : d));
          }
          if (currentSid && payload.document.sessionId === currentSid) {
            return [payload.document, ...prev];
          }
          return prev;
        }
        return prev.map((d) =>
          d.docId === payload.docId
            ? {
                ...d,
                status: payload.status ?? d.status,
                track: payload.track ?? d.track,
                mediaCount: payload.mediaCount ?? d.mediaCount,
                errorMessage: payload.error ?? d.errorMessage,
              }
            : d,
        );
      });
    }, controller.signal);
    return () => controller.abort();
  }, [isOpen, variant]);

  const startNewConversation = async () => {
    useCopilotStore.getState().closeAnalysis();
    conversationSequence.current += 1;
    setStoppedRoute(undefined);
    cancelCopilotRequest(false);
    resetCopilotStream();
    setSending(false);
    setDiagnosisProposal(undefined);
    setDiagnosisPageGoal(undefined);
    setAgentProgress(undefined);
    setAgentProgressRunId(undefined);
    setCommandBarResult(undefined);
    setRuntimeActivity(undefined);
    setQueueNotice("");
    setDraft("");
    setContextHeaderExpanded(false);
    setQuickActionsOpen(false);
    setContextToast("");
    followMessagesRef.current = true;
    try {
      const created = await createCopilotConversation();
      setContext({ selectedImages: [] });
      setImageUploadError("");
      setSessionDocuments([]);
      setActiveDocSessionId(created?.conversationId ?? getCopilotConversationId());
      clearMessages();
      setConversationHistoryOpen(false);
      void refreshConversationHistory();
    } catch (error: unknown) {
      setConversationHistoryError(error instanceof Error ? error.message : "新对话创建失败，请重试。");
      setConversationHistoryOpen(true);
    }
  };

  const restoreConversation = async (conversationId: string) => {
    useCopilotStore.getState().closeAnalysis();
    if (switchingConversationId === conversationId) return;
    conversationSequence.current += 1;
    setStoppedRoute(undefined);
    setSwitchingConversationId(conversationId);
    setConversationHistoryError("");
    cancelCopilotRequest(false);
    resetCopilotStream();
    setSending(false);
    followMessagesRef.current = true;
    try {
      const view = await resumeCopilotConversation(conversationId);
      setContext({ selectedImages: [] });
      setImageUploadError("");
      setRuntimeActivity(view.runtimeActivity as RuntimeActivity | undefined);
      setQueueNotice("");
      const restoredMessages = messagesFromConversation(view);
      if (restoredMessages.length) setMessages(restoredMessages);
      else clearMessages();
      setDraft("");
      setDiagnosisProposal(undefined);
      setDiagnosisPageGoal(undefined);
      setAgentProgress(undefined);
      setAgentProgressRunId(undefined);
      setCommandBarResult(undefined);
      setContextHeaderExpanded(false);
      setQuickActionsOpen(false);
      setContextToast("");
      setConversationHistoryOpen(false);
      void refreshConversationHistory();
      void refreshSessionDocuments(conversationId);
    } catch (error: unknown) {
      setConversationHistoryError(error instanceof Error ? error.message : "该历史会话无法恢复，请重试。");
    } finally {
      setSwitchingConversationId(undefined);
    }
  };

  useEffect(() => () => {
    speechRecognitionRef.current?.stop();
  }, []);

  useEffect(() => {
    if (!isOpen) return;
    const pendingTarget = consumePendingConversationId();
    if (pendingTarget) {
      void restoreConversation(pendingTarget);
      return;
    }
    const sequence = conversationSequence.current;
    void loadCopilotConversation().then((loaded) => {
      if (sequence !== conversationSequence.current || !loaded) return;
      setRuntimeActivity(loaded.runtimeActivity as RuntimeActivity | undefined);
      void refreshSessionDocuments(loaded.conversationId);
      if ((loaded.historyTurns ?? loaded.recentTurns).length === 0) return;
      setMessages(messagesFromConversation(loaded));
    }).catch(() => undefined);
    void refreshConversationHistory();
  }, [isOpen, setMessages]);

  useEffect(() => {
    const onOpenConversation = (event: Event) => {
      const detail = (event as CustomEvent<{ conversationId?: string }>).detail;
      const targetId = detail?.conversationId || consumePendingConversationId();
      if (targetId) {
        void restoreConversation(targetId);
      }
    };
    const onProactiveReceived = (event: Event) => {
      const detail = (event as CustomEvent<{ conversationId?: string }>).detail;
      void refreshConversationHistory();
      if (detail?.conversationId && getCopilotConversationId() === detail.conversationId) {
        void restoreConversation(detail.conversationId);
      }
    };
    window.addEventListener(OPEN_CONVERSATION_EVENT, onOpenConversation);
    window.addEventListener("farmap:proactive-reminder-received", onProactiveReceived);
    return () => {
      window.removeEventListener(OPEN_CONVERSATION_EVENT, onOpenConversation);
      window.removeEventListener("farmap:proactive-reminder-received", onProactiveReceived);
    };
  });

  const memoryFarmId = context.currentFarm.id;
  const memoryFieldId = context.currentField?.id;
  const handleMemoryMutation = (requestId: string | undefined, mutation: CopilotMemoryMutation | undefined) => {
    if (!mutation) return;
    const key = `${requestId ?? "unknown"}:${mutation.key}`;
    if (handledMemoryMutations.current.has(key)) return;
    if (handledMemoryMutations.current.size > 256) handledMemoryMutations.current.clear();
    handledMemoryMutations.current.add(key);
    setMemoryRevision((value) => value + 1);
  };
  const handleSnapshotMemory = (snapshot: CopilotStreamSnapshot) => {
    for (const mutation of snapshot.memoryMutations) handleMemoryMutation(snapshot.requestId, mutation);
  };
  useEffect(() => {
    if (!isOpen) return;
    let active = true;
    setMemoryLoading(true);
    void Promise.all([
      listCopilotMemories(memoryFarmId, memoryFieldId).catch(() => [] as CopilotMemoryView[]),
      listPendingMemoryProposals().catch(() => [] as CopilotMemoryProposalView[]),
    ])
      .then(([memoryItems, proposalItems]) => {
        if (!active) return;
        setMemories(memoryItems.filter((item) => item.status === "ACTIVE"));
        setPendingProposals(proposalItems.filter((item) => !item.status || item.status === "PENDING"));
      })
      .finally(() => { if (active) setMemoryLoading(false); });
    return () => { active = false; };
  }, [memoryFarmId, memoryFieldId, memoryRevision, isOpen]);

  useEffect(() => {
    if (typeof window === "undefined") return;
    const onMemoryUpdated = () => {
      setMemoryRevision((value) => value + 1);
    };
    window.addEventListener("farmap:memory-updated", onMemoryUpdated);
    return () => window.removeEventListener("farmap:memory-updated", onMemoryUpdated);
  }, []);

  useEffect(() => {
    if (!isOpen || diagnosisProposal || typeof window === "undefined") return;
    const saved = window.sessionStorage.getItem(ACTIVE_DIAGNOSIS_KEY);
    if (!saved) return;
    try {
      const restored = JSON.parse(saved) as DiagnosisProposal;
      if (restored?.farmId && restored?.fieldId && restored?.goal) setDiagnosisProposal(restored);
    } catch {
      window.sessionStorage.removeItem(ACTIVE_DIAGNOSIS_KEY);
    }
  }, [diagnosisProposal, isOpen]);

  useEffect(() => {
    if (typeof window === "undefined") return;
    if (diagnosisProposal) window.sessionStorage.setItem(ACTIVE_DIAGNOSIS_KEY, JSON.stringify(diagnosisProposal));
    else window.sessionStorage.removeItem(ACTIVE_DIAGNOSIS_KEY);
  }, [diagnosisProposal]);

  const diagnosisJobId = diagnosisProposal?.jobId;
  const diagnosisStatus = diagnosisProposal?.status;
  useEffect(() => {
    if (!isOpen || !diagnosisJobId || diagnosisStatus !== "RUNNING_DIAGNOSIS" || activeDiagnosisJobId.current === diagnosisJobId) return;
    activeDiagnosisJobId.current = diagnosisJobId;
    let active = true;
    void pollDiagnosisJob(diagnosisJobId, (next) => {
      if (!active) return;
      setDiagnosisProposal((current) => current ? { ...current, progressMessage: next.message || next.stage || "诊断正在后台运行…" } : current);
    }, 1500, { onError: (_error, count) => setDiagnosisProposal((current) => current ? { ...current, progressMessage: `连接暂时中断，正在自动重试（第 ${count} 次）…` } : current) })
      .then((completed) => {
        if (!active) return;
        if (completed.status !== "COMPLETED" || !completed.result?.diagnosisId) throw new DiagnosisApiError(completed.error || completed.message || "诊断任务未完成");
        const response = completed.result;
        if (!response.diagnosis) throw new DiagnosisApiError("诊断任务未返回结构化结论");
        const diagnosisId = response.diagnosisId;
        if (!diagnosisId) throw new DiagnosisApiError("诊断任务未返回稳定 diagnosisId");
        setContext({ selectedDiagnosis: { id: diagnosisId, title: response.diagnosis.title, severity: response.diagnosis.risk_level, confidence: Math.round(response.diagnosis.confidence * 100), summary: response.diagnosis.summary } });
        setDiagnosisProposal((current) => current ? { ...current, diagnosisId, recommendationId: response.recommendations?.[0]?.id, status: "READY", progressMessage: "诊断已完成；正在恢复农业 Agent 调查。", error: undefined } : current);
      })
      .catch((error: unknown) => {
        if (active) setDiagnosisProposal((current) => current ? { ...current, status: "FAILED", error: diagnosisErrorMessage(error) } : current);
      })
      .finally(() => { if (activeDiagnosisJobId.current === diagnosisJobId) activeDiagnosisJobId.current = undefined; });
    return () => { active = false; };
  }, [diagnosisJobId, diagnosisStatus, isOpen, setContext]);

  useEffect(() => {
    const runId = agentProgressRunId;
    if (!runId) return;
    let active = true;
    const controller = new AbortController();
    activeStreamController.current?.abort();
    activeStreamController.current = controller;
    const sync = () => getAgentRun(runId).then((run) => {
      if (!active) return;
      setAgentProgress((current) => current ? { ...current, run, error: undefined } : current);
      setContext({ agentRunId: run.runId });
    });
    const syncFinal = async (expectedStatus?: string) => {
      for (let attempt = 0; attempt < 5 && active; attempt += 1) {
        try {
          const run = await getAgentRun(runId);
          if (!active) return;
          setAgentProgress((current) => current ? { ...current, run, error: undefined } : current);
          setContext({ agentRunId: run.runId });
          if (!expectedStatus || run.status === expectedStatus) return;
        } catch { /* the terminal write may still be committing */ }
        await new Promise((resolve) => window.setTimeout(resolve, 80));
      }
    };
    const fallback = () => pollAgentRun(runId, (run) => {
      if (!active) return;
      setAgentProgress((current) => current ? { ...current, run, error: undefined } : current);
      setContext({ agentRunId: run.runId });
    });
    void (async () => {
      try {
        const result = await streamAgentEvents(runId, (event) => {
          if (!active) return;
          if (event.event === "done") {
            const expected = event.data && typeof event.data === "object" ? String((event.data as Record<string, unknown>).status ?? "") : undefined;
            void syncFinal(expected).catch(() => undefined);
          } else {
            void sync().catch(() => undefined);
          }
        }, controller.signal);
        if (active && !result.completed) await fallback();
      } catch (error: unknown) {
        if (!active || controller.signal.aborted) return;
        try { await fallback(); }
        catch (fallbackError: unknown) {
          if (!active) return;
          const finalError = fallbackError instanceof AgentRuntimeUnavailableError ? fallbackError : error;
          setAgentProgress((current) => current ? { ...current, error: finalError instanceof Error ? finalError.message : "Agent Run 状态暂不可用。" } : current);
        }
      }
    })();
    return () => { active = false; controller.abort(); if (activeStreamController.current === controller) activeStreamController.current = undefined; };
  }, [agentProgressRunId, agentStreamNonce, setContext]);

  const canonicalContext = useMemo(() => toCopilotContext(context), [context]);
  const hasConversation = messages.some((message) => message.id !== "welcome");
  const contextHeaderKey = useMemo(() => [
    canonicalContext.farmId,
    canonicalContext.farmName,
    canonicalContext.fieldId,
    canonicalContext.fieldName,
    canonicalContext.crop,
    canonicalContext.growthStage,
  ].map((value) => value ?? "").join("|"), [canonicalContext]);
  const compactContextLabel = [
    canonicalContext.fieldName || "未选择地块",
    cropLabel(canonicalContext.crop) || "未选择作物",
    growthStageDisplayName(canonicalContext.growthStage) || "物候期未设置",
  ].join(" · ");

  useEffect(() => {
    if (!hasConversation) {
      setContextHeaderExpanded(false);
      setQuickActionsOpen(false);
    }
  }, [hasConversation]);

  useEffect(() => {
    const previousKey = previousContextKeyRef.current;
    previousContextKeyRef.current = contextHeaderKey;
    if (!previousKey || previousKey === contextHeaderKey || !hasConversation) return;
    const target = [canonicalContext.farmName, canonicalContext.fieldName, cropLabel(canonicalContext.crop), growthStageDisplayName(canonicalContext.growthStage)]
      .filter(Boolean)
      .join(" · ");
    setContextToast(`已切换到 ${target || "新的农场上下文"}`);
    if (contextToastTimerRef.current !== undefined) window.clearTimeout(contextToastTimerRef.current);
    contextToastTimerRef.current = window.setTimeout(() => setContextToast(""), 2600);
  }, [canonicalContext, contextHeaderKey, hasConversation]);

  useEffect(() => () => {
    if (contextToastTimerRef.current !== undefined) window.clearTimeout(contextToastTimerRef.current);
  }, []);

  const pageLabel = canonicalContext.pageKey.includes("overview") ? "农场总览" : canonicalContext.pageKey.includes("farm/map") ? "数字农场" : canonicalContext.pageKey.includes("diagnosis") ? "AI 诊断" : canonicalContext.pageKey.includes("analysis") ? "农业 Agent" : canonicalContext.pageKey.includes("operations") ? "农事任务" : "当前页面";
  const workbenchModes = [
    { key: "CONSULT" as const, label: "农事咨询", icon: <MessageOutlined />, placeholder: "输入农事问题，例如：脆李采后恢复期该怎么管理？" },
    { key: "DIAGNOSIS" as const, label: "拍照诊断", icon: <CameraOutlined />, placeholder: "粘贴或上传现场图片，并说明想确认的问题" },
    { key: "PLAN" as const, label: "农事计划", icon: <CalendarOutlined />, placeholder: "例如：请根据当前地块制定本周农事计划" },
    { key: "ANALYTICS" as const, label: "数据分析", icon: <FundOutlined />, placeholder: "例如：请分析当前地块近 7 天的农情变化和风险" },
    { key: "KNOWLEDGE" as const, label: "知识问答", icon: <ReadOutlined />, placeholder: "例如：脆李采后恢复期为什么要恢复树势？" },
  ];
  const activeWorkbenchMode = workbenchModes.find((item) => item.key === workbenchMode) ?? workbenchModes[0];
  const followUpPrompts = workbenchMode === "DIAGNOSIS"
    ? ["这张图有什么异常？", "需要补拍什么部位？", "结合当前地块给出下一步建议"]
    : ["生成本周农事计划", "需要追肥吗？", "查看病虫害风险"];

  const startModelAnswer = (requestId: string, content: string, routed: CopilotRouteResult, evidence: unknown, knowledge?: { count: number; status: string }) => {
    const assistantId = `copilot-answer-${requestId}`;
    const presentation = responsePresentation(routed, context.selectedImages.length > 0);
    const appendAnswer = (answer: string) => {
      const responseMeta: CopilotResponseMetadata = {
        schemaVersion: 1,
        messageId: assistantId,
        responseType: presentation.mode,
        content: answer,
        cards: [],
        sources: [],
        suggestions: [],
        actions: [],
      };
      addMessage({ role: "assistant", content: answer, activity: applyChatActivity(undefined, "knowledge", knowledge), responseMode: presentation.mode, responseLabel: presentation.label, responseMeta });
    };
    updateActivityStep(requestId, "model", { status: "RUNNING", detail: "已拿到真实工具结果，正在生成有证据的简短总结。" });
    void withTimeout(generateCopilotAnswer({
      message: content,
      intent: routed.intent,
      conversationId: routed.conversationId,
      traceId: routed.traceId,
      context: {
        farmId: canonicalContext.farmId,
        fieldId: canonicalContext.fieldId,
        crop: canonicalContext.crop,
        growthStage: canonicalContext.growthStage,
        pageKey: canonicalContext.pageKey,
      },
      evidence,
    }), COPILOT_MODEL_TIMEOUT_MS, "模型总结超时").then((answer) => {
      if (activeRequestId.current !== requestId) return;
      if (answer.available === false) {
        appendAnswer(`${answer.answer}\n\n真实工具结果已保留；模型恢复后可重新生成中文总结。`);
        updateActivity(requestId, (current) => ({
          ...current,
          status: "COMPLETED",
          steps: current.steps.map((step) => step.id === "model" ? { ...step, status: "FAILED", detail: "模型服务当前无可用权限；真实数据工具已完成，未伪造模型回答。" } : step),
        }));
        return;
      }
      appendAnswer(answer.answer);
      updateActivity(requestId, (current) => ({
        ...current,
        status: "COMPLETED",
        model: answer.model,
        steps: current.steps.map((step) => step.id === "model" ? {
          ...step,
          status: "COMPLETED",
          detail: `${answer.model || "Copilot 模型"} 已完成有证据总结${answer.latencyMs ? ` · ${answer.latencyMs}ms` : ""}`,
          durationMs: answer.latencyMs,
        } : step),
      }));
    }).catch((error: unknown) => {
      if (activeRequestId.current !== requestId) return;
      updateActivity(requestId, (current) => ({
        ...current,
        status: "COMPLETED",
        steps: current.steps.map((step) => step.id === "model" ? {
          ...step,
          status: "FAILED",
          detail: error instanceof Error ? `${error.message}；已保留真实工具结果。` : "模型总结不可用；已保留真实工具结果。",
        } : step),
      }));
    });
  };

  const runStreamingChat = async (
    requestId: string,
    content: string,
    isActive: () => boolean,
    context: AIContext,
    onInspectionActivity: () => void,
  ): Promise<CopilotStreamSnapshot> => {
    const assistantId = `copilot-stream-${requestId}`;
    const streamContext = toCopilotContext(context);
    let routed: CopilotRouteResult | undefined;
    let presentation: CopilotResponsePresentation = { mode: "SIMPLE", label: "农事咨询" };
    let workspaceResult: { runId: string; farmId: number; fieldId?: string; view?: "history" | "ranking" } | undefined;
    let workspaceOpened = false;
    let lastStatus = "";
    let routeApplied = false;
    let pendingApplied = false;
    let terminalApplied = false;

    const openWorkspaceResult = (snapshot: CopilotStreamSnapshot) => {
      if (workspaceOpened || !workspaceResult || (!snapshot.presentation?.summary && !snapshot.terminal)) return;
      workspaceOpened = true;
      setPendingAnalysis(false);
      if (useAIContextStore.getState().context.currentFarm.id === workspaceResult.farmId) {
        useCopilotStore.getState().openAnalysis(workspaceResult);
        setChatCollapsed(false);
      }
    };

    const updateFromSnapshot = (snapshot: CopilotStreamSnapshot) => {
      if (!isActive()) return;
      handleSnapshotMemory(snapshot);
      // A zero-event transport failure is recoverable through the established
      // route/command path. Do not leave a stale error bubble if that succeeds.
      if (snapshot.phase === "failed" && snapshot.eventCount === 0) return;
      if (snapshot.route && !routeApplied) {
        routed = snapshot.route;
        routeApplied = true;
        if (routed.conversationId && typeof routed.contextVersion === "number") {
          activeChatRoute.current = { requestId, conversationId: routed.conversationId, contextVersion: routed.contextVersion };
        }
        presentation = responsePresentation(routed, context.selectedImages.length > 0);
        updateActivity(requestId, (current) => ({
          ...current,
          intent: routed?.intent,
          steps: current.steps.map((step) => step.id === "route"
            ? { ...step, status: "COMPLETED", detail: `${routed?.intent ?? "GENERAL_QA"} · 服务端已完成意图识别。` }
            : step),
        }));
      }
      if (snapshot.responseMeta) presentation = responsePresentationFromMetadata(snapshot.responseMeta);
      if (snapshot.workspace) workspaceResult = snapshot.workspace;
      if (snapshot.workspacePending && !pendingApplied) {
        pendingApplied = true;
        setPendingAnalysis(true);
      }
      openWorkspaceResult(snapshot);
      if (snapshot.statusMessage && snapshot.statusMessage !== lastStatus) {
        lastStatus = snapshot.statusMessage;
        const message = snapshot.statusMessage;
        updateActivity(requestId, (current) => ({
          ...current,
          steps: current.steps.map((step) => {
            if (message.includes("检索")) return step.id === "data" ? { ...step, status: "RUNNING", detail: message } : step;
            if (message.includes("生成")) return step.id === "model" ? { ...step, status: "RUNNING", detail: message } : step;
            return step.id === "route" ? { ...step, detail: message } : step;
          }),
        }));
      }
      const responseCompleted = snapshot.terminal && snapshot.phase !== "aborted";
      const visibleBlocks = snapshot.blocks;
      if (!snapshot.terminal && snapshot.eventCount > 0) {
        onInspectionActivity();
      }
      if (!snapshot.terminal && visibleBlocks.some((block) => block.data?.watchEndsAt)) {
        activeChatRoute.current = undefined;
      }
      const fallbackBody = responseCompleted && visibleBlocks.some((block) => !isExecutionBlock(block))
        ? snapshot.route?.clarificationQuestion || "本次查询结果已整理。" : "";
      const body = snapshot.presentation?.summary ?? (snapshot.text || fallbackBody);
      const streamError = snapshot.phase === "failed" ? snapshot.error : undefined;
      const hasParts = snapshot.parts.length > 0;
      if (!body && !streamError && !visibleBlocks.length && !snapshot.activity?.tools.length && !snapshot.activity?.thinking && !snapshot.activity?.knowledge && !hasParts) return;
      upsertMessage({
        id: assistantId,
        role: "assistant",
        content: body,
        streamError,
        presentation: snapshot.presentation,
        ...(hasParts ? { parts: snapshot.parts } : {}),
        activity: snapshot.activity,
        telemetry: snapshot.telemetry,
        startedAt: snapshot.startedAt,
        finishedAt: snapshot.finishedAt,
        uiBlocks: visibleBlocks,
        referenceImages: responseCompleted ? snapshot.referenceImages : [],
        referenceImageNotice: responseCompleted ? snapshot.referenceImageNotice : undefined,
        responseMode: presentation.mode,
        responseLabel: presentation.label,
        responseMeta: responseCompleted ? snapshot.responseMeta : undefined,
      });
      if (snapshot.terminal && !terminalApplied) {
        terminalApplied = true;
        const doneStatus = snapshot.doneStatus;
        updateActivity(requestId, (current) => ({
          ...current,
          status: current.status === "CANCELLED" || snapshot.phase === "failed" ? current.status === "CANCELLED" ? current.status : "FAILED" : "COMPLETED",
          steps: current.steps.map((step) => step.status === "FAILED" ? step
            : step.id === "data" && step.status === "PENDING" ? { ...step, status: "SKIPPED", detail: "本次问答没有返回额外数据卡片。" }
            : step.id === "model" ? {
              ...step,
              status: snapshot.text ? "COMPLETED" : "SKIPPED",
              detail: doneStatus === "RUN_CREATED" ? "本次请求转入 Agent 实时调查。" : snapshot.text ? "回答已完成。" : "没有生成可展示的回答。",
            } : step),
        }));
      }
    };

    const final = await startCopilotStream({
      requestId,
      request: {
        ...createCopilotRequest(content, context, useCopilotStore.getState().context),
        imageUrls: context.selectedImages.map((image) => image.url).filter((url): url is string => Boolean(url)),
      },
      onUpdate: updateFromSnapshot,
    });
    if (!isActive()) return final;
    updateFromSnapshot(final);
    if (final.clarification && routed) {
      const clarificationPresentation = responsePresentation(routed, context.selectedImages.length > 0);
      const responseMeta: CopilotResponseMetadata = {
        schemaVersion: 1,
        messageId: assistantId,
        responseType: clarificationPresentation.mode,
        content: final.clarification,
        cards: [],
        sources: [],
        suggestions: [],
        actions: [],
      };
      upsertMessage({ id: assistantId, role: "assistant", content: final.clarification, activity: final.activity, responseMode: clarificationPresentation.mode, responseLabel: clarificationPresentation.label, responseMeta });
    }
    if (final.agentRun && final.terminal && (final.doneStatus === "RUN_CREATED" || final.doneStatus === "COMPLETED")) {
      setContext({ agentRunId: final.agentRun.runId });
      setAgentProgress({
        runId: final.agentRun.runId,
        diagnosisId: final.agentRun.diagnosisId,
        farmName: streamContext.farmName,
        fieldName: streamContext.fieldName || "当前地块",
        crop: streamContext.crop,
      });
      setAgentProgressRunId(final.agentRun.runId);
    }
    return final;
  };

  const handleSend = async (prompt?: string) => {
    setStoppedRoute(undefined);
    setPendingAnalysis(false);
    const context = useAIContextStore.getState().context;
    const canonicalContext = toCopilotContext(context);
    const content = (prompt ?? useCopilotStore.getState().draft).trim();
    if (!content) return;
    if (voiceListening) speechRecognitionRef.current?.stop();

    const imageAttachments = context.selectedImages
      .filter((image) => Boolean(image.url))
      .map((image) => ({ id: image.id, name: image.name, url: image.url as string }));

    const asksToAnalyzeCurrentField = content.includes("分析当前地块") || content.includes("分析这个地块");
    if (asksToAnalyzeCurrentField && !canonicalContext.fieldId) {
      addMessage({ role: "user", content });
      addMessage({ role: "assistant", content: "请先选择需要分析的地块；农业 Agent 不会猜测分析对象。" });
      setDraft("");
      return;
    }

    setDiagnosisProposal(undefined);
    setDiagnosisPageGoal(undefined);
    setCommandBarResult(undefined);
    setRuntimeActivity(undefined);
    scrollToLatest();
    addMessage({ role: "user", content, ...(imageAttachments.length ? { imageAttachments } : {}) });
    setDraft("");
    if (sending) {
      setActivity((current) => current ? {
        ...current,
        status: "CANCELLED",
        steps: current.steps.map((step) => step.status === "RUNNING" ? { ...step, status: "SKIPPED", detail: "已被新的用户请求替代。" } : step),
      } : current);
    }
    setSending(true);
    abortActiveChat();
    requestSequence.current += 1;
    const requestId = `copilot-${Date.now()}-${requestSequence.current}`;
    const sequence = requestSequence.current;
    activeRequestId.current = requestId;
    let requestTimedOut = false;
    const onTimeout = () => {
      if (activeRequestId.current !== requestId) return;
      requestTimedOut = true;
      abortActiveChat();
    };
    const streamStartedAt = Date.now();
    const MAX_STREAM_DURATION_MS = 180_000;
    let requestTimeout = window.setTimeout(onTimeout, COPILOT_CHAT_TIMEOUT_MS);
    const renewInspectionTimeout = () => {
      window.clearTimeout(requestTimeout);
      const remaining = MAX_STREAM_DURATION_MS - (Date.now() - streamStartedAt);
      if (remaining <= 0) {
        onTimeout();
        return;
      }
      requestTimeout = window.setTimeout(onTimeout, Math.min(COPILOT_CHAT_TIMEOUT_MS, remaining));
    };
    setActivity({
      requestId,
      query: content,
      status: "RUNNING",
      startedAt: Date.now(),
      steps: [
        { id: "accepted", label: "接收请求", detail: "请求已进入农业 Agent 执行队列。", status: "COMPLETED" },
        { id: "route", label: "解析意图与上下文", detail: "正在读取当前农场、地块和页面上下文。", status: "RUNNING" },
        { id: "data", label: "调用真实数据工具", detail: "等待意图路由完成。", status: "PENDING" },
        { id: "model", label: "生成有证据的回答", detail: "将在真实工具结果返回后执行。", status: "PENDING" },
      ],
    });
    const isActive = () => activeRequestId.current === requestId && requestSequence.current === sequence;
    try {
      const streamed = await runStreamingChat(requestId, content, isActive, context, renewInspectionTimeout);
      if (requestTimedOut) throw new Error("Copilot 请求超时");
      if (!isActive() || streamed.phase === "aborted") return;
      // Only a transport with zero server events permits compatibility routing.
      if (streamed.phase !== "failed" || streamed.eventCount > 0) return;
      const routed = await withTimeout(routeCopilot(content, context, copilotContext), COPILOT_ROUTE_TIMEOUT_MS, "Copilot 路由超时，请重试。");
      if (!isActive()) return;
      handleMemoryMutation(requestId, routeMemoryMutation(routed));
      const routePresentation = responsePresentation(routed, imageAttachments.length > 0);
      if (shouldShowRouteAcknowledgement(routed)) {
        addMessage({ role: "assistant", content: formatRouteMessage(routed), responseMode: routePresentation.mode, responseLabel: routePresentation.label });
      }
      updateActivity(requestId, (current) => ({
        ...current,
        intent: routed.intent,
        steps: current.steps.map((step) => step.id === "route" ? { ...step, status: "COMPLETED", detail: `${routed.intent} · ${routed.resolutionStatus}${routed.traceId ? ` · trace ${routed.traceId.slice(0, 12)}` : ""}。` } : step.id === "data" ? { ...step, status: routed.resolutionStatus === "RESOLVED" ? "RUNNING" : "SKIPPED", detail: routed.resolutionStatus === "RESOLVED" ? "已开始读取真实业务数据。" : "未执行数据查询。" } : step),
      }));
      if (routed.intent === "DIAGNOSIS_REQUEST") {
        if (routed.resolutionStatus === "RESOLVED" && routed.capability === "DIAGNOSIS_CREATE") {
          const proposal = buildDiagnosisProposal(routed, context, content);
          if (proposal) {
            setDiagnosisProposal(proposal);
            // A diagnosis request is an explicit, read-only investigation command.
            // Start it in the drawer immediately instead of forcing a second page
            // and another confirmation click. Operations writes still require the
            // Agent approval boundary.
            void startDiagnosis(proposal);
          }
          else setDiagnosisPageGoal(content);
        } else {
          setDiagnosisPageGoal(content);
        }
      }
      if (routed.intent === "GENERAL_QA" && routed.resolutionStatus === "RESOLVED") {
        const contextEvidence = {
          source: "CopilotContext",
          farm: canonicalContext.farmName,
          field: canonicalContext.fieldName,
          crop: cropLabel(canonicalContext.crop),
          growthStage: growthStageDisplayName(canonicalContext.growthStage),
          weather: canonicalContext.weather ? {
            summary: canonicalContext.weather.summary,
            temperature: canonicalContext.weather.temperature,
            precipitation: canonicalContext.weather.precipitation,
            updatedAt: canonicalContext.weather.updatedAt,
          } : undefined,
          page: pageLabel,
        };
        updateActivityStep(requestId, "data", {
          status: "COMPLETED",
          label: "读取当前页面上下文",
          detail: "已读取统一 CopilotContext；无需启动复杂诊断任务。",
        });
        updateActivityStep(requestId, "model", {
          label: "快速模型回答",
          detail: "正在调用低成本问答模型；失败时自动切换到可用备用模型。",
        });
        startModelAnswer(requestId, content, routed, contextEvidence);
      }
      if (routed.intent === "PRIORITIES_QUERY" && routed.resolutionStatus === "RESOLVED") {
        setCommandBarLoading("PRIORITIES");
        try {
          const data = await withTimeout(loadCopilotPriorities(Number(routed.resolvedContext?.farmId ?? context.currentFarm.id)), COPILOT_COMMAND_TIMEOUT_MS, "优先事项查询超时");
          if (!isActive()) return;
          setCommandBarResult({ type: "PRIORITIES", data });
          updateActivityStep(requestId, "data", { status: "COMPLETED", detail: `已读取 Diagnosis、Operations 和农场上下文 · ${data.items.length} 项结果。` });
          startModelAnswer(requestId, content, routed, data);
        } catch (error: unknown) {
          if (!isActive()) return;
          setCommandBarResult({ type: "PRIORITIES", data: { status: "UNAVAILABLE", reason: error instanceof Error ? error.message : "优先事项数据暂不可用。", items: [], sources: { diagnoses: "UNAVAILABLE", operations: "UNAVAILABLE" } } });
          updateActivity(requestId, (current) => ({ ...current, status: "FAILED", steps: current.steps.map((step) => step.id === "data" ? { ...step, status: "FAILED", detail: error instanceof Error ? error.message : "真实数据工具不可用。" } : step) }));
        } finally {
          if (isActive()) setCommandBarLoading(undefined);
        }
      }
      if (routed.intent === "HISTORICAL_CASE_QUERY" && routed.resolutionStatus === "RESOLVED") {
        const imageUrls = context.selectedImages.map((image) => image.url).filter((url): url is string => Boolean(url));
        if (!imageUrls.length) {
          setCommandBarResult({ type: "HISTORICAL_CASES", data: { status: "IMAGE_REQUIRED", reason: "当前历史病例索引基于现场图片，需要先提供一张现场图片。", items: [] } });
          updateActivity(requestId, (current) => ({ ...current, status: "COMPLETED", steps: current.steps.map((step) => step.id === "data" ? { ...step, status: "SKIPPED", detail: "缺少现场图片，未执行历史病例检索。" } : step.id === "model" ? { ...step, status: "SKIPPED", detail: "没有可供模型总结的历史病例结果。" } : step) }));
        } else {
          setCommandBarLoading("HISTORICAL_CASES");
          try {
            const data = await withTimeout(searchHistoricalCases(imageUrls, 3), COPILOT_COMMAND_TIMEOUT_MS, "历史病例检索超时");
            if (!isActive()) return;
            setCommandBarResult({ type: "HISTORICAL_CASES", data });
            updateActivityStep(requestId, "data", { status: "COMPLETED", detail: `已检索历史病例索引 · ${data.items.length} 条结果。` });
            startModelAnswer(requestId, content, routed, data);
          } catch (error: unknown) {
            if (!isActive()) return;
            setCommandBarResult({ type: "HISTORICAL_CASES", data: { status: "UNAVAILABLE", reason: error instanceof Error ? error.message : "历史病例检索暂不可用。", items: [] } });
            updateActivity(requestId, (current) => ({ ...current, status: "FAILED", steps: current.steps.map((step) => step.id === "data" ? { ...step, status: "FAILED", detail: error instanceof Error ? error.message : "历史病例工具不可用。" } : step) }));
          } finally {
            if (isActive()) setCommandBarLoading(undefined);
          }
        }
      }
      if (routed.intent === "FARM_STATUS_QUERY" && routed.resolutionStatus === "RESOLVED") {
        setCommandBarLoading("FARM_STATUS");
        try {
          const data = await withTimeout(loadCopilotFarmStatus(Number(routed.resolvedContext?.farmId ?? context.currentFarm.id)), COPILOT_COMMAND_TIMEOUT_MS, "农场状态查询超时");
          if (!isActive()) return;
          setCommandBarResult({ type: "FARM_STATUS", data });
          updateActivityStep(requestId, "data", { status: "COMPLETED", detail: "已汇总地块、天气、历史诊断和农事任务。" });
          startModelAnswer(requestId, content, routed, data);
        } finally {
          if (isActive()) setCommandBarLoading(undefined);
        }
      }
      if (routed.intent === "FIELD_STATUS_QUERY" && routed.resolutionStatus === "RESOLVED") {
        const fieldId = routed.resolvedContext?.fieldId ?? context.currentField?.id;
        if (fieldId) {
          setCommandBarLoading("FIELD_STATUS");
          try {
            const data = await withTimeout(loadCopilotFieldStatus(Number(routed.resolvedContext?.farmId ?? context.currentFarm.id), fieldId), COPILOT_COMMAND_TIMEOUT_MS, "地块状态查询超时");
            if (!isActive()) return;
            setCommandBarResult({ type: "FIELD_STATUS", data });
          updateActivityStep(requestId, "data", { status: "COMPLETED", detail: `已读取地块、天气和近期诊断。` });
            startModelAnswer(requestId, content, routed, data);
          } finally {
            if (isActive()) setCommandBarLoading(undefined);
          }
        }
      }
      if (routed.intent === "KNOWLEDGE_QUERY" && routed.resolutionStatus === "RESOLVED") {
        try {
          const data = await withTimeout(searchCopilotKnowledge(normalizeKnowledgeQuery(content, canonicalContext.crop, canonicalContext.growthStage), 4), COPILOT_COMMAND_TIMEOUT_MS, "知识库查询超时");
          if (!isActive()) return;
          updateActivityStep(requestId, "data", { status: "COMPLETED", detail: `已完成知识库检索 · ${data.items.length} 条匹配片段。` });
          startModelAnswer(requestId, content, routed, data, { count: data.items.length, status: data.status });
        } finally {
          if (isActive()) setCommandBarLoading(undefined);
        }
      }
      if (routed.intent === "DIAGNOSIS_QUERY" && routed.resolutionStatus === "RESOLVED") {
        setCommandBarLoading("DIAGNOSIS");
        try {
          const data = await withTimeout(loadCopilotDiagnosis(Number(routed.resolvedContext?.farmId ?? context.currentFarm.id), routed.resolvedContext?.fieldId ?? context.currentField?.id, routed.resolvedContext?.diagnosisId), COPILOT_COMMAND_TIMEOUT_MS, "Diagnosis 查询超时");
          if (!isActive()) return;
          setCommandBarResult({ type: "DIAGNOSIS", data });
          updateActivityStep(requestId, "data", { status: "COMPLETED", detail: `已读取已保存诊断与证据。` });
          startModelAnswer(requestId, content, routed, data);
        } finally {
          if (isActive()) setCommandBarLoading(undefined);
        }
      }
      if (routed.intent === "ACTION_REQUEST" && routed.capability === "AGENT_START" && routed.resolutionStatus === "RESOLVED" && routed.resolvedContext?.diagnosisId && routed.resolvedContext.recommendationId && agentMode === "real") {
        const run = await createAgentRun(content, toAgentContext(context), "real", {
          diagnosisId: routed.resolvedContext.diagnosisId,
          recommendationId: routed.resolvedContext.recommendationId,
          intent: routed.intent,
        });
        navigate(`/analysis/${run.runId}`);
      }
      if (isActive()) {
        setActivity((current) => {
          if (!current || current.requestId !== requestId || current.status !== "RUNNING") return current;
          if (current.steps.some((step) => step.status === "RUNNING")) return current;
          return {
            ...current,
            status: "COMPLETED",
            steps: current.steps.map((step) => step.status === "PENDING" ? { ...step, status: "SKIPPED", detail: "本次请求不需要执行该阶段。" } : step),
          };
        });
      }
    } catch (error: unknown) {
      if (isActive()) {
        const message = requestTimedOut
          ? "长时间未收到 Agent 更新，本次请求已停止。"
          : error instanceof Error && error.name === "AbortError"
            ? "本次请求已停止。"
            : `农业 Agent 未能完成本次请求：${error instanceof Error ? error.message : "服务暂不可用"}。未执行任何农事写入。`;
        addMessage({ role: "assistant", content: message, responseMode: "SIMPLE", responseLabel: requestTimedOut ? "响应超时" : "服务状态" });
        updateActivity(requestId, (current) => ({ ...current, status: requestTimedOut ? "FAILED" : error instanceof Error && error.name === "AbortError" ? "CANCELLED" : "FAILED", steps: current.steps.map((step) => step.status === "RUNNING" ? { ...step, status: requestTimedOut ? "FAILED" : "SKIPPED", detail: message } : step) }));
      }
    } finally {
      window.clearTimeout(requestTimeout);
      if (activeChatRoute.current?.requestId === requestId) activeChatRoute.current = undefined;
      if (isActive()) {
        setSending(false);
        setPendingAnalysis(false);
      }
    }
  };

  const openDiagnosisPage = (goal: string, proposal?: DiagnosisProposal) => {
    const params = new URLSearchParams();
    if (proposal?.farmId || context.currentFarm.id > 0) params.set("farmId", String(proposal?.farmId ?? context.currentFarm.id));
    if (proposal?.fieldId || context.currentField?.id) params.set("fieldId", proposal?.fieldId ?? context.currentField?.id ?? "");
    params.set("goal", goal);
    close();
    navigate(`/diagnosis/new?${params.toString()}`);
  };

  const openCommandItem = (path: string) => {
    close();
    navigate(path);
  };

  const startDiagnosis = async (proposalInput?: DiagnosisProposal) => {
    const proposal = proposalInput ?? diagnosisProposal;
    if (!proposal || ["CREATING_DIAGNOSIS", "RUNNING_DIAGNOSIS", "CREATING_AGENT"].includes(proposal.status)) return;
    setDiagnosisProposal((current) => current ? { ...current, status: "CREATING_DIAGNOSIS", progressMessage: "正在创建后台诊断任务…", error: undefined } : current);
    let diagnosisId = proposal.diagnosisId;
    let recommendationId = proposal.recommendationId;
    try {
      if (!diagnosisId) {
        const job = await createDiagnosisJob({
          fieldId: proposal.fieldId,
          farmId: proposal.farmId,
          crop: proposal.crop,
          growthStage: proposal.growthStage,
          imageUrls: proposal.imageUrls,
          weather: weatherInput(context),
          query: proposal.goal,
          topK: 5,
          enabledModalities: ["camera", "weather", "historical_case", "knowledge", "soil", "spatial"],
        });
        activeDiagnosisJobId.current = job.jobId;
        setDiagnosisProposal((current) => current ? { ...current, jobId: job.jobId, status: "RUNNING_DIAGNOSIS", progressMessage: job.message || "正在汇集地块、天气与知识证据…" } : current);
        const completed = await pollDiagnosisJob(job.jobId, (next) => {
          setDiagnosisProposal((current) => current ? { ...current, jobId: next.jobId, status: "RUNNING_DIAGNOSIS", progressMessage: next.message || next.stage || "诊断正在后台运行…" } : current);
        }, 1500, { onError: (_error, count) => setDiagnosisProposal((current) => current ? { ...current, progressMessage: `连接暂时中断，正在自动重试（第 ${count} 次）…` } : current) });
        if (completed.status !== "COMPLETED" || !completed.result) {
          throw new DiagnosisApiError(completed.error || completed.message || "诊断任务未完成");
        }
        const response = completed.result;
        diagnosisId = response.diagnosisId;
        recommendationId = response.recommendations?.[0]?.id;
        if (!diagnosisId) throw new DiagnosisApiError("诊断服务未返回稳定 diagnosisId，已停止创建 Agent。");
        setContext({
          selectedDiagnosis: {
            id: diagnosisId,
            title: response.diagnosis.title,
            severity: response.diagnosis.risk_level,
            confidence: Math.round(response.diagnosis.confidence * 100),
            summary: response.diagnosis.summary,
          },
        });
        setDiagnosisProposal((current) => current ? { ...current, diagnosisId, recommendationId } : current);
        activeDiagnosisJobId.current = undefined;
      }
      setDiagnosisProposal((current) => current ? { ...current, status: "CREATING_AGENT", progressMessage: "Diagnosis 已保存，正在创建 Agent Run…" } : current);
      const run = await createAgentRun(proposal.goal, undefined, "real", { diagnosisId, recommendationId, intent: proposal.goal });
      addMessage({
        role: "assistant",
        content: `多模态 AI 调查已启动\n${proposal.fieldName} · ${cropLabel(proposal.crop) ?? "当前作物"}\n正在分析图片、地块和天气，并检索农业知识与历史案例。`,
        responseMode: "AGENT",
        responseLabel: proposal.imageUrls.length ? "多模态拍照诊断" : "多模态调查",
      });
      setContext({ agentRunId: run.runId });
      setDiagnosisProposal(undefined);
      setAgentProgress({ runId: run.runId, diagnosisId, farmName: proposal.farmName, fieldName: proposal.fieldName, crop: proposal.crop });
      setAgentProgressRunId(run.runId);
    } catch (error: unknown) {
      setDiagnosisProposal((current) => current ? { ...current, diagnosisId, status: "FAILED", error: diagnosisErrorMessage(error) } : current);
    }
  };

  const uploadCopilotImages = async (files: File[]) => {
    if (imageUploading) return;
    if (!files.length || files.some((file) => !file.type.startsWith("image/"))) {
      setImageUploadError("仅支持 JPG、PNG 等现场图片。");
      return;
    }
    if (files.some((file) => file.size > 10 * 1024 * 1024)) {
      setImageUploadError("单张图片不能超过 10MB。");
      return;
    }
    const availableSlots = 5 - context.selectedImages.length;
    if (availableSlots <= 0) {
      setImageUploadError("一次调查最多使用 5 张现场图片。");
      return;
    }
    const filesToUpload = files.slice(0, availableSlots);
    const sequence = conversationSequence.current;
    setImageUploading(true);
    setImageUploadError("");
    try {
      const urls = await uploadDiagnosisImages(filesToUpload, {
        farmId: canonicalContext.farmId > 0 ? canonicalContext.farmId : undefined,
        fieldId: canonicalContext.fieldId,
        pointId: canonicalContext.pointId,
        cameraId: context.selectedDevice?.id,
      });
      const latest = useAIContextStore.getState().context;
      if (sequence !== conversationSequence.current || latest.currentFarm.id !== context.currentFarm.id
        || latest.currentField?.id !== context.currentField?.id || latest.selectedDevice?.id !== context.selectedDevice?.id) return;
      const uploaded = urls.map((url, index) => ({ id: `copilot-image-${Date.now()}-${index}`, name: filesToUpload[index]?.name ?? `现场图片 ${index + 1}`, url }));
      setContext({ selectedImages: [...latest.selectedImages, ...uploaded].slice(0, 5) });
      setDiagnosisProposal((current) => current ? { ...current, imageUrls: [...current.imageUrls, ...urls].slice(0, 5) } : current);
    } catch (error: unknown) {
      if (sequence === conversationSequence.current) setImageUploadError(error instanceof Error ? error.message : "现场图片上传失败，请重试。");
    } finally {
      setImageUploading(false);
    }
  };

  const toggleVoiceInput = () => {
    if (typeof window === "undefined") return;
    const speechWindow = window as unknown as BrowserSpeechWindow;
    const recognitionConstructor = speechWindow.SpeechRecognition ?? speechWindow.webkitSpeechRecognition;
    if (!recognitionConstructor) {
      setVoiceError("当前浏览器不支持语音输入，请使用最新版 Chrome 或 Edge。");
      return;
    }

    let recognition = speechRecognitionRef.current;
    if (!recognition) {
      recognition = new recognitionConstructor();
      recognition.lang = "zh-CN";
      recognition.continuous = true;
      recognition.interimResults = true;
      recognition.onresult = (event) => {
        let transcript = "";
        for (let index = 0; index < event.results.length; index += 1) {
          transcript += event.results[index][0]?.transcript ?? "";
        }
        const spoken = transcript.trim();
        const prefix = speechBaseDraftRef.current.trim();
        setDraft(spoken ? `${prefix}${prefix ? " " : ""}${spoken}` : prefix);
      };
      recognition.onerror = (event) => {
        const messages: Record<string, string> = {
          "not-allowed": "麦克风权限未开启，请允许浏览器访问麦克风后重试。",
          "service-not-allowed": "浏览器语音服务不可用，请检查浏览器设置。",
          "audio-capture": "未检测到可用麦克风。",
          network: "语音识别服务连接失败，请检查网络后重试。",
          "no-speech": "没有检测到语音，请再试一次。",
        };
        if (event.error && event.error !== "aborted") setVoiceError(messages[event.error] ?? "语音输入失败，请重试。");
        setVoiceListening(false);
      };
      recognition.onend = () => setVoiceListening(false);
      speechRecognitionRef.current = recognition;
    }

    if (voiceListening) {
      recognition.stop();
      return;
    }

    speechBaseDraftRef.current = draft;
    setVoiceError("");
    try {
      recognition.start();
      setVoiceListening(true);
    } catch {
      setVoiceListening(false);
      setVoiceError("语音输入未能启动，请稍后重试。");
    }
  };

  const removeCopilotImage = (imageId: string) => {
    setContext({ selectedImages: context.selectedImages.filter((image) => image.id !== imageId) });
    setDiagnosisProposal((current) => current
      ? { ...current, imageUrls: current.imageUrls.filter((url) => !context.selectedImages.some((image) => image.id === imageId && image.url === url)) }
      : current);
  };

  function formatRouteMessage(result: CopilotRouteResult): string {
    if (result.intent === "MEMORY_WRITE_REQUEST" && result.resolutionStatus === "RESOLVED") return result.memoryStatus === "ACTIVE" ? "已记住这项偏好；它不会改变农业 Evidence、授权或人工审批。" : "这项长期偏好已处理。";
    if (result.intent === "MEMORY_FORGET_REQUEST" && result.resolutionStatus === "RESOLVED") return "已撤销这项长期偏好；后续新对话不会再加载它。";
    if (result.intent === "MEMORY_QUERY" && result.resolutionStatus === "RESOLVED") return result.relevantLongTermMemories?.length ? `当前账号可用的长期偏好：${result.relevantLongTermMemories.map((memory) => memory.displayText || `${memory.key}=${memory.value}`).join("；")}` : "当前上下文没有可用的长期偏好。";
    if (result.intent === "NAVIGATION_REQUEST" && result.resolutionStatus === "RESOLVED") {
      return detailRoute(result.safeRoute) ? "已准备安全的工作台入口，请确认后打开。" : "目标页面不在允许的范围内，未执行跳转。";
    }
    if (result.requiresClarification) return result.clarificationQuestion || "请明确要查询的对象或希望执行的动作。";
    if (result.resolutionStatus === "UNSUPPORTED") return result.clarificationQuestion || "当前请求不属于农业 Agent 支持范围。";
    if (result.resolutionStatus === "FORBIDDEN") return "当前账号无权访问该上下文，未继续处理。";
    if (result.resolutionStatus !== "RESOLVED") return result.clarificationQuestion || "当前上下文不可用，请重新选择对象。";
    const target = result.resolvedContext?.fieldId ? `地块 ${result.resolvedContext.fieldId}` : result.resolvedContext?.diagnosisId ? `诊断 ${result.resolvedContext.diagnosisId}` : "当前上下文";
    if (result.intent === "ACTION_REQUEST") return `${target} 已识别为 Agent 动作请求；下一步仍需经过 Evidence Sufficiency 和人工批准，不会直接创建 Operations 任务。`;
    if (result.intent === "DIAGNOSIS_REQUEST") return result.resolutionStatus === "RESOLVED"
      ? `${target} 已确认，正在启动多模态 AI 调查。你可以留在这里查看每一步和最终证据。`
      : `${target} 需要先确认分析地块。`;
    if (result.intent === "GENERAL_QA") return "我已读取当前页面上下文，正在用快速问答模型直接回答；复杂诊断仍会转交农业 Agent。";
    if (result.intent === "PRIORITIES_QUERY") return "我会读取当前农场真实的诊断与 Operations 数据，整理今天最需要处理的事项。";
    if (result.intent === "HISTORICAL_CASE_QUERY") return "我会使用当前现场图片检索专家确认的历史病例；没有图片时不会生成文本猜测。";
    if (result.intent === "FARM_STATUS_QUERY") return "我会读取当前农场的真实地块、天气、诊断和 Operations 上下文。";
    if (result.intent === "FIELD_STATUS_QUERY") return "我会读取当前地块的真实上下文、天气和近期农情记录。";
    if (result.intent === "KNOWLEDGE_QUERY") return "我会检索当前农业知识库，并把匹配到的知识来源和证据一起展示。";
    if (result.intent === "DIAGNOSIS_QUERY") return "我会读取最近一次已保存的 Diagnosis 及其 Evidence，不在聊天窗口临时生成诊断。";
    return `已识别为 ${result.intent}，路由到 ${result.capability}（${target}）。`;
  }

  function openAgentWorkspace(progress: CopilotAgentProgress) {
    close();
    const suffix = progress.diagnosisId ? `?diagnosisId=${encodeURIComponent(progress.diagnosisId)}` : "";
    navigate(`/analysis/${encodeURIComponent(progress.runId)}${suffix}`);
  }

  const approveWorkOrder = async (item: ApprovalWorkOrderItem, edited: EditableApprovalParams): Promise<AgentRun | undefined> => {
    try {
      const next = await approveAgentAction(item.runId, item.actionId, edited);
      setAgentProgress((current) => current ? { ...current, run: next, error: undefined } : current);
      setAgentStreamNonce((value) => value + 1);
      return next;
    } catch (error: unknown) {
      setAgentProgress((current) => current ? { ...current, error: error instanceof Error ? error.message : "审批操作失败，请重试。" } : current);
      throw error;
    }
  };

  const rejectWorkOrder = async (item: ApprovalWorkOrderItem): Promise<void> => {
    try {
      const next = await rejectAgentAction(item.runId, item.actionId);
      setAgentProgress((current) => current ? { ...current, run: next, error: undefined } : current);
      setAgentStreamNonce((value) => value + 1);
    } catch (error: unknown) {
      setAgentProgress((current) => current ? { ...current, error: error instanceof Error ? error.message : "审批操作失败，请重试。" } : current);
      throw error;
    }
  };

  const createTaskDraft = async (request: { fieldId: string; title: string; detail: string; scheduledFor?: string }) => {
    if (draftingTask) return;
    const fieldId = request.fieldId.trim();
    const title = request.title.trim();
    const detail = request.detail.trim();
    const scheduledFor = request.scheduledFor?.trim() || undefined;
    if (!fieldId || !title || !detail || title.length > 120 || detail.length > 1_200
      || (scheduledFor !== undefined && !/^\d{4}-\d{2}-\d{2}$/u.test(scheduledFor))) {
      setContextToast("任务草稿缺少有效地块、标题、说明或日期。");
      return;
    }
    setDraftingTask(true);
    try {
      const run = await req.post<Record<string, string>, AgentRun>(
        "/api/copilot/task-drafts",
        { fieldId, title, detail, ...(scheduledFor ? { scheduledFor } : {}) },
        { Authorization: `Bearer ${permanence.token.useToken()}` },
      );
      if (!run?.runId) throw new Error("任务草稿未返回 Agent Run。");
      const current = useAIContextStore.getState().context;
      setAgentProgress({
        runId: run.runId,
        farmName: current.currentFarm.name,
        fieldName: current.currentField?.name || fieldId,
        crop: current.currentCrop?.name,
        run,
      });
      setAgentProgressRunId(run.runId);
      setContext({ agentRunId: run.runId });
      setContextToast("任务草稿已创建，等待你确认后才会执行。");
    } catch (error: unknown) {
      setContextToast(error instanceof Error ? error.message : "任务草稿创建失败，请稍后重试。");
    } finally {
      setDraftingTask(false);
    }
  };

  const continueStoppedRun = async () => {
    if (!stoppedRoute || sending) return;
    const route = stoppedRoute;
    const requestId = "copilot-continue-" + Date.now() + "-" + ++requestSequence.current;
    activeRequestId.current = requestId;
    activeChatRoute.current = { ...route, requestId };
    setStoppedRoute(undefined);
    scrollToLatest();
    setSending(true);
    try {
      const snapshot = await startCopilotStream({
        requestId,
        continuation: route,
        onUpdate: (snapshot) => {
          if (activeRequestId.current !== requestId) return;
          handleSnapshotMemory(snapshot);
          const blocks = snapshot.blocks;
          if (snapshot.text || snapshot.parts.length || snapshot.error || blocks.length || snapshot.activity) {
            upsertMessage({
              id: "copilot-stream-" + requestId,
              role: "assistant",
              content: snapshot.text || snapshot.error || "",
              presentation: snapshot.presentation,
              uiBlocks: blocks,
              activity: snapshot.activity,
              parts: snapshot.parts,
            });
          }
        },
      });
      if (activeRequestId.current === requestId && snapshot.phase === "failed") setStoppedRoute(route);
    } finally {
      if (activeRequestId.current === requestId) {
        activeRequestId.current = undefined;
        activeChatRoute.current = undefined;
        setSending(false);
        setQueuedInputs([]);
      }
    }
  };

  const submitQueuedInput = async (
    mode: "followUp" | "steer" = "followUp",
    overrideMessage?: string,
    existingId?: string,
  ) => {
    const route = activeChatRoute.current;
    const message = (overrideMessage ?? useCopilotStore.getState().draft).trim();
    if (!route || !message || queueing) return;
    const itemId = existingId ?? `q-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
    setQueueing(true);
    setQueueNotice("");
    if (!overrideMessage && useCopilotStore.getState().draft.trim() === message) setDraft("");
    setQueuedInputs((prev) => {
      if (existingId) {
        return prev.map((item) => (item.id === existingId ? { ...item, mode, status: mode === "steer" ? "steered" : "queued" } : item));
      }
      return [...prev, { id: itemId, message, mode, status: mode === "steer" ? "steered" : "queued" }];
    });
    try {
      const accepted = await enqueue(route, message, mode);
      if (getCopilotConversationId() !== route.conversationId) return;
      if (accepted) {
        if (mode === "steer") {
          setQueuedInputs((prev) => prev.filter((item) => item.id !== itemId));
        } else {
          setQueuedInputs((prev) => prev.map((item) => (item.id === itemId ? { ...item, mode, status: "queued" } : item)));
        }
      } else {
        setQueuedInputs((prev) => prev.map((item) => (item.id === itemId ? { ...item, status: "failed" } : item)));
      }
    } catch {
      if (getCopilotConversationId() === route.conversationId) {
        setQueuedInputs((prev) => prev.map((item) => (item.id === itemId ? { ...item, status: "failed" } : item)));
      }
    } finally { setQueueing(false); }
  };

  const cancelCopilotRequest = (notifyUser = true) => {
    if (!sending) return;
    const assistantId = `copilot-stream-${activeRequestId.current}`;
    const assistant = useCopilotStore.getState().messages.find((message) => message.id === assistantId);
    if (assistant?.uiBlocks?.some((block) => block.data?.watchEndsAt && block.status === "loading")) {
      const stopWatch = (block: AgentUiBlock): AgentUiBlock => block.data?.watchEndsAt
        ? { ...block, status: "completed", summary: "实时观测已停止" } : block;
      upsertMessage({
        ...assistant,
        uiBlocks: assistant.uiBlocks.map(stopWatch),
        parts: assistant.parts?.map((part) => part.type === "ui_block" ? { ...part, block: stopWatch(part.block) } : part),
      });
    }
    setPendingAnalysis(false);
    requestSequence.current += 1;
    activeRequestId.current = undefined;
    if (notifyUser && activeChatRoute.current) setStoppedRoute(activeChatRoute.current);
    abortActiveChat();
    const currentRun = agentProgress?.run;
    if (currentRun && ["CREATED", "PLANNING", "RUNNING"].includes(currentRun.status)) {
      void cancelAgentRun(currentRun.runId).then((run) => setAgentProgress((current) => current ? { ...current, run } : current)).catch(() => undefined);
    }
    setSending(false);
    setCommandBarLoading(undefined);
    setActivity((current) => current ? {
      ...current,
      status: "CANCELLED",
      steps: current.steps.map((step) => step.status === "RUNNING" ? { ...step, status: "SKIPPED", detail: "已由用户停止；未执行写入操作。" } : step),
    } : current);
    if (notifyUser) {
      addMessage({
        role: "assistant",
        content: "已停止生成。本次请求不会继续执行，也没有触发农事写入。",
        responseMode: "SIMPLE",
        responseLabel: "已停止",
      });
    }
  };

  function renderAgentProgress() {
    if (!agentProgress) return null;
    const run = agentProgress.run;
    const diagnosis = run?.context.diagnosis ?? {};
    const severity = typeof diagnosis.severity === "string" ? diagnosis.severity : undefined;
    const steps = run?.steps ?? [];
    const isComplete = run?.status === "COMPLETED";
    const evidence = run?.evidence ?? [];
    const actions = run?.actions ?? [];
    const pendingActions = actions.filter((action) => action.approvalState === "REQUIRED");
    const diagnosisSummary = typeof diagnosis.summary === "string" ? diagnosis.summary : undefined;
    const modalities = Array.from(new Set(evidence.map((item) => evidenceModalityLabel(item.modality))));
    return <Card className="farmap-copilot__agent-progress" size="small" title={<Flex align="center" justify="space-between" gap={8}><span>多模态农业 Agent</span><Tag color={isComplete ? "green" : run?.status === "FAILED" ? "red" : "blue"}>{agentStatusLabel(run?.status)}</Tag></Flex>}>
      <Flex wrap gap={6}>
        <Tag color="green">{agentProgress.farmName}</Tag>
        <Tag color="blue">{agentProgress.fieldName}</Tag>
        {agentProgress.crop && <Tag>{cropLabel(agentProgress.crop)}</Tag>}
        {context.selectedImages.length > 0 && <Tag color="purple">现场图像 {context.selectedImages.length} 张</Tag>}
      </Flex>
      <div className="farmap-copilot__agent-phase-title">Agent 实时执行</div>
      <div className="farmap-copilot__agent-progress-list">
        {steps.length ? steps.map((step) => <div className={`farmap-copilot__agent-progress-row farmap-copilot__agent-progress-row--${step.status.toLowerCase()}`} key={step.id}>
          <span>{agentStepGlyph(step.status)}</span><b>{step.title}</b><small>{step.status === "RUNNING" ? "进行中" : step.status === "COMPLETED" ? "已完成" : step.status === "FAILED" ? "失败" : "等待中"}</small>
        </div>) : <div className="farmap-copilot__agent-progress-row farmap-copilot__agent-progress-row--running"><span>●</span><b>Agent Run</b><small>已创建，正在同步执行步骤</small></div>}
      </div>
      {isComplete && <Flex wrap gap={8} className="farmap-copilot__agent-summary">
        {severity && <Tag color={severity === "high" ? "red" : severity === "medium" ? "orange" : "green"}>风险等级 · {severity.toUpperCase()}</Tag>}
        <Tag>证据 · {evidence.length} 条</Tag>
        <Tag>建议 · {actions.length} 项</Tag>
      </Flex>}
      {isComplete && diagnosisSummary && <div className="farmap-copilot__agent-finding"><b>Agent 结论</b><span>{diagnosisSummary}</span></div>}
      {isComplete && modalities.length > 0 && <div className="farmap-copilot__agent-modalities"><b>本次实际使用</b><Flex wrap gap={6}>{modalities.map((item) => <Tag key={item}>{item}</Tag>)}</Flex></div>}
      {isComplete && evidence.length > 0 && <div className="farmap-copilot__agent-evidence"><b>多模态 RAG 命中</b>{evidence.slice(0, 4).map((item) => <div key={item.id}><span>{evidenceModalityLabel(item.modality)}</span><div><strong>{item.title}</strong><small>{item.summary}{item.score !== undefined ? ` · 相关度 ${Math.round(item.score * 100)}%` : ""}</small></div></div>)}</div>}
      {isComplete && actions.length > 0 && <div className="farmap-copilot__agent-action"><b>建议下一步</b><span>{actions[0].title}</span><small>{actions[0].detail}</small></div>}
      {run && pendingActions.length > 0 && (
        <InlineEditableApprovalCard
          items={approvalItemsFromAgentRun(run)}
          onApprove={approveWorkOrder}
          onReject={rejectWorkOrder}
        />
      )}
      {agentProgress.error && <Alert className="farmap-copilot__agent-progress-error" type="warning" showIcon title="Agent 状态同步暂不可用" description={agentProgress.error} />}
      <Button type={isComplete ? "primary" : "default"} block className="farmap-copilot__agent-progress-action" onClick={() => openAgentWorkspace(agentProgress)}>
        {isComplete ? "展开完整证据与模型信息" : "打开完整调查台（可选）"}
      </Button>
    </Card>;
   }
   const drawerTitle =
        <div className="farmap-copilot__header">
          <div className="farmap-copilot__header-identity">
            <span className="farmap-copilot__header-mark"><RobotOutlined /></span>
            <span>
              <b>FarMap 多模态农业 Agent</b>
              <small><i />在线 · 专业农艺师</small>
            </span>
          </div>
          <div className="fm-toolbar-actions">
            <div className="fm-theme-switch" role="group" aria-label="界面主题切换">
              <button
                type="button"
                className={`fm-theme-switch__btn${themeMode === "light" ? " is-active" : ""}`}
                onClick={() => setThemeMode("light")}
                aria-pressed={themeMode === "light"}
                title="浅色模式（开灯）"
              >
                <Sun size={13} aria-hidden="true" />
                <span>开灯</span>
              </button>
              <button
                type="button"
                className={`fm-theme-switch__btn${themeMode === "dark" ? " is-active" : ""}`}
                onClick={() => setThemeMode("dark")}
                aria-pressed={themeMode === "dark"}
                title="深色模式（关灯）"
              >
                <Moon size={13} aria-hidden="true" />
                <span>关灯</span>
              </button>
              <button
                type="button"
                className={`fm-theme-switch__btn${themeMode === "system" ? " is-active" : ""}`}
                onClick={() => setThemeMode("system")}
                aria-pressed={themeMode === "system"}
                title="跟随系统主题"
              >
                <Monitor size={13} aria-hidden="true" />
                <span>跟随系统</span>
              </button>
            </div>
            <button
              type="button"
              className={`fm-pill-btn${conversationHistoryOpen && drawerInitialTab === "history" ? " is-active" : ""}`}
              onClick={() => {
                setDrawerInitialTab("history");
                const next = !(conversationHistoryOpen && drawerInitialTab === "history");
                setConversationHistoryOpen(next);
                if (next) void refreshConversationHistory();
              }}
              aria-expanded={conversationHistoryOpen && drawerInitialTab === "history"}
              aria-label="查看历史会话"
              title="历史对话"
            >
              <History size={14} aria-hidden="true" />
              <span>历史</span>
            </button>
            <button
              type="button"
              className={`fm-pill-btn${conversationHistoryOpen && drawerInitialTab === "memory" ? " is-active" : ""}`}
              onClick={() => {
                setDrawerInitialTab("memory");
                setConversationHistoryOpen((prev) => !(prev && drawerInitialTab === "memory"));
              }}
              aria-expanded={conversationHistoryOpen && drawerInitialTab === "memory"}
              aria-label="管理果园记忆"
              title="果园长期记忆"
            >
              <BookMarked size={14} aria-hidden="true" />
              <span>记忆</span>
              {pendingProposals.length > 0 ? (
                <span className="fm-pill-badge fm-pill-badge--pending" title={`${pendingProposals.length} 条待确认提议`}>
                  {pendingProposals.length}
                </span>
              ) : memories.length > 0 ? (
                <span className="fm-pill-badge">{memories.length}</span>
              ) : null}
            </button>
            <button
              type="button"
              className="fm-pill-btn fm-pill-btn--primary"
              onClick={() => void startNewConversation()}
              aria-label="新建农业 Agent 对话"
            >
              <Plus size={14} aria-hidden="true" />
              <span>新对话</span>
            </button>
          </div>
        </div>
      ;
  const activeAssistantId = sending && activeRequestId.current ? `copilot-stream-${activeRequestId.current}` : undefined;
  const selectedEvidence = useMemo(() => {
    if (!evidenceDrawer) return undefined;
    const message = messages.find((item) => item.id === evidenceDrawer.messageId);
    return message ? messagePartCitations(message.parts ?? []).get(evidenceDrawer.evidenceId) : undefined;
  }, [evidenceDrawer, messages]);
  const preparationLabel = activity?.requestId === activeRequestId.current
    ? activity?.steps.find((step) => step.status === "RUNNING")?.detail
    : undefined;
  const workspaceBody = (
    <>
      <div ref={messagesContainerRef} className="farmap-copilot__transcript" aria-label="对话消息" tabIndex={0} onScroll={trackMessageScroll}>
      <section className={`farmap-copilot__context-header ${hasConversation ? "is-session" : "is-pre-session"} ${contextHeaderExpanded ? "is-expanded" : ""} ${conversationHistoryOpen ? "is-history-open" : ""}`} aria-label="当前农业上下文">
        <button
          type="button"
          className="farmap-copilot__context-bar"
          onClick={() => hasConversation && setContextHeaderExpanded((current) => !current)}
          aria-expanded={!hasConversation || contextHeaderExpanded}
          aria-controls="farmap-copilot-context-details"
        >
          <span className="farmap-copilot__context-bar-main">
            <small>{hasConversation ? "当前地块" : "当前正在服务"}</small>
            <strong>{compactContextLabel}</strong>
          </span>
          <span className="farmap-copilot__context-bar-side">
            {!hasConversation && <Tag color="green">{growthStageDisplayName(canonicalContext.growthStage) || "等待选择作物"}</Tag>}
            {hasConversation && (contextHeaderExpanded ? <UpOutlined /> : <DownOutlined />)}
          </span>
        </button>

        {(!hasConversation || contextHeaderExpanded) && (
          <div id="farmap-copilot-context-details" className="farmap-copilot__context-details">
            <div className="farmap-copilot__context-details-heading">
              <div>
                <Text strong>当前分析对象</Text>
                <span>{[canonicalContext.farmId > 0 ? canonicalContext.farmName : "未选择农场", canonicalContext.fieldName || "未选择地块"].filter(Boolean).join(" · ")}</span>
              </div>
              <Flex wrap gap={5}>
                <Tag color="purple">{pageLabel}</Tag>
                {canonicalContext.weather && <Tag>{canonicalContext.weather.summary} · {canonicalContext.weather.temperature}</Tag>}
              </Flex>
            </div>
            <div className="farmap-copilot__context-grid">
              <div className="farmap-copilot__context-cell"><span>农场</span><b>{canonicalContext.farmId > 0 ? canonicalContext.farmName : "未选择"}</b></div>
              <div className="farmap-copilot__context-cell"><span>地块</span><b>{canonicalContext.fieldName || "未选择"}</b></div>
              <div className="farmap-copilot__context-cell"><span>地图点</span><b>{canonicalContext.pointId || "未选择"}</b></div>
              <div className="farmap-copilot__context-cell"><span>摄像头</span><b>{context.selectedDevice?.name || "未选择"}</b></div>
              <div className="farmap-copilot__context-cell"><span>生育期</span><b>{growthStageDisplayName(canonicalContext.growthStage) || "—"}</b></div>
              <div className="farmap-copilot__context-cell"><span>现场图片</span><b>{context.selectedImages.length ? `${context.selectedImages.length} 张` : "未添加"}</b></div>
            </div>
          </div>
        )}
        {contextToast && <div className="farmap-copilot__context-toast" role="status" aria-live="polite">{contextToast}</div>}
      </section>

      <HistoryAndMemoryDrawer
        open={conversationHistoryOpen}
        initialTab={drawerInitialTab}
        onClose={() => setConversationHistoryOpen(false)}
        conversations={conversationHistory}
        conversationsLoading={conversationHistoryLoading}
        conversationsError={conversationHistoryError}
        currentConversationId={getCopilotConversationId()}
        switchingConversationId={switchingConversationId}
        onRefreshConversations={() => void refreshConversationHistory()}
        onSelectConversation={(id) => void restoreConversation(id)}
        onStartNewConversation={() => void startNewConversation()}
        onRenameConversation={async (id, title) => {
          await renameCopilotConversation(id, title);
          setConversationHistory((prev) => prev.map((c) => (c.conversationId === id ? { ...c, title } : c)));
        }}
        onTogglePinConversation={async (id, pinned) => {
          await pinCopilotConversation(id, pinned);
          setConversationHistory((prev) => {
            const updated = prev.map((c) => (c.conversationId === id ? { ...c, pinned } : c));
            return [...updated].sort((a, b) => Number(Boolean(b.pinned)) - Number(Boolean(a.pinned)));
          });
        }}
        onDeleteConversation={async (id) => {
          await deleteCopilotConversation(id);
          setConversationHistory((prev) => prev.filter((c) => c.conversationId !== id));
          if (getCopilotConversationId() === id) {
            void startNewConversation();
          }
        }}
        memories={memories}
        memoriesLoading={memoryLoading}
        pendingProposals={pendingProposals}
        onConfirmProposal={async (proposalId, editedValue) => {
          await confirmMemoryProposal(proposalId, editedValue);
          setPendingProposals((current) => current.filter((item) => item.proposalId !== proposalId));
          if (typeof window !== "undefined") {
            window.dispatchEvent(new CustomEvent("farmap:memory-updated"));
          } else {
            setMemoryRevision((value) => value + 1);
          }
        }}
        onIgnoreProposal={async (proposalId) => {
          await ignoreMemoryProposal(proposalId);
          setPendingProposals((current) => current.filter((item) => item.proposalId !== proposalId));
          if (typeof window !== "undefined") {
            window.dispatchEvent(new CustomEvent("farmap:memory-updated"));
          } else {
            setMemoryRevision((value) => value + 1);
          }
        }}
        onRevokeMemory={async (memoryId) => {
          await revokeCopilotMemory(memoryId);
          setMemories((current) => current.filter((item) => item.memoryId !== memoryId));
        }}
        onQuickAddMemoryPrompt={(prompt) => setDraft(prompt)}
        farms={userFarms}
        formatUpdatedAt={formatConversationUpdatedAt}
      />

      {!conversationHistoryOpen && (
        <div className="farmap-copilot__tools-row">
          {hasConversation && (
            <div className="farmap-copilot__quick-actions-toggle">
              <Button
                type="text"
                size="small"
                icon={<AppstoreOutlined />}
                onClick={() => setQuickActionsOpen((current) => !current)}
                aria-expanded={quickActionsOpen}
                aria-controls="farmap-copilot-workbench-tabs"
              >
                {quickActionsOpen ? "收起快捷入口" : "打开快捷入口"}
              </Button>
            </div>
          )}

          {(!hasConversation || quickActionsOpen) && (
            <div id="farmap-copilot-workbench-tabs" className="farmap-copilot__workbench-tabs" role="tablist" aria-label="农业 Agent 工作方式">
              {workbenchModes.map((item) => (
                <Button
                  key={item.key}
                  type="text"
                  role="tab"
                  aria-selected={workbenchMode === item.key}
                  className={workbenchMode === item.key ? "is-active" : ""}
                  icon={item.icon}
                  onClick={() => setWorkbenchMode(item.key)}
                >
                  {item.label}
                </Button>
              ))}
            </div>
          )}
        </div>
      )}

      {(copilotContext || memories.length > 0) && <details className="farmap-copilot__secondary-context">
        <summary>对话上下文与长期记忆 <Tag>{memories.length} 条偏好</Tag></summary>
      {copilotContext && (
        <div className="farmap-copilot__discussion">
          <Flex align="center" justify="space-between" gap={8}>
            <Text strong>当前讨论</Text>
            <Tag color="green">{getOverviewCopilotContextLabel(copilotContext.contextType)}</Tag>
          </Flex>
          <b className="farmap-copilot__discussion-title">{copilotContext.title}</b>
          {copilotContext.field && <span className="farmap-copilot__discussion-line">{copilotContext.field.name}{copilotContext.field.crop ? ` · ${copilotContext.field.crop}` : ""}{copilotContext.field.area !== undefined ? ` · ${copilotContext.field.area} ha` : ""}</span>}
          {copilotContext.risk && <span className="farmap-copilot__discussion-line">关联风险 · {copilotContext.risk.title}{copilotContext.risk.confidenceLabel ? ` · ${copilotContext.risk.confidenceLabel}` : ""}</span>}
          {copilotContext.diagnosis && <span className="farmap-copilot__discussion-line">诊断 · {copilotContext.diagnosis.title}{copilotContext.diagnosis.confidence !== undefined ? ` · ${copilotContext.diagnosis.confidence}% 诊断置信度` : ""}</span>}
          {copilotContext.recommendation && <span className="farmap-copilot__discussion-line">建议动作 · {copilotContext.recommendation.recommendedAction ?? copilotContext.recommendation.title}</span>}
          {copilotContext.operation && <span className="farmap-copilot__discussion-line">任务状态 · {copilotContext.operation.status} · 来源 {copilotContext.operation.source ?? "未关联"}</span>}
          {copilotContext.agent && <span className="farmap-copilot__discussion-line">分析进度 · {copilotContext.agent.status}{copilotContext.agent.approvalState ? ` · ${copilotContext.agent.approvalState}` : ""}</span>}
          {copilotContext.agent?.finding && <span className="farmap-copilot__discussion-line">当前发现 · {copilotContext.agent.finding}</span>}
          {copilotContext.agent?.proposedAction && <span className="farmap-copilot__discussion-line">行动提案 · {copilotContext.agent.proposedAction}</span>}
          <span className="farmap-copilot__discussion-evidence">证据 · {copilotContext.evidence.labels.length ? copilotContext.evidence.labels.join(" · ") : "来源暂不可用"}{copilotContext.evidence.count !== undefined ? ` · ${copilotContext.evidence.count} 条` : ""}{copilotContext.evidence.historyUnavailable ? " · 历史案例暂不可用" : ""}</span>
          {copilotContext.freshness?.updatedAt && <span className="farmap-copilot__discussion-freshness">{copilotContext.mode === "DEMO" ? "演示上下文" : copilotContext.freshness.stale ? "数据更新时间较旧" : "数据更新时间"} · {copilotContext.freshness.updatedAt}</span>}
        </div>
      )}

      <div className="farmap-copilot__memory">
        <Flex align="center" justify="space-between" gap={8}>
          <Text strong>长期记忆</Text>
          <Tag>{memoryLoading ? "读取中…" : `${memories.length} 条有效偏好`}</Tag>
        </Flex>
        {memories.length === 0 ? (
          <Text type="secondary">你可以说“记住我更关注低农药风险”，后续对话会使用这项偏好，也可以随时撤销。</Text>
        ) : (
          <Flex vertical gap={6} className="farmap-copilot__memory-list">
            {memories.slice(0, 4).map((memory) => (
              <div className="farmap-copilot__memory-row" key={memory.memoryId}>
                <span>{memory.displayText || `${memory.key}：${memory.value}`}</span>
                <Button type="link" size="small" onClick={() => void revokeCopilotMemory(memory.memoryId).then(() => setMemories((current) => current.filter((item) => item.memoryId !== memory.memoryId))).catch(() => undefined)}>撤销</Button>
              </div>
            ))}
          </Flex>
        )}
      </div>
      </details>}

      {diagnosisProposal && (
        <Card className="farmap-copilot__diagnosis-proposal" size="small" title="多模态调查正在准备">
          <Flex wrap gap={6}>
            <Tag color="green">{diagnosisProposal.farmName}</Tag>
            <Tag color="blue">{diagnosisProposal.fieldName}</Tag>
            {diagnosisProposal.crop && <Tag>{cropLabel(diagnosisProposal.crop)}</Tag>}
          </Flex>
          <Text className="farmap-copilot__diagnosis-goal">调查目标：{diagnosisProposal.goal}</Text>
          <div className="farmap-copilot__diagnosis-sources">
            <Text type="secondary">可用数据</Text>
            <span>✓ 地块</span>
            <span>{context.currentWeather ? "✓" : "○"} 天气</span>
            <span>✓ 历史农情</span>
            <span>● 农业知识检索</span>
            <span>● 历史案例检索</span>
          </div>
          <Text type="secondary">现场图片：{diagnosisProposal.imageUrls.length ? `已附带 ${diagnosisProposal.imageUrls.length} 张` : "未提供"}</Text>
          {diagnosisProposal.error && <Alert className="farmap-copilot__diagnosis-error" type="error" showIcon title={diagnosisProposal.diagnosisId ? "Diagnosis 已保存，但 Agent 尚未创建" : "AI 调查未完成"} description={diagnosisProposal.error} />}
          {diagnosisProposal.progressMessage && !diagnosisProposal.error && (
            <Alert type="info" showIcon title={diagnosisProposal.progressMessage} description="任务在后台继续运行，可以关闭 Agent 面板或浏览其他页面。" />
          )}
          <Flex wrap gap={8} className="farmap-copilot__diagnosis-actions">
            <Button type="primary" loading={["CREATING_DIAGNOSIS", "RUNNING_DIAGNOSIS", "CREATING_AGENT"].includes(diagnosisProposal.status)} onClick={() => void startDiagnosis()}>
              {diagnosisProposal.diagnosisId ? "重试创建 Agent" : "立即开始"}
            </Button>
            <Button disabled={["CREATING_DIAGNOSIS", "RUNNING_DIAGNOSIS", "CREATING_AGENT"].includes(diagnosisProposal.status)} onClick={() => openDiagnosisPage(diagnosisProposal.goal, diagnosisProposal)}>
              添加图片 / 高级设置
            </Button>
          </Flex>
        </Card>
      )}

      {diagnosisPageGoal && !diagnosisProposal && (
        <Card className="farmap-copilot__diagnosis-proposal" size="small" title="需要确认分析对象">
          <Text type="secondary">农业 Agent 没有拿到可确认的地块上下文，请先在高级设置中选择地块。</Text>
          <Button className="farmap-copilot__diagnosis-actions" onClick={() => openDiagnosisPage(diagnosisPageGoal)}>打开高级调查设置</Button>
        </Card>
      )}

       {variant !== "workspace" && <Divider />}

      <CopilotMessageStream
        messages={messages}
        variant={variant}
        sending={sending}
        activeAssistantId={activeAssistantId}
        preparationLabel={preparationLabel}
        busy={sending}
        onPrompt={(prompt) => void handleSend(prompt)}
        onDraftTask={(payload) => void createTaskDraft(payload)}
        onOpenEvidence={(messageId, evidenceId) => setEvidenceDrawer({ messageId, evidenceId })}
        onOpenAnalysis={(runId, farmId, fieldId) => {
          const current = useAIContextStore.getState().context.currentFarm.id;
          if (current > 0 && (farmId === undefined || farmId === current)) {
            useCopilotStore.getState().openAnalysis({ runId, farmId: current, fieldId });
            setChatCollapsed(false);
          } else setContextToast("请切换到报告所属农场后再打开。");
        }}
        onSelectField={(message, fieldId) => {
          const field = message.uiBlocks?.flatMap((block) => block.data?.fields ?? []).find((item) => item.id === "fieldId")?.options?.find((option) => option.value === fieldId);
          setContext({ currentField: { id: fieldId, name: field?.label ?? fieldId, area: 0, crop: "" }, currentCrop: undefined, currentPhenology: undefined, selectedDevice: undefined, selectedDiagnosis: undefined, agentRunId: undefined, taskId: undefined });
          useCopilotStore.getState().setContext(undefined);
        }}
        onOpenDetail={navigate}
        onSetDraft={setDraft}
      />

      {(runtimeActivity?.pendingInputs?.length ?? 0) > 0 && <details className="farmap-copilot-workspace__activity">
        <summary>查看待确认的队列输入</summary>
        {runtimeActivity?.pendingInputs?.map((input) => <div key={input.requestId} className="farmap-copilot-workspace__saved-input">
          <span>{input.status === "delivered" ? "已加入队列" : input.status === "uncertain" ? "发送状态待确认" : "等待确认的输入"}：{input.message}</span>
          {input.status !== "delivered" && <Button size="small" onClick={() => setDraft(input.message)}>填入输入框</Button>}
        </div>)}
      </details>}
      <div className="farmap-copilot__inline-results">
        {!(agentProgress && messages.some((message) => message.uiBlocks?.some((block) => block.data?.runId === agentProgress.runId))) && renderAgentProgress()}
        <CopilotLegacyCommandPanel
          loading={commandBarLoading}
          result={commandBarResult}
          onOpenPath={openCommandItem}
          onOpenDiagnosisPage={(goal) => openDiagnosisPage(goal)}
        />
      </div>
      </div>
      {hasConversation && <div className="farmap-copilot__jump-row">{showLatest && <button type="button" className="farmap-copilot__jump" onClick={scrollToLatest}><ArrowDown size={14} aria-hidden="true" />回到最新消息</button>}</div>}

      {hasConversation && !sending && !messages.at(-1)?.presentation?.followUps?.length && (
        <div className="farmap-copilot__follow-ups-rail" aria-label="建议追问">
          <div className="farmap-copilot__follow-ups">
            {followUpPrompts.map((prompt) => (
              <Button key={prompt} size="small" onClick={() => setDraft(prompt)}>{prompt}</Button>
            ))}
          </div>
        </div>
      )}

      <div
        className="farmap-copilot__composer"
        style={composerDragActive ? { outline: "2px dashed var(--fm-success, #3d7a52)", background: "var(--fm-success-soft-alt, #ebf4ee)" } : undefined}
        onDragOver={(event) => {
          if (event.dataTransfer?.types?.includes("Files")) {
            event.preventDefault();
            if (!composerDragActive) setComposerDragActive(true);
          }
        }}
        onDragLeave={(event) => {
          if (!event.currentTarget.contains(event.relatedTarget as Node | null)) {
            setComposerDragActive(false);
          }
        }}
        onDrop={(event) => {
          event.preventDefault();
          setComposerDragActive(false);
          const dropped = Array.from(event.dataTransfer.files ?? []);
          if (!dropped.length) return;
          const docExtSet = new Set(["pdf", "docx", "pptx", "txt", "md", "markdown"]);
          const hasNonImageDoc = dropped.some((f) => {
            const ext = f.name.split(".").pop()?.toLowerCase() ?? "";
            return docExtSet.has(ext) || !f.type.startsWith("image/");
          });
          if (!hasNonImageDoc) {
            void uploadCopilotImages(dropped);
            return;
          }
          const batch = dropped.slice(0, MAX_BATCH_UPLOAD_FILES);
          const runOne = async (file: File, tempId: string) => {
            const invalid = validateUserDocFile(file);
            if (invalid) {
              setImageUploadError(`《${file.name}》：${invalid}`);
              return;
            }
            setActiveDocUploads((prev) => [
              ...prev.filter((u) => u.tempId !== tempId),
              {
                tempId,
                file,
                mode: "AUTO",
                progress: {
                  phase: "HASHING",
                  percent: 3,
                  loadedBytes: 0,
                  totalBytes: file.size,
                  completedParts: 0,
                  totalParts: 1,
                },
              },
            ]);
            try {
              const sid = await ensureConversationIdForUpload();
              const res = await uploadUserDocument(file, {
                sessionId: sid,
                requestedMode: "AUTO",
                onProgress: (p) => {
                  setActiveDocUploads((prev) =>
                    prev.map((u) => (u.tempId === tempId ? { ...u, progress: p, error: undefined } : u)),
                  );
                },
              });
              const item: UserDocumentItem = res.document ?? {
                docId: res.docId,
                sessionId: sid,
                fileName: file.name,
                fileSize: file.size,
                track: res.track,
                domainClassification: res.domainClassification,
                cropScope: res.cropScope,
                classificationReason: res.classificationReason,
                status: res.status,
                isScanned: res.isScanned,
                chunkCount: res.fastChunkCount,
              };
              setActiveDocUploads((prev) => prev.filter((u) => u.tempId !== tempId));
              setSessionDocuments((prev) => [item, ...prev.filter((d) => d.docId !== item.docId)]);
            } catch (err) {
              const msg = err instanceof Error ? err.message : "网络波动导致上传中断，可点击断点续传";
              setActiveDocUploads((prev) =>
                prev.map((u) => (u.tempId === tempId ? { ...u, error: msg } : u)),
              );
            }
          };
          void Promise.all(batch.map((file, idx) => runOne(file, `drop-${Date.now()}-${idx}`)));
        }}
      >
        {composerDragActive && (
          <div
            role="status"
            style={{
              padding: "8px 12px",
              marginBottom: 8,
              borderRadius: 8,
              background: "var(--fm-success-soft, #e7f1ea)",
              color: "var(--fm-success-ink, #235335)",
              fontSize: 12.5,
              fontWeight: 600,
              textAlign: "center",
            }}
          >
            松开鼠标即可直接上传文档（自动识别农事叠加或仅当前会话 · ≤ 20 MB，支持一次拖入最多 5 份）
          </div>
        )}
        {queueNotice && <div role="status" className="farmap-copilot-workspace__queue-notice">{queueNotice}</div>}
        {sending && queuedInputs.length > 0 && (
          <div className="at-queue-list" aria-label="已排队消息">
            {queuedInputs.map((item) => (
              <div
                key={item.id}
                className={`at-queue-row${item.status === "failed" ? " at-queue-row--failed" : ""}`}
              >
                <span className="at-queue-row__dot" aria-hidden="true" />
                <span className="at-queue-row__text">{item.message}</span>
                <button
                  type="button"
                  className="at-queue-row__steer"
                  disabled={queueing || !activeChatRoute.current}
                  onClick={() => void submitQueuedInput("steer", item.message, item.id)}
                  aria-label="插话纠偏"
                >
                  <CornerDownRight size={12} aria-hidden="true" />
                  <span>Steer</span>
                </button>
              </div>
            ))}
          </div>
        )}
        {stoppedRoute && !sending && <Button size="small" onClick={() => void continueStoppedRun()}>继续执行</Button>}
        {context.selectedImages.filter((image) => Boolean(image.url)).length > 0 && (
          <div className="farmap-copilot__pending-images">
            {context.selectedImages.filter((image) => Boolean(image.url)).map((image) => (
              <div className="farmap-copilot__pending-image" key={image.id}>
                <Image
                  src={image.url}
                  alt={image.name}
                  width={72}
                  height={52}
                  preview={{ mask: "预览" }}
                  fallback="data:image/gif;base64,R0lGODlhAQABAAD/ACwAAAAAAQABAAACADs="
                  style={{ objectFit: "cover", borderRadius: 6 }}
                />
                <Button
                  type="text"
                  size="small"
                  className="farmap-copilot__pending-image-remove"
                  icon={<DeleteOutlined />}
                  aria-label={`移除图片 ${image.name}`}
                  title="移除图片"
                  onClick={() => removeCopilotImage(image.id)}
                />
              </div>
            ))}
          </div>
        )}
        {imageUploadError && <Alert type="warning" showIcon title={imageUploadError} closable onClose={() => setImageUploadError("")} />}
        {voiceError && <Alert type="warning" showIcon title={voiceError} closable onClose={() => setVoiceError("")} />}
        <CopilotDocumentCapsules
          sessionId={activeDocSessionId ?? getCopilotConversationId()}
          documents={sessionDocuments}
          activeUploads={activeDocUploads}
          onDismissUpload={(tempId) => setActiveDocUploads((prev) => prev.filter((u) => u.tempId !== tempId))}
          onRetryUpload={(item) => {
            void (async () => {
              setActiveDocUploads((prev) =>
                prev.map((u) => (u.tempId === item.tempId ? { ...u, error: undefined } : u)),
              );
              try {
                const sid = await ensureConversationIdForUpload();
                const res = await uploadUserDocument(item.file, {
                  sessionId: sid,
                  requestedMode: item.mode,
                  onProgress: (p) => {
                    setActiveDocUploads((prev) =>
                      prev.map((u) => (u.tempId === item.tempId ? { ...u, progress: p, error: undefined } : u)),
                    );
                  },
                });
                const docItem: UserDocumentItem = res.document ?? {
                  docId: res.docId,
                  sessionId: sid,
                  fileName: item.file.name,
                  fileSize: item.file.size,
                  track: res.track,
                  domainClassification: res.domainClassification,
                  cropScope: res.cropScope,
                  classificationReason: res.classificationReason,
                  status: res.status,
                  isScanned: res.isScanned,
                  chunkCount: res.fastChunkCount,
                };
                setActiveDocUploads((prev) => prev.filter((u) => u.tempId !== item.tempId));
                setSessionDocuments((prev) => [docItem, ...prev.filter((d) => d.docId !== docItem.docId)]);
              } catch (err) {
                const msg = err instanceof Error ? err.message : "断点续传失败，请检查网络后重试";
                setActiveDocUploads((prev) =>
                  prev.map((u) => (u.tempId === item.tempId ? { ...u, error: msg } : u)),
                );
              }
            })();
          }}
          onDocumentsChange={setSessionDocuments}
          onAskAboutDocument={(doc) => {
            setDraft(
              doc.track === "USER_OVERLAY"
                ? `请结合我刚刚上传的农事文档《${doc.fileName}》以及系统知识图谱，总结其中关键农艺要点与安全注意事项。`
                : `请结合本会话上传的临时文档《${doc.fileName}》，概括其核心内容并回答我接下来的问题。`,
            );
          }}
        />
        <Input.TextArea
          aria-label="输入农业咨询或农事指令"
          value={draft}
          onChange={(event) => setDraft(event.target.value)}
          onPaste={(event) => {
            const imageFiles = Array.from(event.clipboardData.items)
              .filter((item) => item.kind === "file" && item.type.startsWith("image/"))
              .map((item) => item.getAsFile())
              .filter((file): file is File => file !== null);
            if (!imageFiles.length) return;
            event.preventDefault();
            void uploadCopilotImages(imageFiles);
          }}
          onPressEnter={(event) => {
            if (!event.shiftKey) {
              event.preventDefault();
              if (!sending) void handleSend();
              else if (draft.trim() && activeChatRoute.current) void submitQueuedInput("followUp");
            }
          }}
          placeholder={variant === "workspace" ? "描述你的农事问题、上传作物照片或农技文档（PDF/Word/PPT/MD ≤20MB）…" : activeWorkbenchMode.placeholder}
          autoSize={{ minRows: 2, maxRows: 5 }}
        />
        <div className="fm-composer-footer">
          <div className="fm-composer-tools">
            <Upload
              accept="image/jpeg,image/png,image/webp"
              showUploadList={false}
              beforeUpload={(file) => { void uploadCopilotImages([file]); return Upload.LIST_IGNORE; }}
              disabled={imageUploading || context.selectedImages.length >= 5}
            >
              <button
                type="button"
                className="fm-icon-btn"
                disabled={imageUploading || context.selectedImages.length >= 5}
                aria-label="上传图片"
                title="上传图片"
              >
                <ImagePlus size={16} aria-hidden="true" />
              </button>
            </Upload>
            <CopilotDocumentUploadTrigger
              ensureSessionId={ensureConversationIdForUpload}
              onDocumentsChange={setSessionDocuments}
              disabled={sending}
            />
            <button
              type="button"
              className={`fm-icon-btn${voiceListening ? " is-recording" : ""}`}
              onClick={toggleVoiceInput}
              disabled={sending}
              aria-label={voiceListening ? "停止语音输入" : "开始语音输入"}
              title={voiceListening ? "停止语音输入" : "语音输入"}
            >
              {voiceListening ? <Square size={14} aria-hidden="true" /> : <Mic size={16} aria-hidden="true" />}
            </button>
            <button
              type="button"
              className={`fm-icon-btn${voiceOutputEnabled ? " is-active" : ""}`}
              onClick={() => setVoiceOutputEnabled((v) => !v)}
              aria-pressed={voiceOutputEnabled}
              aria-label={voiceOutputEnabled ? "关闭语音输出" : "开启语音输出"}
              title={voiceOutputEnabled ? "已开启语音输出" : "语音输出"}
            >
              {voiceOutputEnabled ? <Volume2 size={16} aria-hidden="true" /> : <VolumeX size={16} aria-hidden="true" />}
            </button>
            {voiceListening && <span className="fm-listening-dot" role="status" aria-live="polite">正在聆听…</span>}
            {variant === "workspace" && (
              <div className="fm-composer-quick-modes" role="group" aria-label="快捷意图填充">
                {[
                  { label: "诊断病害", template: "请结合当前地块与上传图片排查可能的病虫害风险：" },
                  { label: "施药配比", template: "请校核当前物候期施药安全红线与稀释配比：" },
                  { label: "农事排期", template: "请结合未来气象窗口起草分阶段农事排期方案：" },
                ].map((chip) => {
                  const safeDraft = typeof draft === "string" ? draft : "";
                  const isActive = safeDraft.startsWith(chip.template);
                  return (
                    <button
                      key={chip.label}
                      type="button"
                      className={`fm-composer-mode-chip${isActive ? " is-active" : ""}`}
                      disabled={sending}
                      onClick={() => setDraft(isActive ? "" : chip.template)}
                    >
                      {chip.label}
                    </button>
                  );
                })}
              </div>
            )}
          </div>
          <div className="fm-composer-actions">
            {sending && draft.trim() && activeChatRoute.current && (
              <button
                type="button"
                className="fm-queue-submit"
                disabled={queueing}
                onClick={() => void submitQueuedInput("followUp")}
              >
                排队
              </button>
            )}
            <button
              type="button"
              className={`fm-send-btn${sending ? " is-stop" : ""}`}
              onClick={sending ? () => cancelCopilotRequest() : () => void handleSend()}
              disabled={sending ? false : !draft.trim() || imageUploading}
              aria-label={sending ? "停止生成" : "发送消息"}
              title={sending ? "停止生成" : "发送消息"}
            >
              {sending ? <><Square size={13} aria-hidden="true" /><span>停止</span></> : <><ArrowUp size={15} strokeWidth={2.3} aria-hidden="true" /><span>发送</span></>}
            </button>
          </div>
        </div>
        <small className="farmap-copilot__composer-note">图片、地块与知识依据按需调用；涉及农事下发与施药执行时始终由你确认。</small>
       </div>
      <CopilotEvidenceDrawer
        open={Boolean(evidenceDrawer)}
        evidence={selectedEvidence}
        onClose={() => setEvidenceDrawer(undefined)}
      />
     </>
  );
  const splitWorkspace = Boolean(activeAnalysis);
  const activeScopeSummary = [
    canonicalContext.farmId > 0 ? canonicalContext.farmName : undefined,
    canonicalContext.fieldName || undefined,
    canonicalContext.weather?.summary && canonicalContext.weather.summary !== "暂无气象观测"
      ? `${canonicalContext.weather.summary}${canonicalContext.weather.temperature && canonicalContext.weather.temperature !== "—" ? ` ${canonicalContext.weather.temperature}` : ""}`
      : undefined,
  ].filter(Boolean).join(" · ");
  const chatContent = <div ref={workspaceChat} className={`farmap-copilot-workspace ${hasConversation || splitWorkspace ? "has-conversation" : "is-empty"}`}>
    <div className="farmap-copilot-workspace__toolbar">{drawerTitle}</div>
    {!hasConversation && !splitWorkspace && (
      <div className="farmap-copilot-workspace__welcome">
        <span className="farmap-copilot-workspace__eyebrow-pill">
          AGRI-INTELLIGENCE DECISION AGENT · 农艺 AI 决策大脑
        </span>
        <h1>{canonicalContext.farmId > 0 && canonicalContext.farmName ? `${canonicalContext.farmName} AI 农艺大脑` : "FarMap AI 农艺大脑"}</h1>
        <p>融合实时气象、农艺本体图谱与施药安全红线引擎，让每一项果园决策有据可查、可控落地。</p>
        {activeScopeSummary && (
          <div className="farmap-copilot-workspace__scope-pill" aria-label="当前工作上下文">
            <span className="farmap-copilot-workspace__scope-dot" aria-hidden="true" />
            <span>{activeScopeSummary}</span>
          </div>
        )}
      </div>
    )}
    {workspaceBody}
    {!hasConversation && !splitWorkspace && <div className="farmap-copilot-workspace__suggestions">{[
      { tag: "安全红线", tone: "danger", desc: "核验施药间隔期、混配禁忌与实时气象红线", title: "L-01 今日能否喷施酸性杀菌剂", icon: <ShieldAlert size={16} aria-hidden="true" />, prompt: "L-01地块今天能不能喷一点多菌灵或者酸性杀菌剂防病？" },
      { tag: "DAG 排期", tone: "success", desc: "编排巡查、施药与复查多阶段门控工作流", title: "起草 L-02 病虫防控分阶段方案", icon: <Workflow size={16} aria-hidden="true" />, prompt: "请帮我起草一份 L-02 地块的病虫防控分阶段方案：先巡园排查越冬虫卵，再根据天气安排一次清园施药，7 天后复查效果。" },
      { tag: "长期记忆", tone: "overlay", desc: "沉淀认证资质、采收节点与地块管理偏好", title: "登记绿色认证与明年采收期", icon: <BookMarked size={16} aria-hidden="true" />, prompt: "我们果园已经通过绿色食品认证，明年脆李预计在 2027年7月20日 左右开摘，请帮我记一下。" },
      { tag: "气象窗口", tone: "success", desc: "结合逐日降雨与风速测算施药适宜窗口", title: "查看未来 72 小时施药适宜度", icon: <CloudSun size={16} aria-hidden="true" />, prompt: "查看 L-01 地块未来 72 小时气象与施药适宜度窗口，近期降雨对清园排水有什么影响？" },
      { tag: "视觉巡检", tone: "success", desc: "联动园区监控画面分析成熟度空间分布", title: "分析果园成熟度空间分布", icon: <Map size={16} aria-hidden="true" />, prompt: farmMaturityPrompt },
      { tag: "农事台账", tone: "warning", desc: "汇总全园待办工单、排期状态与执行留痕", title: "查看本周所有农事任务", icon: <CalendarDays size={16} aria-hidden="true" />, prompt: "查看本周所有农事任务" },
    ].map(({ tag, tone, desc, title, icon, prompt }) => (
      <button type="button" key={title} className={`farmap-copilot-workspace__suggestion is-${tone}`} onClick={() => setDraft(prompt ?? title)}>
        <span className="farmap-copilot-workspace__suggestion-head">
          <span className="farmap-copilot-workspace__suggestion-icon">{icon}</span>
          <span className="farmap-copilot-workspace__suggestion-tag">{tag}</span>
          <span className="farmap-copilot-workspace__suggestion-arrow" aria-hidden="true">↗</span>
        </span>
        <span className="farmap-copilot-workspace__suggestion-title">{title}</span>
        <span className="farmap-copilot-workspace__suggestion-desc">{desc}</span>
      </button>
    ))}</div>}
    {!hasConversation && !splitWorkspace && <nav className="farmap-copilot-workspace__data-views" aria-label="专业数据视图">
      <span>专业视图</span>
      {Object.values(operationsViews).map((view) => <Link key={view.path} to={view.path}>{view.label}</Link>)}
    </nav>}
  </div>;
  if (variant === "workspace") {
    if (!splitWorkspace) return chatContent;
    return <div className={`farmap-analysis-shell${chatCollapsed ? " is-chat-collapsed" : ""}`}>
      <section className="farmap-analysis-shell__chat" aria-label="Agent 对话">
        <button type="button" className="farmap-analysis-shell__chat-toggle" aria-expanded={!chatCollapsed} onClick={() => setChatCollapsed(!chatCollapsed)}>
          <MessageOutlined /> {chatCollapsed ? "展开对话" : "折叠对话"}
        </button>
        {!chatCollapsed && chatContent}
      </section>
      <section className="farmap-analysis-shell__report" aria-label="空间分析工作区">
        {pendingAnalysis && activeAnalysis && <div className="farmap-analysis-shell__pending" role="status">正在更新分析，当前仍可查看上一次结果。</div>}
        {activeAnalysis ? <MaturityWorkspace key={`${activeAnalysis.runId}:${activeAnalysis.fieldId ?? ""}`}
          runId={activeAnalysis.runId} initialFieldId={activeAnalysis.fieldId} initialView={activeAnalysis.view}
          onChangeRun={(runId) => {
            const safeRunId = uiId(runId);
            if (safeRunId) useCopilotStore.getState().openAnalysis({ runId: safeRunId, farmId: activeAnalysis.farmId, view: "history" });
          }}
          onClose={() => useCopilotStore.getState().closeAnalysis()}
          onPrompt={(prompt) => {
            setDraft(prompt);
            setChatCollapsed(false);
            requestAnimationFrame(() => workspaceChat.current?.querySelector("textarea")?.focus());
          }} /> : <div className="farmap-analysis-shell__pending" role="status">正在准备分析工作区。完成后会在这里显示结果。</div>}
      </section>
    </div>;
  }
  return <Drawer title={drawerTitle} placement="right" size={540} open={isOpen} onClose={close} destroyOnHidden={false} closeIcon={<CloseOutlined />} className="farmap-copilot-drawer">{workspaceBody}</Drawer>;
}
