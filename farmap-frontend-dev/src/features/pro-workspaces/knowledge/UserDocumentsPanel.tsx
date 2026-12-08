import { useCallback, useEffect, useState } from "react";
import { Alert, Button, Card, Empty, Image, Modal, Popconfirm, Progress, Radio, Spin, Tag, Typography } from "antd";
import {
  ArrowDownCircle,
  CheckCircle2,
  Eye,
  FileText,
  Images,
  Loader2,
  RefreshCw,
  ShieldCheck,
  Sparkles,
  Trash2,
  UploadCloud,
} from "lucide-react";
import {
  ALLOWED_DOC_EXTENSIONS,
  deleteUserDocument,
  downgradeUserDocumentToSession,
  formatFileSize,
  getUserDocumentDetail,
  listUserDocuments,
  subscribeUserDocumentEvents,
  uploadUserDocument,
  validateUserDocFile,
  type RequestedUploadMode,
  type UploadProgressState,
  type UserDocumentItem,
} from "@/features/copilot/documentUploadService";

const { Text } = Typography;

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

  const overlayDocs = docs.filter((d) => d.track === "USER_OVERLAY");
  const sessionDocs = docs.filter((d) => d.track === "SESSION_ONLY");

  return (
    <section style={{ display: "flex", flexDirection: "column", gap: 16 }}>
      <Card
        size="small"
        style={{ borderRadius: 12, borderColor: "#dce7e0" }}
        title={
          <span style={{ display: "inline-flex", alignItems: "center", gap: 8 }}>
            <UploadCloud size={17} color="#176b4d" />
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
              padding: "7px 14px",
              borderRadius: 8,
              background: uploading ? "#94a3b8" : "#176b4d",
              color: "#fff",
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
            <Progress percent={progress.percent} size="small" strokeColor="#176b4d" />
            <Text type="secondary" style={{ fontSize: 12 }}>
              {progress.phase === "UPLOADING"
                ? `分块上传 ${progress.completedParts}/${progress.totalParts}（${formatFileSize(progress.loadedBytes)} / ${formatFileSize(progress.totalBytes)}）`
                : "正在执行快车道文本提取与领域门禁判定…"}
            </Text>
          </div>
        )}
        <div style={{ marginTop: 10, fontSize: 12, color: "#536c59", display: "flex", alignItems: "center", gap: 6 }}>
          <ShieldCheck size={14} color="#176b4d" />
          <span>支持 PDF/DOCX/PPTX/TXT/MD/图片（≤20 MB）；农事相关文档将自动裁切配图/图表并写入您的个人叠加层，删除文档时连带清空腾讯云 COS 与个人图谱增量。</span>
        </div>
      </Card>

      {error && <Alert type="error" showIcon closable onClose={() => setError(undefined)} message={error} />}
      {notice && <Alert type="success" showIcon closable onClose={() => setNotice(undefined)} message={notice} />}

      <Card
        size="small"
        style={{ borderRadius: 12, borderColor: "#dce7e0" }}
        title={<span>农事叠加知识库文档（USER_OVERLAY · {overlayDocs.length} 篇）</span>}
      >
        {loading ? (
          <div style={{ padding: 24, textAlign: "center" }}><Spin /></div>
        ) : overlayDocs.length === 0 ? (
          <Empty description="暂无个人农事叠加文档，上传脆李种植/病虫害/施肥资料后将自动叠加到您的专属知识图谱。" />
        ) : (
          <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
            {overlayDocs.map((doc) => (
              <div
                key={doc.docId}
                style={{
                  display: "flex",
                  flexWrap: "wrap",
                  alignItems: "center",
                  justifyContent: "space-between",
                  gap: 10,
                  padding: "10px 12px",
                  borderRadius: 10,
                  border: "1px solid #e3ece6",
                  background: "#fafdfb",
                }}
              >
                <div style={{ display: "flex", flexDirection: "column", gap: 4, minWidth: 240, flex: 1 }}>
                  <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                    <FileText size={15} color="#176b4d" />
                    <strong style={{ color: "#143328" }}>{doc.fileName}</strong>
                    <Tag color="green">农事叠加 · {doc.cropScope === "plum" ? "巫山脆李" : "通用农艺"}</Tag>
                    <Tag color={doc.status === "OVERLAY_INDEXED" ? "success" : "processing"}>
                      {doc.status === "OVERLAY_INDEXED" ? (
                        <span style={{ display: "inline-flex", alignItems: "center", gap: 4 }}>
                          <CheckCircle2 size={11} /> 图文与图谱已就绪
                        </span>
                      ) : (
                        <span style={{ display: "inline-flex", alignItems: "center", gap: 4 }}>
                          <Loader2 size={11} /> {doc.status}
                        </span>
                      )}
                    </Tag>
                  </div>
                  <div style={{ fontSize: 12, color: "#536c59" }}>
                    {formatFileSize(doc.fileSize)} · {doc.chunkCount ?? 0} 条文本切片 · {doc.mediaCount ?? 0} 张提取配图/图表
                    {doc.classificationReason ? ` · ${doc.classificationReason}` : ""}
                  </div>
                </div>
                <div style={{ display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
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
                    onConfirm={() => void handleDowngrade(doc)}
                  >
                    <Button size="small" icon={<ArrowDownCircle size={13} />}>仅会话</Button>
                  </Popconfirm>
                  <Popconfirm
                    title="彻底删除该文档？"
                    description="将同步清理个人叠加图谱、Milvus 向量以及腾讯云 COS 中的原始文档和裁切配图（系统基座图谱完全不受影响）。"
                    okButtonProps={{ danger: true }}
                    onConfirm={() => void handleDelete(doc)}
                  >
                    <Button size="small" danger icon={<Trash2 size={13} />}>删除</Button>
                  </Popconfirm>
                </div>
              </div>
            ))}
          </div>
        )}
      </Card>

      {sessionDocs.length > 0 && (
        <Card
          size="small"
          style={{ borderRadius: 12, borderColor: "#e2e8f0" }}
          title={<span>会话级临时文档（SESSION_ONLY · {sessionDocs.length} 篇 · 不写入知识图谱，到期自动清理）</span>}
        >
          <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
            {sessionDocs.map((doc) => (
              <div
                key={doc.docId}
                style={{
                  display: "flex",
                  alignItems: "center",
                  justifyContent: "space-between",
                  gap: 10,
                  padding: "8px 12px",
                  borderRadius: 8,
                  border: "1px solid #e2e8f0",
                  background: "#f8fafc",
                }}
              >
                <div>
                  <strong>{doc.fileName}</strong>
                  <Tag style={{ marginLeft: 8 }} color="geekblue">仅会话临时态</Tag>
                  <span style={{ fontSize: 12, color: "#64748b", marginLeft: 6 }}>
                    {formatFileSize(doc.fileSize)} · {doc.classificationReason || "已物理隔离于农业图谱"}
                  </span>
                </div>
                <Popconfirm
                  title="删除临时文档及 COS 文件？"
                  okButtonProps={{ danger: true }}
                  onConfirm={() => void handleDelete(doc)}
                >
                  <Button size="small" danger icon={<Trash2 size={13} />}>删除</Button>
                </Popconfirm>
              </div>
            ))}
          </div>
        </Card>
      )}

      <Modal
        open={Boolean(detailDoc)}
        onCancel={() => setDetailDoc(null)}
        footer={null}
        width={760}
        title={
          <span style={{ display: "inline-flex", alignItems: "center", gap: 8 }}>
            <Images size={17} color="#176b4d" />
            {detailDoc?.fileName} · 图文对齐与提取详情
          </span>
        }
      >
        {detailLoading ? (
          <div style={{ padding: 24, textAlign: "center" }}><Spin /></div>
        ) : detailDoc ? (
          <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
            <div style={{ fontSize: 12, color: "#475569", display: "flex", flexWrap: "wrap", gap: 8 }}>
              <Tag color={detailDoc.track === "USER_OVERLAY" ? "green" : "geekblue"}>{detailDoc.track}</Tag>
              <Tag>{detailDoc.status}</Tag>
              <span>COS 路径：{detailDoc.cosPrefix}</span>
              {detailDoc.downloadUrl && (
                <a href={detailDoc.downloadUrl} target="_blank" rel="noreferrer">下载原文件</a>
              )}
            </div>
            {(detailDoc.mediaUnits?.length ?? 0) === 0 ? (
              <Empty description="该文档暂无提取的图片/图表单元（纯文本或仍在深度解析中）。" />
            ) : (
              <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fill, minmax(220px, 1fr))", gap: 12 }}>
                {detailDoc.mediaUnits!.map((m) => (
                  <Card key={m.mediaId} size="small" style={{ borderRadius: 10 }}>
                    <div style={{ display: "flex", justifyContent: "space-between", marginBottom: 6 }}>
                      <Tag color="teal">{m.mediaType}</Tag>
                      <Text type="secondary" style={{ fontSize: 11 }}>第 {m.pageNum} 页</Text>
                    </div>
                    {m.imageUrl && (
                      <Image
                        src={m.imageUrl}
                        alt={m.captionText || m.mediaType}
                        style={{ width: "100%", maxHeight: 150, objectFit: "cover", borderRadius: 6 }}
                      />
                    )}
                    <div style={{ fontWeight: 600, fontSize: 13, marginTop: 6 }}>{m.captionText || m.labelCn}</div>
                    {m.detailedDescription && (
                      <p style={{ fontSize: 12, color: "#475569", marginTop: 4, marginBottom: 4 }}>
                        {m.detailedDescription.slice(0, 180)}
                        {m.detailedDescription.length > 180 ? "…" : ""}
                      </p>
                    )}
                    {m.bboxJson && (
                      <Text type="secondary" style={{ fontSize: 11 }}>坐标 bbox：{m.bboxJson}</Text>
                    )}
                  </Card>
                ))}
              </div>
            )}
          </div>
        ) : null}
      </Modal>
    </section>
  );
}
