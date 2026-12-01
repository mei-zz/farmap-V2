import { useEffect, useState } from "react";
import { ArrowRight, Check, Clock, Pencil, Quote, X } from "lucide-react";
import { confirmMemoryProposal, ignoreMemoryProposal, readCopilotMemoryProposalStatus } from "../service";
import type { AgentUiBlock, MemoryActionDecision } from "../uiBlocks";

export type MemoryProposalScope = "USER" | "FARM" | "FIELD";
export type MemoryProposalAction = "ADD" | "UPDATE";

export type MemoryProposalData = {
  proposalId: string;
  displayText: string;
  scope: MemoryProposalScope;
  confirmed: boolean;
  proposalAction?: MemoryProposalAction;
  existingValue?: string;
  evidenceQuote?: string;
  expiresAt?: string;
};

const SCOPE_LABELS: Record<MemoryProposalScope, string> = {
  FARM: "果园",
  FIELD: "地块",
  USER: "个人",
};

const SCOPE_DESCRIPTIONS: Record<MemoryProposalScope, string> = {
  FARM: "保存到该果园",
  FIELD: "保存到该地块",
  USER: "保存到个人偏好",
};

function formatExpiresAt(iso?: string): string | undefined {
  if (!iso) return undefined;
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) return iso.slice(0, 10);
  const year = parsed.getFullYear();
  const month = String(parsed.getMonth() + 1).padStart(2, "0");
  const day = String(parsed.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

export function MemoryProposalCard({ block }: { block: AgentUiBlock }) {
  const proposal = block.data?.memoryProposal;
  const [state, setState] = useState<"idle" | "saving" | "saved" | "ignored" | "failed">("idle");
  const [editing, setEditing] = useState(false);
  const [draftText, setDraftText] = useState(proposal?.displayText ?? "");
  const [savedText, setSavedText] = useState<string | undefined>(undefined);
  const proposalId = proposal?.proposalId;
  const confirmed = proposal?.confirmed;

  useEffect(() => {
    setDraftText(proposal?.displayText ?? "");
    setEditing(false);
    setSavedText(undefined);
  }, [proposalId, proposal?.displayText]);

  useEffect(() => {
    if (!proposalId || confirmed) return;
    let visible = true;
    void readCopilotMemoryProposalStatus(proposalId).then((status) => {
      if (!visible) return;
      if (status === "CONFIRMED") setState("saved");
      if (status === "IGNORED") setState("ignored");
    }).catch(() => undefined);
    return () => { visible = false; };
  }, [proposalId, confirmed]);

  if (!proposal) return null;

  const saved = proposal.confirmed || state === "saved";
  const isUpdate = proposal.proposalAction === "UPDATE";
  const hasDiff = isUpdate && Boolean(proposal.existingValue);
  const formattedExpiry = formatExpiresAt(proposal.expiresAt);
  const effectiveText = savedText ?? (draftText.trim() || proposal.displayText);
  const actions = block.actions.filter((action) => action.type === "confirm-memory" && action.proposalId === proposal.proposalId);

  async function decide(id: string, decision: MemoryActionDecision) {
    setState("saving");
    try {
      if (decision === "confirm") {
        const trimmed = draftText.trim();
        const editedValue = trimmed && trimmed !== proposal.displayText ? trimmed : undefined;
        await confirmMemoryProposal(id, editedValue);
        setSavedText(trimmed || proposal.displayText);
        setEditing(false);
        setState("saved");
        if (typeof window !== "undefined") {
          window.dispatchEvent(new CustomEvent("farmap:memory-updated"));
        }
      } else {
        await ignoreMemoryProposal(id);
        setEditing(false);
        setState("ignored");
        if (typeof window !== "undefined") {
          window.dispatchEvent(new CustomEvent("farmap:memory-updated"));
        }
      }
    } catch {
      setState("failed");
    }
  }

  return (
    <section className="farmap-memory-proposal" aria-label="确认长期记忆">
      <div className="farmap-memory-proposal__badges">
        <span className={`farmap-memory-proposal__badge farmap-memory-proposal__badge--scope-${proposal.scope.toLowerCase()}`}>
          {SCOPE_LABELS[proposal.scope] ?? proposal.scope}
        </span>
        <span className={`farmap-memory-proposal__badge ${isUpdate ? "farmap-memory-proposal__badge--update" : "farmap-memory-proposal__badge--add"}`}>
          {isUpdate ? "更新冲突" : "新增记忆"}
        </span>
        {formattedExpiry && (
          <span className="farmap-memory-proposal__badge farmap-memory-proposal__badge--expiry" title={`有效期至 ${formattedExpiry}`}>
            <Clock size={11} />
            <span>有效期至 {formattedExpiry}</span>
          </span>
        )}
      </div>

      {hasDiff && (
        <div className="farmap-memory-proposal__diff" aria-label="记忆变更对比">
          <div className="farmap-memory-proposal__diff-item is-old">
            <span className="farmap-memory-proposal__diff-label">原记录</span>
            <span className="farmap-memory-proposal__diff-value">{proposal.existingValue}</span>
          </div>
          <ArrowRight size={14} className="farmap-memory-proposal__diff-arrow" aria-hidden="true" />
          <div className="farmap-memory-proposal__diff-item is-new">
            <span className="farmap-memory-proposal__diff-label">新提议</span>
            <span className="farmap-memory-proposal__diff-value">{effectiveText}</span>
          </div>
        </div>
      )}

      {editing && !saved && state !== "ignored" ? (
        <div className="farmap-memory-proposal__editor">
          <textarea
            value={draftText}
            onChange={(event) => setDraftText(event.target.value)}
            maxLength={300}
            rows={2}
            aria-label="微调要保存的记忆文本"
            placeholder="请输入要保存的长期记忆内容…"
          />
          <div className="farmap-memory-proposal__editor-actions">
            <button
              type="button"
              className="farmap-memory-proposal__editor-btn"
              onClick={() => {
                setDraftText(proposal.displayText);
                setEditing(false);
              }}
            >
              <X size={12} />
              <span>还原</span>
            </button>
            <button
              type="button"
              className="farmap-memory-proposal__editor-btn is-done"
              disabled={!draftText.trim()}
              onClick={() => setEditing(false)}
            >
              <Check size={12} />
              <span>完成微调</span>
            </button>
          </div>
        </div>
      ) : (
        <p className="farmap-memory-proposal__text">{effectiveText}</p>
      )}

      {proposal.evidenceQuote && (
        <blockquote className="farmap-memory-proposal__quote">
          <Quote size={12} aria-hidden="true" />
          <span>依据原话：“{proposal.evidenceQuote}”</span>
        </blockquote>
      )}

      <p className="farmap-memory-proposal__meta">
        {SCOPE_DESCRIPTIONS[proposal.scope] ?? "保存到长期记忆"} · 用户自报资料
      </p>

      {saved ? (
        <p className="farmap-memory-proposal__status is-saved" role="status">已保存到长期记忆。</p>
      ) : state === "ignored" ? (
        <p className="farmap-memory-proposal__status is-ignored" role="status">已忽略这条资料提案。</p>
      ) : (
        <div className="farmap-block__actions">
          <button
            type="button"
            className="farmap-block__primary"
            disabled={state === "saving" || !draftText.trim()}
            onClick={() => void decide(proposal.proposalId, "confirm")}
          >
            {state === "saving" ? "保存中…" : (actions.find((action) => action.decision === "confirm")?.label ?? "确认保存")}
          </button>
          <button
            type="button"
            disabled={state === "saving"}
            onClick={() => setEditing((prev) => !prev)}
          >
            <Pencil size={12} />
            <span>{editing ? "收起微调" : "微调"}</span>
          </button>
          <button
            type="button"
            disabled={state === "saving"}
            onClick={() => void decide(proposal.proposalId, "ignore")}
          >
            {actions.find((action) => action.decision === "ignore")?.label ?? "忽略"}
          </button>
        </div>
      )}
      {state === "failed" && <p className="farmap-memory-proposal__status is-failed" role="alert">暂时无法处理资料提案，请重试。</p>}
    </section>
  );
}
