import sampleLeafDemoUrl from "@/assets/demo/diagnosis-camera-chlorosis.png";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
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
import { Camera, X } from "lucide-react";
import {
  listKnowledgeSources,
  getAgronomyOntologyGraph,
  loadKnowledgeGraph,
  searchMultimodalKnowledge,
  type KnowledgeSearchResponse,
  type MultimodalKnowledgeSearchResponse,
} from "@/features/knowledge-expert/service";
import {
  knowledgeProfileForFarm,
  resolveFarmKnowledgeSource,
} from "@/features/knowledge-expert/farmKnowledge";
import { useAIContextStore } from "@/store/aiContext";
import { useCopilotStore } from "@/store/copilot";
import {
  buildBusinessGraph,
  buildOntologyBusinessGraph,
  type BusinessGraph,
  type BusinessNode,
  type KnowledgeCategory,
} from "./knowledge/knowledgeModel";
import { KnowledgeGraphView } from "./knowledge/KnowledgeGraphView";
import { KnowledgeEntityInspector } from "./knowledge/KnowledgeEntityInspector";
import { KnowledgeSearchResults } from "./knowledge/KnowledgeSearchResults";
import { KnowledgeReviewArchive } from "./knowledge/KnowledgeReviewArchive";
import { UserDocumentsPanel } from "./knowledge/UserDocumentsPanel";
import { listUserDocuments } from "@/features/copilot/documentUploadService";
import { PLUM_PHENOLOGY_STAGES, getCurrentPlumStageKey } from "./knowledge/knowledgePrescription";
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

function statusLabel(
  status?: string,
  hasLocalDocs?: boolean,
  userOverlayCount?: number,
): string {
  const overlaySuffix =
    userOverlayCount && userOverlayCount > 0 ? ` · 含个人叠加 ${userOverlayCount} 篇` : "";
  if (status === "READY") return `混合检索就绪${overlaySuffix}`;
  if (status === "DEGRADED") {
    return hasLocalDocs
      ? `本地混合检索就绪${overlaySuffix}`
      : "知识库离线降级";
  }
  if (status === "EMPTY") return "知识库暂无内容";
  return "知识库读取中";
}

function technicalStatus(status?: string | null): string {
  if (status === "READY") return "正常";
  if (status === "DEGRADED") return "本地 BM25 + 多模态就绪（外部向量服务离线）";
  if (status === "EMPTY" || status === "READY_EMPTY") return "暂无内容";
  if (status === "UNAVAILABLE") return "不可用";
  return status ?? "—";
}

export default function KnowledgeWorkspace() {
  const [params, setParams] = useSearchParams();
  const navigate = useNavigate();
  const farm = useAIContextStore((state) => state.context.currentFarm);
  const setContext = useAIContextStore((state) => state.setContext);
  const currentPhenologyStage = useAIContextStore((state) => state.context.currentPhenology?.stage);
  const setDraft = useCopilotStore((state) => state.setDraft);
  const openCopilot = useCopilotStore((state) => state.open);

  const requested = params.get("view");
  const activeTab: "graph" | "review" | "documents" =
    requested === "review" || requested === "cases"
      ? "review"
      : requested === "documents"
        ? "documents"
        : "graph";

  const [graph, setGraph] = useState<BusinessGraph>();
  const [ontologyGraph, setOntologyGraph] = useState<BusinessGraph>();
  const [userOverlayDocCount, setUserOverlayDocCount] = useState<number>(0);
  const [graphMode, setGraphMode] = useState<"ontology" | "provenance">("ontology");
  const [loading, setLoading] = useState(false);
  const [graphError, setGraphError] = useState<string>();
  const [selectedNodeId, setSelectedNodeId] = useState<string>();
  const [activeTopic, setActiveTopic] = useState("all");
  const [query, setQuery] = useState("");
  const [searchMode, setSearchMode] = useState(false);
  const [searchResults, setSearchResults] = useState<KnowledgeSearchResponse>();
  const [searchLoading, setSearchLoading] = useState(false);
  const [searchError, setSearchError] = useState<string>();
  const [uploadedImage, setUploadedImage] = useState<string>();
  const [uploadedImageName, setUploadedImageName] = useState<string>();
  const [multimodalResult, setMultimodalResult] = useState<MultimodalKnowledgeSearchResponse>();
  const [dragOver, setDragOver] = useState(false);
  const fileInputRef = useRef<HTMLInputElement>(null);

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
      void listUserDocuments({ track: "USER_OVERLAY" })
        .then((docs) => setUserOverlayDocCount(docs.filter((d) => d.status !== "DELETING" && d.status !== "DELETED").length))
        .catch(() => setUserOverlayDocCount(0));
      void getAgronomyOntologyGraph(source?.sourceId)
        .then((ontoRaw) => {
          if (ontoRaw && (ontoRaw.nodes?.length ?? 0) > 0) {
            setOntologyGraph(buildOntologyBusinessGraph(ontoRaw, next));
          } else {
            setOntologyGraph(undefined);
          }
        })
        .catch(() => setOntologyGraph(undefined));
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

  const setTab = (tab: "graph" | "review" | "documents") => {
    const next = new URLSearchParams(params);
    if (tab === "graph") next.delete("view");
    else next.set("view", tab);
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
    const id = typeof node === "string" ? node : node.id;
    const isOnto = typeof node === "object" ? Boolean(node.metadata?.ontologyNode) : id.startsWith("onto-");
    setGraphMode(isOnto ? "ontology" : "provenance");
    setSelectedNodeId(id);
    setSearchMode(false);
    setSearchResults(undefined);
    setSearchError(undefined);
    setQuery("");
    setTab("graph");
  }, [params, setParams]);

  const compressImageFile = useCallback((file: File): Promise<string> => {
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onerror = () => reject(new Error("图片读取失败"));
      reader.onload = () => {
        const img = new Image();
        img.onerror = () => reject(new Error("图片格式不支持"));
        img.onload = () => {
          const maxSide = 768;
          const scale = Math.min(1, maxSide / Math.max(img.width, img.height));
          const canvas = document.createElement("canvas");
          canvas.width = Math.max(1, Math.round(img.width * scale));
          canvas.height = Math.max(1, Math.round(img.height * scale));
          const ctx = canvas.getContext("2d");
          if (!ctx) return resolve(String(reader.result));
          ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
          resolve(canvas.toDataURL("image/jpeg", 0.84));
        };
        img.src = String(reader.result);
      };
      reader.readAsDataURL(file);
    });
  }, []);

  const runSearch = useCallback(
    async (value?: string, imageOverride?: string) => {
      const nextQuery = (value ?? query).trim();
      const nextImage = imageOverride !== undefined ? imageOverride : uploadedImage;
      if (!nextQuery && !nextImage) return;
      if (value !== undefined) setQuery(nextQuery);
      setSearchMode(true);
      setSearchLoading(true);
      setSearchError(undefined);
      try {
        const mm = await searchMultimodalKnowledge({
          query: nextQuery || undefined,
          imageBase64: nextImage || undefined,
          topKImages: 4,
          topKChunks: 6,
          includeChunks: true,
          sourceId: graph?.raw?.sourceId || undefined,
          crop: "plum",
          maxContextTokens: 2000,
          maxChunksPerDocument: 2,
        });
        setMultimodalResult(mm);
        setSearchResults({
          status: mm.status,
          results: mm.knowledgeChunks ?? [],
          rewrittenQuery: mm.recognition?.rewrittenQuery ?? nextQuery,
        });
      } catch (error) {
        setMultimodalResult(undefined);
        setSearchResults(undefined);
        setSearchError(error instanceof Error ? error.message : "多模态知识检索暂不可用。");
      } finally {
        setSearchLoading(false);
      }
    },
    [query, uploadedImage, graph?.raw?.sourceId],
  );

  const initialQRef = useRef<string | null>(null);
  useEffect(() => {
    const qParam = params.get("q")?.trim();
    if (qParam && qParam !== initialQRef.current) {
      initialQRef.current = qParam;
      setTab("graph");
      void runSearch(qParam, "");
    }
  }, [params, runSearch]);

  const handleImagePicked = useCallback(
    async (file: File) => {
      if (!file.type.startsWith("image/")) return;
      try {
        const dataUrl = await compressImageFile(file);
        setUploadedImage(dataUrl);
        setUploadedImageName(file.name);
        void runSearch(query, dataUrl);
      } catch (error) {
        setSearchError(error instanceof Error ? error.message : "图片处理失败");
      }
    },
    [compressImageFile, query, runSearch],
  );

  const exitSearch = useCallback(() => {
    setSearchMode(false);
    setSearchResults(undefined);
    setMultimodalResult(undefined);
    setSearchError(undefined);
    setUploadedImage(undefined);
    setUploadedImageName(undefined);
    setQuery("");
  }, []);

  const chooseTopic = (next: Topic) => {
    setActiveTopic(next.key);
    setQuery(next.query ?? "");
    setSearchMode(false);
    setSearchResults(undefined);
    setSearchError(undefined);
  };

  const documentCount = graph?.summary.documentCount;
  const hasLocalSearchableDocs =
    (documentCount ?? 0) > 0 || (graph?.summary.productionChunkCount ?? 0) > 0 || userOverlayDocCount > 0;
  const statusTone =
    graph?.status === "READY"
      ? "ready"
      : graph?.status === "DEGRADED"
        ? hasLocalSearchableDocs
          ? "hybrid"
          : "degraded"
        : graph?.status === "EMPTY"
          ? "empty"
          : "loading";
  const statusContent = (
    <div className="kc-status-popover">
      <strong>知识库索引状态</strong>
      <dl>
        <div><dt>知识来源</dt><dd>{graph?.summary.sourceCount ?? "—"}</dd></div>
        <div><dt>系统文档</dt><dd>{graph?.summary.documentCount ?? "—"}</dd></div>
        <div><dt>个人叠加</dt><dd>{userOverlayDocCount} 篇</dd></div>
        <div><dt>知识切片</dt><dd>{graph?.summary.productionChunkCount ?? "—"}</dd></div>
        <div><dt>向量数量</dt><dd>{graph?.summary.productionVectorCount ?? "—"}</dd></div>
        <div><dt>检索状态</dt><dd>{technicalStatus(graph?.raw.retrieval?.status)}</dd></div>
        <div><dt>覆盖文档</dt><dd>{graph?.raw.coverage?.readyDocuments ?? "—"} / {graph?.raw.coverage?.totalSourceFiles ?? "—"}</dd></div>
      </dl>
      <small>生产向量与历史图像向量分开统计；技术细节仅用于管理员排查。</small>
    </div>
  );

  const activeGraph = graphMode === "ontology" && ontologyGraph && ontologyGraph.nodes.length > 0 ? ontologyGraph : graph;
  const activeSelectedNode = useMemo(() => {
    if (!activeGraph) return undefined;
    return activeGraph.nodes.find((n) => n.id === selectedNodeId) ?? activeGraph.nodes.find((n) => n.label === "采后期" || n.label === "细菌性穿孔病") ?? activeGraph.nodes[0];
  }, [activeGraph, selectedNodeId]);

  return (
    <main className="kc-page">
      <header className="kc-topbar">
        <nav className="kc-tabs" aria-label="知识中心模块">
          <button type="button" className={activeTab === "graph" ? "is-active" : ""} onClick={() => setTab("graph")}>
            知识图谱与检索
          </button>
          <button type="button" className={activeTab === "documents" ? "is-active" : ""} onClick={() => setTab("documents")}>
            我的农事文档
          </button>
          <button type="button" className={activeTab === "review" ? "is-active" : ""} onClick={() => setTab("review")}>
            复核与案例归档
          </button>
        </nav>

        <div className="kc-header-right">
          {farm.id > 0 && <span className="kc-farm-pill">{farm.name}</span>}
          <Popover content={statusContent} trigger="click" placement="bottomRight">
            <button type="button" className={`kc-status-pill is-${statusTone}`}>
              <i />
              {statusLabel(graph?.status, hasLocalSearchableDocs, userOverlayDocCount)}
              {documentCount !== undefined && documentCount !== null ? ` · 系统 ${documentCount} 篇` : ""}
            </button>
          </Popover>
        </div>
      </header>

      {activeTab === "graph" ? (
        <>
          <div
            className={`kc-search-shell${dragOver ? " is-drag-over" : ""}`}
            onDragOver={(e) => { e.preventDefault(); setDragOver(true); }}
            onDragLeave={() => setDragOver(false)}
            onDrop={(e) => {
              e.preventDefault();
              setDragOver(false);
              const f = e.dataTransfer.files?.[0];
              if (f) void handleImagePicked(f);
            }}
          >
            <Search size={19} aria-hidden="true" />
            {uploadedImage && (
              <span className="kc-upload-chip">
                <img src={uploadedImage} alt="已上传现场图" />
                <span>{uploadedImageName ? uploadedImageName.slice(0, 12) : "现场图片"}</span>
                <button
                  type="button"
                  aria-label="移除图片"
                  onClick={() => {
                    setUploadedImage(undefined);
                    setUploadedImageName(undefined);
                    if (!query.trim()) exitSearch();
                  }}
                >
                  <X size={12} />
                </button>
              </span>
            )}
            <input
              value={query}
              onChange={(event) => {
                const value = event.target.value;
                setQuery(value);
                if (!value.trim() && !uploadedImage && searchMode) exitSearch();
              }}
              onPaste={(event) => {
                const item = Array.from(event.clipboardData.items).find((it) => it.type.startsWith("image/"));
                const file = item?.getAsFile();
                if (file) {
                  event.preventDefault();
                  void handleImagePicked(file);
                }
              }}
              onKeyDown={(event) => {
                if (event.key === "Enter") void runSearch();
              }}
              placeholder={uploadedImage ? "可补充描述症状（如：叶背起褐斑），或直接回车以图搜知识…" : "搜索脆李病害、物候期、水肥管理，或点击右侧相机以图搜知识…"}
              aria-label="多模态知识搜索框"
            />
            <input
              ref={fileInputRef}
              type="file"
              accept="image/jpeg,image/png,image/webp"
              className="kc-hidden-file"
              onChange={(event) => {
                const file = event.target.files?.[0];
                if (file) void handleImagePicked(file);
                event.target.value = "";
              }}
            />
            <button
              type="button"
              className="kc-camera-trigger"
              title="上传/拖拽/粘贴田间照片，以图搜标准图鉴与防治规范"
              onClick={() => fileInputRef.current?.click()}
            >
              <Camera size={16} />
              <span>以图搜知识</span>
            </button>
            <button
              type="button"
              className="kc-camera-trigger kc-sample-trigger"
              title="一键加载内置脆李黄化示范病叶图体验多模态图搜"
              onClick={async () => {
                try {
                  const resp = await fetch(sampleLeafDemoUrl);
                  const blob = await resp.blob();
                  const file = new File([blob], "wushan-plum-chlorosis-demo.png", { type: blob.type || "image/png" });
                  await handleImagePicked(file);
                } catch {}
              }}
            >
              <span>示例病叶图</span>
            </button>
            {searchMode ? (
              <button type="button" className="kc-search-back" onClick={exitSearch}>
                <ArrowLeft size={15} /> 返回全景图谱
              </button>
            ) : (
              <button
                type="button"
                className="kc-search-submit"
                disabled={!query.trim() && !uploadedImage}
                onClick={() => void runSearch()}
              >
                搜索
              </button>
            )}
          </div>
          <p className="kc-multimodal-hint">
            多模态检索说明：输入文字检索脆李病害、物候与农艺规范；也可点击相机上传、拖拽或粘贴田间照片（JPG/PNG/WebP）进行以图搜图鉴，或点击「示例病叶图」体验识别流程。
          </p>

          <section className="kc-phenology-strip" aria-label="巫山脆李全年物候快捷轴">
            <div className="kc-phenology-strip__head">
              <span className="kc-phenology-strip__title">巫山脆李全年物候快捷指引</span>
              <span className="kc-phenology-strip__hint">点击任意物候期，直接调取当期标准图鉴与农事处方</span>
            </div>
            <div className="kc-phenology-rail">
              {PLUM_PHENOLOGY_STAGES.map((stage) => {
                const isCurrent = stage.key === getCurrentPlumStageKey(currentPhenologyStage);
                const isSelected = searchMode && query.trim() === stage.label;
                return (
                  <button
                    type="button"
                    key={stage.key}
                    className={`kc-phenology-node${isCurrent ? " is-current" : ""}${isSelected ? " is-selected" : ""}`}
                    onClick={() => { setUploadedImage(undefined); setUploadedImageName(undefined); void runSearch(stage.query, ""); }}
                  >
                    <span className="kc-phenology-node__dot" aria-hidden="true" />
                    <span className="kc-phenology-node__name">{stage.label}</span>
                    <span className="kc-phenology-node__season">{stage.season}</span>
                    {isSelected ? (
                      <span className="kc-phenology-node__badge is-selected">当前选中</span>
                    ) : isCurrent ? (
                      <span className="kc-phenology-node__badge is-current">当前现实物候</span>
                    ) : (
                      <span className="kc-phenology-node__badge is-placeholder" aria-hidden="true">&nbsp;</span>
                    )}
                  </button>
                );
              })}
            </div>
          </section>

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
                uploadedImage={uploadedImage}
                multimodal={multimodalResult}
                response={searchResults}
                loading={searchLoading}
                error={searchError}
                graph={activeGraph ?? graph}
                onSelectNode={jumpToNode}
                onSearchTag={(tagQuery) => {
                  setUploadedImage(undefined);
                  setUploadedImageName(undefined);
                  void runSearch(tagQuery, "");
                }}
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
                    <h2>{graphMode === "ontology" ? "脆李农艺本体图谱" : "知识文档溯源图谱"}</h2>
                    <p>{activeGraph?.sourceLabel ?? graph.sourceLabel}</p>
                  </div>
                  <div className="kc-graph-meta">
                    <div className="kc-graph-mode-switch" role="tablist" aria-label="图谱视角切换">
                      <button
                        type="button"
                        role="tab"
                        aria-selected={graphMode === "ontology"}
                        className={graphMode === "ontology" ? "is-active" : ""}
                        onClick={() => {
                          setGraphMode("ontology");
                          setSelectedNodeId(undefined);
                        }}
                      >
                        农艺知识网
                      </button>
                      <button
                        type="button"
                        role="tab"
                        aria-selected={graphMode === "provenance"}
                        className={graphMode === "provenance" ? "is-active" : ""}
                        onClick={() => {
                          setGraphMode("provenance");
                          setSelectedNodeId(undefined);
                        }}
                      >
                        文档溯源网
                      </button>
                    </div>
                    <span>{(activeGraph ?? graph).nodes.length} 个实体</span>
                    <span>{(activeGraph ?? graph).edges.length} 条关系</span>
                  </div>
                </div>
                <KnowledgeGraphView
                  graph={activeGraph ?? graph}
                  selectedId={activeSelectedNode?.id}
                  activeCategory={topic.category}
                  onSelect={(node) => setSelectedNodeId(node?.id)}
                />
              </section>
              <KnowledgeEntityInspector node={activeSelectedNode} graph={activeGraph ?? graph} onSelectNode={(id) => setSelectedNodeId(id)} onAsk={askAI} />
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
      ) : activeTab === "documents" ? (
        <UserDocumentsPanel onGraphChanged={() => void loadGraph()} onAsk={askAI} />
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
