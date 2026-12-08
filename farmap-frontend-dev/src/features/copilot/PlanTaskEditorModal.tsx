import { useEffect, useRef, useState } from "react";
import { Modal } from "antd";
import { Bell, CalendarDays, Check, LoaderCircle, Mic, MicOff, Play, Sparkles, Trash2 } from "lucide-react";
import { permanence } from "@/utils/permanence";
import {
  createOperationsPlanTask,
  deleteOperationsPlanTask,
  formatOperationsPlanDraft,
  listFarmFieldsForPlan,
  operationsViewErrorMessage,
  startOperationsPlanTask,
  updateOperationsPlanTask,
  type OperationsTaskViewItem,
  type PlanFieldOption,
} from "./operationsTaskViewsService";

type SpeechRecognitionEventLike = {
  results: {
    length: number;
    [index: number]: { [index: number]: { transcript: string } };
  };
};
type SpeechRecognitionLike = {
  lang: string;
  continuous: boolean;
  interimResults: boolean;
  onresult: ((event: SpeechRecognitionEventLike) => void) | null;
  onerror: ((event: { error?: string }) => void) | null;
  onend: (() => void) | null;
  start: () => void;
  stop: () => void;
};
type SpeechWindow = Window & {
  SpeechRecognition?: new () => SpeechRecognitionLike;
  webkitSpeechRecognition?: new () => SpeechRecognitionLike;
};

export type PlanTaskEditorModalProps = {
  open: boolean;
  farmId: number;
  defaultFieldId?: string;
  initialDate?: string;
  editingTask?: OperationsTaskViewItem;
  onClose: () => void;
  onSaved: (message: string) => void;
  onOpenAuditDetail?: (taskId: string) => void;
};

function extractTime(remindAt?: string): string {
  if (!remindAt) return "08:00";
  const trimmed = remindAt.trim().replace("T", " ");
  if (trimmed.length >= 16 && /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}/.test(trimmed)) {
    return trimmed.slice(11, 16);
  }
  if (/^\d{2}:\d{2}$/.test(trimmed)) return trimmed;
  return "08:00";
}

function normalizePriority(value?: string): "HIGH" | "MEDIUM" | "LOW" {
  const u = (value ?? "").toUpperCase();
  if (u === "HIGH" || u === "URGENT") return "HIGH";
  if (u === "LOW" || u === "PREVENTIVE") return "LOW";
  return "MEDIUM";
}

export function PlanTaskEditorModal({
  open,
  farmId,
  defaultFieldId,
  initialDate,
  editingTask,
  onClose,
  onSaved,
  onOpenAuditDetail,
}: PlanTaskEditorModalProps) {
  const token = permanence.token.useToken();
  const isEdit = Boolean(editingTask);

  const [fields, setFields] = useState<PlanFieldOption[]>([]);
  const [rawInput, setRawInput] = useState("");
  const [voiceListening, setVoiceListening] = useState(false);
  const [voiceError, setVoiceError] = useState("");
  const recognitionRef = useRef<SpeechRecognitionLike | null>(null);
  const voiceBaseRef = useRef("");

  const [formatting, setFormatting] = useState(false);
  const [formattedReady, setFormattedReady] = useState(false);
  const [summaryNote, setSummaryNote] = useState("");
  const [formattedBy, setFormattedBy] = useState<string>("");

  const [title, setTitle] = useState("");
  const [fieldId, setFieldId] = useState("");
  const [scheduledFor, setScheduledFor] = useState("");
  const [remindTime, setRemindTime] = useState("08:00");
  const [remindEnabled, setRemindEnabled] = useState(true);
  const [priority, setPriority] = useState<"HIGH" | "MEDIUM" | "LOW">("MEDIUM");
  const [detail, setDetail] = useState("");

  const [saving, setSaving] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [error, setError] = useState("");

  useEffect(() => {
    if (!open || farmId <= 0) return;
    let active = true;
    void listFarmFieldsForPlan(farmId, token).then((items) => {
      if (!active) return;
      setFields(items);
      setFieldId((current) => current || defaultFieldId || items[0]?.fieldId || "");
    }).catch(() => undefined);
    return () => { active = false; };
  }, [open, farmId, defaultFieldId, token]);

  useEffect(() => {
    if (!open) {
      recognitionRef.current?.stop();
      setVoiceListening(false);
      return;
    }
    setError("");
    setVoiceError("");
    setConfirmDelete(false);
    setSaving(false);
    setDeleting(false);
    setSummaryNote("");
    setFormattedBy("");

    if (editingTask) {
      setTitle(editingTask.title || "");
      setFieldId(editingTask.fieldId || defaultFieldId || "");
      setScheduledFor(editingTask.scheduledFor?.slice(0, 10) || initialDate || "");
      setRemindTime(extractTime(editingTask.remindAt));
      setRemindEnabled(editingTask.remindEnabled !== false);
      setPriority(normalizePriority(editingTask.priority));
      setDetail(editingTask.goal || "");
      setRawInput(editingTask.goal || editingTask.title || "");
      setFormattedReady(true);
    } else {
      const dateStr = initialDate || new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Shanghai" }).format(new Date());
      setTitle("");
      setFieldId(defaultFieldId || "");
      setScheduledFor(dateStr);
      setRemindTime("08:00");
      setRemindEnabled(true);
      setPriority("MEDIUM");
      setDetail("");
      setRawInput("");
      setFormattedReady(false);
    }
  }, [open, editingTask, initialDate, defaultFieldId]);

  function toggleVoice() {
    if (typeof window === "undefined") return;
    setVoiceError("");
    if (voiceListening) {
      recognitionRef.current?.stop();
      setVoiceListening(false);
      return;
    }
    const w = window as SpeechWindow;
    const Ctor = w.SpeechRecognition ?? w.webkitSpeechRecognition;
    if (!Ctor) {
      setVoiceError("当前浏览器不支持语音输入，请使用最新版 Chrome 或 Edge。");
      return;
    }
    let rec = recognitionRef.current;
    if (!rec) {
      rec = new Ctor();
      rec.lang = "zh-CN";
      rec.continuous = true;
      rec.interimResults = true;
      rec.onresult = (event) => {
        let spoken = "";
        for (let i = 0; i < event.results.length; i += 1) {
          spoken += event.results[i]?.[0]?.transcript ?? "";
        }
        const prefix = voiceBaseRef.current.trim();
        const trimmed = spoken.trim();
        setRawInput(trimmed ? `${prefix}${prefix ? " " : ""}${trimmed}` : prefix);
      };
      rec.onerror = (event) => {
        if (event.error && event.error !== "aborted") {
          setVoiceError("语音识别失败，请检查麦克风权限后重试。");
        }
        setVoiceListening(false);
      };
      rec.onend = () => setVoiceListening(false);
      recognitionRef.current = rec;
    }
    voiceBaseRef.current = rawInput;
    try {
      rec.start();
      setVoiceListening(true);
    } catch {
      setVoiceError("无法启动语音听写，请重试。");
      setVoiceListening(false);
    }
  }

  async function handleAiFormat() {
    const content = rawInput.trim();
    if (!content) {
      setError("请先输入或语音口述计划内容，再进行 AI 智能整理。");
      return;
    }
    if (voiceListening) {
      recognitionRef.current?.stop();
      setVoiceListening(false);
    }
    setFormatting(true);
    setError("");
    try {
      const draft = await formatOperationsPlanDraft({
        farmId,
        rawText: content,
        defaultDate: scheduledFor || initialDate,
        defaultFieldId: fieldId || defaultFieldId,
      }, token);
      setTitle(draft.title);
      if (draft.fieldId) setFieldId(draft.fieldId);
      if (draft.scheduledFor) setScheduledFor(draft.scheduledFor);
      setRemindEnabled(draft.remindEnabled);
      setRemindTime(extractTime(draft.remindAt));
      setPriority(draft.priority);
      setDetail(draft.detail);
      setSummaryNote(draft.summaryNote || "已完成智能排版，请确认后加入日历。");
      setFormattedBy(draft.formattedBy || "LLM");
      setFormattedReady(true);
    } catch (reason: unknown) {
      setError(operationsViewErrorMessage(reason, "AI 整理排版失败，请稍后重试。"));
    } finally {
      setFormatting(false);
    }
  }

  async function handleConfirmSave() {
    const cleanTitle = title.trim();
    if (!cleanTitle) {
      setError("请先点击「AI 智能整理排版」生成规范标题，或填写计划标题。");
      return;
    }
    const cleanDate = scheduledFor.trim();
    const remindAt = remindEnabled && cleanDate ? `${cleanDate} ${remindTime || "08:00"}` : undefined;
    setSaving(true);
    setError("");
    try {
      if (isEdit && editingTask) {
        await updateOperationsPlanTask(editingTask.taskId, {
          title: cleanTitle,
          detail: detail.trim() || cleanTitle,
          fieldId: fieldId || editingTask.fieldId,
          priority,
          scheduledFor: cleanDate || undefined,
          remindAt,
          remindEnabled,
          version: editingTask.version,
        }, token);
        onSaved(`已更新计划「${cleanTitle}」${remindAt ? `（提醒：${remindAt}）` : ""}。`);
      } else {
        await createOperationsPlanTask({
          farmId,
          fieldId: fieldId || fields[0]?.fieldId,
          title: cleanTitle,
          detail: detail.trim() || rawInput.trim() || cleanTitle,
          priority,
          scheduledFor: cleanDate || undefined,
          remindAt,
          remindEnabled,
        }, token);
        onSaved(`已确认并加入日历：「${cleanTitle}」${remindAt ? `（将于 ${remindAt} 由 Agent 提醒）` : ""}。`);
      }
      onClose();
    } catch (reason: unknown) {
      setError(operationsViewErrorMessage(reason, isEdit ? "保存修改失败" : "创建计划失败"));
    } finally {
      setSaving(false);
    }
  }

  async function handleDelete() {
    if (!editingTask) return;
    setDeleting(true);
    setError("");
    try {
      await deleteOperationsPlanTask(editingTask.taskId, token);
      onSaved(`已删除计划「${editingTask.title}」。`);
      onClose();
    } catch (reason: unknown) {
      setError(operationsViewErrorMessage(reason, "删除计划失败"));
    } finally {
      setDeleting(false);
    }
  }

  async function handleQuickStart() {
    if (!editingTask) return;
    setSaving(true);
    setError("");
    try {
      await startOperationsPlanTask(editingTask.taskId, token);
      onSaved(`计划「${editingTask.title}」已标记为执行中。`);
      onClose();
    } catch (reason: unknown) {
      setError(operationsViewErrorMessage(reason, "开始执行失败"));
    } finally {
      setSaving(false);
    }
  }

  const canQuickStart = editingTask && (editingTask.status === "OPEN" || editingTask.status === "ASSIGNED");

  return (
    <Modal
      open={open}
      onCancel={onClose}
      footer={null}
      width={620}
      zIndex={1300}
      destroyOnHidden
      title={
        <div className="farmap-plan-modal__title">
          <CalendarDays size={18} aria-hidden="true" />
          <span>{isEdit ? "编辑农事计划" : `新增农事计划${scheduledFor ? ` · ${scheduledFor}` : ""}`}</span>
        </div>
      }
      className="farmap-plan-modal"
    >
      <div className="farmap-plan-modal__body">
        <section className="farmap-plan-modal__nl-box">
          <div className="farmap-plan-modal__nl-head">
            <label htmlFor="farmap-plan-raw-input">
              <strong>自然语言 / 语音输入</strong>
              <span>可直接口述或粘贴大白话，AI 将自动提炼统一日历格式，确认后再展示</span>
            </label>
            <button
              type="button"
              className={`farmap-plan-modal__voice-btn${voiceListening ? " is-listening" : ""}`}
              onClick={toggleVoice}
              disabled={formatting || saving}
            >
              {voiceListening ? <MicOff size={14} /> : <Mic size={14} />}
              {voiceListening ? "停止录音" : "语音输入"}
            </button>
          </div>
          <textarea
            id="farmap-plan-raw-input"
            rows={3}
            value={rawInput}
            placeholder="例如：明天早上叫老张去 L-01 核心区喷一遍石硫合剂清园，顺便检查一下排水沟有没有堵，七点半提醒我别忘了"
            onChange={(event) => setRawInput(event.target.value)}
            disabled={formatting || saving}
          />
          {voiceError && <p className="farmap-plan-modal__hint is-error">{voiceError}</p>}
          <div className="farmap-plan-modal__nl-actions">
            <button
              type="button"
              className="farmap-plan-modal__ai-btn"
              onClick={() => void handleAiFormat()}
              disabled={formatting || saving || !rawInput.trim()}
            >
              {formatting ? <LoaderCircle size={14} className="is-spin" /> : <Sparkles size={14} />}
              {formatting ? "大模型正在总结排版…" : formattedReady ? "重新 AI 智能整理排版" : "AI 智能整理并预览"}
            </button>
            {!formattedReady && (
              <button
                type="button"
                className="farmap-plan-modal__ghost-btn"
                onClick={() => setFormattedReady(true)}
                disabled={formatting || saving}
              >
                直接手动填写
              </button>
            )}
          </div>
        </section>

        {formattedReady && (
          <section className="farmap-plan-modal__preview" aria-label="计划排版确认预览">
            <div className="farmap-plan-modal__preview-head">
              <div>
                <span className="farmap-plan-modal__pill-label">日历展示预览</span>
                <span className="farmap-plan-modal__calendar-pill">
                  <span>计划</span>
                  {title.trim() || "请确认规范标题"}
                </span>
              </div>
              {summaryNote && (
                <p className="farmap-plan-modal__summary-note">
                  <Sparkles size={12} aria-hidden="true" />
                  <span>{summaryNote}{formattedBy === "LLM" ? "（大模型已排版）" : ""}</span>
                </p>
              )}
            </div>

            <div className="farmap-plan-modal__grid">
              <label className="is-full">
                规范计划标题（日历展示）
                <input
                  type="text"
                  maxLength={120}
                  value={title}
                  placeholder="如：石硫合剂清园喷施"
                  onChange={(event) => setTitle(event.target.value)}
                  disabled={saving}
                />
              </label>

              <label>
                关联地块
                <select value={fieldId} onChange={(event) => setFieldId(event.target.value)} disabled={saving}>
                  {fields.length === 0 && <option value={fieldId || ""}>{editingTask?.fieldName || "默认地块"}</option>}
                  {fields.map((f) => (
                    <option key={f.fieldId} value={f.fieldId}>{f.name}</option>
                  ))}
                </select>
              </label>

              <label>
                优先级
                <select
                  value={priority}
                  onChange={(event) => setPriority(event.target.value as "HIGH" | "MEDIUM" | "LOW")}
                  disabled={saving}
                >
                  <option value="HIGH">高优先级</option>
                  <option value="MEDIUM">常规计划</option>
                  <option value="LOW">低优先级 / 观察</option>
                </select>
              </label>

              <label>
                计划日期
                <input
                  type="date"
                  value={scheduledFor}
                  onChange={(event) => setScheduledFor(event.target.value)}
                  disabled={saving}
                />
              </label>

              <label>
                <span className="farmap-plan-modal__remind-label">
                  <Bell size={12} aria-hidden="true" />
                  Agent 到期提醒时间（默认 08:00）
                </span>
                <div className="farmap-plan-modal__remind-row">
                  <input
                    type="time"
                    value={remindTime}
                    disabled={!remindEnabled || saving}
                    onChange={(event) => setRemindTime(event.target.value || "08:00")}
                  />
                  <label className="farmap-plan-modal__switch">
                    <input
                      type="checkbox"
                      checked={remindEnabled}
                      disabled={saving}
                      onChange={(event) => setRemindEnabled(event.target.checked)}
                    />
                    <span>开启提醒</span>
                  </label>
                </div>
              </label>

              <label className="is-full">
                排版后的作业说明
                <textarea
                  rows={4}
                  value={detail}
                  placeholder="条理化作业要点与注意事项…"
                  onChange={(event) => setDetail(event.target.value)}
                  disabled={saving}
                />
              </label>
            </div>
          </section>
        )}

        {error && <p className="farmap-plan-modal__error" role="alert">{error}</p>}

        <footer className="farmap-plan-modal__footer">
          <div className="farmap-plan-modal__footer-left">
            {isEdit && editingTask && (
              <>
                {confirmDelete ? (
                  <button
                    type="button"
                    className="farmap-plan-modal__danger-btn"
                    onClick={() => void handleDelete()}
                    disabled={deleting || saving}
                  >
                    <Trash2 size={13} />
                    {deleting ? "正在删除…" : "确认删除"}
                  </button>
                ) : (
                  <button
                    type="button"
                    className="farmap-plan-modal__ghost-btn is-danger"
                    onClick={() => setConfirmDelete(true)}
                    disabled={deleting || saving}
                  >
                    <Trash2 size={13} />
                    删除
                  </button>
                )}
                {canQuickStart && (
                  <button
                    type="button"
                    className="farmap-plan-modal__ghost-btn"
                    onClick={() => void handleQuickStart()}
                    disabled={saving || deleting}
                  >
                    <Play size={13} />
                    开始执行
                  </button>
                )}
                {onOpenAuditDetail && (
                  <button
                    type="button"
                    className="farmap-plan-modal__ghost-btn"
                    onClick={() => {
                      const id = editingTask.taskId;
                      onClose();
                      onOpenAuditDetail(id);
                    }}
                    disabled={saving || deleting}
                  >
                    执行反馈/日志
                  </button>
                )}
              </>
            )}
          </div>
          <div className="farmap-plan-modal__footer-right">
            <button type="button" className="farmap-plan-modal__ghost-btn" onClick={onClose} disabled={saving || deleting}>
              取消
            </button>
            <button
              type="button"
              className="farmap-plan-modal__primary-btn"
              onClick={() => void handleConfirmSave()}
              disabled={saving || deleting || formatting || !formattedReady || !title.trim()}
            >
              {saving ? <LoaderCircle size={14} className="is-spin" /> : <Check size={14} />}
              {saving ? "正在保存…" : isEdit ? "保存修改" : "确认并加入日历"}
            </button>
          </div>
        </footer>
      </div>
    </Modal>
  );
}
