import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";
import type { KnowledgeGraphResponse } from "@/types/knowledge-graph";

type ApiResponse<T> = { code?: number; msg?: string; data?: T };

export type KnowledgeSource = {
  sourceId: string;
  name: string;
  sourceType?: string;
  originUri?: string;
  status?: string;
};

export type ExpertReviewV2Input = Record<string, unknown>;

function authHeaders() {
  return { Authorization: `Bearer ${permanence.token.useToken()}` };
}

export async function listKnowledgeSources(): Promise<KnowledgeSource[]> {
  const response = await req.get<ApiResponse<KnowledgeSource[]>>("/api/knowledge/sources", authHeaders());
  if (!Array.isArray(response.data)) throw new Error(response.msg || "Knowledge Source 接口暂不可用");
  return response.data;
}

export async function loadKnowledgeGraph(options: {
  nodeTypes?: string[];
  sourceId?: string;
  documentId?: string;
  diagnosisId?: string;
  limit?: number;
  includeEvidence?: boolean;
} = {}): Promise<KnowledgeGraphResponse> {
  const params = new URLSearchParams();
  if (options.nodeTypes?.length) params.set("nodeTypes", options.nodeTypes.join(","));
  if (options.sourceId) params.set("sourceId", options.sourceId);
  if (options.documentId) params.set("documentId", options.documentId);
  if (options.diagnosisId) params.set("diagnosisId", options.diagnosisId);
  params.set("limit", String(options.limit ?? 150));
  params.set("includeEvidence", String(options.includeEvidence ?? true));
  const query = params.toString();
  const response = await req.get<ApiResponse<KnowledgeGraphResponse>>(`/api/knowledge/graph?${query}`, authHeaders());
  if (!response.data) throw new Error(response.msg || "Knowledge Graph 接口暂不可用");
  return response.data;
}

export type KnowledgeSearchResponse = {
  status: string;
  results: Array<{
    chunkId?: string;
    sourceId?: string;
    sourceName?: string;
    documentId?: string;
    documentTitle?: string;
    versionId?: string;
    score?: number | null;
    vectorScore?: number | null;
    rerankScore?: number | null;
    retrievalScore?: number | null;
    content?: string;
    classification?: string;
    embeddingModel?: string | null;
    rerankerModel?: string | null;
    origin?: "SYSTEM" | "USER_OVERLAY" | string;
    citationTag?: string;
    pageNum?: number;
    linkedMedia?: Array<{
      mediaId: string;
      docId?: string;
      docTitle?: string;
      pageNum?: number;
      mediaType?: string;
      captionText?: string;
      detailedDescription?: string;
      imageUrl?: string;
    }>;
  }>;
  topK?: number;
  retrievalProvider?: string;
  embeddingModel?: string;
  rerankerModel?: string | null;
  rerankerStatus?: string;
  rewrittenQuery?: string;
};

export async function searchKnowledge(query: string, topK = 5): Promise<KnowledgeSearchResponse> {
  const params = new URLSearchParams({ q: query, topK: String(topK), rerank: "true" });
  const response = await req.get<ApiResponse<KnowledgeSearchResponse>>(`/api/knowledge/search?${params.toString()}`, authHeaders());
  if (!response.data) throw new Error(response.msg || "知识检索接口暂不可用");
  return response.data;
}

export async function listExpertReviews(): Promise<unknown[]> {
  const response = await req.get<ApiResponse<unknown[]>>("/api/expert-review", authHeaders());
  if (!Array.isArray(response.data)) throw new Error(response.msg || "Expert Review 接口暂不可用");
  return response.data;
}

export async function getExpertReviewRecord(diagnosisId: string): Promise<unknown | undefined> {
  const response = await req.get<ApiResponse<Record<string, unknown>>>(`/api/expert-review/${encodeURIComponent(diagnosisId)}`, authHeaders());
  return response.data && Object.keys(response.data).length ? response.data : undefined;
}

export async function saveExpertReviewRecord(diagnosisId: string, input: Record<string, unknown>): Promise<Record<string, unknown>> {
  const response = await req.post<Record<string, unknown>, ApiResponse<Record<string, unknown>>>(`/api/expert-review/${encodeURIComponent(diagnosisId)}`, input, authHeaders());
  if (!response.data) throw new Error(response.msg || "Expert Review 写入失败");
  return response.data;
}

/** Structured V2 contract. The legacy /api/expert-review helpers above remain for old records. */
export async function listExpertReviewsV2(diagnosisId?: string): Promise<unknown[]> {
  const suffix = diagnosisId ? `?diagnosisId=${encodeURIComponent(diagnosisId)}` : "";
  const response = await req.get<ApiResponse<unknown[]>>(`/api/expert-reviews${suffix}`, authHeaders());
  if (!Array.isArray(response.data)) throw new Error(response.msg || "Expert Review V2 接口暂不可用");
  return response.data;
}

export async function updateExpertReviewV2(reviewId: string, input: ExpertReviewV2Input): Promise<Record<string, unknown>> {
  const response = await req.put<ExpertReviewV2Input, ApiResponse<Record<string, unknown>>>(`/api/expert-reviews/${encodeURIComponent(reviewId)}`, input, authHeaders());
  if (!response.data) throw new Error(response.msg || "Expert Review V2 更新失败");
  return response.data;
}

export async function evaluateHistoricalCaseCandidate(reviewId: string): Promise<Record<string, unknown>> {
  const response = await req.post<Record<string, never>, ApiResponse<Record<string, unknown>>>(`/api/expert-reviews/${encodeURIComponent(reviewId)}/candidate`, {}, authHeaders());
  if (!response.data) throw new Error(response.msg || "历史案例候选评估失败");
  return response.data;
}

export interface MultimodalReferenceImage {
  refId: string;
  crop: string;
  refType: "DISEASE" | "PHENOLOGY" | string;
  stageCode?: string;
  diseaseKey?: string;
  labelCn: string;
  sourceSubdir?: string;
  fileName?: string;
  imageUrl: string;
  score?: number | null;
  imageOrigin?: "SYSTEM_ATLAS" | "USER_DOC_MEDIA" | string;
  sourceLabel?: string;
  docId?: string;
  docTitle?: string;
  pageNum?: number;
  mediaType?: string;
  bboxJson?: string;
  detailedDescription?: string;
  structuredDataJson?: string;
  mediaId?: string;
}

export interface MultimodalKnowledgeSearchResponse {
  status: string;
  userMessage?: string | null;
  meta?: {
    resolvedMode?: string;
    pipeline?: string;
    degraded?: boolean;
    degradedReason?: string | null;
    visionModel?: string;
    latencyMs?: number;
  };
  recognition?: {
    confidenceLevel?: "HIGH" | "MEDIUM" | "USER_MEDIA_MATCHED" | "LOW_REJECTED" | "NONE" | string;
    topScore?: number | null;
    refTopScore?: number | null;
    userMediaTopScore?: number | null;
    primaryLabelCn?: string | null;
    diseaseKey?: string | null;
    stageCode?: string | null;
    rewrittenQuery?: string | null;
  };
  conflicts?: Array<{
    code: string;
    severity: "HIGH" | "WARN" | "INFO" | string;
    title: string;
    detail: string;
    sources?: string[];
    conflictScope?: string;
  }>;
  referenceImages: MultimodalReferenceImage[];
  systemReferenceImages?: MultimodalReferenceImage[];
  userDocMedia?: MultimodalReferenceImage[];
  overlayKgExpansion?: {
    entities?: Array<Record<string, unknown>>;
    edges?: Array<Record<string, unknown>>;
  };
  knowledgeChunks: KnowledgeSearchResponse["results"];
}

export async function searchMultimodalKnowledge(input: {
  query?: string;
  imageBase64?: string;
  refType?: string;
  topKImages?: number;
  topKChunks?: number;
  includeChunks?: boolean;
  sourceId?: string;
  crop?: string;
  maxContextTokens?: number;
  maxChunksPerDocument?: number;
}): Promise<MultimodalKnowledgeSearchResponse> {
  const response = await req.post<typeof input, ApiResponse<MultimodalKnowledgeSearchResponse>>(
    "/api/knowledge/multimodal-search",
    input,
    authHeaders(),
  );
  if (!response.data) throw new Error(response.msg || "多模态知识检索暂不可用");
  return response.data;
}

export async function listKnowledgeReferenceImages(
  keyword?: string,
  refType?: string,
  limit = 6,
): Promise<MultimodalReferenceImage[]> {
  const params = new URLSearchParams();
  if (keyword) params.set("keyword", keyword);
  if (refType) params.set("refType", refType);
  params.set("limit", String(limit));
  const response = await req.get<ApiResponse<MultimodalReferenceImage[]>>(
    `/api/knowledge/reference-images?${params.toString()}`,
    authHeaders(),
  );
  return Array.isArray(response.data) ? response.data : [];
}

export interface OntologyGraphNode {
  id: string;
  label: string;
  category: "phenology" | "disease" | "action" | "source";
  summary: string;
  chunkCount: number;
  metadata: Record<string, unknown>;
}

export interface OntologyGraphEdge {
  id: string;
  source: string;
  target: string;
  label: string;
  weight?: number;
}

export interface AgronomyOntologyGraphResponse {
  status: string;
  nodes: OntologyGraphNode[];
  edges: OntologyGraphEdge[];
  summary?: { scannedChunks?: number; entityCount?: number; relationCount?: number };
}

export async function getAgronomyOntologyGraph(sourceId?: string): Promise<AgronomyOntologyGraphResponse> {
  const qs = sourceId ? `?sourceId=${encodeURIComponent(sourceId)}` : "";
  const response = await req.get<ApiResponse<AgronomyOntologyGraphResponse>>(
    `/api/knowledge/ontology-graph${qs}`,
    authHeaders(),
  );
  if (!response.data) throw new Error(response.msg || "农艺本体图谱暂不可用");
  return response.data;
}
