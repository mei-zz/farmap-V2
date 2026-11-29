import { useMemo, useState, type ReactNode } from "react";
import {
  ArrowUpRight,
  BookOpen,
  Bug,
  CheckCircle2,
  FileText,
  Loader2,
  Sparkles,
} from "lucide-react";
import type { KnowledgeSearchResponse } from "@/features/knowledge-expert/service";
import {
  displayLabel,
  formatMatch,
  type BusinessGraph,
  type BusinessNode,
} from "./knowledgeModel";
import { KnowledgeSubGraph } from "./KnowledgeSubGraph";

type SourceFilter = "all" | "standard" | "disease" | "case";

type Props = {
  query: string;
  response?: KnowledgeSearchResponse;
  loading: boolean;
  error?: string;
  graph: BusinessGraph;
  onSelectNode: (node: BusinessNode) => void;
  onAsk: (prompt: string) => void;
};

const FILTERS: Array<{ key: SourceFilter; label: string }> = [
  { key: "all", label: "全部来源" },
  { key: "standard", label: "种植规范" },
  { key: "disease", label: "病虫害库" },
  { key: "case", label: "历史案例" },
];

const DISEASE_PATTERN = /病|虫|害|防治|锈|腐|斑|疫|螨|蚜|菌/;

function firstSentence(value?: string): string {
  if (!value) return "";
  const normalized = value.replace(/\s+/g, " ").trim();
  const cut = normalized.match(/^(.{24,150}?[。！？.!?])\s/);
  return (cut?.[1] ?? normalized).slice(0, 180);
}

function matchValue(result: KnowledgeSearchResponse["results"][number]): number | undefined {
  return result.vectorScore ?? result.rerankScore ?? result.retrievalScore ?? result.score ?? undefined;
}

function sourceType(result: KnowledgeSearchResponse["results"][number]): SourceFilter {
  const text = `${result.sourceName ?? ""} ${result.documentTitle ?? ""}`;
  if (/案例|历史/.test(text)) return "case";
  if (DISEASE_PATTERN.test(text)) return "disease";
  return "standard";
}

function highlight(text: string, query: string): ReactNode {
  const terms = Array.from(
    new Set(
      query
        .split(/[\s,，。；;、/]+/)
        .map((item) => item.trim())
        .filter((item) => item.length >= 2),
    ),
  );
  if (!terms.length) return text;
  const pattern = new RegExp(`(${terms.map((item) => item.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join("|")})`, "gi");
  return text.split(pattern).map((part, index) =>
    terms.some((term) => term.toLowerCase() === part.toLowerCase()) ? (
      <mark className="kc-highlight" key={`${part}-${index}`}>{part}</mark>
    ) : (
      <span key={`${part}-${index}`}>{part}</span>
    ),
  );
}

function tagsFor(result: KnowledgeSearchResponse["results"][number], query: string): string[] {
  const values = [result.documentTitle, query]
    .filter((value): value is string => Boolean(value && value.trim()))
    .map((value) => value.replace(/^(?:ADMIN_CURATED|crop):?/i, "").trim())
    .filter((value) => value.length >= 2 && !/^(?:crop|admin|qwen|knowledge)[:_]/i.test(value));
  return Array.from(new Set(values)).slice(0, 2);
}

export function KnowledgeSearchResults({
  query,
  response,
  loading,
  error,
  graph,
  onSelectNode,
  onAsk,
}: Props) {
  const [filter, setFilter] = useState<SourceFilter>("all");
  const results = useMemo(
    () => (response?.results ?? []).filter((result) => filter === "all" || sourceType(result) === filter),
    [filter, response?.results],
  );
  const documentIds = useMemo(
    () => (response?.results ?? []).map((result) => result.documentId).filter((value): value is string => Boolean(value)),
    [response?.results],
  );
  const synthesis = useMemo(() => {
    const top = (response?.results ?? []).slice(0, 3);
    return top.map((result, index) => ({
      id: result.chunkId ?? `${result.documentId}-${index}`,
      title: result.documentTitle ?? result.sourceName ?? "知识库依据",
      text: firstSentence(result.content) || "已命中相关条款。",
      match: matchValue(result),
    }));
  }, [response?.results]);

  return (
    <div className="kc-results">
      <div className="kc-results-head">
        <div>
          <h2>知识检索结果</h2>
          <p>围绕“{query}”检索到 {(response?.results ?? []).length} 条知识依据</p>
        </div>
        <div className="kc-results-filters" role="group" aria-label="来源筛选">
          {FILTERS.map((item) => (
            <button
              type="button"
              key={item.key}
              className={filter === item.key ? "kc-filter-pill is-active" : "kc-filter-pill"}
              onClick={() => setFilter(item.key)}
            >
              {item.label}
            </button>
          ))}
        </div>
      </div>

      <div className="kc-results-grid">
        <div className="kc-result-list">
          {loading ? (
            <div className="kc-result-state"><Loader2 className="kc-spin" size={20} /> 正在理解问题并检索知识库…</div>
          ) : error ? (
            <div className="kc-result-state kc-result-state--error">{error}</div>
          ) : results.length === 0 ? (
            <div className="kc-result-state">
              <BookOpen size={22} />
              <strong>当前筛选下暂无匹配依据</strong>
              <span>可切换来源筛选，或返回图谱换个关键词继续检索。</span>
            </div>
          ) : (
            results.map((result, index) => {
              const match = matchValue(result);
              const type = sourceType(result);
              return (
                <article className="kc-result-card" key={result.chunkId ?? `${result.documentId}-${index}`}>
                  <header>
                    <div>
                      <span className="kc-result-type">
                        {type === "disease" ? <Bug size={13} /> : type === "case" ? <FileText size={13} /> : <BookOpen size={13} />}
                        {type === "disease" ? "病虫害库" : type === "case" ? "历史案例" : "种植规范"}
                      </span>
                      <h3>{result.documentTitle ?? result.sourceName ?? "农业知识资料"}</h3>
                    </div>
                    <span className="kc-match-badge">{formatMatch(match)}</span>
                  </header>
                  <p className="kc-result-excerpt">
                    {highlight((result.content ?? "").slice(0, 420), query)}
                  </p>
                  <footer>
                    <div className="kc-result-tags">
                      {tagsFor(result, query).map((tag) => (
                        <button
                          type="button"
                          key={tag}
                          onClick={() => {
                            const node = graph.nodes.find(
                              (item) => item.type === "KNOWLEDGE_DOCUMENT" && displayLabel(item).includes(tag),
                            );
                            if (node) onSelectNode(node);
                          }}
                        >
                          #{tag}
                        </button>
                      ))}
                    </div>
                    <span className="kc-result-source">{result.sourceName ?? "农业知识库"}</span>
                  </footer>
                </article>
              );
            })
          )}
        </div>

        <aside className="kc-results-aside">
          <section className="kc-card kc-subgraph-card">
            <div className="kc-card-heading">
              <div>
                <span className="kc-eyebrow">关联知识子图谱</span>
                <h3>关联知识子图谱</h3>
              </div>
              <span className="kc-soft-badge">命中实体</span>
            </div>
            <KnowledgeSubGraph
              graph={graph}
              query={query}
              documentIds={documentIds}
              onSelect={onSelectNode}
            />
            <p className="kc-card-note">点击节点可回到全景图谱，继续查看实体摘要与原文依据。</p>
          </section>

          <section className="kc-card kc-synthesis-card">
            <div className="kc-card-heading">
              <div>
                <span className="kc-eyebrow">知识综合</span>
                <h3>AI 农事要点提炼</h3>
              </div>
              <Sparkles size={18} className="kc-accent-icon" />
            </div>
            {synthesis.length ? (
              <ul className="kc-synthesis-list">
                {synthesis.map((item) => (
                  <li key={item.id}>
                    <CheckCircle2 size={15} />
                    <div>
                      <strong>{item.text}</strong>
                      <small>{item.title}{typeof item.match === "number" ? ` · ${formatMatch(item.match)}` : ""}</small>
                    </div>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="kc-muted">检索命中后可在这里生成 3~4 条可执行农事要点。</p>
            )}
            <button
              type="button"
              className="kc-primary-button kc-synthesis-button"
              onClick={() =>
                onAsk(
                  `基于知识库检索“${query}”的以下依据，请继续给出巫山脆李果园的分阶段农事建议：\n${synthesis.map((item) => `- ${item.title}：${item.text}`).join("\n")}`,
                )
              }
            >
              带入 AI 助手继续追问 <ArrowUpRight size={15} />
            </button>
          </section>
        </aside>
      </div>
    </div>
  );
}
