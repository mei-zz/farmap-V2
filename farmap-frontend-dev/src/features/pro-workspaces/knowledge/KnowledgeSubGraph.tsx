import { useMemo } from "react";
import { Network } from "lucide-react";
import {
  CATEGORY_META,
  displayLabel,
  type BusinessGraph,
  type BusinessNode,
} from "./knowledgeModel";

type Props = {
  graph: BusinessGraph;
  query: string;
  documentIds?: string[];
  onSelect: (node: BusinessNode) => void;
};

function compactLabel(value: string): string {
  const chars = Array.from(value);
  return chars.length > 10 ? `${chars.slice(0, 9).join("")}…` : value;
}

export function KnowledgeSubGraph({ graph, query, documentIds = [], onSelect }: Props) {
  const selected = useMemo(() => {
    const terms = query
      .toLowerCase()
      .split(/[\s,，。；;、/]+/)
      .map((item) => item.trim())
      .filter((item) => item.length >= 2);
    const direct = graph.nodes.filter(
      (node) =>
        documentIds.includes(node.id) ||
        documentIds.includes(String(node.metadata.documentId ?? "")) ||
        terms.some((term) => displayLabel(node).toLowerCase().includes(term)),
    );
    const seeds = direct.length
      ? direct
      : [...graph.nodes]
          .sort(
            (left, right) =>
              graph.edges.filter((edge) => edge.source === right.id || edge.target === right.id).length -
              graph.edges.filter((edge) => edge.source === left.id || edge.target === left.id).length,
          )
          .slice(0, 5);
    const ids = new Set(seeds.map((node) => node.id));
    seeds.forEach((node) => {
      graph.edges.forEach((edge) => {
        if (edge.source === node.id) ids.add(edge.target);
        if (edge.target === node.id) ids.add(edge.source);
      });
    });
    return graph.nodes.filter((node) => ids.has(node.id)).slice(0, 10);
  }, [documentIds, graph, query]);

  const points = useMemo(() => {
    const width = 520;
    const height = 238;
    const center = { x: width / 2, y: height / 2 };
    if (selected.length === 1) return new Map([[selected[0].id, center]]);
    const radius = selected.length <= 6 ? 82 : 104;
    return new Map(
      selected.map((node, index) => {
        const angle = -Math.PI / 2 + (index / selected.length) * Math.PI * 2;
        return [
          node.id,
          {
            x: center.x + Math.cos(angle) * radius,
            y: center.y + Math.sin(angle) * radius * 0.72,
          },
        ];
      }),
    );
  }, [selected]);

  if (!selected.length) {
    return (
      <div className="kc-subgraph-empty">
        <Network size={20} />
        <span>当前结果暂未匹配到图谱实体</span>
      </div>
    );
  }

  return (
    <div className="kc-subgraph">
      <svg viewBox="0 0 520 238" role="img" aria-label="检索结果关联知识子图谱">
        {graph.edges.map((edge) => {
          const from = points.get(edge.source);
          const to = points.get(edge.target);
          if (!from || !to) return null;
          return (
            <line
              key={`${edge.id}-line`}
              x1={from.x}
              y1={from.y}
              x2={to.x}
              y2={to.y}
              className="kc-subgraph-edge"
            />
          );
        })}
        {selected.map((node) => {
          const point = points.get(node.id);
          if (!point) return null;
          const meta = CATEGORY_META[node.category];
          return (
            <g
              key={node.id}
              className="kc-subgraph-node"
              role="button"
              tabIndex={0}
              onClick={() => onSelect(node)}
              onKeyDown={(event) => {
                if (event.key === "Enter" || event.key === " ") onSelect(node);
              }}
            >
              <title>{displayLabel(node)}</title>
              <circle cx={point.x} cy={point.y} r="13" fill={meta.color} stroke="#fff" strokeWidth="2" />
              <circle cx={point.x} cy={point.y} r="4" fill="#fff" opacity="0.9" />
              <text x={point.x} y={point.y + 28} textAnchor="middle" className="kc-subgraph-label">
                {compactLabel(displayLabel(node))}
              </text>
            </g>
          );
        })}
      </svg>
    </div>
  );
}
