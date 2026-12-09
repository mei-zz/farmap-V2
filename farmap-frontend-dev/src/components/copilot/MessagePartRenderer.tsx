import { useEffect, useState, useMemo, type ComponentProps } from "react";
import { Check, LoaderCircle, Wrench } from "lucide-react";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import { AgentUiBlocks } from "@/features/copilot/AgentUiBlocks";
import { chatToolLabel, type ChatActivity } from "@/features/copilot/chatActivity";
import { isExecutionBlock, type MessagePresentation } from "@/features/copilot/presentation";
import {
  messagePartCitations,
  type CitationRef,
  type MessageFollowUpsPart,
  type MessagePart,
  type MessageTextPart,
  type MessageThinkingPart,
  type MessageToolCallPart,
  type MessageUiBlockPart,
} from "@/features/copilot/messageParts";
import type { AgentUiBlock, DraftTaskPayload } from "@/features/copilot/uiBlocks";
import { CopilotTurnActivity } from "./CopilotTurnActivity";

export type MessageBlockActions = {
  onPrompt: (message: string) => void;
  onSelectField?: (id: string) => void;
  onOpenDetail?: (route: string) => void;
  onOpenAnalysis?: (runId: string, farmId?: number, fieldId?: string) => void;
  onDraftTask?: (payload: DraftTaskPayload) => void | Promise<void>;
  onOpenEvidence?: (evidenceId: string) => void;
  busy?: boolean;
};

type MessagePartRendererProps = MessageBlockActions & {
  parts?: MessagePart[];
  content: string;
  presentation?: MessagePresentation;
  uiBlocks?: AgentUiBlock[];
  activity?: ChatActivity;
  pending: boolean;
  answering: boolean;
  preparing?: string;
  error?: string;
  /** Suppresses legacy/secondary process strip when the unified AgentExecutionTelemetryBar timeline is rendered above. */
  hideProcessStrip?: boolean;
};

type RemarkPluginList = NonNullable<ComponentProps<typeof ReactMarkdown>["remarkPlugins"]>;

type MarkdownAstNode = {
  type: string;
  value?: string;
  url?: string;
  children?: MarkdownAstNode[];
  data?: unknown;
};

type RenderUnit =
  | { key: string; kind: "part"; part: Exclude<MessagePart, MessageUiBlockPart> }
  | { key: string; kind: "blocks"; parts: MessageUiBlockPart[] };

const citationPattern = /\[(E?[1-9][0-9]{0,3})\]/gu;
const citationHref = /^#copilot-evidence-(E[1-9][0-9]{0,3})$/u;

function citationLookup(citations: readonly CitationRef[] | undefined): Map<string, CitationRef> {
  const lookup = new Map<string, CitationRef>();
  for (const citation of citations ?? []) {
    lookup.set(citation.evidenceId, citation);
    lookup.set(String(citation.index), citation);
  }
  return lookup;
}

function citationFor(reference: string, lookup: ReadonlyMap<string, CitationRef>): CitationRef | undefined {
  return lookup.get(reference);
}

function citationNodes(text: string, lookup: ReadonlyMap<string, CitationRef>): MarkdownAstNode[] | undefined {
  if (!text || !lookup.size) return undefined;
  const nodes: MarkdownAstNode[] = [];
  let cursor = 0;
  for (const match of text.matchAll(citationPattern)) {
    const index = match.index;
    const citation = citationFor(match[1], lookup);
    if (index === undefined || !citation) continue;
    if (index > cursor) nodes.push({ type: "text", value: text.slice(cursor, index) });
    nodes.push({
      type: "link",
      url: `#copilot-evidence-${citation.evidenceId}`,
      children: [{ type: "text", value: match[0] }],
      data: { hProperties: { className: "farmap-citation", "data-evidence-id": citation.evidenceId } },
    });
    cursor = index + match[0].length;
  }
  if (!nodes.length) return undefined;
  if (cursor < text.length) nodes.push({ type: "text", value: text.slice(cursor) });
  return nodes;
}

function rewriteCitations(node: MarkdownAstNode, lookup: ReadonlyMap<string, CitationRef>) {
  if (!node.children?.length || ["code", "inlineCode", "html", "link"].includes(node.type)) return;
  const children: MarkdownAstNode[] = [];
  for (const child of node.children) {
    if (child.type === "text" && child.value) {
      const replacement = citationNodes(child.value, lookup);
      if (replacement) {
        children.push(...replacement);
        continue;
      }
    }
    rewriteCitations(child, lookup);
    children.push(child);
  }
  node.children = children;
}

/** Remark plugin: turns public citation markers into accessible evidence buttons. */
function remarkEvidenceCitations(lookup: ReadonlyMap<string, CitationRef>) {
  return () => (tree: MarkdownAstNode) => rewriteCitations(tree, lookup);
}

export function MarkdownMessage({
  text,
  citations,
  onEvidenceClick,
}: {
  text: string;
  citations?: readonly CitationRef[];
  onEvidenceClick?: (evidenceId: string) => void;
}) {
  const lookup = useMemo(() => citationLookup(citations), [citations]);
  const plugins = useMemo<RemarkPluginList>(() => {
    const list: RemarkPluginList = [remarkGfm];
    if (lookup.size) list.push(remarkEvidenceCitations(lookup) as unknown as RemarkPluginList[number]);
    return list;
  }, [lookup]);

  return (
    <div className="farmap-copilot__markdown-message">
      <ReactMarkdown
        remarkPlugins={plugins}
        components={{
          p: ({ children }) => <p>{children}</p>,
          ul: ({ children }) => <ul>{children}</ul>,
          ol: ({ children }) => <ol>{children}</ol>,
          strong: ({ children }) => <strong>{children}</strong>,
          code: ({ children, ...props }) => <code {...props}>{children}</code>,
          a: ({ children, href, title }) => {
            const match = href?.match(citationHref);
            if (match && lookup.has(match[1])) {
              return (
                <button
                  type="button"
                  className="farmap-citation"
                  data-evidence-id={match[1]}
                  title={title}
                  aria-label={`查看证据 ${match[1]}`}
                  onClick={() => onEvidenceClick?.(match[1])}
                >
                  {children}
                </button>
              );
            }
            return <a href={href} title={title} target="_blank" rel="noreferrer noopener">{children}</a>;
          },
          table: ({ children }) => (
            <div className="farmap-copilot__markdown-table-wrap">
              <table>{children}</table>
            </div>
          ),
        }}
      >
        {text}
      </ReactMarkdown>
    </div>
  );
}

const HITL_ACTION_TYPES = new Set<string>([
  "ApprovalCard", "ConfirmationCard", "MemoryProposalCard", "ActionChecklistCard",
  "ClarificationForm", "FarmPlanCard", "FertilizerPlanCard", "IrrigationPlanCard",
]);

function isLiveExecutionBlock(block: AgentUiBlock): boolean {
  return isExecutionBlock(block)
    || (block.componentType === "FarmMaturityCard" && (block.status === "loading" || Boolean(block.data?.watchEndsAt)));
}

function dedupeUiBlocks(blocks: readonly AgentUiBlock[]): AgentUiBlock[] {
  const seenIds = new Set<string>();
  const seenSemantic = new Set<string>();
  const result: AgentUiBlock[] = [];
  for (const block of blocks) {
    if (seenIds.has(block.blockId)) continue;
    const semKey = `${block.componentType}::${block.title.trim()}::${block.summary?.trim() ?? ""}`;
    if (!HITL_ACTION_TYPES.has(block.componentType) && seenSemantic.has(semKey)) continue;
    seenIds.add(block.blockId);
    seenSemantic.add(semKey);
    result.push(block);
  }
  return result;
}

function CollapsibleProcessStrip({
  thinkingParts,
  toolParts,
  pending,
}: {
  thinkingParts: MessageThinkingPart[];
  toolParts: MessageToolCallPart[];
  pending: boolean;
}) {
  const [open, setOpen] = useState(pending);
  useEffect(() => { setOpen(pending); }, [pending]);
  if (!thinkingParts.length && !toolParts.length) return null;
  const isBenignNoMatch = (t: MessageToolCallPart) =>
    Boolean(t.summary && /(?:未命中|命中\s*0\s*条|无匹配|未找到匹配|暂未写入)/.test(t.summary));
  const runningTools = toolParts.filter((t) => t.status === "running");
  const noMatchTools = toolParts.filter((t) => t.status !== "running" && isBenignNoMatch(t));
  const doneTools = toolParts.filter((t) => t.status === "done" && !isBenignNoMatch(t));
  const failedTools = toolParts.filter((t) => t.status === "failed" && !isBenignNoMatch(t));
  const isRunning = pending && (runningTools.length > 0 || thinkingParts.some((t) => t.status === "running"));
  const activeLabel = runningTools[0]
    ? (runningTools[0].label || chatToolLabel(runningTools[0].toolName))
    : thinkingParts[thinkingParts.length - 1]?.label;
  const summaryText = isRunning
    ? (toolParts.length > 0
      ? `正在核验农情（已完成 ${doneTools.length + noMatchTools.length}/${toolParts.length}：${activeLabel ?? "处理中"}）`
      : (activeLabel || "正在结合你的农场情况…"))
    : toolParts.length > 0
      ? (failedTools.length === 0 && noMatchTools.length > 0 && doneTools.length === 0
        ? "已完成核验 · 未命中匹配文档"
        : `已完成 ${doneTools.length} 项农情核验${noMatchTools.length > 0 ? `（${noMatchTools.length} 项未命中）` : ""}${failedTools.length > 0 ? `（${failedTools.length} 项跳过）` : ""}`)
      : (thinkingParts[thinkingParts.length - 1]?.label || "分析完成");

  return (
    <div className="farmap-process-strip" data-running={isRunning ? "true" : "false"}>
      <button
        type="button"
        className="farmap-process-strip__toggle"
        aria-expanded={open}
        onClick={() => setOpen((prev) => !prev)}
      >
        <span className="farmap-process-strip__icon" aria-hidden="true">
          {isRunning ? <LoaderCircle size={13} className="farmap-spin" /> : <Check size={13} />}
        </span>
        <span className="farmap-process-strip__label">{summaryText}</span>
        {toolParts.length > 0 && (
          <span className="farmap-process-strip__caret" aria-hidden="true">{open ? "▴" : "▾"}</span>
        )}
      </button>
      {open && toolParts.length > 0 && (
        <div className="farmap-process-strip__list">
          {toolParts.map((part) => <ToolPart key={part.callId} part={part} />)}
        </div>
      )}
    </div>
  );
}

function ThinkingPart({ part, pending }: { part: MessageThinkingPart; pending: boolean }) {
  const running = part.status === "running" && pending;
  return (
    <div className="farmap-message-part-thinking" data-part-kind="thinking" data-status={part.status} role="status">
      {running ? <LoaderCircle size={13} aria-hidden="true" /> : <Check size={13} aria-hidden="true" />}
      <span>{part.label ?? (running ? "正在处理" : "处理完成")}</span>
    </div>
  );
}

function ToolPart({ part }: { part: MessageToolCallPart }) {
  const label = part.status === "running" ? "执行中" : part.status === "done" ? "已完成" : "失败";
  return (
    <span className="farmap-message-part-tool" data-part-kind="tool_call" data-status={part.status} title={part.summary}>
      <Wrench size={13} aria-hidden="true" />
      <span>{part.label || chatToolLabel(part.toolName)}</span>
      <small>{label}</small>
    </span>
  );
}

function FollowUpsPart({ part, onPrompt }: { part: MessageFollowUpsPart; onPrompt: (prompt: string) => void }) {
  return (
    <div className="farmap-response__followups" data-part-kind="follow_ups" aria-label="建议追问">
      {part.items.map((item) => (
        <button type="button" key={`${item.label}:${item.prompt}`} onClick={() => onPrompt(item.prompt)}>{item.label}</button>
      ))}
    </div>
  );
}

function StreamError({ message }: { message: string }) {
  return <div className="farmap-message-parts__error" role="alert">{message}</div>;
}

function blockActionProps(props: MessageBlockActions) {
  return {
    onPrompt: props.onPrompt,
    onSelectField: props.onSelectField,
    onOpenDetail: props.onOpenDetail,
    onOpenAnalysis: props.onOpenAnalysis,
    ...(props.onDraftTask ? { onDraftTask: props.onDraftTask } : {}),
    ...(props.onOpenEvidence ? { onOpenEvidence: props.onOpenEvidence } : {}),
  };
}

function uniqueBlocks(blocks: readonly AgentUiBlock[] | undefined): AgentUiBlock[] {
  const seen = new Set<string>();
  return (blocks ?? []).filter((block) => {
    if (seen.has(block.blockId)) return false;
    seen.add(block.blockId);
    return true;
  });
}

function LegacyMessage({
  content,
  presentation,
  uiBlocks,
  activity,
  pending,
  answering,
  preparing,
  error,
  hideProcessStrip,
  ...actions
}: Omit<MessagePartRendererProps, "parts">) {
  const visibleBlocks = uniqueBlocks(uiBlocks);
  const executionBlocks = visibleBlocks.filter(isLiveExecutionBlock);
  const contentBlocks = visibleBlocks.filter((block) => !isLiveExecutionBlock(block));
  return (
    <>
      {!hideProcessStrip && <CopilotTurnActivity activity={activity} pending={pending} answering={answering} preparing={preparing} />}
      {executionBlocks.length > 0 && <AgentUiBlocks blocks={executionBlocks} {...blockActionProps(actions)} busy={actions.busy} />}
      {content && (
        <div className={presentation?.summary ? "farmap-response__summary" : undefined}>
          <MarkdownMessage text={content} />
        </div>
      )}
      {!pending && contentBlocks.length > 0 && (
        <div className="farmap-message-parts__deferred-blocks">
          <AgentUiBlocks blocks={contentBlocks} {...blockActionProps(actions)} busy={actions.busy} />
        </div>
      )}
      {presentation?.analysis && <section className="farmap-response__analysis" aria-label="补充分析">
        <MarkdownMessage text={presentation.analysis} />
      </section>}
      {error && <StreamError message={error} />}
    </>
  );
}

export function MessagePartRenderer({ parts, ...props }: MessagePartRendererProps) {
  const citations = useMemo(() => [...messagePartCitations(parts ?? []).values()], [parts]);

  if (!parts?.length) return <LegacyMessage {...props} />;

  const thinkingParts = parts.filter((p): p is MessageThinkingPart => p.type === "thinking");
  const toolParts = parts.filter((p): p is MessageToolCallPart => p.type === "tool_call");
  const textParts = parts.filter((p): p is MessageTextPart => p.type === "text" && Boolean(p.markdown.trim()));
  const followUpParts = parts.filter((p): p is MessageFollowUpsPart => p.type === "follow_ups");

  const rawAllBlocks = [
    ...parts.filter((p): p is MessageUiBlockPart => p.type === "ui_block").map((p) => p.block),
    ...(props.uiBlocks ?? []),
  ];
  const allBlocks = dedupeUiBlocks(rawAllBlocks);
  const liveBlocks = allBlocks.filter(isLiveExecutionBlock);
  const evidenceBlocks = allBlocks.filter((b) => !isLiveExecutionBlock(b) && !HITL_ACTION_TYPES.has(b.componentType));
  const hitlBlocks = allBlocks.filter((b) => !isLiveExecutionBlock(b) && HITL_ACTION_TYPES.has(b.componentType));

  const summary = props.presentation?.summary?.trim();
  const analysis = props.presentation?.analysis?.trim();
  const summaryPart = summary ? textParts.find((part) => part.markdown.trim() === summary) : undefined;
  const analysisPart = analysis ? textParts.find((part) => part.markdown.trim() === analysis) : undefined;
  const protocolHasText = textParts.length > 0;
  const hasTraceParts = thinkingParts.length > 0 || toolParts.length > 0;
  const hasLegacyActivity = Boolean(props.activity?.knowledge || props.activity?.thinking || props.activity?.modelStarted);

  return (
    <div className="farmap-message-parts" data-presentation="three-stage">
      {!props.hideProcessStrip && hasTraceParts && <CollapsibleProcessStrip thinkingParts={thinkingParts} toolParts={toolParts} pending={props.pending} />}
      {!props.hideProcessStrip && (!hasTraceParts || hasLegacyActivity) && <CopilotTurnActivity activity={props.activity} pending={props.pending} answering={props.answering} preparing={props.preparing} showTools={!hasTraceParts} />}

      {liveBlocks.length > 0 && (
        <AgentUiBlocks
          blocks={liveBlocks}
          {...blockActionProps(props)}
          busy={props.busy}
        />
      )}

      {summary && !summaryPart && (
        <div className="farmap-response__summary" data-part-kind="summary">
          <MarkdownMessage text={summary} citations={citations} onEvidenceClick={props.onOpenEvidence} />
        </div>
      )}
      {!summary && !protocolHasText && props.content && (
        <div className="farmap-message-parts__text" data-part-kind="legacy_text">
          <MarkdownMessage text={props.content} citations={citations} onEvidenceClick={props.onOpenEvidence} />
        </div>
      )}
      {textParts.map((part) => {
        if (analysisPart?.id === part.id) return (
          <section key={part.id} className="farmap-response__analysis" aria-label="补充分析" data-part-kind="text" data-part-id={part.id}>
            <MarkdownMessage text={part.markdown} citations={part.citations?.length ? part.citations : citations} onEvidenceClick={props.onOpenEvidence} />
          </section>
        );
        const isSummaryPart = summaryPart?.id === part.id;
        return (
          <div
            key={part.id}
            className={isSummaryPart ? "farmap-response__summary" : "farmap-message-parts__text"}
            data-part-kind="text"
            data-part-id={part.id}
          >
            <MarkdownMessage
              text={isSummaryPart ? summary ?? part.markdown : part.markdown}
              citations={part.citations?.length ? part.citations : citations}
              onEvidenceClick={props.onOpenEvidence}
            />
          </div>
        );
      })}
      {analysis && !analysisPart && <section className="farmap-response__analysis" aria-label="补充分析">
        <MarkdownMessage text={analysis} citations={citations} onEvidenceClick={props.onOpenEvidence} />
      </section>}

      {!props.pending && evidenceBlocks.length > 0 && (
        <div className="farmap-message-parts__deferred-blocks">
          <AgentUiBlocks
            blocks={evidenceBlocks}
            {...blockActionProps(props)}
            busy={props.busy}
          />
        </div>
      )}

      {!props.pending && hitlBlocks.length > 0 && (
        <div className="farmap-hitl-dock farmap-message-parts__deferred-blocks" aria-label="待确认与审批操作">
          <AgentUiBlocks
            blocks={hitlBlocks}
            {...blockActionProps(props)}
            busy={props.busy}
          />
        </div>
      )}

      {props.error && <StreamError message={props.error} />}
      {!props.pending && followUpParts.map((part, idx) => <FollowUpsPart key={`follow-${idx}`} part={part} onPrompt={props.onPrompt} />)}
    </div>
  );
}
