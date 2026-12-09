import { useMemo } from "react";
import { Network } from "lucide-react";
import {
  CATEGORY_META,
  displayLabel,
  type BusinessGraph,
  type BusinessNode,
  type KnowledgeCategory,
} from "./knowledgeModel";

export type SubGraphSupplementalTag = {
  id: string;
  label: string;
  category: KnowledgeCategory;
  queryText: string;
};

type Props = {
  graph: BusinessGraph;
  query: string;
  centerSublabel?: string;
  documentIds?: string[];
  supplementalTags?: SubGraphSupplementalTag[];
  onSelect: (node: BusinessNode) => void;
  onSearchTag?: (tagQuery: string) => void;
};

type OrbitItem = {
  id: string;
  label: string;
  category: KnowledgeCategory;
  color: string;
  graphNode?: BusinessNode;
  queryText?: string;
};

function compactLabel(value: string, max = 7): string {
  const clean = value.replace(/^《|》$/g, "").trim();
  const chars = Array.from(clean);
  return chars.length > max ? `${chars.slice(0, max - 1).join("")}…` : clean;
}

const ORBIT_PALETTE: Record<KnowledgeCategory, { fill: string; stroke: string; text: string }> = {
  phenology: { fill: "rgba(91, 79, 168, 0.24)", stroke: "#8f83dc", text: "#dcd7fa" },
  disease: { fill: "rgba(200, 109, 59, 0.22)", stroke: "#d98252", text: "#f6c9ad" },
  action: { fill: "rgba(61, 122, 82, 0.24)", stroke: "#5fb882", text: "#b8ebd0" },
  diagnosis: { fill: "rgba(212, 155, 66, 0.22)", stroke: "#e0ae5c", text: "#f7dca8" },
  review: { fill: "rgba(91, 79, 168, 0.20)", stroke: "#8f83dc", text: "#dcd7fa" },
  source: { fill: "rgba(56, 120, 132, 0.24)", stroke: "#69b7c4", text: "#c4edf4" },
  document: { fill: "rgba(61, 122, 82, 0.20)", stroke: "#5fb882", text: "#c8ebd7" },
  evidence: { fill: "rgba(212, 155, 66, 0.20)", stroke: "#d49b42", text: "#f5d79e" },
};

export function KnowledgeSubGraph({
  graph,
  query,
  centerSublabel = "核心主题",
  documentIds = [],
  supplementalTags = [],
  onSelect,
  onSearchTag,
}: Props) {
  const { centerNode, orbitItems, edgeCount } = useMemo(() => {
    const cleanQuery = query.trim();
    const terms = cleanQuery
      .toLowerCase()
      .split(/[\s,，。；;、/]+/)
      .map((item) => item.trim())
      .filter((item) => item.length >= 2);

    const directNodes = graph.nodes.filter(
      (node) =>
        documentIds.includes(node.id) ||
        documentIds.includes(String(node.metadata.documentId ?? "")) ||
        terms.some((term) => displayLabel(node).toLowerCase().includes(term)),
    );

    const exactCenter =
      directNodes.find((n) => displayLabel(n).trim() === cleanQuery) ??
      directNodes.find((n) => terms.some((t) => displayLabel(n).toLowerCase().includes(t))) ??
      directNodes[0];

    // Gather 1-hop & 2-hop neighbors from graph
    const neighborMap = new Map<string, BusinessNode>();
    const seedIds = new Set(directNodes.map((n) => n.id));
    if (exactCenter) seedIds.add(exactCenter.id);

    const expandOnce = (sourceSet: Set<string>) => {
      const next = new Set<string>();
      for (const edge of graph.edges) {
        if (sourceSet.has(edge.source) && !sourceSet.has(edge.target)) next.add(edge.target);
        if (sourceSet.has(edge.target) && !sourceSet.has(edge.source)) next.add(edge.source);
      }
      for (const id of next) {
        const found = graph.nodes.find((n) => n.id === id);
        if (found && found.id !== exactCenter?.id) neighborMap.set(found.id, found);
      }
      return next;
    };

    const hop1 = expandOnce(seedIds);
    if (neighborMap.size < 5 && hop1.size > 0) {
      expandOnce(new Set([...seedIds, ...hop1]));
    }

    // Also include other direct nodes (excluding exactCenter)
    for (const node of directNodes) {
      if (node.id !== exactCenter?.id && !neighborMap.has(node.id)) {
        neighborMap.set(node.id, node);
      }
    }

    // Also match graph nodes referenced by supplemental tags (pests/remedies/doc titles)
    for (const tag of supplementalTags) {
      const lower = tag.label.toLowerCase();
      const matched = graph.nodes.find(
        (n) =>
          n.id !== exactCenter?.id &&
          !neighborMap.has(n.id) &&
          displayLabel(n).toLowerCase().includes(lower),
      );
      if (matched) neighborMap.set(matched.id, matched);
    }

    const items: OrbitItem[] = [];
    const seenLabels = new Set<string>([cleanQuery.toLowerCase()]);
    if (exactCenter) seenLabels.add(displayLabel(exactCenter).toLowerCase());

    for (const node of neighborMap.values()) {
      if (items.length >= 7) break;
      const lbl = displayLabel(node);
      if (seenLabels.has(lbl.toLowerCase())) continue;
      seenLabels.add(lbl.toLowerCase());
      items.push({
        id: node.id,
        label: lbl,
        category: node.category,
        color: CATEGORY_META[node.category]?.color ?? "#3D7A52",
        graphNode: node,
      });
    }

    // Fill remaining orbit slots (up to 7) with real extracted pests/remedies/docs from matched search chunks
    for (const tag of supplementalTags) {
      if (items.length >= 7) break;
      if (seenLabels.has(tag.label.toLowerCase())) continue;
      seenLabels.add(tag.label.toLowerCase());
      items.push({
        id: tag.id,
        label: tag.label,
        category: tag.category,
        color: CATEGORY_META[tag.category]?.color ?? "#3D7A52",
        queryText: tag.queryText,
      });
    }

    // Count real graph edges touched + spoke links
    const includedIds = new Set<string>(items.filter((i) => i.graphNode).map((i) => i.id));
    if (exactCenter) includedIds.add(exactCenter.id);
    const graphEdgeCount = graph.edges.filter(
      (e) => includedIds.has(e.source) && includedIds.has(e.target),
    ).length;

    return {
      centerNode: exactCenter,
      orbitItems: items,
      edgeCount: Math.max(graphEdgeCount, items.length),
    };
  }, [documentIds, graph, query, supplementalTags]);

  if (!query.trim() && orbitItems.length === 0) {
    return (
      <div className="kc-subgraph-empty">
        <Network size={20} />
        <span>当前结果暂未匹配到图谱实体</span>
      </div>
    );
  }

  const width = 460;
  const height = 276;
  const cx = width / 2;
  const cy = height / 2;
  const rx = 152;
  const ry = 98;

  const orbitPoints = orbitItems.map((item, idx) => {
    const angle = -Math.PI / 2 + (idx / Math.max(1, orbitItems.length)) * Math.PI * 2;
    return {
      item,
      x: cx + Math.cos(angle) * rx,
      y: cy + Math.sin(angle) * ry,
    };
  });

  const centerTitle = compactLabel(query.trim() || (centerNode ? displayLabel(centerNode) : "知识中心"), 6);

  return (
    <div className="kc-subgraph kc-subgraph--radial" data-entity-count={orbitItems.length + 1} data-edge-count={edgeCount}>
      <svg viewBox={`0 0 ${width} ${height}`} role="img" aria-label={`${centerTitle} 关联农艺本体子图谱`}>
        <defs>
          <radialGradient id="kcSubHubGlow" cx="50%" cy="50%" r="50%">
            <stop offset="0%" stopColor="#5fb882" stopOpacity="0.34" />
            <stop offset="68%" stopColor="#3d7a52" stopOpacity="0.10" />
            <stop offset="100%" stopColor="#3d7a52" stopOpacity="0" />
          </radialGradient>
        </defs>

        {/* Concentric orbital guide rings */}
        <circle cx={cx} cy={cy} r={62} className="kc-sub-ring" />
        <circle cx={cx} cy={cy} r={108} className="kc-sub-ring kc-sub-ring--dashed" />
        <circle cx={cx} cy={cy} r={148} className="kc-sub-ring kc-sub-ring--outer" />

        {/* Ambient glow behind hub */}
        <circle cx={cx} cy={cy} r={66} fill="url(#kcSubHubGlow)" />

        {/* Radial spoke lines */}
        {orbitPoints.map(({ item, x, y }) => {
          const palette = ORBIT_PALETTE[item.category] ?? ORBIT_PALETTE.action;
          return (
            <line
              key={`spoke-${item.id}`}
              x1={cx}
              y1={cy}
              x2={x}
              y2={y}
              stroke={palette.stroke}
              strokeOpacity="0.45"
              strokeWidth="1.4"
            />
          );
        })}

        {/* Satellite category pills */}
        {orbitPoints.map(({ item, x, y }) => {
          const palette = ORBIT_PALETTE[item.category] ?? ORBIT_PALETTE.action;
          const short = compactLabel(item.label, 6);
          const pillW = Math.max(76, Math.min(118, short.length * 14 + 24));
          const pillH = 28;
          const handleActivate = () => {
            if (item.graphNode) {
              onSelect(item.graphNode);
            } else if (item.queryText && onSearchTag) {
              onSearchTag(item.queryText);
            }
          };
          return (
            <g
              key={item.id}
              className="kc-subgraph-node kc-sub-pill-node"
              role="button"
              tabIndex={0}
              onClick={handleActivate}
              onKeyDown={(event) => {
                if (event.key === "Enter" || event.key === " ") {
                  event.preventDefault();
                  handleActivate();
                }
              }}
            >
              <title>{item.label}</title>
              <rect
                x={x - pillW / 2}
                y={y - pillH / 2}
                width={pillW}
                height={pillH}
                rx={pillH / 2}
                className="kc-sub-pill-bg"
                style={{ fill: palette.fill, stroke: palette.stroke }}
              />
              <text x={x} y={y + 4} textAnchor="middle" className="kc-sub-pill-text">
                {short}
              </text>
            </g>
          );
        })}

        {/* Center Hub Node */}
        <g
          className="kc-subgraph-node kc-sub-hub"
          role={centerNode ? "button" : undefined}
          tabIndex={centerNode ? 0 : undefined}
          onClick={() => {
            if (centerNode) onSelect(centerNode);
          }}
          onKeyDown={(event) => {
            if (centerNode && (event.key === "Enter" || event.key === " ")) {
              event.preventDefault();
              onSelect(centerNode);
            }
          }}
        >
          <title>{query.trim() || centerTitle}</title>
          <circle cx={cx} cy={cy} r={42} className="kc-sub-hub-outer" />
          <circle cx={cx} cy={cy} r={34} className="kc-sub-hub-inner" />
          <text x={cx} y={cy - 2} textAnchor="middle" className="kc-sub-hub-title">
            {centerTitle}
          </text>
          <text x={cx} y={cy + 14} textAnchor="middle" className="kc-sub-hub-sub">
            ({centerSublabel})
          </text>
        </g>
      </svg>
    </div>
  );
}
