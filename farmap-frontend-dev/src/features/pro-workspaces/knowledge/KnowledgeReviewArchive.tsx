import { useCallback, useEffect, useMemo, useState } from "react";
import { useNavigate } from "react-router";
import {
  AlertTriangle,
  Archive,
  ArrowUpRight,
  BookOpen,
  CheckCircle2,
  ChevronRight,
  Clock3,
  Edit3,
  FileText,
  Image as ImageIcon,
  Loader2,
  MapPin,
  Search,
  ShieldCheck,
  Sparkles,
  Stethoscope,
  X,
} from "lucide-react";
import {
  listExpertReviews,
  listExpertReviewsV2,
  saveExpertReviewRecord,
  updateExpertReviewV2,
} from "@/features/knowledge-expert/service";
import { normalizeExpertReviews } from "@/features/knowledge-expert/adapter";
import type { ExpertReviewRecord } from "@/types/knowledge-expert";
import { req } from "@/utils/reqeust";
import { permanence } from "@/utils/permanence";
import { useAIContextStore } from "@/store/aiContext";
import type { BusinessGraph, BusinessNode } from "./knowledgeModel";

type CaseItem = {
  id?: string;
  caseId?: string;
  title?: string;
  summary?: string;
  diagnosisId?: string;
  fieldId?: string;
  fieldName?: string;
  updatedAt?: string;
  createdAt?: string;
  status?: string;
  imageUrl?: string;
  thumbnailUrl?: string;
  confidence?: number;
  [key: string]: unknown;
};

type DiagnosisItem = {
  diagnosisId: string;
  sourceRunId?: string;
  farmId?: number;
  fieldId?: string;
  crop?: string;
  status?: string;
  riskLevel?: string;
  confidence?: number;
  summary?: string;
  mode?: string;
  createdAt?: string;
  title?: string;
  imageUrl?: string;
};

type QueueItem = {
  id: string;
  kind: "review" | "case" | "diagnosis";
  title: string;
  fieldId?: string;
  fieldName?: string;
  status: string;
  time?: string;
  confidence?: number;
  imageUrl?: string;
  review?: ExpertReviewRecord;
  caseItem?: CaseItem;
  diagnosisItem?: DiagnosisItem;
};

type ReviewFilter = "all" | "pending" | "archived" | "attention";

const LOW_CONFIDENCE_THRESHOLD = 0.7;

function polishReviewText(value: string): string {
  return value
    .replace(/field-wushan-plum-[a-z-]+/gi, "巫山脆李监测区")
    .replace(/field-[0-9a-f-]{16,}/gi, "示范监测片区")
    .replace(/（\s*plum\s*）|\(\s*plum\s*\)/gi, "（巫山脆李）")
    .replace(/（\s*citrus\s*）|\(\s*citrus\s*\)/gi, "（柑橘）")
    .replace(/（\s*rice\s*）|\(\s*rice\s*\)/gi, "（水稻）")
    .replace(/\bplum\b/gi, "巫山脆李")
    .replace(/\bcitrus\b/gi, "柑橘")
    .replace(/\brice\b/gi, "水稻");
}

const FILTERS: Array<{ key: ReviewFilter; label: string }> = [
  { key: "all", label: "全部记录" },
  { key: "pending", label: "待专家复核" },
  { key: "archived", label: "已归档案例" },
  { key: "attention", label: "需重点关注" },
];

function shortId(value?: string): string {
  if (!value) return "未编号";
  const compact = value.replace(/^diagnosis-/, "");
  return compact.length > 12 ? compact.slice(0, 10) : compact;
}

function fieldCode(value?: string): string | undefined {
  if (!value) return undefined;
  return value.match(/L-\d+/i)?.[0]?.toUpperCase() ?? value;
}

function fieldLabel(fieldId?: string, fieldName?: string): string {
  const code = fieldCode(fieldId);
  if (code && /^L-\d+$/i.test(code)) return code;
  return fieldName ?? code ?? "全园";
}

function valueText(value: unknown): string | undefined {
  if (typeof value === "string" && value.trim()) return value.trim();
  if (typeof value === "number") return String(value);
  return undefined;
}

function objectValue(value: unknown, keys: string[]): unknown {
  if (!value || typeof value !== "object" || Array.isArray(value)) return undefined;
  const record = value as Record<string, unknown>;
  return keys.map((key) => record[key]).find((item) => item !== undefined && item !== null);
}

function formatDiagnosis(value: unknown): string {
  if (value === undefined || value === null || value === "") return "尚未记录 AI 诊断结论";
  if (typeof value === "string") return polishReviewText(value);
  if (Array.isArray(value)) return value.map(formatDiagnosis).filter(Boolean).join("；");
  if (typeof value === "object") {
    const text = objectValue(value, ["summary", "conclusion", "diagnosis", "text", "title", "label", "description"]);
    if (text !== undefined) return formatDiagnosis(text);
    return "已记录结构化 AI 诊断，展开技术信息可查看完整依据。";
  }
  return polishReviewText(String(value));
}

function formatList(value: unknown): string[] {
  if (value === undefined || value === null || value === "") return [];
  if (Array.isArray(value)) return value.map((item) => formatDiagnosis(item)).filter(Boolean);
  if (typeof value === "string") return [value];
  if (typeof value === "object") {
    const text = objectValue(value, ["label", "title", "summary", "text", "name", "id", "evidenceId"]);
    return text !== undefined ? [formatDiagnosis(text)] : [];
  }
  return [String(value)];
}

function evidenceIds(value: unknown): string[] {
  if (!Array.isArray(value)) return [];
  return value
    .map((item) =>
      typeof item === "string"
        ? item
        : item && typeof item === "object"
          ? String(
              (item as Record<string, unknown>).id ??
                (item as Record<string, unknown>).evidenceId ??
                (item as Record<string, unknown>).documentId ??
                "",
            )
          : "",
    )
    .filter(Boolean);
}

function confidenceOf(value: unknown): number | undefined {
  if (typeof value === "number" && Number.isFinite(value)) {
    return value > 1 ? value / 100 : value;
  }
  return undefined;
}

function reviewImage(review: ExpertReviewRecord): string | undefined {
  const fromDiagnosis = objectValue(review.aiDiagnosis, ["imageUrl", "thumbnailUrl", "image"]);
  if (typeof fromDiagnosis === "string") return fromDiagnosis;
  if (Array.isArray(review.evidence)) {
    const image = review.evidence
      .map((item) => (item && typeof item === "object" ? (item as Record<string, unknown>).imageUrl : undefined))
      .find((value) => typeof value === "string");
    if (typeof image === "string") return image;
  }
  return undefined;
}

function reviewField(review: ExpertReviewRecord): { fieldId?: string; fieldName?: string } {
  const fieldId = objectValue(review.aiDiagnosis, ["fieldId", "fieldName", "field"]);
  const fieldName = objectValue(review.aiDiagnosis, ["fieldName", "field"]);
  return {
    fieldId: typeof fieldId === "string" ? fieldId : undefined,
    fieldName: typeof fieldName === "string" ? fieldName : undefined,
  };
}

function statusMeta(status: string) {
  if (status === "PENDING") return { label: "待复核", tone: "amber" };
  if (status === "IN_REVIEW") return { label: "复核中", tone: "amber" };
  if (status === "CONFIRMED") return { label: "已归档", tone: "green" };
  if (status === "CORRECTED") return { label: "已修正", tone: "green" };
  if (status === "ARCHIVED") return { label: "已归档", tone: "green" };
  return { label: status || "未知", tone: "slate" };
}

function timeText(value?: string): string {
  if (!value) return "时间未记录";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return value;
  return date.toLocaleString("zh-CN", {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
  });
}

function imageOfCase(item: CaseItem): string | undefined {
  return valueText(item.imageUrl) ?? valueText(item.thumbnailUrl);
}

export function KnowledgeReviewArchive({
  graph,
  onJumpToGraph,
}: {
  graph?: BusinessGraph;
  onJumpToGraph: (nodeId: string) => void;
}) {
  const navigate = useNavigate();
  const currentFarmId = useAIContextStore((state) => state.context.currentFarm.id);
  const [reviews, setReviews] = useState<ExpertReviewRecord[]>([]);
  const [cases, setCases] = useState<CaseItem[]>([]);
  const [diagnoses, setDiagnoses] = useState<DiagnosisItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string>();
  const [filter, setFilter] = useState<ReviewFilter>("all");
  const [search, setSearch] = useState("");
  const [selectedId, setSelectedId] = useState<string>();
  const [correcting, setCorrecting] = useState(false);
  const [correction, setCorrection] = useState("");
  const [saving, setSaving] = useState(false);
  const [notice, setNotice] = useState<string>();

  const loadData = useCallback(async () => {
    if (currentFarmId <= 0) {
      setReviews([]);
      setCases([]);
      setDiagnoses([]);
      return;
    }
    setLoading(true);
    setError(undefined);
    const auth = { Authorization: `Bearer ${permanence.token.useToken()}` };
    const params = new URLSearchParams({ farmId: String(currentFarmId) });
    const [reviewResult, legacyResult, caseResult, diagnosisResult] = await Promise.allSettled([
      listExpertReviewsV2().then(normalizeExpertReviews),
      listExpertReviews().then(normalizeExpertReviews),
      req
        .get<{ data?: { items?: CaseItem[] }; msg?: string }>(
          `/api/historical-cases/library?${params.toString()}`,
          auth,
        )
        .then((response) => {
          if (!response.data || !Array.isArray(response.data.items)) {
            throw new Error(response.msg || "历史案例暂不可用");
          }
          return response.data.items;
        }),
      req
        .get<{ data?: { items?: DiagnosisItem[] }; msg?: string }>(
          `/api/farms/${currentFarmId}/diagnoses?limit=20`,
          auth,
        )
        .then((response) => Array.isArray(response.data?.items) ? response.data.items : []),
    ]);
    const mergedReviews: ExpertReviewRecord[] = [];
    if (reviewResult.status === "fulfilled") mergedReviews.push(...reviewResult.value);
    if (legacyResult.status === "fulfilled") {
      for (const legacy of legacyResult.value) {
        if (!mergedReviews.some((item) => item.diagnosisId === legacy.diagnosisId)) {
          mergedReviews.push(legacy);
        }
      }
    }
    setReviews(mergedReviews);
    if (caseResult.status === "fulfilled") setCases(caseResult.value);
    else setCases([]);
    if (diagnosisResult.status === "fulfilled") setDiagnoses(diagnosisResult.value);
    else setDiagnoses([]);
    if (
      reviewResult.status === "rejected"
      && legacyResult.status === "rejected"
      && caseResult.status === "rejected"
      && diagnosisResult.status === "rejected"
    ) {
      setError("复核与案例数据暂不可用，请稍后重试。");
    }
    setLoading(false);
  }, [currentFarmId]);

  useEffect(() => { void loadData(); }, [loadData]);

  const queue = useMemo<QueueItem[]>(() => {
    const reviewItems: QueueItem[] = reviews.map((review) => {
      const field = reviewField(review);
      return {
        id: `review:${review.reviewId ?? review.diagnosisId}`,
        kind: "review",
        title: `诊断 ${shortId(review.diagnosisId)}`,
        fieldId: field.fieldId,
        fieldName: field.fieldName,
        status: review.status,
        time: review.reviewedAt,
        confidence: review.expertConfidence ?? confidenceOf(objectValue(review.aiDiagnosis, ["confidence", "score"])),
        imageUrl: reviewImage(review),
        review,
      };
    });
    const reviewedDiagnosisIds = new Set(reviews.map((review) => review.diagnosisId));
    const diagnosisItems: QueueItem[] = diagnoses
      .filter((item) => item.diagnosisId && !reviewedDiagnosisIds.has(item.diagnosisId))
      .map((item) => ({
        id: `dx:${item.diagnosisId}`,
        kind: "diagnosis" as const,
        title: item.title ? polishReviewText(item.title) : `诊断 ${shortId(item.diagnosisId)}`,
        fieldId: item.fieldId,
        fieldName: item.fieldId,
        status: "PENDING",
        time: item.createdAt,
        confidence: confidenceOf(item.confidence),
        imageUrl: item.imageUrl,
        diagnosisItem: item,
      }));
    const caseItems: QueueItem[] = cases.map((item, index) => ({
      id: `case:${valueText(item.caseId) ?? valueText(item.id) ?? index}`,
      kind: "case",
      title: valueText(item.title) ?? valueText(item.summary) ?? "历史案例",
      fieldId: valueText(item.fieldId),
      fieldName: valueText(item.fieldName),
      status: valueText(item.status) ?? "ARCHIVED",
      time: valueText(item.updatedAt) ?? valueText(item.createdAt),
      confidence: confidenceOf(item.confidence),
      imageUrl: imageOfCase(item),
      caseItem: item,
    }));
    return [...diagnosisItems, ...reviewItems, ...caseItems].sort((left, right) =>
      String(right.time ?? "").localeCompare(String(left.time ?? "")),
    );
  }, [cases, diagnoses, reviews]);

  const isPendingItem = (item: QueueItem) =>
    item.kind === "diagnosis" || (item.kind === "review" && ["PENDING", "IN_REVIEW"].includes(item.status));
  const isArchivedItem = (item: QueueItem) =>
    item.kind === "case" || (item.kind === "review" && ["CONFIRMED", "CORRECTED"].includes(item.status));
  const pending = queue.filter(isPendingItem);
  const archived = queue.filter(isArchivedItem);
  const fields = new Set(
    queue
      .map((item) => fieldLabel(item.fieldId, item.fieldName))
      .filter((label): label is string => Boolean(label && label !== "全园")),
  );

  const filtered = useMemo(() => {
    const query = search.trim().toLowerCase();
    return queue.filter((item) => {
      if (filter === "pending" && !(item.kind === "diagnosis" || (item.kind === "review" && ["PENDING", "IN_REVIEW"].includes(item.status)))) return false;
      if (filter === "archived" && !(item.kind === "case" || (item.kind === "review" && ["CONFIRMED", "CORRECTED"].includes(item.status)))) return false;
      if (filter === "attention" && !(item.kind === "diagnosis" && item.confidence !== undefined && item.confidence < 0.8) && !(item.kind === "review" && (item.status === "IN_REVIEW" || (item.confidence !== undefined && item.confidence < 0.8)))) return false;
      if (!query) return true;
      return `${item.title} ${item.fieldId ?? ""} ${item.fieldName ?? ""} ${item.review?.diagnosisId ?? ""} ${item.diagnosisItem?.summary ?? ""}`
        .toLowerCase()
        .includes(query);
    });
  }, [filter, queue, search]);

  useEffect(() => {
    if (!filtered.length) {
      setSelectedId(undefined);
      return;
    }
    if (!filtered.some((item) => item.id === selectedId)) setSelectedId(filtered[0].id);
  }, [filtered, selectedId]);

  const selected = filtered.find((item) => item.id === selectedId) ?? filtered[0];
  const review = selected?.kind === "review" ? selected.review : undefined;
  const caseItem = selected?.kind === "case" ? selected.caseItem : undefined;
  const diagnosisItem = selected?.kind === "diagnosis" ? selected.diagnosisItem : undefined;
  const selectedLowConfidence = selected?.confidence !== undefined && selected.confidence < LOW_CONFIDENCE_THRESHOLD;

  useEffect(() => {
    setCorrecting(false);
    setCorrection("");
    setNotice(undefined);
  }, [selected?.id]);

  const citations = useMemo(() => {
    if (!selected) return [];
    const ids = review
      ? evidenceIds(review.evidence)
      : diagnosisItem
        ? [diagnosisItem.diagnosisId, diagnosisItem.title, diagnosisItem.summary].filter((item): item is string => Boolean(item))
        : [caseItem?.diagnosisId, caseItem?.title].filter((item): item is string => Boolean(item));
    const nodes = (graph?.nodes ?? []).filter(
      (node) =>
        ids.includes(node.id) ||
        ids.includes(String(node.metadata.documentId ?? "")) ||
        ids.some((id) => node.label.includes(id) || id.includes(node.label)),
    );
    return nodes.slice(0, 4);
  }, [caseItem, diagnosisItem, graph?.nodes, review, selected]);

  const saveReview = async (decision: "CONFIRMED" | "CORRECTED") => {
    if (!review) return;
    setSaving(true);
    setNotice(undefined);
    try {
      if (review.reviewId) {
        await updateExpertReviewV2(review.reviewId, {
          version: review.version ?? 0,
          diagnosisJudgment: decision === "CONFIRMED" ? "CORRECT" : "INCORRECT",
          diagnosisCorrection: decision === "CORRECTED" ? correction : review.after ?? review.expertDiagnosis,
          notes: review.notes ?? "",
        });
      } else {
        await saveExpertReviewRecord(review.diagnosisId, {
          decision,
          aiDiagnosis: review.aiDiagnosis,
          expertDiagnosis: decision === "CORRECTED" ? correction : review.expertDiagnosis ?? review.aiDiagnosis,
          evidence: review.evidence ?? [],
          recommendations: review.recommendations ?? [],
          before: review.before,
          after: decision === "CORRECTED" ? correction : review.after,
        });
      }
      setNotice(decision === "CONFIRMED" ? "已确认并归入案例库。" : "已提交专家修正意见。");
      setCorrecting(false);
      await loadData();
    } catch (reason) {
      setNotice(reason instanceof Error ? reason.message : "复核提交失败，请稍后重试。");
    } finally {
      setSaving(false);
    }
  };

  const submitDiagnosisReview = async () => {
    if (!diagnosisItem) return;
    setSaving(true);
    setNotice(undefined);
    try {
      await saveExpertReviewRecord(diagnosisItem.diagnosisId, {
        decision: "IN_REVIEW",
        aiDiagnosis: {
          id: diagnosisItem.diagnosisId,
          title: diagnosisItem.title,
          summary: diagnosisItem.summary,
          confidence: diagnosisItem.confidence,
          fieldId: diagnosisItem.fieldId,
          crop: diagnosisItem.crop,
          riskLevel: diagnosisItem.riskLevel,
          imageUrl: diagnosisItem.imageUrl,
        },
        expertDiagnosis: null,
        evidence: [],
        recommendations: [],
      });
      setNotice("已提交专家复核，待复核队列已同步，请等待专家确认或修正。");
      await loadData();
    } catch (reason) {
      setNotice(reason instanceof Error ? reason.message : "提交专家复核失败，请稍后重试。");
    } finally {
      setSaving(false);
    }
  };

  if (currentFarmId <= 0) {
    return (
      <div className="kc-review-empty">
        <MapPin size={26} />
        <strong>请选择农场</strong>
        <span>选择农场后即可查看该片区的复核队列与历史案例。</span>
      </div>
    );
  }

  if (loading) {
    return <div className="kc-result-state"><Loader2 size={20} className="kc-spin" /> 正在读取复核队列与案例归档…</div>;
  }

  const empty = !queue.length;

  return (
    <div className="kc-review">
      <div className="kc-review-kpis">
        <span><small>待复核</small><strong>{pending.length}</strong></span>
        <span><small>已归档案例</small><strong>{archived.length}</strong></span>
        <span><small>覆盖片区</small><strong>{fields.size}</strong></span>
        <span className="kc-kpi-hint"><ShieldCheck size={15} /> 真实复核记录与已归档案例统一管理</span>
      </div>

      <div className="kc-review-toolbar">
        <div className="kc-filter-row">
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
        <label className="kc-compact-search">
          <Search size={15} />
          <input value={search} onChange={(event) => setSearch(event.target.value)} placeholder="按片区 L-01 或病害名过滤" />
        </label>
      </div>

      {error && <div className="kc-review-notice"><AlertTriangle size={15} /> {error}</div>}
      {notice && <div className="kc-review-notice"><CheckCircle2 size={15} /> {notice}</div>}

      {empty ? (
        <div className="kc-review-empty">
          <div className="kc-empty-icon"><Archive size={28} /></div>
          <strong>复核与案例库正在等待第一批真实记录</strong>
          <span>在 AI 助手中完成病害或成熟度诊断并提交专家复核后，典型案例将自动沉淀于此。</span>
          <button type="button" className="kc-primary-button" onClick={() => navigate("/diagnosis/new")}>
            <Sparkles size={16} /> 前往 AI 助手发起诊断
          </button>
        </div>
      ) : (
        <div className="kc-review-grid">
          <aside className="kc-card kc-case-queue">
            <div className="kc-card-heading">
              <div><span className="kc-eyebrow">案例队列</span><h3>案例与复核队列</h3></div>
              <span className="kc-soft-badge">{filtered.length} 条</span>
            </div>
            {filtered.length === 0 ? (
              <p className="kc-muted">当前筛选下暂无记录。</p>
            ) : (
              <div className="kc-queue-list">
                {filtered.map((item) => {
                  const meta = statusMeta(item.status);
                  return (
                    <button
                      type="button"
                      key={item.id}
                      className={selected?.id === item.id ? "kc-queue-item is-active" : "kc-queue-item"}
                      onClick={() => setSelectedId(item.id)}
                    >
                      <span className="kc-queue-thumb">
                        {item.imageUrl ? <img src={item.imageUrl} alt="" loading="lazy" referrerPolicy="no-referrer" /> : <ImageIcon size={18} />}
                      </span>
                      <span className="kc-queue-main">
                        <span className="kc-queue-top">
                          <b>{fieldLabel(item.fieldId, item.fieldName)}</b>
                          <i className={`kc-status-badge is-${meta.tone}`}>{meta.label}</i>
                        </span>
                        <strong>{item.title}</strong>
                        <small>
                          {item.confidence !== undefined && <span>{Math.round(item.confidence * 100)}% 置信度 · </span>}
                          {timeText(item.time)}
                        </small>
                      </span>
                      <ChevronRight size={15} />
                    </button>
                  );
                })}
              </div>
            )}
          </aside>

          <section className="kc-card kc-case-detail">
            {selected ? (
              <>
                <div className="kc-case-detail-head">
                  <div>
                    <span className="kc-eyebrow">{selected.kind === "review" ? "专家复核" : selected.kind === "diagnosis" ? "AI 诊断 · 待复核" : "案例归档"}</span>
                    <h3>{selected.title}</h3>
                    <p>
                      {fieldLabel(selected.fieldId, selected.fieldName)} · {timeText(selected.time)}
                      {selected.confidence !== undefined ? ` · ${Math.round(selected.confidence * 100)}% 置信度` : ""}
                      {selectedLowConfidence ? " · 低置信度，病名仅作待排查方向" : ""}
                    </p>
                  </div>
                  <span className={`kc-status-badge is-${statusMeta(selected.status).tone}`}>
                    {statusMeta(selected.status).label}
                  </span>
                </div>

                <div className="kc-case-body">
                  <div className="kc-case-photo">
                    {selected.imageUrl ? (
                      <img src={selected.imageUrl} alt={`${selected.title} 现场原图`} loading="lazy" referrerPolicy="no-referrer" />
                    ) : (
                      <div className="kc-photo-placeholder"><ImageIcon size={24} /><span>{diagnosisItem ? "现场原图暂未归档，请进入诊断详情核验" : "现场图片暂未归档"}</span></div>
                    )}
                    <div className="kc-case-photo-meta">
                      <span><MapPin size={13} /> {fieldLabel(selected.fieldId, selected.fieldName)}</span>
                      <span><Clock3 size={13} /> {timeText(selected.time)}</span>
                    </div>
                  </div>

                  <div className="kc-case-findings">
                    {review ? (
                      <>
                        <div className="kc-finding-block">
                          <span><Stethoscope size={15} /> AI 诊断结论</span>
                          <p className="kc-finding-clamped" title={formatDiagnosis(review.aiDiagnosis)}>{formatDiagnosis(review.aiDiagnosis)}</p>
                        </div>
                        <div className="kc-finding-block">
                          <span><BookOpen size={15} /> 视觉与环境佐证</span>
                          {formatList(review.evidence).length ? (
                            <ul>{formatList(review.evidence).slice(0, 4).map((item, index) => <li key={`${item}-${index}`}>{item}</li>)}</ul>
                          ) : (
                            <p className="kc-muted">本轮诊断未附结构化佐证。</p>
                          )}
                        </div>
                        <div className="kc-finding-block">
                          <span><Edit3 size={15} /> 专家判断</span>
                          <p className="kc-finding-clamped" title={formatDiagnosis(review.expertDiagnosis ?? review.after)}>{formatDiagnosis(review.expertDiagnosis ?? review.after)}</p>
                        </div>
                      </>
                    ) : diagnosisItem ? (
                      <>
                        {selectedLowConfidence && (
                          <div className="kc-review-notice kc-review-notice--warning">
                            <AlertTriangle size={15} />
                            低置信度诊断（{Math.round((diagnosisItem.confidence ?? 0) * 100)}%）：病名仅作待排查方向，请先对照现场原图核验，再提交专家复核。
                          </div>
                        )}
                        <div className="kc-finding-block">
                          <span><Stethoscope size={15} /> AI 初步方向</span>
                          <p className="kc-finding-clamped">
                            {diagnosisItem.title ? polishReviewText(diagnosisItem.title) : `诊断 ${shortId(diagnosisItem.diagnosisId)}`}
                          </p>
                        </div>
                        <div className="kc-finding-block">
                          <span><FileText size={15} /> 诊断摘要</span>
                          <p className="kc-finding-clamped">{formatDiagnosis(diagnosisItem.summary) || "暂无文字摘要，请打开诊断详情查看证据链。"}</p>
                        </div>
                        <div className="kc-finding-block">
                          <span><Edit3 size={15} /> 专家判断</span>
                          <p className="kc-muted">尚未提交专家复核，复核后此处将记录确认或修正结论。</p>
                        </div>
                      </>
                    ) : (
                      <>
                        <div className="kc-finding-block">
                          <span><FileText size={15} /> 案例摘要</span>
                          <p className="kc-finding-clamped">{valueText(caseItem?.summary) ?? "该案例已归档，暂无摘要。"}</p>
                        </div>
                        <div className="kc-finding-block">
                          <span><Stethoscope size={15} /> 关联诊断</span>
                          <p>{valueText(caseItem?.diagnosisId) ?? "未关联诊断记录"}</p>
                        </div>
                      </>
                    )}

                    {citations.length > 0 && (
                      <div className="kc-finding-block">
                        <span><Sparkles size={15} /> 关联知识依据</span>
                        <div className="kc-citation-list">
                          {citations.map((node: BusinessNode) => (
                            <button type="button" key={node.id} onClick={() => onJumpToGraph(node.id)}>
                              {node.label} <ArrowUpRight size={12} />
                            </button>
                          ))}
                        </div>
                      </div>
                    )}
                  </div>
                </div>

                {diagnosisItem && (
                  <div className="kc-case-actions">
                    <button
                      type="button"
                      className="kc-secondary-button"
                      onClick={() => navigate(`/diagnosis/${encodeURIComponent(diagnosisItem.diagnosisId)}`)}
                    >
                      <ImageIcon size={15} /> 查看诊断详情与原图
                    </button>
                    <button
                      type="button"
                      className="kc-primary-button"
                      disabled={saving}
                      onClick={() => void submitDiagnosisReview()}
                    >
                      {saving ? <Loader2 size={15} className="kc-spin" /> : <ShieldCheck size={15} />} 提交专家复核
                    </button>
                  </div>
                )}
                {review && (
                  <div className="kc-case-actions">
                    {correcting && (
                      <div className="kc-correction-box">
                        <textarea
                          value={correction}
                          onChange={(event) => setCorrection(event.target.value)}
                          placeholder="填写专家修正后的诊断结论或补充判断依据"
                          rows={3}
                        />
                        <div>
                          <button type="button" className="kc-secondary-button" onClick={() => setCorrecting(false)}>
                            <X size={14} /> 取消
                          </button>
                          <button
                            type="button"
                            className="kc-primary-button"
                            disabled={saving || !correction.trim()}
                            onClick={() => void saveReview("CORRECTED")}
                          >
                            {saving ? <Loader2 size={15} className="kc-spin" /> : <CheckCircle2 size={15} />} 提交修正
                          </button>
                        </div>
                      </div>
                    )}
                    {!correcting && (
                      <>
                        <button type="button" className="kc-secondary-button" onClick={() => setCorrecting(true)}>
                          <Edit3 size={15} /> 修正诊断结论
                        </button>
                        <button
                          type="button"
                          className="kc-primary-button"
                          disabled={saving}
                          onClick={() => void saveReview("CONFIRMED")}
                        >
                          {saving ? <Loader2 size={15} className="kc-spin" /> : <ShieldCheck size={15} />} 确认准确并入案例库
                        </button>
                      </>
                    )}
                  </div>
                )}
              </>
            ) : (
              <div className="kc-review-empty">
                <Archive size={26} />
                <strong>选择一条案例查看详情</strong>
                <span>左侧队列中的真实复核记录与已归档案例会在这里展开。</span>
              </div>
            )}
          </section>
        </div>
      )}
    </div>
  );
}
