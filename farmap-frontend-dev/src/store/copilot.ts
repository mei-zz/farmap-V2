import type { AgentUiBlock } from "@/features/copilot/uiBlocks";
import { create } from "zustand";
import type { OverviewCopilotContext } from "@/features/overview/copilot/context";
import type { CopilotResponseMetadata, CopilotResponseMode } from "@/features/copilot/contract";
import type { ChatActivity } from "@/features/copilot/chatActivity";
import type { MessagePresentation } from "@/features/copilot/presentation";
import type { MessagePart } from "@/features/copilot/messageParts";
import type { AgentTurnTelemetry, RuntimeActivityEventLike } from "@/features/copilot/AgentExecutionTelemetryBar";

export type CopilotMessage = {
  id: string;
  role: "user" | "assistant";
  content: string;
  activity?: ChatActivity;
  telemetry?: AgentTurnTelemetry;
  runtimeEvents?: RuntimeActivityEventLike[];
  startedAt?: number;
  finishedAt?: number;
  presentation?: MessagePresentation;
  /**
   * Presentation is intentionally a UI concern. The server stays the source
   * of truth for intent, authorization and tool routing; this only prevents
   * a short answer from being rendered as an oversized decision card.
   */
  responseMode?: CopilotResponseMode;
  responseLabel?: string;
  responseMeta?: CopilotResponseMetadata;
  /** Server-reported stream failure kept separate from ordered public parts. */
  streamError?: string;
  /** Ordered public presentation parts; omitted for restored legacy turns. */
  parts?: MessagePart[];
  uiBlocks?: AgentUiBlock[];
  imageAttachments?: Array<{ id: string; name: string; url: string }>;
  referenceImages?: Array<{ refId: string; label: string; imageUrl: string; match?: string }>;
  referenceImageNotice?: string;
};

export type CopilotAnalysisSelection = {
  runId: string;
  farmId: number;
  fieldId?: string;
  view?: "history" | "ranking";
};

type CopilotStore = {
  isOpen: boolean;
  draft: string;
  context?: OverviewCopilotContext;
  messages: CopilotMessage[];
  analysis?: CopilotAnalysisSelection;
  openAnalysis: (selection: CopilotAnalysisSelection) => void;
  closeAnalysis: () => void;
  open: () => void;
  close: () => void;
  toggle: () => void;
  setDraft: (draft: string) => void;
  setContext: (context: OverviewCopilotContext | undefined) => void;
  addMessage: (message: Omit<CopilotMessage, "id">) => void;
  upsertMessage: (message: CopilotMessage) => void;
  setMessages: (messages: CopilotMessage[]) => void;
  clearMessages: () => void;
};

const initialMessages: CopilotMessage[] = [
  {
    id: "welcome",
    role: "assistant",
    content: "我已准备好。后续会基于当前农场、地块、天气和诊断上下文协助决策。",
  },
];

export const useCopilotStore = create<CopilotStore>((set) => ({
  isOpen: false,
  draft: "",
  context: undefined,
  messages: initialMessages,
  analysis: undefined,
  openAnalysis: (analysis) => set({ analysis, isOpen: true }),
  closeAnalysis: () => set({ analysis: undefined }),
  open: () => set({ isOpen: true }),
  close: () => set({ isOpen: false }),
  toggle: () => set((state) => ({ isOpen: !state.isOpen })),
  setDraft: (draft) => set({ draft: typeof draft === "string" ? draft : "" }),
  setContext: (context) => set({ context }),
  addMessage: (message) =>
    set((state) => ({
      messages: [...state.messages, { ...message, id: `${message.role}-${Date.now()}` }],
    })),
  upsertMessage: (message) => set((state) => ({
    messages: state.messages.some((item) => item.id === message.id)
      ? state.messages.map((item) => item.id === message.id ? message : item)
      : [...state.messages, message],
  })),
  setMessages: (messages) => set({ messages }),
  clearMessages: () => set({ messages: initialMessages, analysis: undefined }),
}));
