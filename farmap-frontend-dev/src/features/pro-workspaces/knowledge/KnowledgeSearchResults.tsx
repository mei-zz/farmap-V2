import { useEffect, useMemo, useState, type ReactNode } from "react";
import { Image } from "antd";
import {
  AlertTriangle,
  ArrowRight,
  ArrowUpRight,
  Ban,
  BookOpen,
  Bug,
  Calculator,
  Camera,
  Check,
  ChevronDown,
  ChevronUp,
  Clock,
  Copy,
  FileText,
  FlaskConical,
  Images,
  ListChecks,
  Loader2,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
} from "lucide-react";
import type { KnowledgeSearchResponse, MultimodalKnowledgeSearchResponse } from "@/features/knowledge-expert/service";
import {
  formatMatch,
  type BusinessGraph,
  type BusinessNode,
} from "./knowledgeModel";
import { KnowledgeSubGraph, type SubGraphSupplementalTag } from "./KnowledgeSubGraph";
import {
  PLUM_PHENOLOGY_STAGES,
  WUSHAN_PLOT_PRESETS,
  calculatePlotDosage,
  parseAgronomyCard,
  type ParsedAgronomyCard,
  type RemedyChip,
  type SafetyRedline,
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
  onSearchTag?: (tagQuery: string) => void;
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

function isOcrNoise(text?: string): boolean {
  if (!text) return true;
  const trimmed = text.trim();
  return /^图片中\s*\d*[.、\s]/.test(trimmed) || trimmed.length < 6;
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

const CARD_KIND_LABEL: Record<string, string> = {
  prescription: "肥药处方卡",
  disease_control: "病虫防控卡",
  field_steps: "田间操作卡",
  phenology_guide: "物候要点卡",
  snippet: "规范摘要卡",
};

type EnrichedResult = {
  result: KnowledgeSearchResponse["results"][number];
  cardKey: string;
  card: ParsedAgronomyCard;
  type: SourceFilter;
  match?: number;
  snippet: string;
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
  onSearchTag,
  onAsk,
}: Props) {
  const [filter, setFilter] = useState<SourceFilter>("all");
  const [expandedRaw, setExpandedRaw] = useState<Record<string, boolean>>({});
  const [copiedBanner, setCopiedBanner] = useState(false);
  const [copiedPrimary, setCopiedPrimary] = useState(false);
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

  const matchedStage = useMemo(
    () => PLUM_PHENOLOGY_STAGES.find((s) => s.label === effectiveQuery.trim() || s.query === query.trim()),
    [effectiveQuery, query],
  );

  // Parse and smartly deduplicate matched chunks while preserving all unique evidence
  const allEnriched = useMemo<EnrichedResult[]>(() => {
    const raw = response?.results ?? [];
    const seenHeadlines = new Set<string>();
    const parsed: EnrichedResult[] = [];

    raw.forEach((result, index) => {
      const card = parseAgronomyCard(result.content, effectiveQuery);
      const cardKey = result.chunkId ?? `${result.documentId ?? "doc"}-${index}`;
      const backendSnippet = (result as { snippet?: string }).snippet;
      const snippet = backendSnippet && backendSnippet.length > 16 ? backendSnippet : card.snippet;
      const dedupeKey = `${result.documentTitle ?? ""}::${card.headline.slice(0, 26)}`;
      if (seenHeadlines.has(dedupeKey)) return;
      seenHeadlines.add(dedupeKey);
      parsed.push({
        result,
        cardKey,
        card,
        type: sourceType(result),
        match: matchValue(result),
        snippet,
      });
    });

    // Rank richer structured agronomy cards (non-OCR noise, with remedies/pests/redlines) first
    return parsed.sort((a, b) => {
      const scoreItem = (x: EnrichedResult) => {
        let s = (x.match ?? 0) * 10;
        if (isOcrNoise(x.card.headline)) s -= 15;
        if (x.card.pests.length > 0) s += 3;
        if (x.card.remedies.length > 0) s += 3;
        if (x.card.safetyRedlines.length > 0) s += 2;
        if (x.card.formulas.length > 0) s += 3;
        return s;
      };
      return scoreItem(b) - scoreItem(a);
    });
  }, [effectiveQuery, response?.results]);

  const filteredResults = useMemo(
    () => allEnriched.filter((item) => filter === "all" || item.type === filter),
    [allEnriched, filter],
  );

  const primaryItem = filteredResults[0];
  const secondaryItems = filteredResults.slice(1);

  // Aggregate unique real facts across all matched chunks for the primary 2x2 prescription card
  const aggregatedPrescription = useMemo(() => {
    const pests: string[] = [];
    const seenPests = new Set<string>();
    const remedies: RemedyChip[] = [];
    const seenRemedies = new Set<string>();
    const redlines: SafetyRedline[] = [];
    const seenRedlines = new Set<string>();
    const steps: string[] = [];
    const seenSteps = new Set<string>();
    let period = primaryItem?.card.period;
    let purpose = primaryItem?.card.purpose;

    const pool = primaryItem ? [primaryItem, ...secondaryItems.slice(0, 3)] : [];
    for (const item of pool) {
      if (!period && item.card.period) period = item.card.period;
      if (!purpose && item.card.purpose) purpose = item.card.purpose;
      for (const p of item.card.pests) {
        if (!seenPests.has(p) && pests.length < 8) {
          seenPests.add(p);
          pests.push(p);
        }
      }
      for (const r of item.card.remedies) {
        if (!seenRemedies.has(r.agent) && remedies.length < 6) {
          seenRemedies.add(r.agent);
          remedies.push(r);
        }
      }
      for (const line of item.card.safetyRedlines) {
        const key = `${line.tag}:${line.text.slice(0, 16)}`;
        if (!seenRedlines.has(key) && redlines.length < 3) {
          seenRedlines.add(key);
          redlines.push(line);
        }
      }
      for (const step of item.card.steps) {
        const key = step.slice(0, 20);
        if (!isOcrNoise(step) && !seenSteps.has(key) && steps.length < 4) {
          seenSteps.add(key);
          steps.push(step);
        }
      }
    }
    return { pests, remedies, redlines, steps, period, purpose };
  }, [primaryItem, secondaryItems]);

  const primaryEstimate = useMemo(
    () => (primaryItem ? calculatePlotDosage(primaryItem.card, calcAreaMu, calcTrees) : null),
    [calcAreaMu, calcTrees, primaryItem],
  );

  const documentIds = useMemo(
    () => (response?.results ?? []).map((r) => r.documentId).filter((v): v is string => Boolean(v)),
    [response?.results],
  );

  const uniqueDocTitles = useMemo(() => {
    const titles: string[] = [];
    const seen = new Set<string>();
    for (const r of response?.results ?? []) {
      const title = (r.documentTitle || r.sourceName || "").trim();
      if (title && !seen.has(title)) {
        seen.add(title);
        titles.push(title);
      }
    }
    return titles;
  }, [response?.results]);

  // Real supplemental entity tags for radial subgraph when graph has sparse direct edges
  const supplementalGraphTags = useMemo<SubGraphSupplementalTag[]>(() => {
    const tags: SubGraphSupplementalTag[] = [];
    for (const p of aggregatedPrescription.pests.slice(0, 3)) {
      tags.push({ id: `pest-${p}`, label: p, category: "disease", queryText: p });
    }
    for (const r of aggregatedPrescription.remedies.slice(0, 2)) {
      tags.push({ id: `rem-${r.agent}`, label: r.agent, category: "action", queryText: r.agent });
    }
    if (matchedStage) {
      const idx = PLUM_PHENOLOGY_STAGES.findIndex((s) => s.key === matchedStage.key);
      const prevStage = idx > 0 ? PLUM_PHENOLOGY_STAGES[idx - 1] : undefined;
      const nextStage = idx >= 0 && idx < PLUM_PHENOLOGY_STAGES.length - 1 ? PLUM_PHENOLOGY_STAGES[idx + 1] : undefined;
      if (prevStage) tags.push({ id: `st-${prevStage.key}`, label: prevStage.label, category: "phenology", queryText: prevStage.query });
      if (nextStage) tags.push({ id: `st-${nextStage.key}`, label: nextStage.label, category: "phenology", queryText: nextStage.query });
    }
    for (const title of uniqueDocTitles.slice(0, 2)) {
      tags.push({ id: `doc-${title}`, label: title, category: "source", queryText: title });
    }
    return tags;
  }, [aggregatedPrescription.pests, aggregatedPrescription.remedies, matchedStage, uniqueDocTitles]);

  // Deduplicated RAG bullet points (strictly from real retrieved chunks, skipping OCR noise)
  const synthesisPoints = useMemo(() => {
    const out: Array<{ id: string; heading: string; detail: string; source: string; match?: number }> = [];
    const seen = new Set<string>();

    for (const item of allEnriched) {
      if (out.length >= 4) break;
      const candidateText = !isOcrNoise(item.card.headline)
        ? item.card.headline
        : !isOcrNoise(item.snippet)
          ? item.snippet
          : "";
      if (!candidateText) continue;
      const normKey = candidateText.slice(0, 22);
      if (seen.has(normKey)) continue;
      seen.add(normKey);

      const colonIdx = candidateText.search(/[：:]/);
      const heading =
        colonIdx > 1 && colonIdx <= 14
          ? candidateText.slice(0, colonIdx).trim()
          : item.card.pests.length > 0
            ? `重点防控 · ${item.card.pests.slice(0, 2).join(" / ")}`
            : item.card.remedies.length > 0
              ? `药肥方案 · ${item.card.remedies[0].agent}`
              : CARD_KIND_LABEL[item.card.kind] || "核心农艺依据";
      const detail =
        colonIdx > 1 && colonIdx <= 14 ? candidateText.slice(colonIdx + 1).trim() : candidateText;

      out.push({
        id: item.cardKey,
        heading,
        detail,
        source: item.result.documentTitle ?? item.result.sourceName ?? "农业知识库",
        match: item.match,
      });
    }
    return out;
  }, [allEnriched]);

  const modeLabel =
    multimodal?.meta?.resolvedMode === "HYBRID"
      ? "图文混合检索"
      : multimodal?.meta?.resolvedMode === "IMAGE_TO_TEXT"
        ? "以图搜知识 · 视觉锚点级联"
        : "文图联合检索";

  const farmName =
    currentFarm?.id && currentFarm.id > 0 && currentFarm.name !== "未选择农场"
      ? currentFarm.name
      : "巫山脆李基地";
  const targetScope = currentField?.name ? `${farmName} · ${currentField.name}` : farmName;

  const copyPrescriptionSummary = (target: "banner" | "primary") => {
    const lines = [
      `【${matchedStage ? `${matchedStage.label}（${matchedStage.season}）` : effectiveQuery} · 农艺处方摘要】`,
      primaryItem ? `核心依据：${primaryItem.card.headline}` : "",
      aggregatedPrescription.pests.length ? `重点防控：${aggregatedPrescription.pests.join("、")}` : "",
      aggregatedPrescription.remedies.length
        ? `推荐药肥：${aggregatedPrescription.remedies.map((r) => `${r.agent}${r.ratio ? `(${r.ratio})` : ""}`).join("、")}`
        : "",
      aggregatedPrescription.redlines.length
        ? `安全红线：${aggregatedPrescription.redlines.map((r) => `${r.tag}：${r.text}`).join("；")}`
        : "",
      primaryEstimate ? `地块估算（${calcAreaMu}亩/${calcTrees}株）：${primaryEstimate.summary}` : "",
    ]
      .filter(Boolean)
      .join("\n");
    void navigator.clipboard?.writeText(lines);
    if (target === "banner") {
      setCopiedBanner(true);
      window.setTimeout(() => setCopiedBanner(false), 2000);
    } else {
      setCopiedPrimary(true);
      window.setTimeout(() => setCopiedPrimary(false), 2000);
    }
  };

  const triggerPlanAsk = () => {
    onAsk(
      `请结合「${targetScope}」（参考规模 ${calcAreaMu} 亩 / ${calcTrees} 株），针对「${matchedStage ? `${matchedStage.label}（${matchedStage.season}）` : effectiveQuery}」，依据《${primaryItem?.result.documentTitle ?? effectiveQuery}》的核心要点（${primaryItem?.card.headline ?? effectiveQuery}），帮我核算总肥药用量并生成可执行农事计划。`,
    );
  };

  const triggerFollowupAsk = () => {
    const bulletLines = synthesisPoints.map((p) => `- ${p.heading}：${p.detail}`).join("\n");
    onAsk(
      `基于知识库检索「${effectiveQuery}」的以下规范依据，请继续为「${targetScope}」给出分阶段可落地的农事指导与风险排查建议：\n${bulletLines || `- ${effectiveQuery}`}`,
    );
  };

  const subgraphEntityCount = Math.min(8, Math.max(1, supplementalGraphTags.length + 1));

  return (
    <div className="kc-results">
      {/* Context Summary Banner matching Image 1 */}
      <section className="kc-stage-banner" aria-label="当期核心农艺指引概览">
        <div className="kc-stage-banner__copy">
          <h2>
            {matchedStage
              ? `${matchedStage.label}（${matchedStage.season}）· 核心农艺指引与知识网`
              : `「${effectiveQuery}」· 核心农艺指引与知识网`}
          </h2>
          <p>
            {loading
              ? "正在联动多模态图鉴、规范切片与农艺本体图谱…"
              : `${primaryItem && !isOcrNoise(primaryItem.card.headline) ? `核心焦点：${primaryItem.card.headline.slice(0, 42)}${primaryItem.card.headline.length > 42 ? "…" : ""} · ` : ""}关联 ${uniqueDocTitles.length} 篇规范文档 / ${(response?.results ?? []).length} 条切片${refImages.length > 0 ? ` · ${refImages.length} 张参考图鉴` : ""}`}
          </p>
        </div>
        <div className="kc-stage-banner__actions">
          <button
            type="button"
            className="kc-primary-button"
            disabled={loading}
            onClick={triggerPlanAsk}
          >
            让 AI 生成当期执行计划 <ArrowRight size={14} />
          </button>
          <button
            type="button"
            className="kc-secondary-button"
            disabled={loading || !primaryItem}
            onClick={() => copyPrescriptionSummary("banner")}
          >
            {copiedBanner ? <><Check size={14} /> 已复制处方</> : <><Copy size={14} /> 复制标准处方</>}
          </button>
          <button
            type="button"
            className="kc-secondary-button"
            disabled={loading}
            onClick={triggerFollowupAsk}
          >
            带入 AI 助手追问
          </button>
        </div>
      </section>

      {/* Cross-source agronomy safety conflicts */}
      {!loading && (multimodal?.conflicts?.length ?? 0) > 0 && (
        <section className="kc-conflict-panel" aria-label="跨文档农艺冲突与安全校验">
          {multimodal!.conflicts!.map((c) => (
            <div key={c.code} className={`kc-conflict-item is-${(c.severity || "WARN").toLowerCase()}`}>
              <ShieldAlert size={16} />
              <div>
                <strong>
                  {c.title}
                  {c.conflictScope === "CROSS_SOURCE_SYS_VS_USER" && (
                    <span className="kc-conflict-badge">系统红线优先</span>
                  )}
                </strong>
                <p>{c.detail}</p>
                {c.sources && c.sources.length > 0 && (
                  <div className="kc-conflict-sources">
                    {c.sources.map((src) => (
                      <span key={src}>{src}</span>
                    ))}
                  </div>
                )}
              </div>
            </div>
          ))}
        </section>
      )}

      {/* Main 2-Column Studio Grid: Left (Gallery + Unified Prescription + Excerpts) | Right (Subgraph + AI Synthesis) */}
      <div className="kc-results-grid">
        <div className="kc-result-list">
          {/* ② Unified Reference Gallery inside Left Column */}
          {!loading && (uploadedImage || refImages.length > 0) && (
            <section className="kc-mm-panel" aria-label="匹配的参考图鉴与现场配图">
              <div className="kc-mm-head">
                <div className="kc-mm-head__left">
                  <Images size={16} className="kc-accent-icon" />
                  <h3>
                    {uploadedImage
                      ? isUserMediaMatched
                        ? `命中个人文档配图：${recog?.primaryLabelCn || "个人农事资料"}`
                        : recog?.primaryLabelCn
                          ? `最相似标准图鉴：${recog.primaryLabelCn}`
                          : "现场图与标准图鉴比对"
                      : `匹配的标准参考图鉴与文档配图（${refImages.length} 张）`}
                  </h3>
                  <span className="kc-mm-mode-pill">{modeLabel}</span>
                </div>
                {(recog?.topScore != null || recog?.userMediaTopScore != null) && uploadedImage && (
                  <span className={`kc-mm-conf-pill is-${(recog?.confidenceLevel || "NONE").toLowerCase()}`}>
                    <ShieldCheck size={14} />
                    {isUserMediaMatched
                      ? `个人文档相似度 ${Math.round((recog?.userMediaTopScore ?? recog?.topScore ?? 0) * 100)}%`
                      : `视觉相似度 ${Math.round((recog?.topScore ?? 0) * 100)}%`}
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
                    <span className="kc-mm-card-tag is-user">
                      <Camera size={11} /> 我的现场图
                    </span>
                    <img src={uploadedImage} alt="用户上传的果园现场照片" />
                    <div className="kc-mm-card-foot">
                      <strong>待比对样本</strong>
                      <span>{query ? `附言：${query}` : "已完成视觉特征比对"}</span>
                    </div>
                  </div>
                )}
                {refImages.slice(0, 4).map((img) => {
                  const isUserMedia = img.imageOrigin === "USER_DOC_MEDIA";
                  const isDisease = img.refType === "DISEASE";
                  return (
                    <div className="kc-mm-ref-card" key={img.refId || img.mediaId}>
                      <span
                        className={`kc-mm-card-tag${isUserMedia ? " is-overlay" : isDisease ? " is-disease" : ""}`}
                      >
                        {isUserMedia
                          ? `我的文档${img.pageNum ? ` · P${img.pageNum}` : ""}`
                          : img.refType === "PHENOLOGY"
                            ? "标准图鉴"
                            : "病害参考"}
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
                              ? "系统脆李物候标准图鉴"
                              : "系统脆李病害参考图鉴"}
                        </span>
                      </div>
                    </div>
                  );
                })}
              </div>
            </section>
          )}

          {/* ③ Core Agronomy Prescription & Deduplicated Evidence Studio */}
          <section className="kc-rx-studio" aria-label="核心农艺处方与规范切片">
            <header className="kc-rx-studio__head">
              <div className="kc-rx-studio__title">
                <BookOpen size={16} className="kc-accent-icon" />
                <h3>核心农艺处方与规范切片</h3>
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
            </header>

            {loading ? (
              <div className="kc-result-state">
                <Loader2 className="kc-spin" size={20} /> 正在理解问题并检索知识库…
              </div>
            ) : error ? (
              <div className="kc-result-state kc-result-state--error">{error}</div>
            ) : isLowRejected && filteredResults.length === 0 ? (
              <div className="kc-result-state">
                <AlertTriangle size={22} />
                <strong>视觉置信度不足，已拦截处方输出</strong>
                <span>建议靠近叶片或果实病斑重新拍摄清晰特写，或在顶部输入框补充症状关键词后再检索。</span>
              </div>
            ) : !primaryItem ? (
              <div className="kc-result-state">
                <BookOpen size={22} />
                <strong>当前筛选下暂无匹配依据</strong>
                <span>可切换来源筛选，或点击上方其他物候阶段继续查阅。</span>
              </div>
            ) : (
              <>
                {/* Featured Primary Prescription Card (2x2 Bento + Unified Action Bar) */}
                <article className="kc-primary-rx-card">
                  <div className="kc-primary-rx-card__head">
                    <div className="kc-primary-rx-card__title-wrap">
                      <h4>
                        <span className="kc-origin-bracket">
                          【{primaryItem.result.origin === "USER_OVERLAY" ? "个人叠加依据" : "官方权威依据"}】
                        </span>
                        {primaryItem.result.documentTitle ?? primaryItem.result.sourceName ?? "农业知识规范"}
                      </h4>
                      <p className="kc-primary-rx-card__lead">
                        {highlight(primaryItem.card.headline, effectiveQuery)}
                      </p>
                    </div>
                    <div className="kc-primary-rx-card__badges">
                      <span
                        className={`kc-origin-pill${primaryItem.result.origin === "USER_OVERLAY" ? " is-overlay" : ""}`}
                        title={primaryItem.result.citationTag || undefined}
                      >
                        {primaryItem.result.origin === "USER_OVERLAY" ? "个人文档" : "官方依据"}
                      </span>
                      <span className="kc-card-kind-pill">{CARD_KIND_LABEL[primaryItem.card.kind]}</span>
                      <span className="kc-match-badge">{formatMatch(primaryItem.match)}</span>
                    </div>
                  </div>

                  {/* 2×2 Structured Agronomy Quad Grid */}
                  <div className="kc-rx-quad-grid">
                    {/* Box 1: 重点防控与管理目标 */}
                    <div className="kc-quad-box">
                      <div className="kc-quad-box__head">
                        <Bug size={14} className="is-success" />
                        <span>重点防控与目标</span>
                      </div>
                      {aggregatedPrescription.pests.length > 0 ? (
                        <div className="kc-quad-tags">
                          {aggregatedPrescription.pests.map((p) => (
                            <span key={p} className="kc-rx-pest-tag">{p}</span>
                          ))}
                        </div>
                      ) : (
                        <p className="kc-quad-text">
                          {aggregatedPrescription.purpose || primaryItem.snippet}
                        </p>
                      )}
                      {aggregatedPrescription.purpose && aggregatedPrescription.pests.length > 0 && (
                        <p className="kc-quad-sub">{aggregatedPrescription.purpose}</p>
                      )}
                    </div>

                    {/* Box 2: 推荐药肥与操作 */}
                    <div className="kc-quad-box">
                      <div className="kc-quad-box__head">
                        <FlaskConical size={14} className="is-warning" />
                        <span>推荐药肥与操作</span>
                      </div>
                      {aggregatedPrescription.remedies.length > 0 ? (
                        <div className="kc-quad-tags">
                          {aggregatedPrescription.remedies.map((r) => (
                            <span key={r.agent} className="kc-remedy-pill">
                              {r.agent}
                              {r.ratio && <em>{r.ratio}</em>}
                            </span>
                          ))}
                        </div>
                      ) : aggregatedPrescription.steps.length > 0 ? (
                        <ul className="kc-quad-steps">
                          {aggregatedPrescription.steps.slice(0, 2).map((s, i) => (
                            <li key={i}>{s}</li>
                          ))}
                        </ul>
                      ) : (
                        <p className="kc-quad-text">当前命中切片以农艺管理与物候特征为主，无固定单一化学配比。</p>
                      )}
                    </div>

                    {/* Box 3: 适配禁忌与安全红线 */}
                    <div className={`kc-quad-box${aggregatedPrescription.redlines.length > 0 ? " is-redline" : ""}`}>
                      <div className="kc-quad-box__head">
                        <Ban size={14} className="is-danger" />
                        <span>适配禁忌与红线</span>
                      </div>
                      {aggregatedPrescription.redlines.length > 0 ? (
                        <ul className="kc-quad-redlines">
                          {aggregatedPrescription.redlines.slice(0, 2).map((line, i) => (
                            <li key={i} className={`is-${line.level}`}>
                              <strong>{line.tag}：</strong>
                              <span>{line.text}</span>
                            </li>
                          ))}
                        </ul>
                      ) : (
                        <p className="kc-quad-text">
                          当前切片未标注额外混配禁忌；施药请严格遵循农药登记标签、避开大风与降雨前 12 小时。
                        </p>
                      )}
                    </div>

                    {/* Box 4: 关键农时与执行要点 */}
                    <div className="kc-quad-box">
                      <div className="kc-quad-box__head">
                        <Clock size={14} className="is-info" />
                        <span>关键农时与管控要点</span>
                      </div>
                      {aggregatedPrescription.period && (
                        <p className="kc-quad-period"><strong>适用农时：</strong>{aggregatedPrescription.period}</p>
                      )}
                      {aggregatedPrescription.steps.length > 0 ? (
                        <ul className="kc-quad-steps">
                          {aggregatedPrescription.steps.slice(0, 2).map((s, i) => (
                            <li key={i}>{highlight(s, effectiveQuery)}</li>
                          ))}
                        </ul>
                      ) : (
                        <p className="kc-quad-text">{highlight(primaryItem.snippet, effectiveQuery)}</p>
                      )}
                    </div>
                  </div>

                  {/* Structured Formulas Table (if present in real chunk) */}
                  {primaryItem.card.formulas.length > 0 && (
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
                          {primaryItem.card.formulas.map((row) => (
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

                  {/* Interactive Plot Dosage Calculator (when applicable) */}
                  {primaryEstimate && (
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
                        <strong>{primaryEstimate.summary}</strong>
                        <small>{primaryEstimate.detail} · {primaryEstimate.disclaimer}</small>
                      </div>
                    </div>
                  )}

                  {/* ④ Unified Single Action Bar */}
                  <div className="kc-unified-action-bar">
                    <div className="kc-unified-action-bar__left">
                      <button
                        type="button"
                        className="kc-action-chip is-primary"
                        onClick={triggerPlanAsk}
                      >
                        <Check size={13} /> 采纳并生成计划
                      </button>
                      <button
                        type="button"
                        className="kc-action-chip"
                        onClick={() =>
                          onAsk(
                            `请引用《${primaryItem.result.documentTitle ?? effectiveQuery}》的切片内容（${primaryItem.card.headline}），结合当前果园地块说明注意事项与操作顺序。`,
                          )
                        }
                      >
                        <Sparkles size={13} /> 引用此切片问 AI
                      </button>
                      <button
                        type="button"
                        className="kc-action-chip"
                        onClick={() => copyPrescriptionSummary("primary")}
                      >
                        {copiedPrimary ? <><Check size={13} /> 已复制</> : <><Copy size={13} /> 复制处方</>}
                      </button>
                      <button
                        type="button"
                        className="kc-action-chip"
                        onClick={() =>
                          setExpandedRaw((prev) => ({
                            ...prev,
                            [primaryItem.cardKey]: !prev[primaryItem.cardKey],
                          }))
                        }
                      >
                        {expandedRaw[primaryItem.cardKey] ? (
                          <>收起原文出处 <ChevronUp size={13} /></>
                        ) : (
                          <>查看原文出处 <ChevronDown size={13} /></>
                        )}
                      </button>
                    </div>
                    <span className="kc-result-source">{primaryItem.result.sourceName ?? "农业知识库"}</span>
                  </div>

                  {expandedRaw[primaryItem.cardKey] && (
                    <div className="kc-rx-raw-drawer">
                      <p className="kc-result-excerpt">
                        {highlight(primaryItem.result.content ?? "", effectiveQuery)}
                      </p>
                      {primaryItem.result.linkedMedia && primaryItem.result.linkedMedia.length > 0 && (
                        <div className="kc-linked-media">
                          <div className="kc-linked-media__title">
                            文档关联配图 / 图表（{primaryItem.result.linkedMedia.length}）
                          </div>
                          <Image.PreviewGroup>
                            <div className="kc-linked-media__row">
                              {primaryItem.result.linkedMedia.slice(0, 4).map((m) => (
                                <div key={m.mediaId} className="kc-linked-media__item">
                                  {m.imageUrl && (
                                    <Image
                                      src={m.imageUrl}
                                      alt={sanitizeMediaText(m.captionText, primaryItem.result.documentTitle) || formatMediaTypeLabel(m.mediaType)}
                                      fallback={MEDIA_FALLBACK_SVG}
                                      width={112}
                                      height={76}
                                      style={{ objectFit: "cover" }}
                                      preview={{ mask: "查看" }}
                                    />
                                  )}
                                  <div className="kc-linked-media__cap">
                                    {m.pageNum ? `P${m.pageNum} · ` : ""}
                                    {sanitizeMediaText(m.captionText, primaryItem.result.documentTitle) || formatMediaTypeLabel(m.mediaType)}
                                  </div>
                                </div>
                              ))}
                            </div>
                          </Image.PreviewGroup>
                        </div>
                      )}
                    </div>
                  )}
                </article>

                {/* Secondary Compact Excerpts & Related Evidence Cards */}
                {secondaryItems.length > 0 && (
                  <div className="kc-secondary-section">
                    <div className="kc-secondary-section__head">
                      <ListChecks size={14} className="kc-accent-icon" />
                      <span>选摘依据与扩展切片（{secondaryItems.length}）</span>
                    </div>
                    <div className="kc-secondary-grid">
                      {secondaryItems.map((item) => {
                        const isOpen = Boolean(expandedRaw[item.cardKey]);
                        const summaryText = !isOcrNoise(item.card.headline) ? item.card.headline : item.snippet;
                        return (
                          <article key={item.cardKey} className="kc-secondary-card">
                            <div className="kc-secondary-card__top">
                              <span
                                className={`kc-origin-pill${item.result.origin === "USER_OVERLAY" ? " is-overlay" : ""}`}
                              >
                                {item.type === "user"
                                  ? "个人文档"
                                  : item.type === "disease"
                                    ? "病虫害库"
                                    : item.type === "case"
                                      ? "历史案例"
                                      : "官方规范"}
                              </span>
                              <span className="kc-match-badge">{formatMatch(item.match)}</span>
                            </div>
                            <h5>{item.result.documentTitle ?? item.result.sourceName ?? "扩展农艺依据"}</h5>
                            <p className={isOpen ? "kc-secondary-card__body is-expanded" : "kc-secondary-card__body"}>
                              {highlight(isOpen ? item.result.content ?? summaryText : summaryText, effectiveQuery)}
                            </p>
                            <div className="kc-secondary-card__foot">
                              <button
                                type="button"
                                className="kc-mini-link"
                                onClick={() =>
                                  setExpandedRaw((prev) => ({ ...prev, [item.cardKey]: !prev[item.cardKey] }))
                                }
                              >
                                {isOpen ? "收起" : "展开原文"}
                              </button>
                              <button
                                type="button"
                                className="kc-mini-link"
                                onClick={() =>
                                  onAsk(
                                    `请结合《${item.result.documentTitle ?? effectiveQuery}》的要点（${summaryText}），补充说明在「${targetScope}」的实操建议。`,
                                  )
                                }
                              >
                                引用问 AI <ArrowUpRight size={12} />
                              </button>
                            </div>
                          </article>
                        );
                      })}
                    </div>
                  </div>
                )}
              </>
            )}
          </section>
        </div>

        {/* Right Sticky Aside: ⑤ Radial Ontology Subgraph + ⑥ AI Agronomy Synthesis */}
        <aside className="kc-results-aside">
          <section className="kc-card kc-subgraph-card">
            <div className="kc-card-heading">
              <div className="kc-card-heading__title">
                <FileText size={15} className="kc-accent-icon" />
                <h3>{effectiveQuery} 关联农艺本体子图谱</h3>
              </div>
              <span className="kc-soft-badge">
                实体 {subgraphEntityCount} · 文档 {uniqueDocTitles.length}
              </span>
            </div>
            <KnowledgeSubGraph
              graph={graph}
              query={effectiveQuery}
              centerSublabel={matchedStage ? "物候期" : "检索主题"}
              documentIds={documentIds}
              supplementalTags={supplementalGraphTags}
              onSelect={onSelectNode}
              onSearchTag={onSearchTag}
            />
            <p className="kc-card-note">点击任意实体节点可快速聚焦关联知识，或跳转全景图谱检视完整关系网。</p>
          </section>

          <section className="kc-card kc-synthesis-card">
            <div className="kc-card-heading">
              <div className="kc-card-heading__title">
                <Sparkles size={16} className="kc-accent-icon" />
                <h3>AI 农事要点提炼（RAG 核心证据）</h3>
              </div>
            </div>
            {synthesisPoints.length > 0 ? (
              <ul className="kc-synthesis-list">
                {synthesisPoints.map((item) => (
                  <li key={item.id}>
                    <i className="kc-synth-dot" aria-hidden="true" />
                    <div>
                      <strong>{item.heading}</strong>
                      <p>{item.detail}</p>
                    </div>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="kc-muted">检索命中后将自动分层提炼核心农事要点，避免信息堆砌与重复。</p>
            )}

            {uniqueDocTitles.length > 0 && (
              <div className="kc-rag-sources">
                <span className="kc-rag-sources__label">
                  <BookOpen size={13} /> RAG 证据溯源
                </span>
                <ul>
                  {uniqueDocTitles.slice(0, 4).map((title) => (
                    <li key={title}>《{title}》</li>
                  ))}
                </ul>
              </div>
            )}

            <button
              type="button"
              className="kc-primary-button kc-synthesis-button"
              onClick={triggerFollowupAsk}
            >
              带入 AI 助手继续追问 <ArrowRight size={15} />
            </button>
          </section>
        </aside>
      </div>
    </div>
  );
}
