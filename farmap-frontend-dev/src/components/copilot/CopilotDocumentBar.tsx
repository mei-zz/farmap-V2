import { useRef, useState } from "react";
import { Alert, Modal, Popconfirm, Progress, Radio, Tag, Tooltip } from "antd";
import {
  AlertTriangle,
  ArrowDownCircle,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  FileText,
  Layers,
  Loader2,
  Paperclip,
  RotateCcw,
  ShieldCheck,
  Sparkles,
  Trash2,
  UploadCloud,
  X,
} from "lucide-react";
import {
  ALLOWED_DOC_EXTENSIONS,
  MAX_USER_DOC_BYTES,
  deleteUserDocument,
  downgradeUserDocumentToSession,
  formatDocStatusMeta,
  formatFileSize,
  retryUserDocumentOcr,
  uploadUserDocument,
  validateUserDocFile,
  type RequestedUploadMode,
  type UploadProgressState,
  type UserDocumentItem,
} from "@/features/copilot/documentUploadService";

export const MAX_BATCH_UPLOAD_FILES = 5;

export type ActiveDocUploadItem = {
  tempId: string;
  file: File;
  mode: RequestedUploadMode;
  progress: UploadProgressState;
  error?: string;
};

type Props = {
  sessionId?: string;
  ensureSessionId: () => Promise<string | undefined>;
  documents: UserDocumentItem[];
  activeUploads?: ActiveDocUploadItem[];
  onRetryUpload?: (item: ActiveDocUploadItem) => void;
  onDismissUpload?: (tempId: string) => void;
  onDocumentsChange: (updater: (prev: UserDocumentItem[]) => UserDocumentItem[]) => void;
  onAskAboutDocument?: (doc: UserDocumentItem) => void;
  disabled?: boolean;
};

export function CopilotDocumentCapsules({
  sessionId,
  documents,
  activeUploads = [],
  onRetryUpload,
  onDismissUpload,
  onDocumentsChange,
  onAskAboutDocument,
}: Pick<
  Props,
  "sessionId" | "documents" | "activeUploads" | "onRetryUpload" | "onDismissUpload" | "onDocumentsChange" | "onAskAboutDocument"
>) {
  const [busyDocId, setBusyDocId] = useState<string>();
  const [trayExpanded, setTrayExpanded] = useState(false);

  if (!documents.length && !activeUploads.length) return null;

  const shouldCollapse = documents.length >= 3;
  const overlayCount = documents.filter((d) => d.track === "USER_OVERLAY").length;
  const sessionCount = documents.length - overlayCount;
  const showDocList = !shouldCollapse || trayExpanded;

  const handleDowngrade = async (doc: UserDocumentItem) => {
    setBusyDocId(doc.docId);
    try {
      const res = await downgradeUserDocumentToSession(doc.docId, sessionId);
      onDocumentsChange((prev) =>
        prev.map((d) =>
          d.docId === doc.docId
            ? { ...(res.document ?? d), track: "SESSION_ONLY", status: res.document?.status ?? "SESSION_READY" }
            : d,
        ),
      );
    } finally {
      setBusyDocId(undefined);
    }
  };

  const handleRetryOcr = async (doc: UserDocumentItem) => {
    setBusyDocId(doc.docId);
    try {
      const res = await retryUserDocumentOcr(doc.docId);
      onDocumentsChange((prev) =>
        prev.map((d) =>
          d.docId === doc.docId
            ? { ...(res.document ?? d), status: res.status ?? "OCR_PROCESSING", errorMessage: null }
            : d,
        ),
      );
    } finally {
      setBusyDocId(undefined);
    }
  };

  const handleDelete = async (doc: UserDocumentItem) => {
    setBusyDocId(doc.docId);
    try {
      onDocumentsChange((prev) => prev.map((d) => (d.docId === doc.docId ? { ...d, status: "DELETING" } : d)));
      await deleteUserDocument(doc.docId);
      onDocumentsChange((prev) => prev.filter((d) => d.docId !== doc.docId));
    } finally {
      setBusyDocId(undefined);
    }
  };

  return (
    <div className="farmap-doc-capsules" aria-label="当前会话与已上传文档附件">
      {activeUploads.map((item) => {
        const p = item.progress;
        const statusText = item.error
          ? item.error
          : p.phase === "HASHING"
            ? "校验文件指纹中…"
            : p.phase === "INIT"
              ? "初始化分块传输中…"
              : p.phase === "UPLOADING"
                ? p.retryingPart
                  ? `网络波动重试分块 #${p.retryingPart}（${p.completedParts}/${p.totalParts} 块）…`
                  : `上传中 ${p.percent}%（${p.completedParts}/${p.totalParts} 块）`
                : "快车道解析与农事分流中…";
        return (
          <div key={item.tempId} className="farmap-doc-capsule is-uploading">
            <div className="farmap-doc-capsule__head">
              <UploadCloud size={14} aria-hidden="true" color={item.error ? "#dc2626" : "#176b4d"} />
              <span className="farmap-doc-capsule__name" title={item.file.name}>
                {item.file.name}
              </span>
              <span className="farmap-doc-capsule__size">{formatFileSize(item.file.size)}</span>
              <Tag color={item.error ? "error" : "processing"} style={{ marginInlineEnd: 0, fontSize: 11 }}>
                {item.error ? "上传中断" : `${p.percent}%`}
              </Tag>
            </div>
            {!item.error && (
              <Progress percent={p.percent} size="small" showInfo={false} strokeColor="#176b4d" style={{ margin: "2px 0" }} />
            )}
            <div className="farmap-doc-capsule__meta">
              <span className="farmap-doc-capsule__status" style={item.error ? { color: "#dc2626" } : undefined}>
                {item.error ? <AlertTriangle size={12} /> : <Loader2 size={12} className="farmap-spin" />}
                <span>{statusText}</span>
              </span>
              <div className="farmap-doc-capsule__actions">
                {item.error && onRetryUpload && (
                  <button
                    type="button"
                    className="farmap-doc-capsule__btn"
                    onClick={() => onRetryUpload(item)}
                  >
                    <RotateCcw size={12} /> 断点续传
                  </button>
                )}
                {onDismissUpload && (
                  <button
                    type="button"
                    className="farmap-doc-capsule__btn"
                    onClick={() => onDismissUpload(item.tempId)}
                    aria-label="移除上传项"
                  >
                    <X size={12} />
                  </button>
                )}
              </div>
            </div>
          </div>
        );
      })}
      {shouldCollapse && (
        <button
          type="button"
          className="farmap-doc-tray-toggle"
          onClick={() => setTrayExpanded((prev) => !prev)}
          aria-expanded={trayExpanded}
        >
          <span className="farmap-doc-tray-toggle__summary">
            <Layers size={13} aria-hidden="true" />
            <strong>已关联 {documents.length} 份文档</strong>
            <span className="farmap-doc-tray-toggle__breakdown">
              {overlayCount > 0 ? `${overlayCount} 份农事叠加` : null}
              {overlayCount > 0 && sessionCount > 0 ? " / " : null}
              {sessionCount > 0 ? `${sessionCount} 份本会话` : null}
            </span>
          </span>
          <span className="farmap-doc-tray-toggle__action">
            {trayExpanded ? (
              <>收起 <ChevronUp size={13} /></>
            ) : (
              <>展开查看 <ChevronDown size={13} /></>
            )}
          </span>
        </button>
      )}
      {showDocList && documents.map((doc) => {
        const meta = formatDocStatusMeta(doc);
        const isOverlay = doc.track === "USER_OVERLAY";
        const busy = busyDocId === doc.docId || doc.status === "DELETING";
        return (
          <div key={doc.docId} className={`farmap-doc-capsule is-${isOverlay ? "overlay" : "session"}`}>
            <div className="farmap-doc-capsule__head">
              <FileText size={14} aria-hidden="true" />
              <span className="farmap-doc-capsule__name" title={doc.fileName}>
                {doc.fileName}
              </span>
              <span className="farmap-doc-capsule__size">{formatFileSize(doc.fileSize)}</span>
              <Tag color={isOverlay ? "green" : "geekblue"} style={{ marginInlineEnd: 0, fontSize: 11 }}>
                {isOverlay ? "农事叠加层" : "仅当前会话"}
              </Tag>
            </div>
            <div className="farmap-doc-capsule__meta">
              <span className="farmap-doc-capsule__status">
                {meta.spinning ? (
                  <Loader2 size={12} className="farmap-spin" />
                ) : meta.needsRetry ? (
                  <AlertTriangle size={12} color="#d97706" />
                ) : (
                  <CheckCircle2 size={12} />
                )}
                <span>{meta.label}</span>
              </span>
              <div className="farmap-doc-capsule__actions">
                {meta.needsRetry && (
                  <Tooltip title="重新触发扫描件 OCR 解析">
                    <button
                      type="button"
                      className="farmap-doc-capsule__btn"
                      onClick={() => void handleRetryOcr(doc)}
                      disabled={busy}
                    >
                      <RotateCcw size={12} /> 重新 OCR
                    </button>
                  </Tooltip>
                )}
                {onAskAboutDocument && doc.status !== "DELETING" && doc.status !== "FAILED" && (
                  <Tooltip title="围绕该文档快速提问">
                    <button
                      type="button"
                      className="farmap-doc-capsule__btn"
                      onClick={() => onAskAboutDocument(doc)}
                      disabled={busy}
                    >
                      <Sparkles size={12} /> 提问
                    </button>
                  </Tooltip>
                )}
                {isOverlay && doc.status !== "DELETING" && (
                  <Popconfirm
                    title="降级为仅当前会话？"
                    description="将从您的个人农事叠加图谱移除，仅保留在本次会话临时上下文中。"
                    okText="确认降级"
                    cancelText="取消"
                    okButtonProps={{ danger: true }}
                    onConfirm={() => void handleDowngrade(doc)}
                  >
                    <button type="button" className="farmap-doc-capsule__btn" disabled={busy}>
                      <ArrowDownCircle size={12} /> 仅本次会话
                    </button>
                  </Popconfirm>
                )}
                <Popconfirm
                  title="删除该文档并清理云端存储？"
                  description="将同步清理个人叠加图谱、向量索引及腾讯云 COS 中的原始与派生文件，系统基座图谱不受影响。"
                  okText="确认删除"
                  cancelText="取消"
                  okButtonProps={{ danger: true }}
                  onConfirm={() => void handleDelete(doc)}
                >
                  <button
                    type="button"
                    className="farmap-doc-capsule__btn is-danger"
                    disabled={busy}
                    aria-label={`删除文档 ${doc.fileName}`}
                  >
                    <Trash2 size={12} />
                  </button>
                </Popconfirm>
              </div>
            </div>
          </div>
        );
      })}
    </div>
  );
}

export function CopilotDocumentUploadTrigger({
  ensureSessionId,
  onDocumentsChange,
  disabled,
}: Pick<Props, "ensureSessionId" | "onDocumentsChange" | "disabled">) {
  const [open, setOpen] = useState(false);
  const [mode, setMode] = useState<RequestedUploadMode>("AUTO");
  const [selectedFiles, setSelectedFiles] = useState<File[]>([]);
  const [currentFileIdx, setCurrentFileIdx] = useState(0);
  const [error, setError] = useState<string>("");
  const [hint, setHint] = useState<string>("");
  const [uploading, setUploading] = useState(false);
  const [progress, setProgress] = useState<UploadProgressState | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const abortRef = useRef<AbortController | null>(null);

  const pickFiles = (incoming: FileList | File[] | null) => {
    setError("");
    setHint("");
    if (!incoming || incoming.length === 0) return;
    const list = Array.from(incoming);
    const valid: File[] = [];
    const errors: string[] = [];
    for (const file of list) {
      const err = validateUserDocFile(file);
      if (err) {
        errors.push(`《${file.name}》：${err}`);
      } else {
        valid.push(file);
      }
    }
    setSelectedFiles((prev) => {
      const merged = [...prev];
      for (const f of valid) {
        if (!merged.some((e) => e.name === f.name && e.size === f.size)) {
          merged.push(f);
        }
      }
      if (merged.length > MAX_BATCH_UPLOAD_FILES) {
        errors.push(`单次最多同时上传 ${MAX_BATCH_UPLOAD_FILES} 个文档，已保留前 ${MAX_BATCH_UPLOAD_FILES} 个。`);
        return merged.slice(0, MAX_BATCH_UPLOAD_FILES);
      }
      return merged;
    });
    if (errors.length > 0) setError(errors.join("；"));
  };

  const handleStartUpload = async () => {
    if (!selectedFiles.length || uploading) return;
    setError("");
    setHint("");
    setUploading(true);
    const controller = new AbortController();
    abortRef.current = controller;
    const failedFiles: File[] = [];
    const errors: string[] = [];
    let lastHint = "";
    try {
      const sid = await ensureSessionId();
      for (let i = 0; i < selectedFiles.length; i += 1) {
        if (controller.signal.aborted) break;
        const file = selectedFiles[i];
        setCurrentFileIdx(i);
        try {
          const res = await uploadUserDocument(file, {
            sessionId: sid,
            requestedMode: mode,
            onProgress: (p) => setProgress(p),
            signal: controller.signal,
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
          onDocumentsChange((prev) => [item, ...prev.filter((d) => d.docId !== item.docId)]);
          lastHint = res.userHint || "上传完成，可立即在对话框提问。";
        } catch (err) {
          failedFiles.push(file);
          errors.push(`《${file.name}》：${err instanceof Error ? err.message : "上传失败"}`);
        }
      }
      if (failedFiles.length === 0) {
        setHint(
          selectedFiles.length > 1
            ? `已完成 ${selectedFiles.length} 份文档快车道入库，可立即提问。`
            : lastHint || "上传完成，可立即在对话框提问。",
        );
        setSelectedFiles([]);
        setProgress(null);
        window.setTimeout(() => setOpen(false), 750);
      } else {
        setSelectedFiles(failedFiles);
        setError(`${errors.join("；")}（网络恢复后点击“开始上传”即可断点续传未完成文件）`);
      }
    } finally {
      setUploading(false);
      abortRef.current = null;
    }
  };

  const handleClose = () => {
    if (uploading) {
      abortRef.current?.abort();
    }
    setOpen(false);
    setError("");
    setHint("");
    setProgress(null);
  };

  return (
    <>
      <button
        type="button"
        className="fm-icon-btn"
        disabled={disabled}
        onClick={() => setOpen(true)}
        aria-label="上传文档（PDF/Word/PPT/Markdown，最大 20MB，支持多选与拖拽）"
        title="上传文档（≤20MB，支持多选、拖拽与断点续传）"
      >
        <Paperclip size={16} aria-hidden="true" />
      </button>

      <Modal
        title={
          <span style={{ display: "inline-flex", alignItems: "center", gap: 8 }}>
            <UploadCloud size={18} color="#176b4d" />
            上传对话文档（≤ 20 MB · 支持批量多选与弱网断点续传）
          </span>
        }
        open={open}
        onCancel={handleClose}
        onOk={() => void handleStartUpload()}
        okText={
          uploading
            ? `上传中（${currentFileIdx + 1}/${selectedFiles.length}）…`
            : selectedFiles.length > 1
              ? `开始上传（${selectedFiles.length} 份文档）`
              : "开始上传"
        }
        okButtonProps={{ disabled: selectedFiles.length === 0 || uploading, loading: uploading }}
        cancelText={uploading ? "中止上传" : "关闭"}
        destroyOnHidden
        width={540}
      >
        <div style={{ display: "flex", flexDirection: "column", gap: 14, paddingTop: 6 }}>
          <div
            onDragOver={(e) => e.preventDefault()}
            onDrop={(e) => {
              e.preventDefault();
              pickFiles(e.dataTransfer.files);
            }}
            onClick={() => !uploading && inputRef.current?.click()}
            style={{
              border: "1.5px dashed #8fb5a2",
              borderRadius: 10,
              padding: "18px 16px",
              textAlign: "center",
              cursor: uploading ? "not-allowed" : "pointer",
              background: "#f7fbf9",
            }}
          >
            <input
              ref={inputRef}
              type="file"
              multiple
              style={{ display: "none" }}
              accept={ALLOWED_DOC_EXTENSIONS.map((e) => `.${e}`).join(",")}
              onChange={(e) => {
                pickFiles(e.target.files);
                e.target.value = "";
              }}
            />
            <UploadCloud size={26} color="#176b4d" style={{ marginBottom: 6 }} />
            <div style={{ fontWeight: 600, color: "#143328" }}>
              {selectedFiles.length > 0
                ? `已选择 ${selectedFiles.length} 份文档（点击可继续追加，单批最多 ${MAX_BATCH_UPLOAD_FILES} 份）`
                : "点击或拖拽 1~5 份文档到此区域（也可直接拖入底部输入框自动上传）"}
            </div>
            <div style={{ fontSize: 12, color: "#536c59", marginTop: 4 }}>
              支持 PDF / DOCX / PPTX / TXT / Markdown / 图片 · 严格限制 ≤ {MAX_USER_DOC_BYTES / (1024 * 1024)} MB · 大于 2 MB 自动 1 MB 分块并发续传
            </div>
          </div>

          {selectedFiles.length > 0 && (
            <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
              {selectedFiles.map((f, idx) => (
                <div
                  key={`${f.name}-${f.size}`}
                  style={{
                    display: "flex",
                    alignItems: "center",
                    justifyContent: "space-between",
                    gap: 8,
                    padding: "6px 10px",
                    borderRadius: 8,
                    border: "1px solid #dce7e0",
                    background: uploading && idx === currentFileIdx ? "#eef8f2" : "#fff",
                    fontSize: 12,
                  }}
                >
                  <span style={{ display: "inline-flex", alignItems: "center", gap: 6, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                    <FileText size={13} color="#176b4d" />
                    <strong>{f.name}</strong>
                    <span style={{ color: "#64748b" }}>({formatFileSize(f.size)})</span>
                  </span>
                  {!uploading && (
                    <button
                      type="button"
                      aria-label={`移除 ${f.name}`}
                      onClick={() => setSelectedFiles((prev) => prev.filter((_, i) => i !== idx))}
                      style={{ border: "none", background: "transparent", cursor: "pointer", color: "#64748b", padding: 2 }}
                    >
                      <X size={13} />
                    </button>
                  )}
                </div>
              ))}
            </div>
          )}

          <div style={{ background: "#f8faf9", borderRadius: 8, padding: "10px 12px", border: "1px solid #e4ece7" }}>
            <div style={{ fontSize: 12, fontWeight: 600, color: "#143328", marginBottom: 6, display: "flex", alignItems: "center", gap: 6 }}>
              <Layers size={14} color="#176b4d" /> 文档分流策略（不修改系统脆李基座图谱）
            </div>
            <Radio.Group
              value={mode}
              onChange={(e) => setMode(e.target.value as RequestedUploadMode)}
              disabled={uploading}
              style={{ display: "flex", flexDirection: "column", gap: 6 }}
            >
              <Radio value="AUTO">
                <strong>自动识别</strong>
                <span style={{ fontSize: 12, color: "#5a6b61", marginLeft: 6 }}>
                  农事相关自动叠加到个人知识图谱；非农事自动隔离为仅本次会话
                </span>
              </Radio>
              <Radio value="SESSION_ONLY">
                <strong>仅本次会话问答</strong>
                <span style={{ fontSize: 12, color: "#5a6b61", marginLeft: 6 }}>
                  不建图、不入个人知识库，切换新对话后自动消失
                </span>
              </Radio>
              <Radio value="USER_OVERLAY">
                <strong>沉淀到我的农事知识库</strong>
                <span style={{ fontSize: 12, color: "#5a6b61", marginLeft: 6 }}>
                  经门禁确认为农事相关后写入个人叠加图谱（非农事自动锁回会话态）
                </span>
              </Radio>
            </Radio.Group>
          </div>

          {progress && (
            <div>
              <Progress percent={progress.percent} size="small" strokeColor="#176b4d" />
              <div style={{ fontSize: 12, color: "#536c59", display: "flex", justifyContent: "space-between" }}>
                <span>
                  {progress.phase === "HASHING" && "正在校验文件 SHA-256（支持秒传）…"}
                  {progress.phase === "INIT" && "正在向后端签发对象存储分块会话…"}
                  {progress.phase === "UPLOADING" && (
                    progress.retryingPart
                      ? `弱网自动重试分块 #${progress.retryingPart}（已完成 ${progress.completedParts}/${progress.totalParts}）…`
                      : `${progress.resumed ? "断点续传中" : "分块稳定上传中"}：${progress.completedParts}/${progress.totalParts} 块`
                  )}
                  {progress.phase === "COMPLETING" && "快车道文本提取与领域门禁判定中（1~3秒）…"}
                  {progress.phase === "DONE" && "快车道已就绪！"}
                </span>
                <span>{formatFileSize(progress.loadedBytes)} / {formatFileSize(progress.totalBytes)}</span>
              </div>
            </div>
          )}

          {error && <Alert type="error" showIcon title={error} />}
          {hint && <Alert type="success" showIcon title={hint} />}

          <div style={{ fontSize: 11.5, color: "#64748b", display: "flex", alignItems: "center", gap: 6 }}>
            <ShieldCheck size={13} color="#176b4d" />
            <span>个人农事文档仅作用于您的专属叠加层；用药安全红线（石硫合剂混配禁忌、花期防伤蜂、采前 PHI、2026 禁限用名录）始终以系统规范为准。</span>
          </div>
        </div>
      </Modal>
    </>
  );
}
