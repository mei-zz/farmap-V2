import { useCallback, useEffect, useMemo, useState } from "react";
import { useNavigate, useSearchParams } from "react-router";
import { Popover } from "antd";
import {
  AlertTriangle,
  ArrowLeft,
  BookOpen,
  ChevronRight,
  Loader2,
  Search,
  Sparkles,
} from "lucide-react";
import {
  listKnowledgeSources,
  loadKnowledgeGraph,
  searchKnowledge,
  type KnowledgeSearchResponse,
} from "@/features/knowledge-expert/service";
import {
  knowledgeProfileForFarm,
  resolveFarmKnowledgeSource,
} from "@/features/knowledge-expert/farmKnowledge";
import { useAIContextStore } from "@/store/aiContext";
import { useCopilotStore } from "@/store/copilot";
import {
  buildBusinessGraph,
  type BusinessGraph,
  type BusinessNode,
  type KnowledgeCategory,
} from "./knowledge/knowledgeModel";
import { KnowledgeGraphView } from "./knowledge/KnowledgeGraphView";
import { KnowledgeEntityInspector } from "./knowledge/KnowledgeEntityInspector";
import { KnowledgeSearchResults } from "./knowledge/KnowledgeSearchResults";
import { KnowledgeReviewArchive } from "./knowledge/KnowledgeReviewArchive";
import "./knowledge-center.css";

type Topic = {
  key: string;
  label: string;
  category: KnowledgeCategory | "all";
  query?: string;
};

const TOPICS: Topic[] = [
  { key: "all", label: "全部主题", category: "all" },
  { key: "disease", label: "病虫害防治", category: "disease", query: "脆李病害 防治" },
  { key: "water", label: "水肥与控水", category: "action", query: "水肥 控水" },
  { key: "phenology", label: "物候期管理", category: "phenology" },
  { key: "action", label: "农事措施", category: "action", query: "农事措施" },
];

function statusLabel(status?: string): string {
  if (status === "READY") return "知识库运行正常";
  if (status === "DEGRADED") return "知识库部分降级";
  if (status === "EMPTY") return "知识库暂无内容";
  return "知识库读取中";
}

function technicalStatus(status?: string | null): string {
  if (status === "READY") return "正常";
  if (status === "DEGRADED") return "部分降级";
  if (status === "EMPTY" || status === "READY_EMPTY") return "暂无内容";
  if (status === "UNAVAILABLE") return "不可用";
  return status ?? "—";
}

export default function KnowledgeWorkspace() {
  const [params, setParams] = useSearchParams();
  const navigate = useNavigate();
  const farm = useAIContextStore((state) => state.context.currentFarm);
  const setContext = useAIContextStore((state) => state.setContext);
  const setDraft = useCopilotStore((state) => state.setDraft);
  const openCopilot = useCopilotStore((state) => state.open);

  const requested = params.get("view");
  const activeTab: "graph" | "review" = requested === "review" || requested === "cases" ? "review" : "graph";

  const [graph, setGraph] = useState<BusinessGraph>();
  const [loading, setLoading] = useState(false);
  const [graphError, setGraphError] = useState<string>();
  const [selectedNodeId, setSelectedNodeId] = useState<string>();
  const [activeTopic, setActiveTopic] = useState("all");
  const [query, setQuery] = useState("");
  const [searchMode, setSearchMode] = useState(false);
  const [searchResults, setSearchResults] = useState<KnowledgeSearchResponse>();
  const [searchLoading, setSearchLoading] = useState(false);
  const [searchError, setSearchError] = useState<string>();

  const selectedNode = useMemo(
    () => graph?.nodes.find((node) => node.id === selectedNodeId) ?? graph?.nodes[0],
    [graph, selectedNodeId],
  );
  const topic = TOPICS.find((item) => item.key === activeTopic) ?? TOPICS[0];

  const loadGraph = useCallback(async () => {
    if (farm.id <= 0) {
      setGraph(undefined);
      setGraphError("请先在顶部选择农场。");
      return;
    }
    setLoading(true);
    setGraphError(undefined);
    try {
      const sources = await listKnowledgeSources().catch(() => []);
      const profile = knowledgeProfileForFarm(farm.id);
      const source = resolveFarmKnowledgeSource(sources, farm.id);
      const raw = await loadKnowledgeGraph({
        sourceId: source?.sourceId,
        limit: 120,
        includeEvidence: true,
      });
      const next = buildBusinessGraph(raw, profile?.corpusFolder ?? source?.name);
      setGraph(next);
      setSelectedNodeId((current) =>
        current && next.nodes.some((node) => node.id === current)
          ? current
          : next.nodes.find((node) => node.category === "phenology")?.id ?? next.nodes[0]?.id,
      );
    } catch (error) {
      setGraph(undefined);
      setGraphError(error instanceof Error ? error.message : "知识图谱暂不可用。");
    } finally {
      setLoading(false);
    }
  }, [farm.id]);

  useEffect(() => {
    void loadGraph();
  }, [loadGraph]);

  useEffect(() => {
    setSelectedNodeId(undefined);
    setActiveTopic("all");
    setQuery("");
    setSearchMode(false);
    setSearchResults(undefined);
    setSearchError(undefined);
  }, [farm.id]);

  const setTab = (tab: "graph" | "review") => {
    const next = new URLSearchParams(params);
    if (tab === "graph") next.delete("view");
    else next.set("view", "review");
    setParams(next, { replace: true });
  };

  const askAI = useCallback(
    (prompt: string) => {
      setContext({ currentPage: "/workspace", pageKey: "/workspace" });
      setDraft(prompt);
      openCopilot();
      navigate("/workspace");
    },
    [navigate, openCopilot, setContext, setDraft],
  );

  const jumpToNode = useCallback((node: BusinessNode | string) => {
    setSelectedNodeId(typeof node === "string" ? node : node.id);
    setSearchMode(false);
    setSearchResults(undefined);
    setSearchError(undefined);
    setQuery("");
    setTab("graph");
  }, [params, setParams]);

  const runSearch = useCallback(
    async (value?: string) => {
      const nextQuery = (value ?? query).trim();
      if (!nextQuery) return;
      setQuery(nextQuery);
      setSearchMode(true);
      setSearchLoading(true);
      setSearchError(undefined);
      try {
        setSearchResults(await searchKnowledge(nextQuery, 6));
      } catch (error) {
        setSearchResults(undefined);
        setSearchError(error instanceof Error ? error.message : "知识检索暂不可用。");
      } finally {
        setSearchLoading(false);
      }
    },
    [query],
  );

  const exitSearch = useCallback(() => {
    setSearchMode(false);
    setSearchResults(undefined);
    setSearchError(undefined);
    setQuery("");
  }, []);

  const chooseTopic = (next: Topic) => {
    setActiveTopic(next.key);
    setQuery(next.query ?? "");
    setSearchMode(false);
    setSearchResults(undefined);
    setSearchError(undefined);
  };

  const statusTone =
    graph?.status === "READY"
      ? "ready"
      : graph?.status === "DEGRADED"
        ? "degraded"
        : graph?.status === "EMPTY"
          ? "empty"
          : "loading";
  const documentCount = graph?.summary.documentCount;
  const statusContent = (
    <div className="kc-status-popover">
      <strong>知识库索引状态</strong>
      <dl>
        <div><dt>知识来源</dt><dd>{graph?.summary.sourceCount ?? "—"}</dd></div>
        <div><dt>当前文档</dt><dd>{graph?.summary.documentCount ?? "—"}</dd></div>
        <div><dt>知识切片</dt><dd>{graph?.summary.productionChunkCount ?? "—"}</dd></div>
        <div><dt>向量数量</dt><dd>{graph?.summary.productionVectorCount ?? "—"}</dd></div>
        <div><dt>检索状态</dt><dd>{technicalStatus(graph?.raw.retrieval?.status)}</dd></div>
        <div><dt>覆盖文档</dt><dd>{graph?.raw.coverage?.readyDocuments ?? "—"} / {graph?.raw.coverage?.totalSourceFiles ?? "—"}</dd></div>
      </dl>
      <small>生产向量与历史图像向量分开统计；技术细节仅用于管理员排查。</small>
    </div>
  );

  return (
    <main className="kc-page">
      <header className="kc-header">
        <div>
          <span className="kc-eyebrow">农业知识中心</span>
          <h1>知识中心</h1>
          <p>把脆李物候、病虫害与农事依据连成可追溯的知识关系，直接带入 AI 助手。</p>
        </div>
        <div className="kc-header-right">
          {farm.id > 0 && <span className="kc-farm-pill">{farm.name}</span>}
          <Popover content={statusContent} trigger="click" placement="bottomRight">
            <button type="button" className={`kc-status-pill is-${statusTone}`}>
              <i />
              {statusLabel(graph?.status)}
              {documentCount !== undefined && documentCount !== null ? ` · ${documentCount} 篇` : ""}
            </button>
          </Popover>
        </div>
      </header>

      <nav className="kc-tabs" aria-label="知识中心模块">
        <button type="button" className={activeTab === "graph" ? "is-active" : ""} onClick={() => setTab("graph")}>
          知识图谱与检索
        </button>
        <button type="button" className={activeTab === "review" ? "is-active" : ""} onClick={() => setTab("review")}>
          复核与案例归档
        </button>
      </nav>

      {activeTab === "graph" ? (
        <>
          <div className="kc-search-shell">
            <Search size={19} aria-hidden="true" />
            <input
              value={query}
              onChange={(event) => {
                const value = event.target.value;
                setQuery(value);
                if (!value.trim() && searchMode) exitSearch();
              }}
              onKeyDown={(event) => {
                if (event.key === "Enter") void runSearch();
              }}
              placeholder="搜索脆李病害、物候期、水肥管理或农事问题…"
              aria-label="搜索知识库"
            />
            {searchMode ? (
              <button type="button" className="kc-search-back" onClick={exitSearch}>
                <ArrowLeft size={15} /> 返回全景图谱
              </button>
            ) : (
              <button
                type="button"
                className="kc-search-submit"
                disabled={!query.trim()}
                onClick={() => void runSearch()}
              >
                搜索
              </button>
            )}
          </div>

          {!searchMode && (
            <div className="kc-topic-chips" role="group" aria-label="快捷主题">
              {TOPICS.map((item) => (
                <button
                  type="button"
                  key={item.key}
                  className={activeTopic === item.key ? "kc-chip is-active" : "kc-chip"}
                  onClick={() => chooseTopic(item)}
                >
                  {item.label}
                </button>
              ))}
            </div>
          )}

          {searchMode ? (
            graph ? (
              <KnowledgeSearchResults
                query={query}
                response={searchResults}
                loading={searchLoading}
                error={searchError}
                graph={graph}
                onSelectNode={jumpToNode}
                onAsk={askAI}
              />
            ) : (
              <section className="kc-card kc-graph-state">
                <Loader2 size={20} className="kc-spin" />
                <strong>正在准备知识图谱</strong>
                <span>知识检索结果会在图谱加载完成后显示关联实体。</span>
              </section>
            )
          ) : loading ? (
            <div className="kc-graph-layout">
              <section className="kc-card kc-graph-state">
                <Loader2 size={22} className="kc-spin" />
                <strong>正在构建脆李知识图谱</strong>
                <span>读取当前农场的知识来源、文档关系与诊断证据…</span>
              </section>
              <div className="kc-inspector kc-inspector--empty">
                <Loader2 size={22} className="kc-spin" />
                <strong>正在加载实体检视</strong>
              </div>
            </div>
          ) : graphError ? (
            <section className="kc-card kc-graph-state kc-graph-state--error">
              <AlertTriangle size={22} />
              <strong>知识图谱暂不可用</strong>
              <span>{graphError}</span>
              <button type="button" className="kc-primary-button" onClick={() => void loadGraph()}>
                重新加载
              </button>
            </section>
          ) : graph && graph.nodes.length > 0 ? (
            <div className="kc-graph-layout">
              <section className="kc-card kc-graph-card">
                <div className="kc-graph-card-heading">
                  <div>
                    <span className="kc-eyebrow">知识图谱</span>
                    <h2>脆李知识图谱</h2>
                    <p>当前知识域：{graph.sourceLabel}</p>
                  </div>
                  <div className="kc-graph-meta">
                    <span>{graph.nodes.length} 个实体</span>
                    <span>{graph.edges.length} 条关系</span>
                  </div>
                </div>
                <KnowledgeGraphView
                  graph={graph}
                  selectedId={selectedNode?.id}
                  activeCategory={topic.category}
                  onSelect={(node) => setSelectedNodeId(node?.id)}
                />
              </section>
              <KnowledgeEntityInspector node={selectedNode} graph={graph} onAsk={askAI} />
            </div>
          ) : (
            <section className="kc-card kc-graph-state">
              <BookOpen size={24} />
              <strong>当前知识域暂无可视化实体</strong>
              <span>知识库已可检索，但还没有生成跨业务关系。可先检索知识，或让管理员补充知识文档。</span>
              <button type="button" className="kc-primary-button" onClick={() => void loadGraph()}>
                刷新知识图谱
              </button>
            </section>
          )}
        </>
      ) : (
        <KnowledgeReviewArchive graph={graph} onJumpToGraph={(nodeId) => jumpToNode(nodeId)} />
      )}

      <footer className="kc-footer-note">
        <Sparkles size={14} />
        知识依据来自当前农场已授权的知识库；图谱关系仅使用服务端稳定实体。
        <ChevronRight size={14} />
      </footer>
    </main>
  );
}
