import { useEffect, useMemo, useState } from "react";
import {
  ArrowUpRight,
  BookOpen,
  Bug,
  ChevronDown,
  Droplets,
  Leaf,
  Loader2,
  Search,
  Sparkles,
  Stethoscope,
} from "lucide-react";
import {
  searchKnowledge,
  type KnowledgeSearchResponse,
} from "@/features/knowledge-expert/service";
import {
  CATEGORY_META,
  displayLabel,
  formatMatch,
  type BusinessGraph,
  type BusinessNode,
} from "./knowledgeModel";

type Props = {
  node?: BusinessNode;
  graph: BusinessGraph;
  onAsk: (prompt: string) => void;
};

function iconFor(node: BusinessNode) {
  if (node.category === "disease") return Bug;
  if (node.category === "action") return Droplets;
  if (node.category === "phenology") return Leaf;
  if (node.type === "DIAGNOSIS") return Stethoscope;
  return BookOpen;
}

function firstSentence(value?: string): string {
  if (!value) return "";
  const normalized = value.replace(/\s+/g, " ").trim();
  const cut = normalized.match(/^(.{24,150}?[。！？.!?])\s/);
  return (cut?.[1] ?? normalized).slice(0, 180);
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

function cleanSentence(value: string | undefined, title?: string): string {
  const sentence = firstSentence(value);
  if (!sentence || !title) return sentence;
  return sentence.startsWith(title) ? sentence.slice(title.length).trim() || sentence : sentence;
}

export function KnowledgeEntityInspector({ node, graph, onAsk }: Props) {
  const [excerpts, setExcerpts] = useState<KnowledgeSearchResponse>();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string>();

  const relationCounts = useMemo(() => {
    if (!node) return { documents: 0, diagnoses: 0, total: 0 };
    const connected = new Set<string>();
    graph.edges.forEach((edge) => {
      if (edge.source === node.id) connected.add(edge.target);
      if (edge.target === node.id) connected.add(edge.source);
    });
    const nodes = graph.nodes.filter((item) => connected.has(item.id));
    return {
      documents: nodes.filter((item) => item.type === "KNOWLEDGE_DOCUMENT").length +
        (node.type === "KNOWLEDGE_DOCUMENT" ? 1 : 0),
      diagnoses: nodes.filter((item) => item.type === "DIAGNOSIS").length,
      total: nodes.length,
    };
  }, [graph.edges, graph.nodes, node]);

  useEffect(() => {
    let active = true;
    setExcerpts(undefined);
    setError(undefined);
    if (!node) return () => { active = false; };
    setLoading(true);
    searchKnowledge(searchQueryFor(node, graph), 3)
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
  const relevantExcerpts = (excerpts?.results ?? []).filter((item) => matchOf(item) >= 0.15).slice(0, 3);
  const summary = node.type === "KNOWLEDGE_SOURCE"
    ? `${node.summary}，当前知识域覆盖 ${relationCounts.documents} 篇文档。`
    : node.type === "KNOWLEDGE_DOCUMENT"
      ? cleanSentence(relevantExcerpts[0]?.content, node.label) || node.summary
      : node.summary;
  const phenology = node.category === "phenology"
    ? displayLabel(node)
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
          <span className="kc-inspector-category" style={{ color: meta.color, background: meta.soft }}>
            {meta.label}
          </span>
          <h2>{displayLabel(node)}</h2>
          <p>{node.summary}</p>
        </div>
        {node.imageUrl ? (
          <img className="kc-inspector-thumb" src={node.imageUrl} alt={displayLabel(node)} loading="lazy" referrerPolicy="no-referrer" />
        ) : (
          <div className="kc-inspector-thumb kc-inspector-thumb--icon" style={{ color: meta.color, background: meta.soft }}>
            <Icon size={24} />
          </div>
        )}
      </header>

      <section className="kc-inspector-section">
        <h3>农艺摘要</h3>
        <p>{summary}</p>
        <div className="kc-attribute-row">
          <span><small>适用物候</small>{phenology}</span>
          <span><small>关联文档</small>{relationCounts.documents}</span>
          <span><small>关联诊断</small>{relationCounts.diagnoses}</span>
          <span><small>关系总数</small>{relationCounts.total}</span>
        </div>
      </section>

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
            {relevantExcerpts.map((result, index) => (
              <article className="kc-excerpt-card" key={result.chunkId ?? `${result.documentId}-${index}`}>
                <div>
                  <strong>{result.documentTitle ?? result.sourceName ?? "知识库依据"}</strong>
                  <span className="kc-match-badge">
                    {formatMatch(result.vectorScore ?? result.rerankScore ?? result.score)}
                  </span>
                </div>
                <p>{firstSentence(result.content) || "已命中相关条款，展开可查看完整原文。"}</p>
                <small>{result.sourceName ?? "农业知识库"}</small>
              </article>
            ))}
          </div>
        ) : (
          <p className="kc-muted">暂未检索到直接匹配的原文片段，可向 AI 助手继续追问。</p>
        )}
      </section>

      {techRows.length > 0 && (
        <details className="kc-tech-details">
          <summary><ChevronDown size={14} /> 查看索引技术信息</summary>
          <dl>
            {techRows.map(([label, value]) => (
              <div key={label}><dt>{label}</dt><dd>{value}</dd></div>
            ))}
          </dl>
        </details>
      )}

      <button
        type="button"
        className="kc-primary-button kc-inspector-ask"
        onClick={() =>
          onAsk(
            `请结合知识库中「${displayLabel(node)}」的以下依据，给出可在巫山脆李果园执行的农事建议：\n${summary}\n${relevantExcerpts.slice(0, 2).map((item) => `- ${firstSentence(item.content)}`).join("\n")}`,
          )
        }
      >
        <Sparkles size={16} /> 向 AI 咨询此知识点 <ArrowUpRight size={15} />
      </button>
    </aside>
  );
}
