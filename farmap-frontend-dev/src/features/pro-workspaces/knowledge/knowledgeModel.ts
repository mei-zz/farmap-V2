import type {
  KnowledgeGraphNode,
  KnowledgeGraphNodeType,
  KnowledgeGraphResponse,
} from "@/types/knowledge-graph";

export type KnowledgeCategory = "phenology" | "disease" | "action" | "source";

export type BusinessNode = {
  id: string;
  type: KnowledgeGraphNodeType;
  label: string;
  category: KnowledgeCategory;
  summary: string;
  metadata: Record<string, unknown>;
  imageUrl?: string;
  original: KnowledgeGraphNode;
};

export type BusinessEdge = {
  id: string;
  source: string;
  target: string;
  type: string;
  label: string;
};

export type BusinessGraph = {
  nodes: BusinessNode[];
  edges: BusinessEdge[];
  summary: KnowledgeGraphResponse["summary"];
  status: string;
  sourceLabel: string;
  raw: KnowledgeGraphResponse;
};

export const CATEGORY_META: Record<
  KnowledgeCategory,
  { label: string; english: string; color: string; soft: string }
> = {
  phenology: {
    label: "物候期",
    english: "PHENOLOGY",
    color: "#143328",
    soft: "#E7F0EA",
  },
  disease: {
    label: "病虫害",
    english: "PEST & DISEASE",
    color: "#E07A5F",
    soft: "#FBEDE8",
  },
  action: {
    label: "农事与证据",
    english: "FIELD ACTION",
    color: "#0F766E",
    soft: "#E7F4F1",
  },
  source: {
    label: "来源标准",
    english: "SOURCE",
    color: "#475569",
    soft: "#EEF2F6",
  },
};

const PHENOLOGY_PATTERN = /花期|果期|成熟|采收|落叶|休眠|萌动|露白|硬核|膨大|幼果|采后|着色|转色|花芽|新梢/;
const DISEASE_PATTERN = /病|虫|害|防治|锈|腐|斑|疫|螨|蚜|蛾|菌/;
const ACTION_PATTERN = /管理|技术|生产|修剪|施肥|水肥|控水|农事|建园|整形|疏果|套袋|灌溉|土壤/;

export function categoryOf(node: KnowledgeGraphNode): KnowledgeCategory {
  if (node.type === "DIAGNOSIS") return "disease";
  if (node.type === "KNOWLEDGE_SOURCE") return "source";
  if (node.type === "EVIDENCE") return "action";
  if (node.type === "KNOWLEDGE_DOCUMENT") {
    if (DISEASE_PATTERN.test(node.label)) return "disease";
    if (PHENOLOGY_PATTERN.test(node.label)) return "phenology";
    if (ACTION_PATTERN.test(node.label)) return "action";
    return "source";
  }
  return "source";
}

export function edgeLabel(type: string): string {
  const labels: Record<string, string> = {
    HAS_DOCUMENT: "包含文档",
    HAS_VERSION: "关联版本",
    USED_BY: "作为依据",
    SUPPORTS: "支撑诊断",
    EVIDENCE_FOR: "关联依据",
    DIAGNOSIS_FOR: "对应诊断",
    HAS_EVIDENCE: "包含证据",
    PRODUCED_BY: "生成来源",
    REFERENCES: "引用",
    RELATED_TO: "相关",
  };
  return labels[type] ?? "关联关系";
}

function text(value: unknown): string | undefined {
  return typeof value === "string" && value.trim() ? value.trim() : undefined;
}

function number(value: unknown): number | undefined {
  return typeof value === "number" && Number.isFinite(value) ? value : undefined;
}

function confidenceText(value: unknown): string {
  const score = number(value);
  return score === undefined ? "" : ` · 置信度 ${Math.round(score * 100)}%`;
}

function imageOf(node: KnowledgeGraphNode): string | undefined {
  const metadata = node.metadata ?? {};
  const direct = text(metadata.imageUrl) ?? text(metadata.thumbnailUrl) ?? text(metadata.url);
  if (direct) return direct;
  if (Array.isArray(metadata.images)) {
    const first = metadata.images.find((item) => typeof item === "string");
    if (typeof first === "string") return first;
  }
  return undefined;
}

export function nodeSummary(node: KnowledgeGraphNode): string {
  const metadata = node.metadata ?? {};
  if (node.type === "KNOWLEDGE_SOURCE") {
    const rawType = text(metadata.sourceType);
    const sourceType =
      rawType === "ADMIN_CURATED"
        ? "管理员维护知识库"
        : rawType === "PACKAGED"
          ? "平台内置知识库"
          : rawType === "ADMIN_EXPORT"
            ? "管理员导出知识库"
            : "平台知识库";
    return `知识来源 · ${sourceType}`;
  }
  if (node.type === "KNOWLEDGE_DOCUMENT") {
    const chunks = number(metadata.chunkCount);
    const version = number(metadata.version);
    const labels: string[] = [];
    if (PHENOLOGY_PATTERN.test(node.label)) labels.push("物候期管理");
    if (DISEASE_PATTERN.test(node.label)) labels.push("病虫害防治");
    if (ACTION_PATTERN.test(node.label)) labels.push("农事措施");
    if (chunks !== undefined) labels.push(`${chunks} 个知识片段`);
    if (version !== undefined) labels.push(`第 ${version} 版`);
    return labels.length ? labels.join(" · ") : "标准化种植知识文档";
  }
  if (node.type === "DIAGNOSIS") {
    const risk = text(metadata.riskLevel) ?? "待评估";
    return `AI 现场诊断 · 风险 ${risk}${confidenceText(metadata.confidence)}`;
  }
  if (node.type === "EVIDENCE") {
    const modality = text(metadata.modality);
    const modalityLabel: Record<string, string> = {
      camera: "摄像头画面",
      knowledge: "知识库依据",
      historical_case: "历史相似案例",
      spatial: "地块空间上下文",
      weather: "环境气象",
    };
    const score = number(metadata.score);
    return `${modalityLabel[modality ?? ""] ?? "关联证据"}${score === undefined ? "" : ` · 匹配度 ${Math.round(Math.min(1, score) * 100)}%`}`;
  }
  return "知识图谱实体";
}

export function buildBusinessGraph(
  raw: KnowledgeGraphResponse,
  sourceLabel?: string,
): BusinessGraph {
  const versionToDocument = new Map<string, string>();
  raw.nodes
    .filter((node) => node.type === "KNOWLEDGE_VERSION")
    .forEach((node) => {
      const documentId = text(node.metadata?.documentId);
      if (documentId) versionToDocument.set(node.id, documentId);
    });

  const technicalEvidenceToDocument = new Map<string, string>();
  raw.nodes
    .filter(
      (node) =>
        node.type === "EVIDENCE" &&
        (String(node.metadata?.modality ?? "") === "knowledge" ||
          node.label.startsWith("管理员知识")),
    )
    .forEach((node) => {
      const documentId =
        text(node.metadata?.documentId) ??
        versionToDocument.get(text(node.metadata?.versionId) ?? "");
      if (documentId) technicalEvidenceToDocument.set(node.id, documentId);
    });

  const remap = (id: string) =>
    versionToDocument.get(id) ?? technicalEvidenceToDocument.get(id) ?? id;
  const visible = raw.nodes.filter(
    (node) =>
      node.type !== "KNOWLEDGE_VERSION" && !technicalEvidenceToDocument.has(node.id),
  );
  const nodeIds = new Set(visible.map((node) => node.id));

  const nodes: BusinessNode[] = visible.map((node) => ({
    id: node.id,
    type: node.type,
    label: node.label,
    category: categoryOf(node),
    summary: nodeSummary(node),
    metadata: node.metadata ?? {},
    imageUrl: imageOf(node),
    original: node,
  }));

  const seen = new Set<string>();
  const edges: BusinessEdge[] = [];
  raw.edges.forEach((edge) => {
    const source = remap(edge.source);
    const target = remap(edge.target);
    if (!nodeIds.has(source) || !nodeIds.has(target) || source === target) return;
    const key = `${source}|${target}|${edge.type}`;
    if (seen.has(key)) return;
    seen.add(key);
    edges.push({
      id: edge.id,
      source,
      target,
      type: edge.type,
      label: edgeLabel(edge.type),
    });
  });

  const sourceNode = raw.nodes.find((node) => node.type === "KNOWLEDGE_SOURCE");
  return {
    nodes,
    edges,
    summary: raw.summary,
    status: raw.status,
    sourceLabel: sourceLabel ?? sourceNode?.label ?? "全部知识库",
    raw,
  };
}

export function displayLabel(node: BusinessNode): string {
  if (node.type === "EVIDENCE") {
    if (node.label.startsWith("管理员知识")) return "知识库依据片段";
    if (node.label.startsWith("相似现场图")) return "历史相似现场图";
    if (node.label.startsWith("Camera")) return "摄像头现场画面";
    if (node.label.startsWith("GIS")) return "地块空间上下文";
    if (node.label.startsWith("Qwen")) return "AI 视觉分析";
    return node.label;
  }
  if (node.type === "DIAGNOSIS") {
    const meta = node.metadata ?? {};
    const rawDate = text(meta.createdAt) ?? text(meta.diagnosedAt) ?? text(meta.updatedAt);
    const dateMatch = rawDate?.match(/(\d{4})[-/](\d{2})[-/](\d{2})/);
    if (dateMatch) {
      return `现场诊断 · ${dateMatch[2]}/${dateMatch[3]}`;
    }
    const fieldName = text(meta.fieldName) ?? text(meta.fieldCode);
    if (fieldName) {
      return `现场诊断 · ${fieldName.slice(0, 6)}`;
    }
    const risk = text(meta.riskLevel);
    if (risk && risk !== "待评估") {
      return `现场诊断 · ${risk}`;
    }
    return "AI 现场诊断";
  }
  if (node.type === "KNOWLEDGE_SOURCE") {
    const part = node.label.split("/").pop()?.trim();
    return part ? `${part}知识库` : node.label;
  }
  if (node.type === "KNOWLEDGE_DOCUMENT") {
    if (node.label.includes("1年生")) return "1年生树周年管理";
    if (node.label.includes("3年生")) return "3年生投产树管理";
  }
  return node.label;
}

export function nodeDegree(graph: BusinessGraph, id: string): number {
  return graph.edges.filter((edge) => edge.source === id || edge.target === id).length;
}

export function neighborIds(graph: BusinessGraph, id: string): Set<string> {
  const result = new Set<string>([id]);
  graph.edges.forEach((edge) => {
    if (edge.source === id) result.add(edge.target);
    if (edge.target === id) result.add(edge.source);
  });
  return result;
}

export function businessNodeById(graph: BusinessGraph | undefined, id?: string) {
  return id ? graph?.nodes.find((node) => node.id === id) : undefined;
}

export function formatMatch(value?: number | null): string {
  if (value === undefined || value === null || !Number.isFinite(value)) return "相关依据";
  if (value < 0.15) return "相关依据";
  return `${Math.round(Math.min(0.99, Math.max(0.01, value)) * 100)}% 匹配`;
}

export function buildOntologyBusinessGraph(
  raw: {
    status?: string;
    nodes?: Array<{
      id: string;
      label: string;
      category: KnowledgeCategory;
      summary: string;
      scope?: string;
      chunkCount?: number;
      metadata?: Record<string, unknown>;
    }>;
    edges?: Array<{ id: string; source: string; target: string; label: string; scope?: string }>;
    summary?: {
      scannedChunks?: number;
      entityCount?: number;
      relationCount?: number;
      overlayEntityCount?: number;
      overlayEnrichedSystemCount?: number;
      overlayEdgeCount?: number;
    };
  },
  fallbackGraph: BusinessGraph,
): BusinessGraph {
  const nodes: BusinessNode[] = (raw.nodes ?? []).map((n) => ({
    id: n.id,
    type: n.category === "disease" ? "KNOWLEDGE_DOCUMENT" : n.category === "phenology" ? "KNOWLEDGE_DOCUMENT" : "KNOWLEDGE_DOCUMENT",
    label: n.label,
    category: n.category,
    summary: n.summary,
    metadata: {
      ...(n.metadata ?? {}),
      scope: n.scope ?? (n.metadata?.scope as string | undefined),
      chunkCount: n.chunkCount ?? (n.metadata?.chunkCount as number | undefined),
      ontologyNode: true,
    },
    original: {
      id: n.id,
      type: "KNOWLEDGE_DOCUMENT",
      label: n.label,
      metadata: n.metadata ?? {},
    },
  }));
  const edges = (raw.edges ?? []).map((e) => ({
    id: e.id,
    source: e.source,
    target: e.target,
    type: e.scope === "USER_OVERLAY" ? "USER_OVERLAY" : "ONTOLOGY",
    label: e.label,
  }));
  const overlayNodes = (raw.summary?.overlayEntityCount ?? 0) + (raw.summary?.overlayEnrichedSystemCount ?? 0);
  return {
    ...fallbackGraph,
    sourceLabel: overlayNodes > 0
      ? `脆李农艺本体（系统基座 ${raw.summary?.scannedChunks ?? 0} 条切片 + 您的个人文档叠加 ${overlayNodes} 节点）`
      : `脆李农艺本体（已扫描 ${raw.summary?.scannedChunks ?? 0} 条真实切片）`,
    nodes,
    edges,
  };
}
