import { Fragment, useMemo, useState } from "react";
import { Maximize2, Minus, Plus, RotateCcw } from "lucide-react";
import {
  CATEGORY_META,
  displayLabel,
  neighborIds,
  type BusinessGraph,
  type BusinessNode,
  type KnowledgeCategory,
} from "./knowledgeModel";

type Props = {
  graph: BusinessGraph;
  selectedId?: string;
  activeCategory?: KnowledgeCategory | "all";
  onSelect: (node?: BusinessNode) => void;
};

type Point = { x: number; y: number };

function hash(value: string): number {
  let result = 2166136261;
  for (let index = 0; index < value.length; index += 1) {
    result = Math.imul(result ^ value.charCodeAt(index), 16777619);
  }
  return (result >>> 0) / 4294967295;
}

function wrapLabel(value: string, size = 8): string[] {
  if (value.includes(" · ")) {
    const [head, tail] = value.split(" · ", 2);
    if (head && tail) return [head, tail.length > size ? `${tail.slice(0, size - 1)}…` : tail];
  }
  const chars = Array.from(value);
  if (chars.length <= size) return [value];
  const first = chars.slice(0, size).join("");
  const rest = chars.slice(size);
  const second = rest.length > size ? `${rest.slice(0, size - 1).join("")}…` : rest.join("");
  return [first, second];
}

function radiusOf(node: BusinessNode, degree: number, anchor: boolean): number {
  const base = node.category === "source" ? 21 : node.category === "disease" ? 18 : 16;
  return Math.min(anchor ? 30 : 25, base + Math.min(6, degree * 0.55) + (anchor ? 4 : 0));
}

function buildLayout(nodes: BusinessNode[], edges: BusinessGraph["edges"], selectedId?: string) {
  const width = 1000;
  const height = 620;
  const center = { x: width / 2, y: height / 2 };
  const nodeIds = new Set(nodes.map((node) => node.id));
  const adjacency = new Map<string, Set<string>>();
  nodes.forEach((node) => adjacency.set(node.id, new Set()));
  edges.forEach((edge) => {
    if (!nodeIds.has(edge.source) || !nodeIds.has(edge.target)) return;
    adjacency.get(edge.source)?.add(edge.target);
    adjacency.get(edge.target)?.add(edge.source);
  });
  const degree = new Map(nodes.map((node) => [node.id, adjacency.get(node.id)?.size ?? 0]));
  const anchor =
    nodes.find((node) => node.id === selectedId)?.id ??
    [...nodes].sort(
      (left, right) =>
        (degree.get(right.id) ?? 0) - (degree.get(left.id) ?? 0) ||
        left.id.localeCompare(right.id),
    )[0]?.id;
  const positions = new Map<string, Point>();
  const radii = new Map<string, number>();
  const distances = new Map<string, number>();

  if (anchor) {
    distances.set(anchor, 0);
    const queue = [anchor];
    while (queue.length) {
      const current = queue.shift()!;
      for (const next of adjacency.get(current) ?? []) {
        if (distances.has(next)) continue;
        distances.set(next, (distances.get(current) ?? 0) + 1);
        queue.push(next);
      }
    }
  }

  nodes.forEach((node) => {
    const isAnchor = node.id === anchor;
    const radius = radiusOf(node, degree.get(node.id) ?? 0, isAnchor);
    radii.set(node.id, radius);
    if (isAnchor) {
      positions.set(node.id, center);
      return;
    }
    const distance = distances.get(node.id) ?? 3;
    const angle = hash(node.id) * Math.PI * 2;
    const ring = Math.min(2.8, 0.58 + distance * 0.42);
    positions.set(node.id, {
      x: center.x + Math.cos(angle) * (width * 0.13 + width * 0.115 * ring),
      y: center.y + Math.sin(angle) * (height * 0.13 + height * 0.105 * ring),
    });
  });

  const velocities = new Map(nodes.map((node) => [node.id, { x: 0, y: 0 }]));
  for (let iteration = 0; iteration < 125; iteration += 1) {
    const forces = new Map(nodes.map((node) => [node.id, { x: 0, y: 0 }]));
    for (let leftIndex = 0; leftIndex < nodes.length; leftIndex += 1) {
      const left = nodes[leftIndex];
      const leftPoint = positions.get(left.id)!;
      for (let rightIndex = leftIndex + 1; rightIndex < nodes.length; rightIndex += 1) {
        const right = nodes[rightIndex];
        const rightPoint = positions.get(right.id)!;
        const dx = rightPoint.x - leftPoint.x;
        const dy = rightPoint.y - leftPoint.y;
        const distance = Math.max(1, Math.hypot(dx, dy));
        const minimumDistance =
          (radii.get(left.id) ?? 15) + (radii.get(right.id) ?? 15) + 34;
        const force =
          distance < minimumDistance
            ? (minimumDistance - distance) * 0.26 + 3
            : 12500 / (distance * distance);
        const fx = (dx / distance) * force;
        const fy = (dy / distance) * force;
        forces.get(left.id)!.x -= fx;
        forces.get(left.id)!.y -= fy;
        forces.get(right.id)!.x += fx;
        forces.get(right.id)!.y += fy;
      }
    }
    edges.forEach((edge) => {
      if (!nodeIds.has(edge.source) || !nodeIds.has(edge.target)) return;
      const from = positions.get(edge.source)!;
      const to = positions.get(edge.target)!;
      const dx = to.x - from.x;
      const dy = to.y - from.y;
      const distance = Math.max(1, Math.hypot(dx, dy));
      const targetDistance =
        168 + Math.abs((distances.get(edge.source) ?? 2) - (distances.get(edge.target) ?? 2)) * 12;
      const force = (distance - targetDistance) * 0.008;
      const fx = (dx / distance) * force;
      const fy = (dy / distance) * force;
      forces.get(edge.source)!.x += fx;
      forces.get(edge.source)!.y += fy;
      forces.get(edge.target)!.x -= fx;
      forces.get(edge.target)!.y -= fy;
    });
    nodes.forEach((node) => {
      if (node.id === anchor) return;
      const point = positions.get(node.id)!;
      const force = forces.get(node.id)!;
      const toCenter = {
        x: (center.x - point.x) * 0.0024,
        y: (center.y - point.y) * 0.0024,
      };
      const velocity = velocities.get(node.id)!;
      velocity.x = (velocity.x + force.x + toCenter.x) * 0.84;
      velocity.y = (velocity.y + force.y + toCenter.y) * 0.84;
      velocity.x = Math.max(-9, Math.min(9, velocity.x));
      velocity.y = Math.max(-9, Math.min(9, velocity.y));
      point.x = Math.max(
        62 + (radii.get(node.id) ?? 15),
        Math.min(width - 62 - (radii.get(node.id) ?? 15), point.x + velocity.x),
      );
      point.y = Math.max(
        78 + (radii.get(node.id) ?? 15),
        Math.min(height - 92 - (radii.get(node.id) ?? 15), point.y + velocity.y),
      );
    });
  }
  return { positions, radii, degree, anchor, width, height };
}

function edgePath(
  from: Point,
  to: Point,
  seed: string,
  fromRadius: number,
  toRadius: number,
) {
  const dx = to.x - from.x;
  const dy = to.y - from.y;
  const distance = Math.max(1, Math.hypot(dx, dy));
  const start = {
    x: from.x + (dx / distance) * fromRadius,
    y: from.y + (dy / distance) * fromRadius,
  };
  const end = {
    x: to.x - (dx / distance) * (toRadius + 3),
    y: to.y - (dy / distance) * (toRadius + 3),
  };
  const bend = (hash(seed) - 0.5) * 26;
  const control = {
    x: (start.x + end.x) / 2 - (dy / distance) * bend,
    y: (start.y + end.y) / 2 + (dx / distance) * bend,
  };
  return {
    d: `M ${start.x} ${start.y} Q ${control.x} ${control.y} ${end.x} ${end.y}`,
    label: control,
  };
}

export function KnowledgeGraphView({ graph, selectedId, activeCategory = "all", onSelect }: Props) {
  const [hidden, setHidden] = useState<Set<KnowledgeCategory>>(new Set());
  const [onlyOverlay, setOnlyOverlay] = useState(false);
  const [zoom, setZoom] = useState(1);
  const [hoveredId, setHoveredId] = useState<string>();
  const selected = graph.nodes.find((node) => node.id === selectedId);

  const hasOverlay = useMemo(
    () =>
      graph.nodes.some((n) => {
        const sc = String(n.metadata?.scope ?? "");
        return sc === "USER_OVERLAY" || sc === "SYSTEM_WITH_OVERLAY";
      }) || graph.edges.some((e) => e.type === "USER_OVERLAY"),
    [graph.nodes, graph.edges],
  );

  const visibleNodes = useMemo(() => {
    let base = graph.nodes.filter((node) => !hidden.has(node.category));
    if (onlyOverlay && hasOverlay) {
      const overlayIds = new Set(
        base
          .filter((n) => {
            const sc = String(n.metadata?.scope ?? "");
            return sc === "USER_OVERLAY" || sc === "SYSTEM_WITH_OVERLAY";
          })
          .map((n) => n.id),
      );
      graph.edges.forEach((edge) => {
        if (edge.type === "USER_OVERLAY") {
          overlayIds.add(edge.source);
          overlayIds.add(edge.target);
        }
      });
      if (overlayIds.size > 0) {
        base = base.filter((n) => overlayIds.has(n.id));
      }
    }
    if (activeCategory === "all") return base;
    const primaryIds = new Set(base.filter((n) => n.category === activeCategory).map((n) => n.id));
    if (primaryIds.size === 0) return base;
    const keepIds = new Set(primaryIds);
    graph.edges.forEach((edge) => {
      if (primaryIds.has(edge.source)) keepIds.add(edge.target);
      if (primaryIds.has(edge.target)) keepIds.add(edge.source);
    });
    return base.filter((n) => keepIds.has(n.id));
  }, [graph.nodes, graph.edges, hidden, activeCategory, onlyOverlay, hasOverlay]);
  const visibleIds = useMemo(() => new Set(visibleNodes.map((node) => node.id)), [visibleNodes]);
  const visibleEdges = useMemo(
    () =>
      graph.edges.filter(
        (edge) => visibleIds.has(edge.source) && visibleIds.has(edge.target),
      ),
    [graph.edges, visibleIds],
  );
  const layout = useMemo(
    () => buildLayout(visibleNodes, visibleEdges, selectedId),
    [visibleNodes, visibleEdges, selectedId],
  );
  const related = selected ? neighborIds(graph, selected.id) : undefined;
  const selectedEdges = selected
    ? visibleEdges.filter(
        (edge) => edge.source === selected.id || edge.target === selected.id,
      )
    : [];

  const toggleCategory = (category: KnowledgeCategory) => {
    setHidden((previous) => {
      const next = new Set(previous);
      if (next.has(category)) next.delete(category);
      else next.add(category);
      return next;
    });
  };

  return (
    <div className="kc-graph-view">
      {visibleNodes.length === 0 ? (
        <div className="kc-graph-empty">
          <strong>当前主题下暂无知识实体</strong>
          <span>切换主题或恢复全部图例后查看完整知识关系。</span>
        </div>
      ) : (
        <svg
          viewBox={`0 0 ${layout.width} ${layout.height}`}
          className="kc-graph-svg"
          role="img"
          aria-label="脆李知识图谱"
        >
          <defs>
            <marker
              id="kc-arrow"
              markerWidth="8"
              markerHeight="8"
              refX="7"
              refY="4"
              orient="auto"
            >
              <path d="M0,0 L8,4 L0,8 z" fill="#C8C3B8" />
            </marker>
            <marker
              id="kc-arrow-active"
              markerWidth="8"
              markerHeight="8"
              refX="7"
              refY="4"
              orient="auto"
            >
              <path d="M0,0 L8,4 L0,8 z" fill="#3D7A52" />
            </marker>
            <marker
              id="kc-arrow-overlay"
              markerWidth="8"
              markerHeight="8"
              refX="7"
              refY="4"
              orient="auto"
            >
              <path d="M0,0 L8,4 L0,8 z" fill="#5B4FA8" />
            </marker>
          </defs>
          {/* Subtle Concentric Botanical Guide Rings */}
          <g className="kc-graph-rings" aria-hidden="true">
            {[110, 200, 290].map((r) => (
              <circle
                key={r}
                cx={layout.width / 2}
                cy={layout.height / 2}
                r={r}
                fill="none"
                stroke="#E6E2D8"
                strokeWidth="1"
                strokeDasharray={r === 200 ? "4 5" : undefined}
                opacity="0.72"
              />
            ))}
          </g>
          <g
            transform={`translate(${(layout.width * (1 - zoom)) / 2} ${
              (layout.height * (1 - zoom)) / 2
            }) scale(${zoom})`}
          >
            {visibleEdges.map((edge) => {
              const from = layout.positions.get(edge.source);
              const to = layout.positions.get(edge.target);
              if (!from || !to) return null;
              const active = selectedEdges.some((item) => item.id === edge.id);
              const isOverlayEdge = edge.type === "USER_OVERLAY";
              const dimmed = Boolean(selected && !active);
              const path = edgePath(
                from,
                to,
                edge.id,
                layout.radii.get(edge.source) ?? 15,
                layout.radii.get(edge.target) ?? 15,
              );
              return (
                <g key={edge.id} className={dimmed ? "is-dimmed" : ""}>
                  <path
                    d={path.d}
                    className={active ? "kc-graph-edge is-active" : "kc-graph-edge"}
                    style={
                      isOverlayEdge
                        ? {
                            stroke: "#5B4FA8",
                            strokeDasharray: "4 3",
                            strokeWidth: active ? 2.2 : 1.5,
                          }
                        : undefined
                    }
                    markerEnd={`url(#${isOverlayEdge ? "kc-arrow-overlay" : active ? "kc-arrow-active" : "kc-arrow"})`}
                  />
                  {(active ||
                    Boolean(
                      hoveredId &&
                        (edge.source === hoveredId || edge.target === hoveredId),
                    )) && (
                    <text
                      x={path.label.x}
                      y={path.label.y - 3}
                      className="kc-graph-edge-label"
                      style={isOverlayEdge ? { fill: "#473C8B", fontWeight: 650 } : undefined}
                    >
                      {edge.label}
                    </text>
                  )}
                </g>
              );
            })}
            {visibleNodes.map((node) => {
              const point = layout.positions.get(node.id);
              if (!point) return null;
              const category = CATEGORY_META[node.category];
              const radius = layout.radii.get(node.id) ?? 15;
              const isSelected = node.id === selectedId;
              const isRelated = !selected || related?.has(node.id);
              const scope = String(node.metadata?.scope ?? "SYSTEM");
              const isUserOverlay = scope === "USER_OVERLAY";
              const isSystemWithOverlay = scope === "SYSTEM_WITH_OVERLAY";
              const label = displayLabel(node);
              const lines = wrapLabel(label);
              const scopeLabel = isUserOverlay
                ? "我的文档叠加实体（仅本人可见）"
                : isSystemWithOverlay
                  ? "系统农艺基座 + 个人文档补充"
                  : "系统农艺基座（只读）";
              return (
                <Fragment key={node.id}>
                  <g
                    className={`kc-graph-node${isSelected ? " is-selected" : ""}${
                      isRelated ? "" : " is-dimmed"
                    }`}
                    role="button"
                    tabIndex={0}
                    onClick={() => onSelect(node)}
                    onMouseEnter={() => setHoveredId(node.id)}
                    onMouseLeave={() => setHoveredId(undefined)}
                    onKeyDown={(event) => {
                      if (event.key === "Enter" || event.key === " ") onSelect(node);
                    }}
                  >
                    <title>{`${label} · ${scopeLabel} · ${node.summary}`}</title>
                    {isSelected && (
                      <circle
                        cx={point.x}
                        cy={point.y}
                        r={radius + 9}
                        fill={isUserOverlay ? "#5B4FA8" : category.color}
                        opacity="0.18"
                        className="kc-graph-node__halo"
                      />
                    )}
                    {(isUserOverlay || isSystemWithOverlay) && (
                      <circle
                        cx={point.x}
                        cy={point.y}
                        r={radius + 4.5}
                        fill="none"
                        stroke="#5B4FA8"
                        strokeWidth={1.8}
                        strokeDasharray={isUserOverlay ? "4 2.5" : undefined}
                        opacity={0.92}
                      />
                    )}
                    <circle
                      cx={point.x}
                      cy={point.y}
                      r={radius}
                      fill={isUserOverlay ? "#5B4FA8" : category.color}
                      stroke={isSelected ? "#D49B42" : "#FCFBF8"}
                      strokeWidth={isSelected ? 3 : 2}
                    />
                    <circle
                      cx={point.x}
                      cy={point.y}
                      r={Math.max(4, radius * 0.28)}
                      fill="#FCFBF8"
                      opacity="0.92"
                    />
                    <text
                      x={point.x}
                      y={point.y + radius + 16}
                      textAnchor="middle"
                      className="kc-graph-node__label"
                      style={isUserOverlay ? { fill: "#473C8B", fontWeight: 650 } : undefined}
                    >
                      {lines.map((line, index) => (
                        <tspan key={line + index} x={point.x} dy={index === 0 ? 0 : 13}>
                          {line}
                        </tspan>
                      ))}
                    </text>
                  </g>
                </Fragment>
              );
            })}
          </g>
        </svg>
      )}

      <div className="kc-graph-legend" aria-label="图谱图例">
        {(Object.keys(CATEGORY_META) as KnowledgeCategory[]).map((category) => {
          const meta = CATEGORY_META[category];
          const enabled = !hidden.has(category) && (activeCategory === "all" || activeCategory === category);
          return (
            <button
              key={category}
              type="button"
              className={enabled ? "kc-legend-item is-enabled" : "kc-legend-item"}
              onClick={() => toggleCategory(category)}
              title={`显示/隐藏${meta.label}`}
            >
              <i style={{ background: meta.color }} />
              {meta.label}
            </button>
          );
        })}
        {hasOverlay && (
          <>
            <span
              className="kc-legend-item is-enabled"
              style={{ borderColor: "#CEC7EB", color: "#473C8B", background: "#F2F0FA", cursor: "default" }}
              title="黛青紫外环/虚线边表示仅您本人可见的个人农事文档叠加层（系统基座只读不变）"
            >
              <i style={{ background: "#5B4FA8" }} />
              个人叠加（虚线边）
            </span>
            <button
              type="button"
              className={onlyOverlay ? "kc-legend-item is-enabled" : "kc-legend-item"}
              style={
                onlyOverlay
                  ? { background: "#5B4FA8", color: "#FCFBF8", borderColor: "#5B4FA8", fontWeight: 600 }
                  : { borderColor: "#CEC7EB", color: "#5B4FA8" }
              }
              onClick={() => setOnlyOverlay((v) => !v)}
              title="一键只看个人文档叠加的新增节点、被补充节点与增量关系"
            >
              {onlyOverlay ? "✓ 仅看我的叠加增量" : "仅看我的叠加增量"}
            </button>
          </>
        )}
      </div>

      <div className="kc-graph-controls">
        <button type="button" aria-label="缩小图谱" onClick={() => setZoom((value) => Math.max(0.7, Number((value - 0.12).toFixed(2))))}>
          <Minus size={15} />
        </button>
        <button type="button" aria-label="放大图谱" onClick={() => setZoom((value) => Math.min(1.45, Number((value + 0.12).toFixed(2))))}>
          <Plus size={15} />
        </button>
        <button type="button" aria-label="适配图谱" onClick={() => setZoom(1)}>
          <Maximize2 size={15} />
        </button>
        <button
          type="button"
          aria-label="重置图谱"
          onClick={() => {
            setHidden(new Set());
            setOnlyOverlay(false);
            setZoom(1);
            onSelect(undefined);
          }}
        >
          <RotateCcw size={14} />
        </button>
      </div>

      {selected && (
        <div className="kc-graph-selection-pill">
          <i style={{ background: CATEGORY_META[selected.category].color }} />
          {displayLabel(selected)}
        </div>
      )}
    </div>
  );
}
