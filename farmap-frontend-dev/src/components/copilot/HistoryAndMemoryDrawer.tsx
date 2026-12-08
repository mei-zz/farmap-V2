import { useEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { ArrowRight, Bell, BookMarked, Check, Clock, History, Pencil, Pin, PinOff, Plus, Quote, RefreshCw, Search, Sparkles, Trash2, X } from "lucide-react";
import type { CopilotConversationListItem, CopilotIntent, CopilotMemoryProposalView, CopilotMemoryView } from "@/features/copilot/contract";
import "./history-memory-drawer.css";

export type FarmOption = { id: number; name: string };

export type HistoryAndMemoryDrawerProps = {
  open: boolean;
  initialTab?: "history" | "memory";
  onClose: () => void;
  conversations: CopilotConversationListItem[];
  conversationsLoading: boolean;
  conversationsError?: string;
  currentConversationId?: string;
  switchingConversationId?: string;
  onRefreshConversations: () => void;
  onSelectConversation: (conversationId: string) => void;
  onStartNewConversation: () => void;
  onRenameConversation: (conversationId: string, title: string) => Promise<void> | void;
  onTogglePinConversation: (conversationId: string, pinned: boolean) => Promise<void> | void;
  onDeleteConversation: (conversationId: string) => Promise<void> | void;
  memories: CopilotMemoryView[];
  memoriesLoading: boolean;
  pendingProposals?: CopilotMemoryProposalView[];
  onConfirmProposal?: (proposalId: string, editedValue?: string) => Promise<void> | void;
  onIgnoreProposal?: (proposalId: string) => Promise<void> | void;
  onRevokeMemory: (memoryId: string) => Promise<void> | void;
  onQuickAddMemoryPrompt: (prompt: string) => void;
  farms: FarmOption[];
  formatUpdatedAt: (value?: string) => string;
};

const INTENT_LABELS: Partial<Record<CopilotIntent, string>> = {
  GENERAL_QA: "农事咨询",
  KNOWLEDGE_QUERY: "知识问答",
  FARM_STATUS_QUERY: "果园状态",
  FIELD_STATUS_QUERY: "地块农情",
  PRIORITIES_QUERY: "今日优先",
  DIAGNOSIS_REQUEST: "病虫诊断",
  DIAGNOSIS_QUERY: "诊断复查",
  HISTORICAL_CASE_QUERY: "历史病例",
  ACTION_REQUEST: "农事排程",
  OPERATIONS_STATUS_QUERY: "农事状态",
  MEMORY_WRITE_REQUEST: "果园记忆",
  MEMORY_QUERY: "果园记忆",
};

const SCOPE_LABELS: Record<CopilotMemoryView["scope"], string> = {
  USER: "个人",
  FARM: "果园",
  FIELD: "地块",
};

const MEMORY_TYPE_LABELS: Record<string, string> = {
  USER_PREFERENCE: "使用偏好",
  FARM_PREFERENCE: "果园规则",
  FIELD_PREFERENCE: "地块特征",
  OPERATING_CONSTRAINT: "作业红线",
  COMMUNICATION_PREFERENCE: "表达风格",
  ORCHARD_PROFILE: "果园档案",
};

const QUICK_MEMORY_TEMPLATES = [
  { label: "记录有机/绿色认证", prompt: "记住：巫山脆李园目前为绿色食品认证果园，施药需优先符合绿色标准。" },
  { label: "记录上次施药日期", prompt: "记住：巫山脆李园 L-01 地块最近一次施药日期为 2026-11-10，药剂为常规杀菌剂。" },
  { label: "记录预计采收时间", prompt: "记住：巫山脆李园 L-01 地块预计采收期为明年 7 月中旬。" },
];

type GroupBucket = "置顶" | "今天" | "昨天" | "近 7 天" | "更早";

function getTimeBucket(iso?: string): Exclude<GroupBucket, "置顶"> {
  if (!iso) return "更早";
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) return "更早";
  const now = new Date();
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const ts = parsed.getTime();
  const diffDays = (startOfToday - ts) / 86_400_000;
  if (ts >= startOfToday) return "今天";
  if (diffDays <= 1) return "昨天";
  if (diffDays <= 7) return "近 7 天";
  return "更早";
}

function formatExpiryDate(iso?: string): string | undefined {
  if (!iso) return undefined;
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) return iso.slice(0, 10);
  const year = parsed.getFullYear();
  const month = String(parsed.getMonth() + 1).padStart(2, "0");
  const day = String(parsed.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

function resolveFarmName(farmIdRaw: string | undefined, farms: FarmOption[]): string | undefined {
  if (!farmIdRaw) return undefined;
  const num = Number(farmIdRaw);
  const found = farms.find((f) => f.id === num || String(f.id) === farmIdRaw);
  return found ? found.name : `园区 #${farmIdRaw}`;
}

function formatFieldShort(fieldId?: string): string | undefined {
  if (!fieldId) return undefined;
  const trimmed = fieldId.trim();
  if (/^field-wushan-plum-core/i.test(trimmed)) return "L-01 核心区";
  if (/^field-wushan-plum-west/i.test(trimmed)) return "L-02 西区";
  if (/^field-wushan-plum-central/i.test(trimmed)) return "L-03 中区";
  if (/^field-wushan-plum-east/i.test(trimmed)) return "L-04 东区";
  if (/^field-wushan-plum-south/i.test(trimmed)) return "L-05 南区";
  if (/^field-wushan-plum-north/i.test(trimmed)) return "L-06 北区";
  return trimmed.length > 18 ? `${trimmed.slice(0, 16)}…` : trimmed;
}

export function HistoryAndMemoryDrawer({
  open,
  initialTab = "history",
  onClose,
  conversations,
  conversationsLoading,
  conversationsError,
  currentConversationId,
  switchingConversationId,
  onRefreshConversations,
  onSelectConversation,
  onStartNewConversation,
  onRenameConversation,
  onTogglePinConversation,
  onDeleteConversation,
  memories,
  memoriesLoading,
  pendingProposals = [],
  onConfirmProposal,
  onIgnoreProposal,
  onRevokeMemory,
  onQuickAddMemoryPrompt,
  farms,
  formatUpdatedAt,
}: HistoryAndMemoryDrawerProps) {
  const [activeTab, setActiveTab] = useState<"history" | "memory">(initialTab);
  const [searchQuery, setSearchQuery] = useState("");
  const [selectedFarmId, setSelectedFarmId] = useState<string>("ALL");
  const [memoryScopeFilter, setMemoryScopeFilter] = useState<"ALL" | CopilotMemoryView["scope"]>("ALL");
  const [revokingId, setRevokingId] = useState<string>("");
  const [proposalBusyId, setProposalBusyId] = useState<string>("");
  const [editingId, setEditingId] = useState<string>("");
  const [editingTitle, setEditingTitle] = useState<string>("");
  const [confirmDeleteId, setConfirmDeleteId] = useState<string>("");
  const [busyId, setBusyId] = useState<string>("");
  const panelRef = useRef<HTMLElement | null>(null);
  const previousFocusRef = useRef<HTMLElement | null>(null);

  useEffect(() => {
    if (open) {
      setActiveTab(initialTab);
      setEditingId("");
      setConfirmDeleteId("");
      if (typeof document !== "undefined") {
        previousFocusRef.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
        requestAnimationFrame(() => panelRef.current?.focus());
      }
      return;
    }
    const prev = previousFocusRef.current;
    if (prev && prev.isConnected) {
      previousFocusRef.current = null;
      requestAnimationFrame(() => prev.focus());
    }
  }, [open, initialTab]);

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        if (editingId) setEditingId("");
        else if (confirmDeleteId) setConfirmDeleteId("");
        else onClose();
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [open, editingId, confirmDeleteId, onClose]);

  const farmFilterOptions = useMemo(() => {
    const presentIds = new Set(
      conversations.map((c) => c.activeContext?.farmId).filter((id): id is string => Boolean(id)),
    );
    const list: Array<{ id: string; label: string }> = [{ id: "ALL", label: "全部园区" }];
    for (const farm of farms) {
      if (presentIds.has(String(farm.id)) || farms.length <= 5) {
        if (!farm.name.startsWith("PHASE_G")) {
          list.push({ id: String(farm.id), label: farm.name });
        }
      }
    }
    return list;
  }, [conversations, farms]);

  const groupedConversations = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    const filtered = conversations.filter((item) => {
      if (selectedFarmId !== "ALL" && item.activeContext?.farmId !== selectedFarmId) return false;
      if (!q) return true;
      const farmName = resolveFarmName(item.activeContext?.farmId, farms) ?? "";
      return (
        (item.title ?? "").toLowerCase().includes(q) ||
        farmName.toLowerCase().includes(q) ||
        (item.activeContext?.fieldId ?? "").toLowerCase().includes(q)
      );
    });
    const order: GroupBucket[] = ["置顶", "今天", "昨天", "近 7 天", "更早"];
    const buckets = new Map<GroupBucket, CopilotConversationListItem[]>();
    for (const key of order) buckets.set(key, []);
    for (const item of filtered) {
      const bucket: GroupBucket = item.pinned ? "置顶" : getTimeBucket(item.updatedAt);
      buckets.get(bucket)?.push(item);
    }
    return order
      .map((label) => ({ label, items: buckets.get(label) ?? [] }))
      .filter((group) => group.items.length > 0);
  }, [conversations, searchQuery, selectedFarmId, farms]);

  const visiblePendingProposals = useMemo(
    () => pendingProposals.filter((item) => !item.status || item.status === "PENDING"),
    [pendingProposals],
  );

  const filteredMemories = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    return memories.filter((item) => {
      if (memoryScopeFilter !== "ALL" && item.scope !== memoryScopeFilter) return false;
      if (!q) return true;
      const text = `${item.displayText ?? ""} ${item.key} ${item.value}`.toLowerCase();
      return text.includes(q);
    });
  }, [memories, memoryScopeFilter, searchQuery]);

  async function saveRename(conversationId: string) {
    const trimmed = editingTitle.trim();
    if (!trimmed || busyId) return;
    setBusyId(conversationId);
    try {
      await onRenameConversation(conversationId, trimmed);
      setEditingId("");
    } finally {
      setBusyId("");
    }
  }

  async function togglePin(item: CopilotConversationListItem) {
    if (busyId) return;
    setBusyId(item.conversationId);
    try {
      await onTogglePinConversation(item.conversationId, !item.pinned);
    } finally {
      setBusyId("");
    }
  }

  async function confirmDelete(conversationId: string) {
    if (busyId) return;
    setBusyId(conversationId);
    try {
      await onDeleteConversation(conversationId);
      setConfirmDeleteId("");
    } finally {
      setBusyId("");
    }
  }

  async function handleProposalAction(proposalId: string, action: "confirm" | "ignore") {
    if (proposalBusyId) return;
    setProposalBusyId(proposalId);
    try {
      if (action === "confirm") await onConfirmProposal?.(proposalId);
      else await onIgnoreProposal?.(proposalId);
    } finally {
      setProposalBusyId("");
    }
  }

  if (!open) return null;

  const drawerNode = (
    <div className="fm-drawer-backdrop" role="presentation" onClick={onClose}>
      <aside
        ref={panelRef}
        tabIndex={-1}
        className="fm-drawer-panel"
        role="dialog"
        aria-modal="true"
        aria-label="历史对话与果园记忆"
        onClick={(event) => event.stopPropagation()}
      >
        <div className="fm-drawer-head">
          <div className="fm-drawer-tabs" role="tablist" aria-label="抽屉视图切换">
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === "history"}
              className={`fm-drawer-tab${activeTab === "history" ? " is-active" : ""}`}
              onClick={() => setActiveTab("history")}
            >
              <History size={14} aria-hidden="true" />
              <span>历史对话</span>
              <span className="fm-drawer-tab__count">{conversations.length}</span>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === "memory"}
              className={`fm-drawer-tab${activeTab === "memory" ? " is-active" : ""}`}
              onClick={() => setActiveTab("memory")}
            >
              <BookMarked size={14} aria-hidden="true" />
              <span>果园记忆</span>
              <span className="fm-drawer-tab__count">{memories.length}</span>
              {visiblePendingProposals.length > 0 && (
                <span className="fm-drawer-tab__pending" title={`${visiblePendingProposals.length} 条待确认提议`}>
                  +{visiblePendingProposals.length}
                </span>
              )}
            </button>
          </div>
          <div className="fm-drawer-head__actions">
            {activeTab === "history" && (
              <button
                type="button"
                className="fm-drawer-icon-btn"
                onClick={onRefreshConversations}
                disabled={conversationsLoading}
                aria-label="刷新历史对话"
                title="刷新"
              >
                <RefreshCw size={14} aria-hidden="true" className={conversationsLoading ? "fm-spin" : ""} />
              </button>
            )}
            <button
              type="button"
              className="fm-drawer-icon-btn"
              onClick={onClose}
              aria-label="关闭抽屉"
              title="关闭 (Esc)"
            >
              <X size={16} aria-hidden="true" />
            </button>
          </div>
        </div>

        <div className="fm-drawer-search-wrap">
          <div className="fm-drawer-search">
            <Search size={14} aria-hidden="true" className="fm-drawer-search__icon" />
            <input
              type="search"
              autoComplete="off"
              value={searchQuery}
              onChange={(event) => setSearchQuery(event.target.value)}
              placeholder={activeTab === "history" ? "搜索历史对话标题或园区…" : "搜索果园偏好、认证或作业约束…"}
              aria-label={activeTab === "history" ? "搜索历史对话" : "搜索果园记忆"}
            />
            {searchQuery && (
              <button
                type="button"
                className="fm-drawer-search__clear"
                onClick={() => setSearchQuery("")}
                aria-label="清空搜索"
              >
                <X size={12} aria-hidden="true" />
              </button>
            )}
          </div>

          {activeTab === "history" ? (
            <div className="fm-drawer-filters">
              <div className="fm-drawer-chips" role="group" aria-label="按园区筛选">
                {farmFilterOptions.map((opt) => (
                  <button
                    key={opt.id}
                    type="button"
                    className={`fm-drawer-chip${selectedFarmId === opt.id ? " is-active" : ""}`}
                    onClick={() => setSelectedFarmId(opt.id)}
                  >
                    {opt.label}
                  </button>
                ))}
              </div>
              <button
                type="button"
                className="fm-drawer-new-btn"
                onClick={() => {
                  onStartNewConversation();
                  onClose();
                }}
              >
                <Plus size={13} aria-hidden="true" />
                <span>新对话</span>
              </button>
            </div>
          ) : (
            <div className="fm-drawer-chips" role="group" aria-label="按记忆范围筛选">
              {(["ALL", "FARM", "FIELD", "USER"] as const).map((scope) => (
                <button
                  key={scope}
                  type="button"
                  className={`fm-drawer-chip${memoryScopeFilter === scope ? " is-active" : ""}`}
                  onClick={() => setMemoryScopeFilter(scope)}
                >
                  {scope === "ALL" ? "全部范围" : SCOPE_LABELS[scope]}
                </button>
              ))}
            </div>
          )}
        </div>

        <div className="fm-drawer-body">
          {activeTab === "history" ? (
            <>
              {conversationsError && <div className="fm-drawer-alert">{conversationsError}</div>}
              {conversationsLoading && conversations.length === 0 ? (
                <div className="fm-drawer-empty">正在读取历史会话…</div>
              ) : groupedConversations.length === 0 ? (
                <div className="fm-drawer-empty">
                  {searchQuery || selectedFarmId !== "ALL"
                    ? "没有匹配的历史对话，试试切换园区或清空关键词。"
                    : "还没有历史对话，发起一次农事咨询后会自动保存。"}
                </div>
              ) : (
                groupedConversations.map((group) => (
                  <div className="fm-drawer-group" key={group.label}>
                    <div className="fm-drawer-group__label">{group.label}</div>
                    <div className="fm-drawer-group__list">
                      {group.items.map((item) => {
                        const isCurrent = currentConversationId === item.conversationId;
                        const isSwitching = switchingConversationId === item.conversationId;
                        const isEditing = editingId === item.conversationId;
                        const isConfirmingDelete = confirmDeleteId === item.conversationId;
                        const isBusy = busyId === item.conversationId;
                        const isProactiveThread = item.conversationId.startsWith("proactive-reminders-");
                        const farmName = resolveFarmName(item.activeContext?.farmId, farms);
                        const fieldLabel = formatFieldShort(item.activeContext?.fieldId);
                        const intentLabel = item.lastIntent ? INTENT_LABELS[item.lastIntent] : undefined;
                        return (
                          <div
                            key={item.conversationId}
                            className={`fm-history-card-wrap${isCurrent ? " is-current" : ""}${item.pinned ? " is-pinned" : ""}`}
                          >
                            {isEditing ? (
                              <div className="fm-history-inline-edit">
                                <input
                                  type="text"
                                  value={editingTitle}
                                  maxLength={120}
                                  autoFocus
                                  aria-label="编辑会话标题"
                                  onChange={(e) => setEditingTitle(e.target.value)}
                                  onKeyDown={(e) => {
                                    if (e.key === "Enter") {
                                      e.preventDefault();
                                      void saveRename(item.conversationId);
                                    } else if (e.key === "Escape") {
                                      setEditingId("");
                                    }
                                  }}
                                />
                                <button
                                  type="button"
                                  className="fm-history-inline-btn fm-history-inline-btn--primary"
                                  disabled={isBusy || !editingTitle.trim()}
                                  onClick={() => void saveRename(item.conversationId)}
                                >
                                  保存
                                </button>
                                <button
                                  type="button"
                                  className="fm-history-inline-btn"
                                  onClick={() => setEditingId("")}
                                >
                                  取消
                                </button>
                              </div>
                            ) : isConfirmingDelete ? (
                              <div className="fm-history-confirm-delete">
                                <span>确定删除这条会话记录？</span>
                                <div className="fm-history-confirm-delete__actions">
                                  <button
                                    type="button"
                                    className="fm-history-inline-btn fm-history-inline-btn--danger"
                                    disabled={isBusy}
                                    onClick={() => void confirmDelete(item.conversationId)}
                                  >
                                    {isBusy ? "删除中…" : "确认删除"}
                                  </button>
                                  <button
                                    type="button"
                                    className="fm-history-inline-btn"
                                    onClick={() => setConfirmDeleteId("")}
                                  >
                                    取消
                                  </button>
                                </div>
                              </div>
                            ) : (
                              <>
                                <button
                                  type="button"
                                  className="fm-history-card"
                                  disabled={Boolean(switchingConversationId) || isBusy}
                                  onClick={() => {
                                    onSelectConversation(item.conversationId);
                                    onClose();
                                  }}
                                >
                                  <div className="fm-history-card__top">
                                    <span className="fm-history-card__title">
                                      {isProactiveThread && <Bell size={13} aria-hidden="true" style={{ marginRight: 5, color: "#176b4d", verticalAlign: "-2px" }} />}
                                      {item.title || "未命名农事对话"}
                                    </span>
                                    {isProactiveThread && !isCurrent && (
                                      <span className="fm-history-tag fm-history-tag--farm">专属固定</span>
                                    )}
                                    {isCurrent && (
                                      <span className="fm-history-card__current">
                                        <Check size={11} aria-hidden="true" /> 当前
                                      </span>
                                    )}
                                    {isSwitching && <span className="fm-history-card__current">恢复中…</span>}
                                  </div>
                                  <div className="fm-history-card__meta">
                                    {farmName && <span className="fm-history-tag fm-history-tag--farm">{farmName}</span>}
                                    {fieldLabel && <span className="fm-history-tag">{fieldLabel}</span>}
                                    {intentLabel && <span className="fm-history-tag">{intentLabel}</span>}
                                    <span className="fm-history-meta-text">
                                      {item.turnCount} 轮 · {formatUpdatedAt(item.updatedAt)}
                                    </span>
                                  </div>
                                </button>
                                {!isProactiveThread && (
                                <div className="fm-history-card__actions">
                                  <button
                                    type="button"
                                    className={`fm-history-act-btn${item.pinned ? " is-pinned" : ""}`}
                                    disabled={isBusy}
                                    aria-label={item.pinned ? "取消置顶" : "置顶会话"}
                                    title={item.pinned ? "取消置顶" : "置顶"}
                                    onClick={() => void togglePin(item)}
                                  >
                                    {item.pinned ? <PinOff size={13} aria-hidden="true" /> : <Pin size={13} aria-hidden="true" />}
                                  </button>
                                  <button
                                    type="button"
                                    className="fm-history-act-btn"
                                    disabled={isBusy}
                                    aria-label="重命名会话"
                                    title="重命名"
                                    onClick={() => {
                                      setConfirmDeleteId("");
                                      setEditingId(item.conversationId);
                                      setEditingTitle(item.title || "");
                                    }}
                                  >
                                    <Pencil size={13} aria-hidden="true" />
                                  </button>
                                  <button
                                    type="button"
                                    className="fm-history-act-btn fm-history-act-btn--danger"
                                    disabled={isBusy}
                                    aria-label="删除会话"
                                    title="删除"
                                    onClick={() => {
                                      setEditingId("");
                                      setConfirmDeleteId(item.conversationId);
                                    }}
                                  >
                                    <Trash2 size={13} aria-hidden="true" />
                                  </button>
                                </div>
                                )}
                              </>
                            )}
                          </div>
                        );
                      })}
                    </div>
                  </div>
                ))
              )}
            </>
          ) : (
            <>
              {visiblePendingProposals.length > 0 && (
                <section className="fm-memory-pending" aria-label="待确认提议">
                  <div className="fm-memory-pending__header">
                    <span className="fm-memory-pending__title">
                      待确认提议 ({visiblePendingProposals.length})
                    </span>
                    <span className="fm-memory-pending__hint">确认后立即写入长期记忆</span>
                  </div>
                  <div className="fm-memory-pending__list">
                    {visiblePendingProposals.map((proposal) => {
                      const isUpdate = proposal.proposalAction === "UPDATE";
                      const hasDiff = isUpdate && Boolean(proposal.existingValue);
                      const expiryLabel = formatExpiryDate(proposal.expiresAt);
                      const isBusy = proposalBusyId === proposal.proposalId;
                      return (
                        <div className="fm-memory-pending__card" key={proposal.proposalId}>
                          <div className="fm-memory-pending__tags">
                            <span className="fm-history-tag fm-history-tag--farm">
                              {SCOPE_LABELS[proposal.scope] ?? proposal.scope}
                            </span>
                            <span className={`fm-memory-action-tag ${isUpdate ? "is-update" : "is-add"}`}>
                              {isUpdate ? "更新冲突" : "新增记忆"}
                            </span>
                            {expiryLabel && (
                              <span className="fm-memory-card__expiry">
                                <Clock size={11} aria-hidden="true" />
                                <span>有效期至 {expiryLabel}</span>
                              </span>
                            )}
                          </div>
                          {hasDiff && (
                            <div className="fm-memory-pending__diff">
                              <span className="fm-memory-pending__diff-old">{proposal.existingValue}</span>
                              <ArrowRight size={12} className="fm-memory-pending__diff-arrow" aria-hidden="true" />
                              <span className="fm-memory-pending__diff-new">{proposal.displayText}</span>
                            </div>
                          )}
                          <p className="fm-memory-pending__text">{proposal.displayText}</p>
                          {proposal.evidenceQuote && (
                            <div className="fm-memory-pending__quote">
                              <Quote size={11} aria-hidden="true" />
                              <span>依据原话：“{proposal.evidenceQuote}”</span>
                            </div>
                          )}
                          <div className="fm-memory-pending__actions">
                            <button
                              type="button"
                              className="fm-memory-pending__btn fm-memory-pending__btn--primary"
                              disabled={Boolean(proposalBusyId)}
                              onClick={() => void handleProposalAction(proposal.proposalId, "confirm")}
                            >
                              <Check size={12} aria-hidden="true" />
                              <span>{isBusy ? "处理中…" : "确认保存"}</span>
                            </button>
                            <button
                              type="button"
                              className="fm-memory-pending__btn"
                              disabled={Boolean(proposalBusyId)}
                              onClick={() => void handleProposalAction(proposal.proposalId, "ignore")}
                            >
                              <X size={12} aria-hidden="true" />
                              <span>忽略</span>
                            </button>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                </section>
              )}

              <div className="fm-memory-quick">
                <div className="fm-memory-quick__title">
                  <Sparkles size={13} aria-hidden="true" />
                  <span>快捷录入果园前提（点一下自动填入对话框）</span>
                </div>
                <div className="fm-memory-quick__chips">
                  {QUICK_MEMORY_TEMPLATES.map((tpl) => (
                    <button
                      key={tpl.label}
                      type="button"
                      className="fm-memory-quick__btn"
                      onClick={() => {
                        onQuickAddMemoryPrompt(tpl.prompt);
                        onClose();
                      }}
                    >
                      + {tpl.label}
                    </button>
                  ))}
                </div>
              </div>

              {memoriesLoading && memories.length === 0 ? (
                <div className="fm-drawer-empty">正在读取果园长期记忆…</div>
              ) : filteredMemories.length === 0 ? (
                <div className="fm-drawer-empty">
                  {searchQuery || memoryScopeFilter !== "ALL"
                    ? "没有匹配的记忆条目。"
                    : "暂无已记住的果园偏好。在对话中说「记住：…」或点击上方快捷录入，后续施药与排程会自动复用。"}
                </div>
              ) : (
                <div className="fm-memory-list">
                  {filteredMemories.map((memory) => {
                    const expiryLabel = formatExpiryDate(memory.expiresAt);
                    return (
                      <div className="fm-memory-card" key={memory.memoryId}>
                        <div className="fm-memory-card__head">
                          <div className="fm-memory-card__tags">
                            <span className="fm-history-tag fm-history-tag--farm">
                              {SCOPE_LABELS[memory.scope] ?? memory.scope}
                            </span>
                            <span className="fm-history-tag">
                              {MEMORY_TYPE_LABELS[memory.type] ?? "农事记忆"}
                            </span>
                            {expiryLabel && (
                              <span className="fm-memory-card__expiry" title={`有效期至 ${expiryLabel}`}>
                                <Clock size={11} aria-hidden="true" />
                                <span>有效期至 {expiryLabel}</span>
                              </span>
                            )}
                          </div>
                          <button
                            type="button"
                            className="fm-memory-card__revoke"
                            disabled={revokingId === memory.memoryId}
                            onClick={async () => {
                              setRevokingId(memory.memoryId);
                              try {
                                await onRevokeMemory(memory.memoryId);
                              } finally {
                                setRevokingId("");
                              }
                            }}
                            title="撤销这条记忆"
                          >
                            <Trash2 size={12} aria-hidden="true" />
                            <span>{revokingId === memory.memoryId ? "撤销中…" : "撤销"}</span>
                          </button>
                        </div>
                        <p className="fm-memory-card__text">
                          {memory.displayText || `${memory.key}：${memory.value}`}
                        </p>
                        {memory.updatedAt && (
                          <div className="fm-memory-card__time">
                            更新于 {formatUpdatedAt(memory.updatedAt)}
                          </div>
                        )}
                      </div>
                    );
                  })}
                </div>
              )}
            </>
          )}
        </div>
      </aside>
    </div>
  );

  return typeof document !== "undefined" ? createPortal(drawerNode, document.body) : drawerNode;
}
