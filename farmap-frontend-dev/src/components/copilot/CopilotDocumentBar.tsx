import { useRef, useState } from "react";
import { Alert, Modal, Popconfirm, Progress, Radio, Tag, Tooltip } from "antd";
import {
  ArrowDownCircle,
  CheckCircle2,
  FileText,
  Layers,
  Loader2,
  Paperclip,
  ShieldCheck,
  Sparkles,
  Trash2,
  UploadCloud,
} from "lucide-react";
import {
  ALLOWED_DOC_EXTENSIONS,
  MAX_USER_DOC_BYTES,
  deleteUserDocument,
  downgradeUserDocumentToSession,
  formatFileSize,
  uploadUserDocument,
  validateUserDocFile,
  type RequestedUploadMode,
  type UploadProgressState,
  type UserDocumentItem,
} from "@/features/copilot/documentUploadService";

type Props = {
  sessionId?: string;
  ensureSessionId: () => Promise<string | undefined>;
  documents: UserDocumentItem[];
  onDocumentsChange: (updater: (prev: UserDocumentItem[]) => UserDocumentItem[]) => void;
  onAskAboutDocument?: (doc: UserDocumentItem) => void;
  disabled?: boolean;
};

function statusBadgeMeta(doc: UserDocumentItem): { label: string; color: string; spinning?: boolean } {
  const st = doc.status;
  if (st === "OVERLAY_INDEXED") {
    return {
      label: `图文与农事图谱已就绪${doc.mediaCount ? ` · ${doc.mediaCount} 图/表` : ""}`,
      color: "green",
    };
  }
  if (st === "MEDIA_AND_KG_READY") {
    return {
      label: `图文图表已就绪${doc.mediaCount ? ` · ${doc.mediaCount} 图/表` : ""}`,
      color: "blue",
    };
  }
  if (st === "OCR_PROCESSING") {
    return { label: "检测到扫描件，正在加速 OCR…", color: "gold", spinning: true };
  }
  if (st === "DEEP_PROCESSING") {
    return { label: "已可提问 · 后台深度解析配图与图谱中…", color: "processing", spinning: true };
  }
  if (st === "FAST_READY") {
    return doc.track === "USER_OVERLAY"
      ? { label: "已就绪，可提问 · 后台正在升级图文与图谱", color: "cyan", spinning: true }
      : { label: "已就绪，可提问 · 仅当前会话有效", color: "default" };
  }
  if (st === "DELETING") {
    return { label: "正在清理图谱、向量与 COS…", color: "warning", spinning: true };
  }
  if (st === "FAILED") {
    return { label: doc.errorMessage || "处理失败", color: "error" };
  }
  return { label: st || "处理中", color: "default" };
}

export function CopilotDocumentCapsules({
  sessionId,
  documents,
  onDocumentsChange,
  onAskAboutDocument,
}: Pick<Props, "sessionId" | "documents" | "onDocumentsChange" | "onAskAboutDocument">) {
  const [busyDocId, setBusyDocId] = useState<string>();

  if (!documents.length) return null;

  const handleDowngrade = async (doc: UserDocumentItem) => {
    setBusyDocId(doc.docId);
    try {
      const res = await downgradeUserDocumentToSession(doc.docId, sessionId);
      onDocumentsChange((prev) =>
        prev.map((d) =>
          d.docId === doc.docId
            ? { ...(res.document ?? d), track: "SESSION_ONLY", status: res.document?.status ?? "FAST_READY" }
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
      {documents.map((doc) => {
        const meta = statusBadgeMeta(doc);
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
                {meta.spinning ? <Loader2 size={12} className="farmap-spin" /> : <CheckCircle2 size={12} />}
                <span>{meta.label}</span>
              </span>
              <div className="farmap-doc-capsule__actions">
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
  const [selectedFile, setSelectedFile] = useState<File | null>(null);
  const [error, setError] = useState<string>("");
  const [hint, setHint] = useState<string>("");
  const [uploading, setUploading] = useState(false);
  const [progress, setProgress] = useState<UploadProgressState | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const abortRef = useRef<AbortController | null>(null);

  const pickFile = (file: File | null) => {
    setError("");
    setHint("");
    if (!file) {
      setSelectedFile(null);
      return;
    }
    const err = validateUserDocFile(file);
    if (err) {
      setError(err);
      setSelectedFile(null);
      return;
    }
    setSelectedFile(file);
  };

  const handleStartUpload = async () => {
    if (!selectedFile || uploading) return;
    setError("");
    setHint("");
    setUploading(true);
    const controller = new AbortController();
    abortRef.current = controller;
    try {
      const sid = await ensureSessionId();
      const res = await uploadUserDocument(selectedFile, {
        sessionId: sid,
        requestedMode: mode,
        onProgress: (p) => setProgress(p),
        signal: controller.signal,
      });
      const item: UserDocumentItem = res.document ?? {
        docId: res.docId,
        sessionId: sid,
        fileName: selectedFile.name,
        fileSize: selectedFile.size,
        track: res.track,
        domainClassification: res.domainClassification,
        cropScope: res.cropScope,
        classificationReason: res.classificationReason,
        status: res.status,
        isScanned: res.isScanned,
        chunkCount: res.fastChunkCount,
      };
      onDocumentsChange((prev) => [item, ...prev.filter((d) => d.docId !== item.docId)]);
      setHint(res.userHint || "上传完成，可立即在对话框提问。");
      setSelectedFile(null);
      setProgress(null);
      window.setTimeout(() => setOpen(false), 750);
    } catch (err) {
      setError(err instanceof Error ? err.message : "上传失败，网络恢复后再次选择同一文件可断点续传。");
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
        aria-label="上传文档（PDF/Word/PPT/Markdown，最大 20MB）"
        title="上传文档（≤20MB，支持断点续传与农事叠加分流）"
      >
        <Paperclip size={16} aria-hidden="true" />
      </button>

      <Modal
        title={
          <span style={{ display: "inline-flex", alignItems: "center", gap: 8 }}>
            <UploadCloud size={18} color="#176b4d" />
            上传对话文档（≤ 20 MB · 弱网断点续传）
          </span>
        }
        open={open}
        onCancel={handleClose}
        onOk={() => void handleStartUpload()}
        okText={uploading ? "上传与快车道解析中…" : "开始上传"}
        okButtonProps={{ disabled: !selectedFile || uploading, loading: uploading }}
        cancelText={uploading ? "中止上传" : "关闭"}
        destroyOnHidden
        width={540}
      >
        <div style={{ display: "flex", flexDirection: "column", gap: 14, paddingTop: 6 }}>
          <div
            onDragOver={(e) => e.preventDefault()}
            onDrop={(e) => {
              e.preventDefault();
              pickFile(e.dataTransfer.files?.[0] ?? null);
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
              style={{ display: "none" }}
              accept={ALLOWED_DOC_EXTENSIONS.map((e) => `.${e}`).join(",")}
              onChange={(e) => {
                pickFile(e.target.files?.[0] ?? null);
                e.target.value = "";
              }}
            />
            <UploadCloud size={26} color="#176b4d" style={{ marginBottom: 6 }} />
            <div style={{ fontWeight: 600, color: "#143328" }}>
              {selectedFile
                ? `${selectedFile.name}（${formatFileSize(selectedFile.size)}）`
                : "点击或拖拽文件到此区域"}
            </div>
            <div style={{ fontSize: 12, color: "#536c59", marginTop: 4 }}>
              支持 PDF / DOCX / PPTX / TXT / Markdown / 图片 · 严格限制 ≤ {MAX_USER_DOC_BYTES / (1024 * 1024)} MB · 大于 2 MB 自动 1 MB 分块并发续传
            </div>
          </div>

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

          {error && <Alert type="error" showIcon message={error} />}
          {hint && <Alert type="success" showIcon message={hint} />}

          <div style={{ fontSize: 11.5, color: "#64748b", display: "flex", alignItems: "center", gap: 6 }}>
            <ShieldCheck size={13} color="#176b4d" />
            <span>个人农事文档仅作用于您的专属叠加层；用药安全红线（石硫合剂混配禁忌、花期防伤蜂、采前 PHI、2026 禁限用名录）始终以系统规范为准。</span>
          </div>
        </div>
      </Modal>
    </>
  );
}
