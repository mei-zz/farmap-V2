import { useCallback, useEffect, useState } from "react";
import { Alert, Button, Card, Empty, Image, Modal, Popconfirm, Progress, Radio, Skeleton, Spin, Tag, Typography } from "antd";
import {
  AlertTriangle,
  ArrowDownCircle,
  CheckCircle2,
  Eye,
  FileText,
  Images,
  Loader2,
  RefreshCw,
  RotateCcw,
  ShieldCheck,
  Sparkles,
  Trash2,
  UploadCloud,
} from "lucide-react";
import {
  ALLOWED_DOC_EXTENSIONS,
  MEDIA_FALLBACK_SVG,
  deleteUserDocument,
  downgradeUserDocumentToSession,
  formatDocStatusMeta,
  formatFileSize,
  formatMediaTypeLabel,
  formatTrackLabel,
  getUserDocumentDetail,
  listUserDocuments,
  retryUserDocumentOcr,
  sanitizeMediaText,
  subscribeUserDocumentEvents,
  uploadUserDocument,
  validateUserDocFile,
  type RequestedUploadMode,
  type UploadProgressState,
  type UserDocMediaUnit,
  type UserDocumentItem,
} from "@/features/copilot/documentUploadService";

const { Text } = Typography;

type ParsedTableData = { headers: string[]; rows: string[][] };

/** Parses structuredDataJson or raw Markdown pipe table into headers + rows for compact table rendering (N4). */
function parseStructuredTable(unit: UserDocMediaUnit): ParsedTableData | null {
  if (unit.structuredDataJson) {
    try {
      const parsed = JSON.parse(unit.structuredDataJson) as {
        columns?: unknown[];
        rows?: unknown[];
      };
      if (Array.isArray(parsed.columns) && parsed.columns.length >= 2) {
        const headers = parsed.columns.map((c) => String(c ?? "").replace(/[\u0000-\u001F\uFFFD]/g, "").trim());
        const rows = Array.isArray(parsed.rows)
          ? parsed.rows
              .filter((r): r is unknown[] => Array.isArray(r))
              .map((r) => headers.map((_, idx) => String(r[idx] ?? "").replace(/[\u0000-\u001F\uFFFD]/g, "").trim()))
          : [];
        if (headers.some(Boolean)) return { headers, rows };
      }
    } catch {
      /* fall through to Markdown parsing */
    }
  }
  const raw = (unit.detailedDescription ?? "").replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F\uFFFD]/g, "");
  if (!raw.includes("|")) return null;
  const pipeLines = raw
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.startsWith("|") && line.endsWith("|") && line.split("|").length >= 4);
  if (pipeLines.length < 2) return null;
  const parsedRows: string[][] = [];
  for (const line of pipeLines) {
    if (/^\|[\s:\-|]+\|$/.test(line)) continue;
    const cells = line
      .slice(1, -1)
      .split("|")
      .map((cell) => cell.replace(/\\\|/g, "|").trim());
    if (cells.length >= 2) parsedRows.push(cells);
  }
  if (parsedRows.length < 1) return null;
  const headers = parsedRows[0];
  const rows = parsedRows.slice(1).map((r) => headers.map((_, idx) => r[idx] ?? ""));
  return { headers, rows };
}

type Props = {
  onGraphChanged?: () => void;
  onAsk?: (prompt: string) => void;
};

export function UserDocumentsPanel({ onGraphChanged, onAsk }: Props) {
  const [docs, setDocs] = useState<UserDocumentItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string>();
  const [notice, setNotice] = useState<string>();
  const [uploadMode, setUploadMode] = useState<RequestedUploadMode>("AUTO");
  const [uploading, setUploading] = useState(false);
  const [progress, setProgress] = useState<UploadProgressState | null>(null);
  const [detailDoc, setDetailDoc] = useState<UserDocumentItem | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);

  const loadDocs = useCallback(async () => {
    setLoading(true);
    setError(undefined);
    try {
      const items = await listUserDocuments({ track: "ALL" });
      setDocs(items);
    } catch (err) {
      setError(err instanceof Error ? err.message : "加载个人文档列表失败");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadDocs();
  }, [loadDocs]);

  useEffect(() => {
    const controller = new AbortController();
    void subscribeUserDocumentEvents((eventName, payload) => {
      if (payload.docId) {
        setDocs((prev) => {
          if (eventName === "DELETED" || payload.status === "DELETED") {
            return prev.filter((d) => d.docId !== payload.docId);
          }
          if (payload.document) {
            const exists = prev.some((d) => d.docId === payload.docId);
            return exists
              ? prev.map((d) => (d.docId === payload.docId ? { ...d, ...payload.document } : d))
              : [payload.document, ...prev];
          }
          return prev.map((d) =>
            d.docId === payload.docId
              ? { ...d, status: payload.status ?? d.status, track: payload.track ?? d.track }
              : d,
          );
        });
        if (["OVERLAY_INDEXED", "DELETED", "DOWNGRADED"].includes(eventName)) {
          onGraphChanged?.();
        }
      }
    }, controller.signal);
    return () => controller.abort();
  }, [onGraphChanged]);

  const handleFileSelected = async (file: File | null) => {
    if (!file || uploading) return;
    const err = validateUserDocFile(file);
    if (err) {
      setError(err);
      return;
    }
    setError(undefined);
    setNotice(undefined);
    setUploading(true);
    try {
      const res = await uploadUserDocument(file, {
        requestedMode: uploadMode,
        onProgress: (p) => setProgress(p),
      });
      setNotice(res.userHint || "文档上传完成，正在后台深度解析图文与农事叠加图谱。");
      await loadDocs();
      onGraphChanged?.();
    } catch (e) {
      setError(e instanceof Error ? e.message : "上传失败");
    } finally {
      setUploading(false);
      setProgress(null);
    }
  };

  const handleInspect = async (docId: string) => {
    setDetailLoading(true);
    try {
      const full = await getUserDocumentDetail(docId);
      setDetailDoc(full);
    } catch (e) {
      setError(e instanceof Error ? e.message : "读取文档详情失败");
    } finally {
      setDetailLoading(false);
    }
  };

  const handleDelete = async (doc: UserDocumentItem) => {
    try {
      const res = await deleteUserDocument(doc.docId);
      setDocs((prev) => prev.filter((d) => d.docId !== doc.docId));
      setNotice(
        `已彻底删除《${doc.fileName}》（清理 COS 对象 ${res.cosDeletedObjects ?? 0} 个，剥离个人叠加图谱实体 ${res.removedKgEntities ?? 0} 个、关系 ${res.removedKgEdges ?? 0} 条；系统基座图谱零受损）。`,
      );
      onGraphChanged?.();
    } catch (e) {
      setError(e instanceof Error ? e.message : "删除失败");
    }
  };

  const handleDowngrade = async (doc: UserDocumentItem) => {
    try {
      await downgradeUserDocumentToSession(doc.docId);
      setNotice(`已将《${doc.fileName}》从个人农事叠加层降级为会话临时态。`);
      await loadDocs();
      onGraphChanged?.();
    } catch (e) {
      setError(e instanceof Error ? e.message : "降级失败");
    }
  };

  const handleRetryOcr = async (doc: UserDocumentItem) => {
    try {
      setError(undefined);
      const res = await retryUserDocumentOcr(doc.docId);
      setNotice(res.message || `已重新提交《${doc.fileName}》进行 OCR 识别。`);
      await loadDocs();
    } catch (e) {
      setError(e instanceof Error ? e.message : "重试 OCR 失败");
    }
  };

  const overlayDocs = docs.filter((d) => d.track === "USER_OVERLAY");
  const sessionDocs = docs.filter((d) => d.track === "SESSION_ONLY");

  return (
    <section style={{ display: "flex", flexDirection: "column", gap: 16 }}>
      <Card
        size="small"
        style={{ borderRadius: 14, borderColor: "var(--fm-border, #e6e2d8)", background: "var(--fm-surface, #fcfbf8)" }}
        title={
          <span style={{ display: "inline-flex", alignItems: "center", gap: 8, color: "var(--fm-ink, #1e2a24)" }}>
            <UploadCloud size={17} color="var(--fm-success, #3d7a52)" />
            上传我的农事资料（自动叠加到个人知识图谱 · 系统基座只读不变）
          </span>
        }
        extra={
          <Button size="small" icon={<RefreshCw size={13} />} onClick={() => void loadDocs()} loading={loading}>
            刷新列表
          </Button>
        }
      >
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 12 }}>
          <Radio.Group value={uploadMode} onChange={(e) => setUploadMode(e.target.value as RequestedUploadMode)} disabled={uploading}>
            <Radio value="AUTO">自动分流（推荐）</Radio>
            <Radio value="USER_OVERLAY">沉淀到我的农事知识库</Radio>
            <Radio value="SESSION_ONLY">仅会话临时问答</Radio>
          </Radio.Group>
          <label
            style={{
              display: "inline-flex",
              alignItems: "center",
              gap: 6,
              padding: "8px 16px",
              borderRadius: 10,
              background: uploading ? "var(--fm-disabled-bg, #d8d4ca)" : "var(--fm-pine, #152820)",
              color: uploading ? "var(--fm-ink-disabled, #8a867c)" : "var(--fm-pine-ink, #fcfbf8)",
              fontWeight: 600,
              cursor: uploading ? "not-allowed" : "pointer",
            }}
          >
            <UploadCloud size={15} />
            <span>{uploading ? "分块上传中…" : "选择文档（≤ 20 MB）"}</span>
            <input
              type="file"
              style={{ display: "none" }}
              disabled={uploading}
              accept={ALLOWED_DOC_EXTENSIONS.map((e) => `.${e}`).join(",")}
              onChange={(e) => {
                void handleFileSelected(e.target.files?.[0] ?? null);
                e.target.value = "";
              }}
            />
          </label>
        </div>
        {progress && (
          <div style={{ marginTop: 10 }}>
            <Progress percent={progress.percent} size="small" strokeColor="#3D7A52" />
            <Text type="secondary" style={{ fontSize: 12 }}>
              {progress.phase === "UPLOADING"
                ? `分块上传 ${progress.completedParts}/${progress.totalParts}（${formatFileSize(progress.loadedBytes)} / ${formatFileSize(progress.totalBytes)}）`
                : "正在执行快车道文本提取与领域门禁判定…"}
            </Text>
          </div>
        )}
        <div style={{ marginTop: 10, fontSize: 12, color: "var(--fm-ink-secondary, #4a554e)", display: "flex", alignItems: "center", gap: 6 }}>
          <ShieldCheck size={14} color="var(--fm-success, #3d7a52)" />
          <span>支持 PDF/DOCX/PPTX/TXT/MD/图片（≤20 MB）；农事相关文档将自动裁切配图/图表并写入您的个人叠加层，删除文档时连带清空腾讯云 COS 与个人图谱增量。</span>
        </div>
      </Card>

      {error && <Alert type="error" showIcon closable onClose={() => setError(undefined)} title={error} />}
      {notice && <Alert type="success" showIcon closable onClose={() => setNotice(undefined)} title={notice} />}

      <Card
        size="small"
        style={{ borderRadius: 14, borderColor: "var(--fm-border, #e6e2d8)", background: "var(--fm-surface, #fcfbf8)" }}
        title={<span>我的农事叠加知识库（{overlayDocs.length} 篇）</span>}
      >
        {loading ? (
          <div style={{ padding: 24, textAlign: "center" }}><Spin /></div>
        ) : overlayDocs.length === 0 ? (
          <Empty description="暂无个人农事叠加文档，上传脆李种植/病虫害/施肥资料后将自动叠加到您的专属知识图谱。" />
        ) : (
          <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
            {overlayDocs.map((doc) => {
              const statusMeta = formatDocStatusMeta(doc);
              return (
              <div
                key={doc.docId}
                style={{
                  display: "flex",
                  flexWrap: "wrap",
                  alignItems: "center",
                  justifyContent: "space-between",
                  gap: 10,
                  padding: "11px 14px",
                  borderRadius: 12,
                  border: "1px solid var(--fm-border, #e6e2d8)",
                  background: "var(--fm-surface-elevated, #ffffff)",
                }}
              >
                <div style={{ display: "flex", flexDirection: "column", gap: 4, minWidth: 240, flex: 1 }}>
                  <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                    <FileText size={15} color="var(--fm-overlay, #5b4fa8)" />
                    <strong style={{ color: "var(--fm-ink, #1e2a24)" }}>{doc.fileName}</strong>
                    <Tag style={{ background: "var(--fm-overlay-soft, #f2f0fa)", color: "var(--fm-overlay-ink, #473c8b)", borderColor: "var(--fm-overlay-border, #cec7eb)" }}>
                      农事叠加 · {doc.cropScope === "plum" ? "巫山脆李" : "通用农艺"}
                    </Tag>
                    <Tag color={statusMeta.color}>
                      <span style={{ display: "inline-flex", alignItems: "center", gap: 4 }}>
                        {statusMeta.spinning ? (
                          <Loader2 size={11} />
                        ) : statusMeta.needsRetry ? (
                          <AlertTriangle size={11} />
                        ) : (
                          <CheckCircle2 size={11} />
                        )}
                        {statusMeta.label}
                      </span>
                    </Tag>
                  </div>
                  <div style={{ fontSize: 12, color: "var(--fm-ink-secondary, #4a554e)" }}>
                    {formatFileSize(doc.fileSize)} · {doc.chunkCount ?? 0} 条文本切片 · {doc.mediaCount ?? 0} 张提取配图/图表
                    {doc.classificationReason ? ` · ${doc.classificationReason}` : ""}
                  </div>
                </div>
                <div style={{ display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
                  {statusMeta.needsRetry && (
                    <Button size="small" type="primary" ghost icon={<RotateCcw size={13} />} onClick={() => void handleRetryOcr(doc)}>
                      重新 OCR 解析
                    </Button>
                  )}
                  <Button size="small" icon={<Eye size={13} />} onClick={() => void handleInspect(doc.docId)}>
                    图文详情
                  </Button>
                  {onAsk && (
                    <Button
                      size="small"
                      icon={<Sparkles size={13} />}
                      onClick={() => onAsk(`请结合系统规范和我上传的《${doc.fileName}》分析关键农事建议与安全注意事项。`)}
                    >
                      问 AI
                    </Button>
                  )}
                  <Popconfirm
                    title="降级为仅会话临时文档？"
                    description="将从个人农事叠加图谱移除。"
                    okText="确认降级"
                    cancelText="取消"
                    okButtonProps={{ danger: true }}
                    onConfirm={() => void handleDowngrade(doc)}
                  >
                    <Button size="small" icon={<ArrowDownCircle size={13} />}>仅会话</Button>
                  </Popconfirm>
                  <Popconfirm
                    title="彻底删除该文档？"
                    description="将同步清理个人叠加图谱、Milvus 向量以及腾讯云 COS 中的原始文档和裁切配图（系统基座图谱完全不受影响）。"
                    okText="确认删除"
                    cancelText="取消"
                    okButtonProps={{ danger: true }}
                    onConfirm={() => void handleDelete(doc)}
                  >
                    <Button size="small" danger icon={<Trash2 size={13} />}>删除</Button>
                  </Popconfirm>
                </div>
              </div>
              );
            })}
          </div>
        )}
      </Card>

      {sessionDocs.length > 0 && (
        <Card
          size="small"
          style={{ borderRadius: 14, borderColor: "var(--fm-border, #e6e2d8)", background: "var(--fm-surface, #fcfbf8)" }}
          title={<span>仅当前会话临时文档（{sessionDocs.length} 篇 · 不写入知识图谱，到期自动清理）</span>}
        >
          <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
            {sessionDocs.map((doc) => {
              const statusMeta = formatDocStatusMeta(doc);
              return (
              <div
                key={doc.docId}
                style={{
                  display: "flex",
                  flexWrap: "wrap",
                  alignItems: "center",
                  justifyContent: "space-between",
                  gap: 10,
                  padding: "9px 12px",
                  borderRadius: 10,
                  border: "1px solid var(--fm-border, #e6e2d8)",
                  background: "var(--fm-surface-hover, #f8f6f1)",
                }}
              >
                <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 6 }}>
                  <strong style={{ color: "var(--fm-ink, #1e2a24)" }}>{doc.fileName}</strong>
                  <Tag style={{ background: "var(--fm-surface-subtle, #f2efe8)", color: "var(--fm-ink-secondary, #4a554e)", borderColor: "var(--fm-border-strong, #dfdbd2)" }}>仅当前会话</Tag>
                  <Tag color={statusMeta.color}>{statusMeta.label}</Tag>
                  <span style={{ fontSize: 12, color: "var(--fm-ink-muted, #7d7a72)" }}>
                    {formatFileSize(doc.fileSize)} · {doc.classificationReason || "已物理隔离于农业图谱"}
                  </span>
                </div>
                <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                  {statusMeta.needsRetry && (
                    <Button size="small" icon={<RotateCcw size={13} />} onClick={() => void handleRetryOcr(doc)}>
                      重新 OCR 解析
                    </Button>
                  )}
                  {(doc.mediaCount ?? 0) > 0 && (
                    <Button size="small" icon={<Eye size={13} />} onClick={() => void handleInspect(doc.docId)}>
                      图文详情
                    </Button>
                  )}
                  <Popconfirm
                    title="删除临时文档及云端文件？"
                    okText="确认删除"
                    cancelText="取消"
                    okButtonProps={{ danger: true }}
                    onConfirm={() => void handleDelete(doc)}
                  >
                    <Button size="small" danger icon={<Trash2 size={13} />}>删除</Button>
                  </Popconfirm>
                </div>
              </div>
              );
            })}
          </div>
        </Card>
      )}

      <Modal
        open={Boolean(detailDoc)}
        onCancel={() => setDetailDoc(null)}
        footer={null}
        width={760}
        title={
          <span style={{ display: "inline-flex", alignItems: "center", gap: 8, color: "var(--fm-ink, #1e2a24)" }}>
            <Images size={17} color="var(--fm-success, #3d7a52)" />
            {detailDoc?.fileName} · 图文对齐与提取详情
          </span>
        }
      >
        {detailLoading ? (
          <div style={{ padding: 24, textAlign: "center" }}><Spin /></div>
        ) : detailDoc ? (
          <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
            <div style={{ fontSize: 12, color: "var(--fm-ink-secondary, #4a554e)", display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8 }}>
              <Tag
                style={
                  detailDoc.track === "USER_OVERLAY"
                    ? { background: "var(--fm-overlay-soft, #f2f0fa)", color: "var(--fm-overlay-ink, #5b4fa8)", borderColor: "var(--fm-overlay-border, #d6cff0)" }
                    : { background: "var(--fm-surface-subtle, #f2efe8)", color: "var(--fm-ink-secondary, #4a554e)", borderColor: "var(--fm-border-strong, #dfdbd2)" }
                }
              >
                {formatTrackLabel(detailDoc.track)}
              </Tag>
              <Tag color={formatDocStatusMeta(detailDoc).color}>
                {formatDocStatusMeta(detailDoc).label}
              </Tag>
              <span>
                {formatFileSize(detailDoc.fileSize)}
                {detailDoc.pageCount ? ` · 共 ${detailDoc.pageCount} 页` : ""}
                {` · ${detailDoc.chunkCount ?? 0} 条切片 · ${detailDoc.mediaUnits?.length ?? detailDoc.mediaCount ?? 0} 个视觉/表格单元`}
              </span>
              {detailDoc.downloadUrl && (
                <a href={detailDoc.downloadUrl} target="_blank" rel="noreferrer" style={{ color: "var(--fm-success, #3d7a52)", fontWeight: 600 }}>下载原文件</a>
              )}
            </div>
            {(detailDoc.mediaUnits?.length ?? 0) === 0 ? (
              detailDoc.status === "DEEP_PROCESSING" || detailDoc.status === "OCR_PROCESSING" ? (
                <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fill, minmax(220px, 1fr))", gap: 12 }}>
                  {[0, 1].map((idx) => (
                    <Card key={idx} size="small" style={{ borderRadius: 12, borderColor: "var(--fm-border, #e6e2d8)" }}>
                      <Skeleton.Image active style={{ width: "100%", height: 120 }} />
                      <Skeleton active paragraph={{ rows: 2 }} title={false} style={{ marginTop: 10 }} />
                    </Card>
                  ))}
                </div>
              ) : (
                <Empty description="该文档暂无提取的图片/图表单元（纯文本或扫描件待重试）。" />
              )
            ) : (
              <Image.PreviewGroup>
                <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fill, minmax(220px, 1fr))", gap: 12 }}>
                  {detailDoc.mediaUnits!.map((m) => {
                    const cleanCaption = sanitizeMediaText(m.captionText || m.labelCn, detailDoc.fileName);
                    const parsedTable = m.mediaType === "TABLE" ? parseStructuredTable(m) : null;
                    const cleanDesc = parsedTable ? "" : sanitizeMediaText(m.detailedDescription, detailDoc.fileName);
                    return (
                      <Card
                        key={m.mediaId}
                        size="small"
                        style={{
                          borderRadius: 12,
                          borderColor: "var(--fm-border, #e6e2d8)",
                          background: "var(--fm-surface, #fcfbf8)",
                          gridColumn: parsedTable ? "1 / -1" : undefined,
                        }}
                      >
                        <div style={{ display: "flex", justifyContent: "space-between", marginBottom: 6 }}>
                          <Tag
                            style={
                              m.mediaType === "TABLE"
                                ? { background: "var(--fm-overlay-soft, #f2f0fa)", color: "var(--fm-overlay-ink, #5b4fa8)", borderColor: "var(--fm-overlay-border, #d6cff0)" }
                                : m.mediaType === "CHART"
                                  ? { background: "var(--fm-warning-soft, #fdf5e8)", color: "var(--fm-warning-ink, #9a5d18)", borderColor: "var(--fm-warning-border, #e7c896)" }
                                  : { background: "var(--fm-success-soft, #e7f1ea)", color: "var(--fm-success-ink, #235335)", borderColor: "var(--fm-success-border, #b8d8c2)" }
                            }
                          >
                            {formatMediaTypeLabel(m.mediaType)}
                          </Tag>
                          <Text type="secondary" style={{ fontSize: 11 }}>第 {m.pageNum} 页</Text>
                        </div>
                        {m.imageUrl && (
                          <Image
                            src={m.imageUrl}
                            alt={cleanCaption || formatMediaTypeLabel(m.mediaType)}
                            fallback={MEDIA_FALLBACK_SVG}
                            style={{ width: "100%", maxHeight: 150, objectFit: "cover", borderRadius: 8 }}
                            preview={{ mask: "放大" }}
                          />
                        )}
                        <div style={{ fontWeight: 600, fontSize: 13, marginTop: 6, color: "var(--fm-ink, #1e2a24)" }}>
                          {cleanCaption || formatMediaTypeLabel(m.mediaType)}
                        </div>
                        {parsedTable ? (
                          <div style={{ marginTop: 8, overflowX: "auto", borderRadius: 10, border: "1px solid var(--fm-border, #e6e2d8)" }}>
                            <table
                              style={{
                                width: "100%",
                                borderCollapse: "collapse",
                                fontSize: 12,
                                lineHeight: 1.5,
                              }}
                            >
                              <thead>
                                <tr style={{ background: "var(--fm-surface-subtle, #f6f4ef)" }}>
                                  {parsedTable.headers.map((col, colIdx) => (
                                    <th
                                      key={`h-${colIdx}`}
                                      style={{
                                        textAlign: "left",
                                        padding: "6px 10px",
                                        color: "var(--fm-ink, #1e2a24)",
                                        fontWeight: 600,
                                        borderBottom: "1px solid var(--fm-border-strong, #dfdbd2)",
                                        whiteSpace: "nowrap",
                                      }}
                                    >
                                      {col}
                                    </th>
                                  ))}
                                </tr>
                              </thead>
                              <tbody>
                                {parsedTable.rows.map((row, rowIdx) => (
                                  <tr
                                    key={`r-${rowIdx}`}
                                    style={{ background: rowIdx % 2 === 1 ? "var(--fm-surface-hover, #f8f6f1)" : "var(--fm-surface-elevated, #ffffff)" }}
                                  >
                                    {row.map((cell, cellIdx) => (
                                      <td
                                        key={`c-${rowIdx}-${cellIdx}`}
                                        style={{
                                          padding: "6px 10px",
                                          color: "var(--fm-ink-secondary, #4a554e)",
                                          borderBottom: rowIdx < parsedTable.rows.length - 1 ? "1px solid var(--fm-border-subtle, #ece8df)" : "none",
                                          verticalAlign: "top",
                                        }}
                                      >
                                        {cell}
                                      </td>
                                    ))}
                                  </tr>
                                ))}
                              </tbody>
                            </table>
                          </div>
                        ) : cleanDesc ? (
                          <p style={{ fontSize: 12, color: "var(--fm-ink-secondary, #4a554e)", marginTop: 4, marginBottom: 4 }}>
                            {cleanDesc.slice(0, 220)}
                            {cleanDesc.length > 220 ? "…" : ""}
                          </p>
                        ) : null}
                      </Card>
                    );
                  })}
                </div>
              </Image.PreviewGroup>
            )}
          </div>
        ) : null}
      </Modal>
    </section>
  );
}
