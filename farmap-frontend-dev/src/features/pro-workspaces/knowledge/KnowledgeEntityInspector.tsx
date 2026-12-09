import { useEffect, useMemo, useState, type ReactNode } from "react";
import { Image } from "antd";
import {
  ArrowUpRight,
  BookOpen,
  Bug,
  ChevronDown,
  ChevronUp,
  Droplets,
  Leaf,
  Loader2,
  Search,
  Sparkles,
  Stethoscope,
} from "lucide-react";
import {
  listKnowledgeReferenceImages,
  searchKnowledge,
  type KnowledgeSearchResponse,
  type MultimodalReferenceImage,
} from "@/features/knowledge-expert/service";
import {
  CATEGORY_META,
  displayLabel,
  formatMatch,
  type BusinessGraph,
  type BusinessNode,
} from "./knowledgeModel";
import { extractMatchedSnippet } from "./knowledgePrescription";
import {
  MEDIA_FALLBACK_SVG,
  formatMediaTypeLabel,
  sanitizeMediaText,
} from "@/features/copilot/documentUploadService";

type Props = {
  node?: BusinessNode;
  graph: BusinessGraph;
  onSelectNode?: (nodeId: string) => void;
  onAsk: (prompt: string) => void;
};

function iconFor(node: BusinessNode) {
  if (node.category === "disease") return Bug;
  if (node.category === "action") return Droplets;
  if (node.category === "phenology") return Leaf;
  if (node.type === "DIAGNOSIS") return Stethoscope;
  return BookOpen;
}

function searchQueryFor(node: BusinessNode, graph: BusinessGraph): string {
  if (node.type === "KNOWLEDGE_DOCUMENT" || node.type === "KNOWLEDGE_SOURCE") {
    return displayLabel(node).replace(/知识库$/, "").trim();
  }
  if (node.type === "EVIDENCE") {
    const documentId = typeof node.metadata.documentId === "string" ? node.metadata.documentId : undefined;
    const document = graph.nodes.find(
      (item) => item.type === "KNOWLEDGE_DOCUMENT" && item.id === documentId,
    );
    if (document) return displayLabel(document);
  }
  return displayLabel(node);
}

function valueText(value: unknown): string | undefined {
  if (typeof value === "string" && value.trim()) return value.trim();
  if (typeof value === "number") return String(value);
  return undefined;
}

function matchOf(result: NonNullable<KnowledgeSearchResponse["results"]>[number]): number {
  return result.vectorScore ?? result.rerankScore ?? result.retrievalScore ?? result.score ?? 0;
}

function highlightTerm(text: string, term?: string): ReactNode {
  if (!term || term.trim().length < 2) return text;
  const escaped = term.trim().replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const parts = text.split(new RegExp(`(${escaped})`, "gi"));
  return parts.map((part, idx) =>
    part.toLowerCase() === term.trim().toLowerCase() ? (
      <mark className="kc-highlight" key={`${part}-${idx}`}>{part}</mark>
    ) : (
      <span key={`${part}-${idx}`}>{part}</span>
    ),
  );
}

export function KnowledgeEntityInspector({ node, graph, onSelectNode, onAsk }: Props) {
  const [excerpts, setExcerpts] = useState<KnowledgeSearchResponse>();
  const [loading, setLoading] = useState(false);
  const [refImages, setRefImages] = useState<MultimodalReferenceImage[]>([]);
  const [expandedExcerpts, setExpandedExcerpts] = useState<Record<string, boolean>>({});
  const [error, setError] = useState<string>();

  const { relationCounts, neighborLinks } = useMemo(() => {
    if (!node) {
      return {
        relationCounts: { documents: 0, diagnoses: 0, total: 0 },
        neighborLinks: [] as { id: string; targetId: string; rel: string; label: string }[],
      };
    }
    const nodeById = new Map(graph.nodes.map((item) => [item.id, item]));
    const connected = new Set<string>();
    const links: { id: string; targetId: string; rel: string; label: string }[] = [];
    graph.edges.forEach((edge) => {
      const otherId = edge.source === node.id ? edge.target : edge.target === node.id ? edge.source : undefined;
      if (!otherId) return;
      connected.add(otherId);
      const other = nodeById.get(otherId);
      if (other) {
        links.push({
          id: `${edge.id}-${otherId}`,
          targetId: otherId,
          rel: edge.label || "关联",
          label: displayLabel(other),
        });
      }
    });
    const nodes = graph.nodes.filter((item) => connected.has(item.id));
    const metaDocCount = typeof node.metadata.documentCount === "number" ? node.metadata.documentCount : undefined;
    return {
      relationCounts: {
        documents:
          metaDocCount ??
          nodes.filter((item) => item.type === "KNOWLEDGE_DOCUMENT").length +
            (node.type === "KNOWLEDGE_DOCUMENT" ? 1 : 0),
        diagnoses: nodes.filter((item) => item.type === "DIAGNOSIS").length,
        total: nodes.length,
      },
      neighborLinks: links.slice(0, 6),
    };
  }, [graph.edges, graph.nodes, node]);

  useEffect(() => {
    let active = true;
    setExcerpts(undefined);
    setRefImages([]);
    setExpandedExcerpts({});
    setError(undefined);
    if (!node) return () => { active = false; };
    setLoading(true);
    const q = searchQueryFor(node, graph);
    void listKnowledgeReferenceImages(q, undefined, 3)
      .then((imgs) => { if (active) setRefImages(imgs); })
      .catch(() => { if (active) setRefImages([]); });
    searchKnowledge(q, 3)
      .then((value) => { if (active) setExcerpts(value); })
      .catch((reason: unknown) => {
        if (active) setError(reason instanceof Error ? reason.message : "知识片段暂不可用");
      })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [node, graph]);

  if (!node) {
    return (
      <aside className="kc-inspector kc-inspector--empty">
        <div className="kc-inspector-empty-icon"><Search size={22} /></div>
        <strong>选择一个知识实体</strong>
        <p>点击图谱中的文档、物候期或诊断证据，查看农艺摘要、原文依据与关联关系。</p>
      </aside>
    );
  }

  const meta = CATEGORY_META[node.category];
  const Icon = iconFor(node);
  const label = displayLabel(node);
  const relevantExcerpts = (excerpts?.results ?? []).filter((item) => matchOf(item) >= 0.15).slice(0, 3);
  const systemExcerpts = relevantExcerpts.filter((item) => item.origin !== "USER_OVERLAY");
  const isOntologyNode = Boolean(node.metadata.ontologyNode);
  const ontologyExcerpt = valueText(node.metadata.excerpt);
  const overlayScope = valueText(node.metadata.scope);
  const isSystemBaseNode = overlayScope !== "USER_OVERLAY";
  const overlayExcerptRaw = valueText(node.metadata.overlayExcerpt);
  const overlaySourceDocs = Array.isArray(node.metadata.overlaySourceDocuments)
    ? (node.metadata.overlaySourceDocuments as unknown[]).filter((d): d is string => typeof d === "string" && Boolean(d.trim()))
    : [];
  const overlayMediaList = Array.isArray(node.metadata.overlayMedia)
    ? (node.metadata.overlayMedia as Array<{
        mediaId?: string;
        docId?: string;
        docTitle?: string;
        pageNum?: number;
        mediaType?: string;
        caption?: string;
        captionText?: string;
        detailedDescription?: string;
        imageUrl?: string;
      }>)
    : [];
  // N1 fix: unify deduplicated document titles & count across text chunk attributions and linked media units
  const mergedOverlayDocTitles = Array.from(
    new Set([
      ...overlaySourceDocs,
      ...overlayMediaList.map((m) => (m.docTitle || "").trim()).filter(Boolean),
    ]),
  );
  const mergedOverlayDocIds = new Set(
    overlayMediaList.map((m) => (m.docId || "").trim()).filter(Boolean),
  );
  const metaOverlayDocCount =
    typeof node.metadata.overlayDocumentCount === "number" ? node.metadata.overlayDocumentCount : 0;
  const unifiedOverlayDocCount = Math.max(
    metaOverlayDocCount,
    mergedOverlayDocIds.size,
    mergedOverlayDocTitles.length,
    overlayMediaList.length > 0 ? 1 : 0,
  );
  const displayNodeSummary =
    unifiedOverlayDocCount > 0 && node.summary.includes("0 篇个人文档")
      ? node.summary.replace("0 篇个人文档", `${unifiedOverlayDocCount} 篇个人文档`)
      : node.summary;
  const cleanOverlayExcerpt = sanitizeMediaText(overlayExcerptRaw, mergedOverlayDocTitles[0]);

  // System base nodes ALWAYS keep authoritative system summary/excerpt; user overlay supplements stay strictly in their dedicated block.
  const summary = isOntologyNode && ontologyExcerpt
    ? (isSystemBaseNode ? ontologyExcerpt : sanitizeMediaText(ontologyExcerpt, overlaySourceDocs[0]) || ontologyExcerpt)
    : node.type === "KNOWLEDGE_SOURCE"
      ? `${node.summary}，当前知识域覆盖 ${relationCounts.documents} 篇文档。`
      : isSystemBaseNode
        ? (systemExcerpts[0]?.content
            ? extractMatchedSnippet(systemExcerpts[0].content, label, 115)
            : node.summary)
        : (relevantExcerpts[0]?.content
            ? extractMatchedSnippet(relevantExcerpts[0].content, label, 115)
            : node.summary);

  const phenology = node.category === "phenology"
    ? label
    : graph.nodes
        .filter((item) => item.category === "phenology" && graph.edges.some(
          (edge) =>
            (edge.source === node.id && edge.target === item.id) ||
            (edge.target === node.id && edge.source === item.id),
        ))
        .map(displayLabel)
        .slice(0, 2)
        .join(" / ") || "全生育期";
  const updatedAt = valueText(node.metadata.updatedAt) ?? valueText(node.metadata.createdAt);
  const techRows = [
    ["实体标识", node.id],
    ["索引模型", valueText(node.metadata.embeddingModel)],
    ["索引集合", valueText(node.metadata.indexCollection)],
    ["创建时间", valueText(node.metadata.createdAt)],
    ["更新时间", updatedAt],
  ].filter(([, value]) => Boolean(value)) as [string, string][];

  return (
    <aside className="kc-inspector">
      <header className="kc-inspector-head">
        <div>
          <div style={{ display: "flex", flexWrap: "wrap", gap: 6, alignItems: "center" }}>
            <span className="kc-inspector-category" style={{ color: meta.color, background: meta.soft }}>
              {meta.label}
            </span>
            {overlayScope === "USER_OVERLAY" && (
              <span className="kc-inspector-category" style={{ color: "#473C8B", background: "#F2F0FA" }}>
                个人文档叠加节点
              </span>
            )}
            {overlayScope === "SYSTEM_WITH_OVERLAY" && (
              <span className="kc-inspector-category" style={{ color: "#473C8B", background: "#F2F0FA" }}>
                系统基座 + 个人补充
              </span>
            )}
          </div>
          <h2>{label}</h2>
          <p>{displayNodeSummary}</p>
        </div>
        {node.imageUrl ? (
          <img className="kc-inspector-thumb" src={node.imageUrl} alt={label} loading="lazy" referrerPolicy="no-referrer" />
        ) : (
          <div className="kc-inspector-thumb kc-inspector-thumb--icon" style={{ color: meta.color, background: meta.soft }}>
            <Icon size={24} />
          </div>
        )}
      </header>

      <section className="kc-inspector-section">
        <h3>农艺摘要</h3>
        {summary && summary !== node.summary && (
          <p className="kc-inspector-summary-text">{highlightTerm(summary, label)}</p>
        )}
        <div className="kc-attribute-row">
          <span><small>适用物候</small>{phenology}</span>
          <span><small>关联文档</small>{relationCounts.documents}</span>
          <span><small>关联诊断</small>{relationCounts.diagnoses}</span>
          <span><small>关系总数</small>{relationCounts.total}</span>
        </div>
        {neighborLinks.length > 0 && (
          <div className="kc-relation-chips">
            {neighborLinks.map((item) => (
              <button
                type="button"
                key={item.id}
                className="kc-relation-chip"
                onClick={() => onSelectNode?.(item.targetId)}
                title={`跳转到「${item.label}」`}
              >
                <em>{item.rel}</em>
                {item.label}
              </button>
            ))}
          </div>
        )}
      </section>

      {(mergedOverlayDocTitles.length > 0 || overlayMediaList.length > 0 || Boolean(cleanOverlayExcerpt)) && (
        <section className="kc-inspector-section">
          <div className="kc-section-title">
            <h3>我的农事文档叠加补充</h3>
            <span className="kc-soft-badge" style={{ background: "#F2F0FA", color: "#473C8B" }}>
              {unifiedOverlayDocCount} 篇个人文档
            </span>
          </div>
          {mergedOverlayDocTitles.length > 0 && (
            <p className="kc-muted" style={{ marginBottom: 8 }}>
              来源文档：{mergedOverlayDocTitles.join(" · ")}（仅对您本人可见，不修改系统基座图谱）
            </p>
          )}
          {cleanOverlayExcerpt && (
            <p
              className="kc-inspector-summary-text"
              style={{
                background: "#F2F0FA",
                border: "1px solid #CEC7EB",
                borderRadius: 10,
                padding: "9px 11px",
                marginBottom: 10,
                fontSize: 12.5,
                color: "#473C8B",
              }}
            >
              {highlightTerm(cleanOverlayExcerpt, label)}
            </p>
          )}
          {overlayMediaList.length > 0 && (
            <Image.PreviewGroup>
              <div className="kc-inspector-atlas">
                {overlayMediaList.map((img, idx) => {
                  const rawCaption = img.caption || img.captionText || "";
                  const cleanCaption = sanitizeMediaText(rawCaption, img.docTitle);
                  const cleanDesc = sanitizeMediaText(img.detailedDescription, img.docTitle);
                  const subtitle = cleanCaption || (cleanDesc ? cleanDesc.slice(0, 64) + (cleanDesc.length > 64 ? "…" : "") : formatMediaTypeLabel(img.mediaType));
                  return (
                    <figure key={img.mediaId || `ovm-${idx}`} className="kc-inspector-atlas-item">
                      {img.imageUrl && (
                        <Image
                          src={img.imageUrl}
                          alt={cleanCaption || formatMediaTypeLabel(img.mediaType)}
                          fallback={MEDIA_FALLBACK_SVG}
                          loading="lazy"
                          preview={{ mask: "放大" }}
                        />
                      )}
                      <figcaption>
                        <strong>
                          {img.docTitle ? `《${img.docTitle}》` : "我的文档"}
                          {img.pageNum ? ` · 第 ${img.pageNum} 页` : ""}
                        </strong>
                        {subtitle && <div style={{ color: "#475569", marginTop: 2 }}>{subtitle}</div>}
                      </figcaption>
                    </figure>
                  );
                })}
              </div>
            </Image.PreviewGroup>
          )}
        </section>
      )}

      {refImages.length > 0 && (
        <section className="kc-inspector-section">
          <div className="kc-section-title">
            <h3>标准参考图鉴</h3>
            <span className="kc-soft-badge">{refImages.length} 张图鉴</span>
          </div>
          <Image.PreviewGroup>
            <div className="kc-inspector-atlas">
              {refImages.map((img) => (
                <figure key={img.refId} className="kc-inspector-atlas-item">
                  <Image src={img.imageUrl} alt={img.labelCn} fallback={MEDIA_FALLBACK_SVG} loading="lazy" preview={{ mask: "放大" }} />
                  <figcaption>{img.labelCn}</figcaption>
                </figure>
              ))}
            </div>
          </Image.PreviewGroup>
        </section>
      )}

      <section className="kc-inspector-section">
        <div className="kc-section-title">
          <h3>命中知识库原文</h3>
          {relevantExcerpts.length > 0 && <span className="kc-soft-badge">{relevantExcerpts.length} 条依据</span>}
        </div>
        {loading ? (
          <div className="kc-loading-row"><Loader2 size={15} className="kc-spin" /> 正在检索关联依据…</div>
        ) : error ? (
          <p className="kc-muted">{error}</p>
        ) : relevantExcerpts.length ? (
          <div className="kc-excerpt-list">
            {relevantExcerpts.map((result, index) => {
              const key = result.chunkId ?? `${result.documentId}-${index}`;
              const expanded = Boolean(expandedExcerpts[key]);
              const snippet = extractMatchedSnippet(result.content, label, 96);
              const hasMore = (result.content ?? "").trim().length > snippet.length + 12;
              return (
                <article className="kc-excerpt-card" key={key}>
                  <div>
                    <strong>{result.documentTitle ?? result.sourceName ?? "知识库依据"}</strong>
                    <span className="kc-match-badge">
                      {formatMatch(result.vectorScore ?? result.rerankScore ?? result.score)}
                    </span>
                  </div>
                  <p className={expanded ? "kc-excerpt-full" : "kc-excerpt-clamped"}>
                    {highlightTerm(expanded ? (result.content ?? snippet) : snippet, label)}
                  </p>
                  <div className="kc-excerpt-foot">
                    <small>{result.sourceName ?? "农业知识库"}</small>
                    {hasMore && (
                      <button
                        type="button"
                        className="kc-excerpt-toggle"
                        onClick={() => setExpandedExcerpts((prev) => ({ ...prev, [key]: !prev[key] }))}
                      >
                        {expanded ? (
                          <>收起 <ChevronUp size={12} /></>
                        ) : (
                          <>展开原文 <ChevronDown size={12} /></>
                        )}
                      </button>
                    )}
                  </div>
                </article>
              );
            })}
          </div>
        ) : (
          <p className="kc-muted">暂未检索到直接匹配的原文片段，可向 AI 助手继续追问。</p>
        )}
      </section>

      {techRows.length > 0 && (
        <details className="kc-tech-details">
          <summary><ChevronDown size={14} /> 查看索引技术信息</summary>
          <dl>
            {techRows.map(([k, v]) => (
              <div key={k}><dt>{k}</dt><dd>{v}</dd></div>
            ))}
          </dl>
        </details>
      )}

      <button
        type="button"
        className="kc-primary-button kc-inspector-ask"
        onClick={() =>
          onAsk(
            `请结合知识库中「${label}」的以下依据，给出可在巫山脆李果园执行的农事建议：\n${summary}\n${relevantExcerpts.slice(0, 2).map((item) => `- ${extractMatchedSnippet(item.content, label, 90)}`).join("\n")}`,
          )
        }
      >
        <Sparkles size={16} /> 向 AI 咨询此知识点 <ArrowUpRight size={15} />
      </button>
    </aside>
  );
}
