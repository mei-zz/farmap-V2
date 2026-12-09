import { useMemo, useState } from "react";
import { ArrowUpRight, BookOpen, Network, Sparkles } from "lucide-react";
import type { AgentUiBlock } from "../uiBlocks";
import { MEDIA_FALLBACK_SVG, sanitizeMediaText } from "../documentUploadService";

export type OntologyGraphMedia = {
  mediaId?: string;
  docTitle?: string;
  pageNum?: number;
  mediaType?: string;
  caption?: string;
  captionText?: string;
  detailedDescription?: string;
  imageUrl?: string;
};

export type OntologyGraphNode = {
  id: string;
  label: string;
  category: string;
  summary?: string;
  chunkCount?: number;
  excerpt?: string;
  sourceDocuments?: string[];
  matched?: boolean;
  scope?: "SYSTEM" | "USER_OVERLAY" | "SYSTEM_WITH_OVERLAY" | string;
  overlaySourceDocuments?: string[];
  overlayExcerpt?: string;
  overlayMedia?: OntologyGraphMedia[];
};

export type OntologyGraphEdge = {
  id: string;
  source: string;
  target: string;
  label?: string;
  weight?: number;
  scope?: "SYSTEM" | "USER_OVERLAY" | string;
};

export type OntologyGraphData = {
  queryEntity?: string;
  nodes: OntologyGraphNode[];
  edges: OntologyGraphEdge[];
};

const CATEGORY_META: Record<string, { label: string; color: string; bg: string }> = {
  PHENOLOGY: { label: "物候期", color: "#15803d", bg: "#dcfce7" },
  PEST: { label: "病虫害", color: "#dc2626", bg: "#fee2e2" },
  DISEASE: { label: "病虫害", color: "#dc2626", bg: "#fee2e2" },
  ACTION: { label: "农事措施", color: "#0284c7", bg: "#e0f2fe" },
  OPERATION: { label: "农事措施", color: "#0284c7", bg: "#e0f2fe" },
  MEASURE: { label: "农事措施", color: "#0284c7", bg: "#e0f2fe" },
  SOURCE: { label: "肥药与标准", color: "#b45309", bg: "#fef3c7" },
  INPUT: { label: "肥药投入品", color: "#b45309", bg: "#fef3c7" },
  CHEMICAL: { label: "肥药投入品", color: "#b45309", bg: "#fef3c7" },
};

function categoryStyle(category?: string) {
  const key = (category ?? "").toUpperCase();
  return CATEGORY_META[key] ?? { label: category || "农艺实体", color: "#176b4d", bg: "#e6f5ee" };
}

function shortLabel(value: string): string {
  const chars = Array.from(value);
  return chars.length > 8 ? `${chars.slice(0, 7).join("")}…` : value;
}

type Props = {
  block: AgentUiBlock;
  onPrompt: (message: string) => void;
  onOpenDetail?: (route: string) => void;
};

export function AgronomyOntologyGraphCard({ block, onPrompt, onOpenDetail }: Props) {
  const graph = block.data?.ontologyGraph;
  const rawNodes = useMemo(() => graph?.nodes ?? [], [graph?.nodes]);
  const rawEdges = useMemo(() => graph?.edges ?? [], [graph?.edges]);
  const [onlyOverlay, setOnlyOverlay] = useState(false);

  const hasOverlay = useMemo(
    () =>
      rawNodes.some((n) => n.scope === "USER_OVERLAY" || n.scope === "SYSTEM_WITH_OVERLAY") ||
      rawEdges.some((e) => e.scope === "USER_OVERLAY"),
    [rawNodes, rawEdges],
  );

  const nodes = useMemo(() => {
    if (!onlyOverlay || !hasOverlay) return rawNodes;
    const keep = new Set(
      rawNodes
        .filter((n) => n.scope === "USER_OVERLAY" || n.scope === "SYSTEM_WITH_OVERLAY")
        .map((n) => n.id),
    );
    rawEdges.forEach((e) => {
      if (e.scope === "USER_OVERLAY") {
        keep.add(e.source);
        keep.add(e.target);
      }
    });
    const filtered = rawNodes.filter((n) => keep.has(n.id));
    return filtered.length > 0 ? filtered : rawNodes;
  }, [rawNodes, rawEdges, onlyOverlay, hasOverlay]);

  const edges = useMemo(() => {
    const ids = new Set(nodes.map((n) => n.id));
    return rawEdges.filter((e) => ids.has(e.source) && ids.has(e.target));
  }, [rawEdges, nodes]);

  const initialSelected = useMemo(() => {
    const matched = nodes.find((n) => n.matched);
    return (matched ?? nodes[0])?.id;
  }, [nodes]);
  const [selectedId, setSelectedId] = useState<string | undefined>(initialSelected);

  const selectedNode = useMemo(
    () => nodes.find((n) => n.id === selectedId) ?? nodes[0],
    [nodes, selectedId],
  );

  // Concentric layout: primary matched node(s) in center, neighbor nodes around outer ring
  const layout = useMemo(() => {
    const width = 620;
    const height = 290;
    const cx = width / 2;
    const cy = height / 2;
    const map = new Map<string, { x: number; y: number }>();
    if (!nodes.length) return map;
    if (nodes.length === 1) {
      map.set(nodes[0].id, { x: cx, y: cy });
      return map;
    }

    const primary = nodes.filter((n) => n.matched).slice(0, 2);
    const centers = primary.length > 0 && primary.length < nodes.length ? primary : [nodes[0]];
    const centerIds = new Set(centers.map((n) => n.id));
    const ring = nodes.filter((n) => !centerIds.has(n.id));

    if (centers.length === 1) {
      map.set(centers[0].id, { x: cx, y: cy });
    } else {
      map.set(centers[0].id, { x: cx - 72, y: cy });
      map.set(centers[1].id, { x: cx + 72, y: cy });
    }

    const rx = ring.length <= 6 ? 205 : 235;
    const ry = ring.length <= 6 ? 102 : 114;
    ring.forEach((node, index) => {
      const angle = -Math.PI / 2 + (index / Math.max(1, ring.length)) * Math.PI * 2;
      map.set(node.id, {
        x: cx + Math.cos(angle) * rx,
        y: cy + Math.sin(angle) * ry,
      });
    });
    return map;
  }, [nodes]);

  const incidentEdges = useMemo(() => {
    if (!selectedNode) return [];
    const byId = new Map(nodes.map((n) => [n.id, n]));
    return edges
      .filter((e) => e.source === selectedNode.id || e.target === selectedNode.id)
      .map((e) => ({
        ...e,
        fromLabel: byId.get(e.source)?.label ?? e.source,
        toLabel: byId.get(e.target)?.label ?? e.target,
      }));
  }, [edges, nodes, selectedNode]);

  if (!nodes.length) {
    return (
      <div className="farmap-ontology-card__empty">
        <Network size={18} aria-hidden="true" />
        <span>当前未匹配到知识图谱实体，可前往知识中心浏览完整图谱。</span>
      </div>
    );
  }

  const activeCategory = categoryStyle(selectedNode?.category);

  return (
    <section className="farmap-ontology-card" aria-label={block.title}>
      <div className="farmap-ontology-card__legend" aria-label="实体类型图例">
        {[
          { key: "PHENOLOGY", label: "物候期", color: "#15803d" },
          { key: "PEST", label: "病虫害", color: "#dc2626" },
          { key: "OPERATION", label: "农事措施", color: "#0284c7" },
          { key: "INPUT", label: "肥药投入品", color: "#b45309" },
          { key: "USER_OVERLAY", label: "个人文档叠加", color: "#7c3aed" },
        ].map((item) => (
          <span key={item.key}>
            <i style={{ background: item.color }} aria-hidden="true" />
            {item.label}
          </span>
        ))}
        <small>{nodes.length} 节点 · {edges.length} 关系</small>
        {hasOverlay && (
          <button
            type="button"
            onClick={() => setOnlyOverlay((v) => !v)}
            style={{
              marginLeft: "auto",
              fontSize: 11,
              padding: "2px 8px",
              borderRadius: 999,
              border: "1px solid #c4b5fd",
              background: onlyOverlay ? "#7c3aed" : "#f5f3ff",
              color: onlyOverlay ? "#ffffff" : "#6d28d9",
              cursor: "pointer",
              fontWeight: 600,
            }}
          >
            {onlyOverlay ? "✓ 仅看我的叠加增量" : "仅看我的叠加增量"}
          </button>
        )}
      </div>

      <div className="farmap-ontology-card__canvas">
        <svg viewBox="0 0 620 290" role="img" aria-label="交互式农艺本体知识图谱">
          <defs>
            <marker id="fm-onto-arrow" viewBox="0 0 10 10" refX="22" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
              <path d="M 0 1 L 10 5 L 0 9 z" fill="#8fb5a2" />
            </marker>
            <marker id="fm-onto-arrow-active" viewBox="0 0 10 10" refX="22" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
              <path d="M 0 1 L 10 5 L 0 9 z" fill="#176b4d" />
            </marker>
          </defs>
          {edges.map((edge) => {
            const from = layout.get(edge.source);
            const to = layout.get(edge.target);
            if (!from || !to) return null;
            const active = selectedNode && (edge.source === selectedNode.id || edge.target === selectedNode.id);
            const mx = (from.x + to.x) / 2;
            const my = (from.y + to.y) / 2;
            return (
              <g key={edge.id} className={`farmap-ontology-card__edge${active ? " is-active" : ""}`}>
                <line
                  x1={from.x}
                  y1={from.y}
                  x2={to.x}
                  y2={to.y}
                  strokeDasharray={edge.scope === "USER_OVERLAY" ? "5 3" : undefined}
                  markerEnd={active ? "url(#fm-onto-arrow-active)" : "url(#fm-onto-arrow)"}
                />
                {edge.label && active && (
                  <g transform={`translate(${mx}, ${my})`}>
                    <rect x="-24" y="-9" width="48" height="17" rx="8" className="farmap-ontology-card__edge-pill" />
                    <text y="3" textAnchor="middle" className="farmap-ontology-card__edge-label">
                      {edge.label}
                    </text>
                  </g>
                )}
              </g>
            );
          })}

          {nodes.map((node) => {
            const pt = layout.get(node.id);
            if (!pt) return null;
            const style = categoryStyle(node.category);
            const isSelected = selectedNode?.id === node.id;
            const isConnected = selectedNode
              ? isSelected || edges.some((e) => (e.source === selectedNode.id && e.target === node.id) || (e.target === selectedNode.id && e.source === node.id))
              : true;
            return (
              <g
                key={node.id}
                className={`farmap-ontology-card__node${isSelected ? " is-selected" : ""}${isConnected ? "" : " is-dimmed"}`}
                role="button"
                tabIndex={0}
                aria-label={`${node.label}（${style.label}），点击查看详情`}
                onClick={() => setSelectedId(node.id)}
                onKeyDown={(e) => {
                  if (e.key === "Enter" || e.key === " ") {
                    e.preventDefault();
                    setSelectedId(node.id);
                  }
                }}
              >
                <title>{node.label} · {style.label}</title>
                {isSelected && <circle cx={pt.x} cy={pt.y} r="22" fill={style.color} opacity="0.16" />}
                {(node.scope === "USER_OVERLAY" || node.scope === "SYSTEM_WITH_OVERLAY") && (
                  <circle
                    cx={pt.x}
                    cy={pt.y}
                    r={isSelected ? 20 : 18}
                    fill="none"
                    stroke="#7c3aed"
                    strokeWidth={1.8}
                    strokeDasharray={node.scope === "USER_OVERLAY" ? "4 2" : undefined}
                  />
                )}
                <circle
                  cx={pt.x}
                  cy={pt.y}
                  r={isSelected ? 16 : node.matched ? 15 : 13}
                  fill={node.scope === "USER_OVERLAY" ? "#7c3aed" : style.color}
                  stroke="#ffffff"
                  strokeWidth={isSelected ? 2.5 : 2}
                />
                <circle cx={pt.x} cy={pt.y} r="4" fill="#ffffff" opacity="0.92" />
                <text x={pt.x} y={pt.y + 29} textAnchor="middle" className="farmap-ontology-card__node-label">
                  {shortLabel(node.label)}
                </text>
              </g>
            );
          })}
        </svg>
      </div>

      {selectedNode && (
        <div className="farmap-ontology-card__inspector">
          <div className="farmap-ontology-card__inspector-head">
            <div className="farmap-ontology-card__inspector-title">
              <strong>{selectedNode.label}</strong>
              <span style={{ background: activeCategory.bg, color: activeCategory.color }}>{activeCategory.label}</span>
              {selectedNode.scope === "USER_OVERLAY" && (
                <span style={{ background: "#f3e8ff", color: "#6d28d9" }}>个人文档新增</span>
              )}
              {selectedNode.scope === "SYSTEM_WITH_OVERLAY" && (
                <span style={{ background: "#ede9fe", color: "#5b21b6" }}>系统基座 + 个人补充</span>
              )}
              {selectedNode.chunkCount ? <small>关联 {selectedNode.chunkCount} 条知识切片</small> : null}
            </div>
            <div className="farmap-ontology-card__inspector-actions">
              <button
                type="button"
                onClick={() => onPrompt(`请结合知识图谱详细说明「${selectedNode.label}」的防治要点、适用农事措施与合规注意事项。`)}
              >
                <Sparkles size={12} aria-hidden="true" />
                深入追问
              </button>
              {onOpenDetail && (
                <button type="button" onClick={() => onOpenDetail("/knowledge")}>
                  知识图谱大图 <ArrowUpRight size={12} aria-hidden="true" />
                </button>
              )}
            </div>
          </div>

          {selectedNode.summary && <p className="farmap-ontology-card__summary">{selectedNode.summary}</p>}
          {selectedNode.excerpt && (
            <blockquote className="farmap-ontology-card__excerpt">
              <BookOpen size={12} aria-hidden="true" />
              <span>{selectedNode.excerpt}</span>
            </blockquote>
          )}

          {incidentEdges.length > 0 && (
            <div className="farmap-ontology-card__rels">
              {incidentEdges.slice(0, 6).map((rel) => (
                <button
                  key={rel.id}
                  type="button"
                  onClick={() => setSelectedId(rel.source === selectedNode.id ? rel.target : rel.source)}
                >
                  <span>{rel.fromLabel}</span>
                  <em>{rel.label || "关联"}</em>
                  <span>{rel.toLabel}</span>
                </button>
              ))}
            </div>
          )}

          {selectedNode.sourceDocuments && selectedNode.sourceDocuments.length > 0 && (
            <div className="farmap-ontology-card__docs">
              系统基座文档：{selectedNode.sourceDocuments.join(" · ")}
            </div>
          )}
          {selectedNode.overlaySourceDocuments && selectedNode.overlaySourceDocuments.length > 0 && (
            <div className="farmap-ontology-card__docs" style={{ color: "#6d28d9" }}>
              我的叠加文档：{selectedNode.overlaySourceDocuments.join(" · ")}
            </div>
          )}
          {selectedNode.overlayMedia && selectedNode.overlayMedia.length > 0 && (
            <div style={{ display: "flex", gap: 8, flexWrap: "wrap", marginTop: 8 }}>
              {selectedNode.overlayMedia.slice(0, 3).map((m, idx) => {
                const cleanCaption = sanitizeMediaText(m.caption || m.captionText, m.docTitle);
                return (
                <div
                  key={m.mediaId || `om-${idx}`}
                  style={{
                    display: "flex",
                    alignItems: "center",
                    gap: 6,
                    padding: "4px 8px",
                    borderRadius: 8,
                    border: "1px solid #ddd6fe",
                    background: "#faf5ff",
                    fontSize: 11,
                    color: "#4c1d95",
                  }}
                >
                  {m.imageUrl && (
                    <img
                      src={m.imageUrl}
                      alt={cleanCaption || "文档配图"}
                      onError={(e) => {
                        if (e.currentTarget.src !== MEDIA_FALLBACK_SVG) {
                          e.currentTarget.src = MEDIA_FALLBACK_SVG;
                        }
                      }}
                      style={{ width: 32, height: 24, objectFit: "cover", borderRadius: 4 }}
                    />
                  )}
                  <span>
                    {m.docTitle ? `《${m.docTitle}》` : "我的文档"}
                    {m.pageNum ? ` · P${m.pageNum}` : ""}
                    {cleanCaption ? ` · ${cleanCaption}` : ""}
                  </span>
                </div>
                );
              })}
            </div>
          )}
        </div>
      )}
    </section>
  );
}
