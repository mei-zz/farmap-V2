import { useEffect, useMemo, useState, type ReactNode } from "react";
import { Image } from "antd";
import {
  AlertTriangle,
  ArrowUpRight,
  BookOpen,
  Bug,
  Calculator,
  Camera,
  Check,
  CheckCircle2,
  ChevronDown,
  Copy,
  ChevronUp,
  FileText,
  Images,
  ListChecks,
  Loader2,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
} from "lucide-react";
import type { KnowledgeSearchResponse, MultimodalKnowledgeSearchResponse } from "@/features/knowledge-expert/service";
import {
  displayLabel,
  formatMatch,
  type BusinessGraph,
  type BusinessNode,
} from "./knowledgeModel";
import { KnowledgeSubGraph } from "./KnowledgeSubGraph";
import {
  WUSHAN_PLOT_PRESETS,
  calculatePlotDosage,
  parseAgronomyCard,
} from "./knowledgePrescription";
import {
  MEDIA_FALLBACK_SVG,
  formatMediaTypeLabel,
  sanitizeMediaText,
} from "@/features/copilot/documentUploadService";
import { useAIContextStore } from "@/store/aiContext";

type SourceFilter = "all" | "standard" | "disease" | "case" | "user";

type Props = {
  query: string;
  uploadedImage?: string;
  multimodal?: MultimodalKnowledgeSearchResponse;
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
  { key: "user", label: "我的文档" },
  { key: "case", label: "历史案例" },
];

const DISEASE_PATTERN = /病|虫|害|防治|锈|腐|斑|疫|螨|蚜|菌/;

function matchValue(result: KnowledgeSearchResponse["results"][number]): number | undefined {
  return result.vectorScore ?? result.rerankScore ?? result.retrievalScore ?? result.score ?? undefined;
}

function sourceType(result: KnowledgeSearchResponse["results"][number]): SourceFilter {
  if (result.origin === "USER_OVERLAY" || result.citationTag?.includes("USR#")) return "user";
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

const CARD_KIND_LABEL: Record<string, string> = {
  prescription: "肥药处方卡",
  disease_control: "病虫防控卡",
  field_steps: "田间操作卡",
  phenology_guide: "物候要点卡",
  snippet: "规范摘要卡",
};

export function KnowledgeSearchResults({
  query,
  uploadedImage,
  multimodal,
  response,
  loading,
  error,
  graph,
  onSelectNode,
  onAsk,
}: Props) {
  const [filter, setFilter] = useState<SourceFilter>("all");
  const [expandedRaw, setExpandedRaw] = useState<Record<string, boolean>>({});
  const [copiedCardKey, setCopiedCardKey] = useState<string>();
  const [selectedPlotKey, setSelectedPlotKey] = useState<string>(WUSHAN_PLOT_PRESETS[0].key);
  const [customAreaMu, setCustomAreaMu] = useState<number>(WUSHAN_PLOT_PRESETS[0].areaMu);

  const currentFarm = useAIContextStore((s) => s.context.currentFarm);
  const currentField = useAIContextStore((s) => s.context.currentField);

  useEffect(() => {
    const name = currentField?.name ?? "";
    const matched = WUSHAN_PLOT_PRESETS.find((p) => name.includes(p.key));
    if (matched) setSelectedPlotKey(matched.key);
  }, [currentField?.name]);

  const activePreset = WUSHAN_PLOT_PRESETS.find((p) => p.key === selectedPlotKey) ?? WUSHAN_PLOT_PRESETS[0];
  const calcAreaMu = selectedPlotKey === "custom" ? Math.max(1, customAreaMu) : activePreset.areaMu;
  const calcTrees = selectedPlotKey === "custom" ? Math.max(1, Math.round(customAreaMu * 40)) : activePreset.trees;

  const refImages = multimodal?.referenceImages ?? [];
  const recog = multimodal?.recognition;
  const isUserMediaMatched = Boolean(uploadedImage && recog?.confidenceLevel === "USER_MEDIA_MATCHED");
  const isLowRejected = Boolean(uploadedImage && recog?.confidenceLevel === "LOW_REJECTED");
  const effectiveQuery = recog?.rewrittenQuery || query || recog?.primaryLabelCn || "上传现场图";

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
    return top.map((result, index) => {
      const card = parseAgronomyCard(result.content, effectiveQuery);
      return {
        id: result.chunkId ?? `${result.documentId}-${index}`,
        title: result.documentTitle ?? result.sourceName ?? "知识库依据",
        text: card.headline,
        match: matchValue(result),
      };
    });
  }, [response?.results, effectiveQuery]);

  const modeLabel =
    multimodal?.meta?.resolvedMode === "HYBRID"
      ? "图文混合检索"
      : multimodal?.meta?.resolvedMode === "IMAGE_TO_TEXT"
        ? "以图搜知识 · 视觉锚点级联"
        : "文图联合检索";

  const farmName = currentFarm?.id && currentFarm.id > 0 && currentFarm.name !== "未选择农场"
    ? currentFarm.name
    : "巫山脆李基地";
  const targetScope = currentField?.name ? `${farmName} · ${currentField.name}` : farmName;

  return (
    <div className="kc-results">
      {!loading && (uploadedImage || refImages.length > 0) && (
        <section className="kc-mm-panel" aria-label="多模态标准图鉴比对">
          <div className="kc-mm-head">
            <div>
              <span className="kc-mm-mode-pill">
                <Images size={13} />
                {modeLabel}
              </span>
              <h3>
                {uploadedImage
                  ? isUserMediaMatched
                    ? `命中您的个人文档配图：${recog?.primaryLabelCn || "个人农事资料"}`
                    : recog?.primaryLabelCn
                      ? `最相似标准图鉴：${recog.primaryLabelCn}`
                      : "现场图与图鉴/文档配图比对"
                  : `匹配的参考图鉴与文档配图（${refImages.length} 张）`}
              </h3>
            </div>
            {(recog?.topScore != null || recog?.userMediaTopScore != null) && uploadedImage && (
              <span className={`kc-mm-conf-pill is-${(recog?.confidenceLevel || "NONE").toLowerCase()}`}>
                <ShieldCheck size={14} />
                {isUserMediaMatched
                  ? `个人文档配图相似度 ${Math.round((recog?.userMediaTopScore ?? recog?.topScore ?? 0) * 100)}%`
                  : `最高视觉相似度 ${Math.round((recog?.topScore ?? 0) * 100)}%`}
              </span>
            )}
          </div>

          {multimodal?.userMessage && (
            <div className={`kc-mm-safety is-${(recog?.confidenceLevel || "NONE").toLowerCase()}`}>
              {isLowRejected ? <AlertTriangle size={15} /> : <ShieldCheck size={15} />}
              <span>{multimodal.userMessage}</span>
            </div>
          )}

          <div className={uploadedImage ? "kc-mm-compare-grid" : "kc-mm-atlas-strip"}>
            {uploadedImage && (
              <div className="kc-mm-query-card">
                <span className="kc-mm-card-tag is-user"><Camera size={11} /> 我的现场图</span>
                <img src={uploadedImage} alt="用户上传的果园现场照片" />
                <div className="kc-mm-card-foot">
                  <strong>待比对样本</strong>
                  <span>{query ? `附言：${query}` : "已完成病斑/物候视觉特征比对"}</span>
                </div>
              </div>
            )}
            {refImages.map((img) => {
              const isUserMedia = img.imageOrigin === "USER_DOC_MEDIA";
              return (
                <div className="kc-mm-ref-card" key={img.refId || img.mediaId}>
                  <span
                    className={`kc-mm-card-tag${isUserMedia ? " is-user-doc" : ""}`}
                    style={isUserMedia ? { background: "#0369a1", color: "#fff" } : undefined}
                  >
                    {isUserMedia
                      ? `我的文档${img.pageNum ? ` · P${img.pageNum}` : ""}`
                      : img.refType === "PHENOLOGY"
                        ? "系统标准物候"
                        : "系统标准病害"}
                    {img.score != null && img.score > 0.25 ? ` · ${Math.round(img.score * 100)}%` : ""}
                  </span>
                  <Image
                    src={img.imageUrl}
                    alt={img.labelCn}
                    fallback={MEDIA_FALLBACK_SVG}
                    loading="lazy"
                    preview={{ mask: "放大" }}
                  />
                  <div className="kc-mm-card-foot">
                    <strong>{img.labelCn || img.diseaseKey || img.stageCode || img.docTitle}</strong>
                    <span>
                      {isUserMedia
                        ? img.sourceLabel || `《${img.docTitle || "我的农事文档"}》${img.pageNum ? `第 ${img.pageNum} 页` : ""}`
                        : img.refType === "PHENOLOGY"
                          ? "系统脆李物候图鉴"
                          : "系统脆李病害图鉴"}
                    </span>
                  </div>
                </div>
              );
            })}
          </div>
        </section>
      )}

      {!loading && (multimodal?.conflicts?.length ?? 0) > 0 && (
        <section className="kc-conflict-panel" aria-label="跨文档农艺冲突与安全校验">
          {multimodal!.conflicts!.map((c) => (
            <div key={c.code} className={`kc-conflict-item is-${(c.severity || "WARN").toLowerCase()}`}>
              <ShieldAlert size={16} />
              <div>
                <strong>
                  {c.title}
                  {c.conflictScope === "CROSS_SOURCE_SYS_VS_USER" && (
                    <span
                      style={{
                        marginLeft: 8,
                        padding: "1px 6px",
                        borderRadius: 999,
                        fontSize: 11,
                        background: "#fee2e2",
                        color: "#b91c1c",
                      }}
                    >
                      系统红线优先
                    </span>
                  )}
                </strong>
                <p>{c.detail}</p>
                {c.sources && c.sources.length > 0 && (
                  <div style={{ display: "flex", flexWrap: "wrap", gap: 6, marginTop: 4 }}>
                    {c.sources.map((src) => (
                      <span
                        key={src}
                        style={{
                          fontSize: 11,
                          padding: "1px 7px",
                          borderRadius: 6,
                          background: "rgba(15, 23, 42, 0.06)",
                          color: "#334155",
                        }}
                      >
                        {src}
                      </span>
                    ))}
                  </div>
                )}
              </div>
            </div>
          ))}
        </section>
      )}

      <div className="kc-results-head">
        <div>
          <h2>知识检索结果</h2>
          <p>围绕“{effectiveQuery}”检索到 {(response?.results ?? []).length} 条农事规范依据{refImages.length > 0 ? `与 ${refImages.length} 张标准参考图` : ""}</p>
        </div>
        {!isLowRejected && (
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
        )}
      </div>

      <div className="kc-results-grid">
        <div className="kc-result-list">
          {loading ? (
            <div className="kc-result-state"><Loader2 className="kc-spin" size={20} /> 正在理解问题并检索知识库…</div>
          ) : error ? (
            <div className="kc-result-state kc-result-state--error">{error}</div>
          ) : isLowRejected && results.length === 0 ? (
            <div className="kc-result-state">
              <AlertTriangle size={22} />
              <strong>视觉置信度不足，已拦截处方输出</strong>
              <span>建议靠近叶片或果实病斑重新拍摄清晰特写，或在顶部输入框补充症状关键词（如“叶片穿孔”“果面褐腐”）后再检索。</span>
            </div>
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
              const cardKey = result.chunkId ?? `${result.documentId}-${index}`;
              const card = parseAgronomyCard(result.content, effectiveQuery);
              const showRaw = Boolean(expandedRaw[cardKey]);
              const backendSnippet = (result as { snippet?: string }).snippet;
              const displaySnippet = backendSnippet && backendSnippet.length > 16 ? backendSnippet : card.snippet;
              const plotEstimate = calculatePlotDosage(card, calcAreaMu, calcTrees);

              return (
                <article className="kc-result-card" key={cardKey}>
                  <header>
                    <div>
                      <div className="kc-result-badges">
                        <span
                          className="kc-result-type"
                          style={
                            result.origin === "USER_OVERLAY"
                              ? { background: "#e0f2fe", color: "#0369a1" }
                              : undefined
                          }
                        >
                          {type === "disease" ? <Bug size={13} /> : type === "case" || type === "user" ? <FileText size={13} /> : <BookOpen size={13} />}
                          {type === "user"
                            ? `我的文档${result.pageNum ? ` · 第 ${result.pageNum} 页` : ""}`
                            : type === "disease"
                              ? "病虫害库"
                              : type === "case"
                                ? "历史案例"
                                : "官方种植规范"}
                        </span>
                        <span
                          title={result.citationTag || undefined}
                          style={{
                            fontSize: 11,
                            fontWeight: 600,
                            padding: "1px 6px",
                            borderRadius: 6,
                            background: result.origin === "USER_OVERLAY" ? "#dbeafe" : "#e6f5ee",
                            color: result.origin === "USER_OVERLAY" ? "#1d4ed8" : "#156245",
                          }}
                        >
                          {result.origin === "USER_OVERLAY" ? "个人文档" : "官方依据"}
                        </span>
                        <span className="kc-card-kind-pill">{CARD_KIND_LABEL[card.kind]}</span>
                      </div>
                      <h3>{result.documentTitle ?? result.sourceName ?? "农业知识资料"}</h3>
                    </div>
                    <span className="kc-match-badge">{formatMatch(match)}</span>
                  </header>

                  {/* P1: 药肥安全红线 / 作业提醒置顶条 */}
                  {card.safetyRedlines.length > 0 && (
                    <div className="kc-safety-redlines">
                      {card.safetyRedlines.map((line, i) => (
                        <div key={`${cardKey}-red-${i}`} className={`kc-safety-redline is-${line.level}`}>
                          <ShieldAlert size={14} />
                          <strong>{line.tag}：</strong>
                          <span>{line.text}</span>
                        </div>
                      ))}
                    </div>
                  )}

                  {/* P0: 3 秒结论先行 */}
                  <div className="kc-card-headline">
                    <Sparkles size={14} />
                    <span>{highlight(card.headline, effectiveQuery)}</span>
                  </div>

                  {/* P0: 多类型结构化农艺内容 */}
                  <div className="kc-rx-box">
                    {(() => {
                      const showPurpose = Boolean(card.purpose && !card.headline.includes(card.purpose));
                      if (!card.period && !showPurpose) return null;
                      return (
                        <div className="kc-rx-meta">
                          {card.period && <span><strong>关键农时：</strong>{card.period}</span>}
                          {showPurpose && <span><strong>管理目标：</strong>{card.purpose}</span>}
                        </div>
                      );
                    })()}

                    {card.formulas.length > 0 && (
                      <div className="kc-rx-table-wrap">
                        <table className="kc-rx-table">
                          <thead>
                            <tr>
                              <th>适用土壤 / 场景</th>
                              <th>推荐配方</th>
                              <th>单株 / 标准用量</th>
                            </tr>
                          </thead>
                          <tbody>
                            {card.formulas.map((row) => (
                              <tr key={row.label}>
                                <td><span className="kc-rx-soil">{row.soilOrScene}</span></td>
                                <td>{highlight(row.formula, effectiveQuery)}</td>
                                <td className="kc-rx-dosage">{row.dosage}</td>
                              </tr>
                            ))}
                          </tbody>
                        </table>
                      </div>
                    )}

                    {card.pests.length > 0 && (
                      <div className="kc-rx-pests">
                        <strong>重点防控对象：</strong>
                        {card.pests.map((p) => (
                          <span key={p} className="kc-rx-pest-tag">{p}</span>
                        ))}
                      </div>
                    )}

                    {card.remedies.length > 0 && (
                      <div className="kc-remedy-strip">
                        <strong>推荐药肥与浓度：</strong>
                        {card.remedies.map((r) => (
                          <span key={r.agent} className="kc-remedy-pill">
                            {r.agent}
                            {r.ratio && <em>{r.ratio}</em>}
                          </span>
                        ))}
                      </div>
                    )}

                    {card.steps.length > 0 && card.formulas.length === 0 && (
                      <ol className="kc-step-list">
                        {card.steps.map((step, sIdx) => (
                          <li key={`${cardKey}-step-${sIdx}`}>
                            <ListChecks size={13} />
                            <span>{highlight(step, effectiveQuery)}</span>
                          </li>
                        ))}
                      </ol>
                    )}

                    {card.kind === "snippet" && (
                      <p className="kc-result-snippet-clamped">
                        {highlight(displaySnippet, effectiveQuery)}
                      </p>
                    )}

                    {/* P1: 地块亩数实时用量计算条 */}
                    {plotEstimate && (
                      <div className="kc-dosage-calc-bar">
                        <div className="kc-dosage-calc-head">
                          <span className="kc-dosage-calc-title">
                            <Calculator size={13} /> 地块用量即时估算
                          </span>
                          <div className="kc-dosage-plot-pills">
                            {WUSHAN_PLOT_PRESETS.map((preset) => (
                              <button
                                type="button"
                                key={preset.key}
                                className={selectedPlotKey === preset.key ? "is-active" : ""}
                                onClick={() => setSelectedPlotKey(preset.key)}
                              >
                                {preset.key} ({preset.areaMu}亩)
                              </button>
                            ))}
                            <button
                              type="button"
                              className={selectedPlotKey === "custom" ? "is-active" : ""}
                              onClick={() => setSelectedPlotKey("custom")}
                            >
                              自定义
                            </button>
                            {selectedPlotKey === "custom" && (
                              <label className="kc-custom-mu-input">
                                <input
                                  type="number"
                                  min={1}
                                  max={500}
                                  value={customAreaMu}
                                  onChange={(e) => setCustomAreaMu(Math.max(1, Number(e.target.value) || 1))}
                                />
                                亩
                              </label>
                            )}
                          </div>
                        </div>
                        <div className="kc-dosage-calc-result">
                          <strong>{plotEstimate.summary}</strong>
                          <small>{plotEstimate.detail} · {plotEstimate.disclaimer}</small>
                        </div>
                      </div>
                    )}

                    <div className="kc-rx-actions">
                      <button
                        type="button"
                        className="kc-rx-calc-btn"
                        onClick={() =>
                          onAsk(
                            `请结合「${targetScope}」（参考规模 ${calcAreaMu} 亩 / ${calcTrees} 株），按照《${result.documentTitle ?? effectiveQuery}》的规范要点（${card.headline}），帮我核算总肥药用量并生成可执行农事计划。`,
                          )
                        }
                      >
                        <Calculator size={13} />
                        按 {targetScope} 让 AI 生成执行计划
                      </button>
                      <button
                        type="button"
                        className="kc-rx-copy-btn"
                        onClick={() => {
                          const lines = [
                            `【${result.documentTitle ?? effectiveQuery}】`,
                            `要点：${card.headline}`,
                            plotEstimate ? `估算用量（${calcAreaMu}亩/${calcTrees}株）：${plotEstimate.summary}` : "",
                            card.safetyRedlines.length ? `安全红线：${card.safetyRedlines.map((r) => `${r.tag}-${r.text}`).join("；")}` : "",
                          ].filter(Boolean).join("\n");
                          void navigator.clipboard?.writeText(lines);
                          setCopiedCardKey(cardKey);
                          window.setTimeout(() => setCopiedCardKey((k) => (k === cardKey ? undefined : k)), 2000);
                        }}
                      >
                        {copiedCardKey === cardKey ? <><Check size={13} /> 已复制</> : <><Copy size={13} /> 复制处方</>}
                      </button>
                      <button
                        type="button"
                        className="kc-rx-toggle-raw"
                        onClick={() =>
                          setExpandedRaw((prev) => ({ ...prev, [cardKey]: !prev[cardKey] }))
                        }
                      >
                        {showRaw ? (
                          <>收起完整原文 <ChevronUp size={13} /></>
                        ) : (
                          <>查看完整原文 <ChevronDown size={13} /></>
                        )}
                      </button>
                    </div>

                    {showRaw && (
                      <p className="kc-result-excerpt kc-rx-raw">
                        {highlight(result.content ?? "", effectiveQuery)}
                      </p>
                    )}

                    {result.linkedMedia && result.linkedMedia.length > 0 && (
                      <div style={{ marginTop: 10, paddingTop: 8, borderTop: "1px dashed #dce7e0" }}>
                        <div style={{ fontSize: 11.5, fontWeight: 600, color: "#156245", marginBottom: 6 }}>
                          文档关联配图 / 图表（{result.linkedMedia.length}）
                        </div>
                        <Image.PreviewGroup>
                          <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
                            {result.linkedMedia.slice(0, 3).map((m) => (
                              <div
                                key={m.mediaId}
                                style={{
                                  width: 112,
                                  borderRadius: 8,
                                  border: "1px solid #d9e7df",
                                  overflow: "hidden",
                                  background: "#fff",
                                }}
                              >
                                {m.imageUrl && (
                                  <Image
                                    src={m.imageUrl}
                                    alt={sanitizeMediaText(m.captionText, result.documentTitle) || formatMediaTypeLabel(m.mediaType)}
                                    fallback={MEDIA_FALLBACK_SVG}
                                    width={112}
                                    height={76}
                                    style={{ objectFit: "cover" }}
                                    preview={{ mask: "查看" }}
                                  />
                                )}
                                <div style={{ padding: "3px 6px", fontSize: 10.5, color: "#475569", whiteSpace: "nowrap", overflow: "hidden", textOverflow: "ellipsis" }}>
                                  {m.pageNum ? `P${m.pageNum} · ` : ""}
                                  {sanitizeMediaText(m.captionText, result.documentTitle) || formatMediaTypeLabel(m.mediaType)}
                                </div>
                              </div>
                            ))}
                          </div>
                        </Image.PreviewGroup>
                      </div>
                    )}
                  </div>

                  <footer>
                    <div className="kc-result-tags">
                      {tagsFor(result, effectiveQuery).map((tag) => (
                        <button
                          type="button"
                          key={tag}
                          onClick={() => {
                            const node = graph.nodes.find((item) => displayLabel(item).includes(tag));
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
              query={effectiveQuery}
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
                      <strong className="kc-synthesis-line">{item.text}</strong>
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
                  `基于知识库检索“${effectiveQuery}”的以下依据，请继续给出巫山脆李果园的分阶段农事建议：\n${synthesis.map((item) => `- ${item.title}：${item.text}`).join("\n")}`,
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
