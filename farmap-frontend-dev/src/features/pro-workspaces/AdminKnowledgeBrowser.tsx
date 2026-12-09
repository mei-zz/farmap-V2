import { useEffect, useState } from "react";
import { Alert, Button, Empty, Popconfirm, Spin } from "antd";
import { BookMarked, CheckCircle2, FileText, History } from "lucide-react";
import {
  listKnowledgeSources,
  type KnowledgeSource,
} from "@/features/knowledge-expert/service";
import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";

type Document = {
  documentId: string;
  title: string;
  status?: string;
  currentVersionId?: string;
};

type Version = {
  versionId: string;
  versionNumber?: number;
  content?: string;
  createdAt?: string;
};

type Envelope<T> = { data?: T; msg?: string; code?: number };

const headers = () => ({
  Authorization: `Bearer ${permanence.token.useToken()}`,
});

async function readList<T>(path: string): Promise<T[]> {
  const res = await req.get<Envelope<T[]>>(path, headers());
  if (!Array.isArray(res.data)) throw new Error(res.msg || "数据不可用");
  return res.data;
}

function formatStatusBadge(status?: string): { label: string; cls: string } {
  const upper = (status || "").toUpperCase();
  if (upper === "ACTIVE" || upper === "ENABLED" || upper === "READY") {
    return { label: "已启用", cls: "is-ok" };
  }
  if (upper === "DISABLED" || upper === "INACTIVE") {
    return { label: "已停用", cls: "is-muted" };
  }
  return { label: status || "未知", cls: "is-warn" };
}

export default function AdminKnowledgeBrowser() {
  const [sources, setSources] = useState<KnowledgeSource[]>([]);
  const [source, setSource] = useState<KnowledgeSource>();
  const [docs, setDocs] = useState<Document[]>([]);
  const [doc, setDoc] = useState<Document>();
  const [versions, setVersions] = useState<Version[]>([]);
  const [loading, setLoading] = useState("");
  const [error, setError] = useState<string>();

  const loadSources = async () => {
    setSources(await listKnowledgeSources());
  };

  useEffect(() => {
    let live = true;
    setLoading("sources");
    listKnowledgeSources()
      .then((data) => {
        if (live) setSources(data);
      })
      .catch((e: unknown) => {
        if (live) setError(e instanceof Error ? e.message : "来源不可用");
      })
      .finally(() => {
        if (live) setLoading("");
      });
    return () => {
      live = false;
    };
  }, []);

  const openSource = async (item: KnowledgeSource) => {
    setSource(item);
    setDoc(undefined);
    setDocs([]);
    setVersions([]);
    setError(undefined);
    setLoading("docs");
    try {
      setDocs(
        await readList<Document>(
          `/api/knowledge/sources/${encodeURIComponent(item.sourceId)}/documents`,
        ),
      );
    } catch (e) {
      setError(e instanceof Error ? e.message : "文档不可用");
    } finally {
      setLoading("");
    }
  };

  const openDoc = async (item: Document) => {
    setDoc(item);
    setVersions([]);
    setError(undefined);
    setLoading("versions");
    try {
      setVersions(
        await readList<Version>(
          `/api/knowledge/documents/${encodeURIComponent(item.documentId)}/versions`,
        ),
      );
    } catch (e) {
      setError(e instanceof Error ? e.message : "版本不可用");
    } finally {
      setLoading("");
    }
  };

  const action = async (path: string, after: () => Promise<void>) => {
    setError(undefined);
    setLoading("action");
    try {
      const res = await req.post<Record<string, never>, Envelope<unknown>>(
        path,
        {},
        headers(),
      );
      if (!res.data) throw new Error(res.msg || "操作失败");
      await after();
    } catch (e) {
      setError(e instanceof Error ? e.message : "操作失败");
    } finally {
      setLoading("");
    }
  };

  const protectedSource = source?.sourceType === "PACKAGED";

  return (
    <div className="fm-kb-shell">
      {error && (
        <Alert
          className="fm-kb-error"
          showIcon
          type="error"
          closable
          onClose={() => setError(undefined)}
          title={error}
        />
      )}

      <div className="fm-pro-admin-knowledge">
        {/* Column 1: Knowledge Sources */}
        <section className="fm-kb-col">
          <header className="fm-kb-col__head">
            <span className="fm-kb-col__title">
              <BookMarked size={15} />
              <strong>知识来源</strong>
            </span>
            <span className="fm-kb-col__count">{sources.length}</span>
          </header>

          <div className="fm-kb-col__body">
            {loading === "sources" ? (
              <div className="fm-admin-loading">
                <Spin size="small" />
                <span>加载来源…</span>
              </div>
            ) : sources.length ? (
              sources.map((item) => {
                const status = formatStatusBadge(item.status);
                const selected = source?.sourceId === item.sourceId;
                return (
                  <div
                    className={`fm-kb-item${selected ? " is-selected" : ""}`}
                    key={item.sourceId}
                  >
                    <button
                      type="button"
                      className="fm-kb-item__select"
                      onClick={() => void openSource(item)}
                    >
                      <span className="fm-kb-item__name">{item.name}</span>
                      {item.sourceType === "PACKAGED" && (
                        <small className="fm-kb-item__sub">系统只读基座</small>
                      )}
                    </button>
                    <div className="fm-kb-item__actions">
                      <span className={`fm-kb-badge ${status.cls}`}>{status.label}</span>
                      {item.sourceType !== "PACKAGED" && (
                        <Popconfirm
                          title={`确认${item.status === "DISABLED" ? "启用" : "停用"}该来源？`}
                          okText="确认"
                          cancelText="取消"
                          onConfirm={() =>
                            void action(
                              `/api/knowledge/sources/${encodeURIComponent(item.sourceId)}/${item.status === "DISABLED" ? "enable" : "disable"}`,
                              async () => {
                                await loadSources();
                                if (source?.sourceId === item.sourceId) {
                                  setSource({
                                    ...item,
                                    status:
                                      item.status === "DISABLED"
                                        ? "ACTIVE"
                                        : "DISABLED",
                                  });
                                }
                              },
                            )
                          }
                        >
                          <Button size="small" loading={loading === "action"}>
                            {item.status === "DISABLED" ? "启用" : "停用"}
                          </Button>
                        </Popconfirm>
                      )}
                    </div>
                  </div>
                );
              })
            ) : (
              <div className="fm-admin-empty">
                <Empty description="暂无知识来源" />
              </div>
            )}
          </div>
        </section>

        {/* Column 2: Documents */}
        <section className="fm-kb-col">
          <header className="fm-kb-col__head">
            <span className="fm-kb-col__title">
              <FileText size={15} />
              <strong>{source ? `${source.name} · 文档` : "文档列表"}</strong>
            </span>
            {source && <span className="fm-kb-col__count">{docs.length}</span>}
          </header>

          <div className="fm-kb-col__body">
            {!source ? (
              <div className="fm-admin-empty">
                <Empty description="请在左侧选择知识来源" />
              </div>
            ) : loading === "docs" ? (
              <div className="fm-admin-loading">
                <Spin size="small" />
                <span>加载文档…</span>
              </div>
            ) : docs.length ? (
              docs.map((item) => {
                const status = formatStatusBadge(item.status);
                const selected = doc?.documentId === item.documentId;
                return (
                  <div
                    className={`fm-kb-item${selected ? " is-selected" : ""}`}
                    key={item.documentId}
                  >
                    <button
                      type="button"
                      className="fm-kb-item__select"
                      onClick={() => void openDoc(item)}
                    >
                      <span className="fm-kb-item__name">{item.title}</span>
                    </button>
                    <div className="fm-kb-item__actions">
                      <span className={`fm-kb-badge ${status.cls}`}>{status.label}</span>
                      {!protectedSource && (
                        <Popconfirm
                          title={`确认${item.status === "DISABLED" ? "启用" : "停用"}该文档？`}
                          okText="确认"
                          cancelText="取消"
                          onConfirm={() =>
                            void action(
                              `/api/knowledge/documents/${encodeURIComponent(item.documentId)}/${item.status === "DISABLED" ? "enable" : "disable"}`,
                              () => openSource(source),
                            )
                          }
                        >
                          <Button size="small" loading={loading === "action"}>
                            {item.status === "DISABLED" ? "启用" : "停用"}
                          </Button>
                        </Popconfirm>
                      )}
                    </div>
                  </div>
                );
              })
            ) : (
              <div className="fm-admin-empty">
                <Empty description="暂无文档" />
              </div>
            )}
          </div>
        </section>

        {/* Column 3: Versions */}
        <section className="fm-kb-col">
          <header className="fm-kb-col__head">
            <span className="fm-kb-col__title">
              <History size={15} />
              <strong>{doc ? `${doc.title} · 版本` : "版本历史"}</strong>
            </span>
            {doc && <span className="fm-kb-col__count">{versions.length}</span>}
          </header>

          <div className="fm-kb-col__body">
            {!doc ? (
              <div className="fm-admin-empty">
                <Empty description="请选择文档查看版本历史" />
              </div>
            ) : loading === "versions" ? (
              <div className="fm-admin-loading">
                <Spin size="small" />
                <span>加载版本…</span>
              </div>
            ) : versions.length ? (
              versions.map((item) => {
                const isCurrent = doc.currentVersionId === item.versionId;
                return (
                  <div
                    className={`fm-pro-version${isCurrent ? " is-current" : ""}`}
                    key={item.versionId}
                  >
                    <div className="fm-pro-version__head">
                      <div>
                        <b>版本 {item.versionNumber ?? "—"}</b>
                        {item.createdAt && <small>{item.createdAt}</small>}
                      </div>
                      {isCurrent ? (
                        <span className="fm-kb-badge is-ok">
                          <CheckCircle2 size={12} />
                          当前版本
                        </span>
                      ) : (
                        !protectedSource && (
                          <Popconfirm
                            title="确认启用此版本？"
                            okText="确认"
                            cancelText="取消"
                            onConfirm={() =>
                              void action(
                                `/api/knowledge/documents/${encodeURIComponent(doc.documentId)}/versions/${encodeURIComponent(item.versionId)}/activate`,
                                async () => {
                                  const next = {
                                    ...doc,
                                    currentVersionId: item.versionId,
                                  };
                                  setDoc(next);
                                  setDocs((current) =>
                                    current.map((d) =>
                                      d.documentId === next.documentId ? next : d,
                                    ),
                                  );
                                },
                              )
                            }
                          >
                            <Button size="small" loading={loading === "action"}>
                              设为当前版本
                            </Button>
                          </Popconfirm>
                        )
                      )}
                    </div>
                    {item.content && (
                      <details className="fm-pro-version__content">
                        <summary>查看正文内容</summary>
                        <p>{item.content}</p>
                      </details>
                    )}
                  </div>
                );
              })
            ) : (
              <div className="fm-admin-empty">
                <Empty description="暂无版本" />
              </div>
            )}
          </div>
        </section>
      </div>
    </div>
  );
}
