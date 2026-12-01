import { useEffect, useMemo, useState } from "react";
import { CircleAlert, Clock3, CloudSun, GitBranch, Leaf, ListChecks, ShieldAlert } from "lucide-react";
import type { AgentUiBlock, DraftTaskPayload } from "../uiBlocks";

export type ChecklistPriority = "urgent" | "routine" | "preventive";

export type ChecklistGateKind = "weather" | "phenology" | "delay" | "dependency" | "custom";

export type ChecklistGate = {
  type?: string;
  label?: string;
  condition?: string;
};

export type ChecklistItem = {
  id: string;
  title: string;
  detail?: string;
  priority: ChecklistPriority;
  prerequisites?: string[];
  scheduledFor?: string;
  draftTask?: DraftTaskPayload;
  /** 可选 DAG 节点键 */
  nodeKey?: string;
  /** 可选前置依赖节点键列表 */
  dependsOnKeys?: string[];
  /** 可选最小间隔天数 */
  minDelayDays?: number;
  /** 可选门控约束（如气象门控、物候门控） */
  gates?: Array<string | ChecklistGate>;
};

export type ActionChecklistData = {
  items: ChecklistItem[];
  note?: string;
};

const emptyItems: ChecklistItem[] = [];
const priorityLabels: Record<ChecklistPriority, string> = { urgent: "紧急", routine: "常规", preventive: "预防" };

type NormalizedGatePill = {
  kind: ChecklistGateKind;
  text: string;
};

type ChecklistStageGroup = {
  stageIndex: number;
  items: ChecklistItem[];
};

type Props = {
  block: AgentUiBlock;
  onDraftTask?: (payload: DraftTaskPayload) => void;
  onDraftBatch?: (payload: DraftTaskPayload[]) => void;
};

function normalizeGateKind(rawType?: string, rawText?: string): ChecklistGateKind {
  const probe = `${rawType ?? ""} ${rawText ?? ""}`.toLowerCase();
  if (probe.includes("weather") || probe.includes("meteo") || probe.includes("rain") || probe.includes("wind") || probe.includes("气象") || probe.includes("天气") || probe.includes("降雨") || probe.includes("风速")) {
    return "weather";
  }
  if (probe.includes("phenology") || probe.includes("growth") || probe.includes("stage") || probe.includes("物候") || probe.includes("生育期") || probe.includes("花期") || probe.includes("萌芽")) {
    return "phenology";
  }
  if (probe.includes("delay") || probe.includes("interval") || probe.includes("间隔") || probe.includes("安全期")) {
    return "delay";
  }
  if (probe.includes("depend") || probe.includes("prereq") || probe.includes("前置")) {
    return "dependency";
  }
  return "custom";
}

function defaultGateLabel(kind: ChecklistGateKind): string {
  if (kind === "weather") return "气象门控";
  if (kind === "phenology") return "物候门控";
  if (kind === "delay") return "间隔门控";
  if (kind === "dependency") return "前置门控";
  return "执行门控";
}

function normalizeGatePill(gate: string | ChecklistGate): NormalizedGatePill | null {
  if (typeof gate === "string") {
    const trimmed = gate.trim();
    if (!trimmed) return null;
    const kind = normalizeGateKind(trimmed, trimmed);
    const upper = trimmed.toUpperCase();
    const text = upper === "WEATHER" || upper === "PHENOLOGY" || upper === "DELAY" || upper === "DEPENDENCY"
      ? defaultGateLabel(kind)
      : trimmed;
    return { kind, text };
  }
  const label = gate.label?.trim();
  const condition = gate.condition?.trim();
  const kind = normalizeGateKind(gate.type, `${label ?? ""} ${condition ?? ""}`);
  const base = label || defaultGateLabel(kind);
  const text = condition && !base.includes(condition) ? `${base}：${condition}` : base;
  return { kind, text };
}

function resolveDependencyGraph(items: ChecklistItem[]) {
  const byId = new Map<string, ChecklistItem>();
  const byNodeKey = new Map<string, ChecklistItem>();
  const byTitle = new Map<string, ChecklistItem>();

  for (const item of items) {
    byId.set(item.id, item);
    if (item.nodeKey?.trim()) byNodeKey.set(item.nodeKey.trim(), item);
    const normalizedTitle = item.title.trim();
    if (normalizedTitle) byTitle.set(normalizedTitle, item);
  }

  const resolveRef = (ref: string, selfId: string): ChecklistItem | undefined => {
    const trimmed = ref.trim();
    if (!trimmed) return undefined;
    const exact = byNodeKey.get(trimmed) ?? byId.get(trimmed) ?? byTitle.get(trimmed);
    if (exact && exact.id !== selfId) return exact;
    for (const candidate of items) {
      if (candidate.id === selfId) continue;
      const title = candidate.title.trim();
      if (title && trimmed.startsWith(title)) return candidate;
    }
    return undefined;
  };

  const parentIdsById = new Map<string, string[]>();
  const childIdsById = new Map<string, string[]>();
  for (const item of items) {
    parentIdsById.set(item.id, []);
    childIdsById.set(item.id, []);
  }

  for (const item of items) {
    const parents = new Set<string>();
    for (const depKey of item.dependsOnKeys ?? []) {
      const target = resolveRef(depKey, item.id);
      if (target) parents.add(target.id);
    }
    for (const prereq of item.prerequisites ?? []) {
      const target = resolveRef(prereq, item.id);
      if (target) parents.add(target.id);
    }
    const parentList = [...parents];
    parentIdsById.set(item.id, parentList);
    for (const pid of parentList) {
      childIdsById.get(pid)?.push(item.id);
    }
  }

  const stageCache = new Map<string, number>();
  const computeStage = (id: string, visiting: Set<string>): number => {
    const cached = stageCache.get(id);
    if (cached !== undefined) return cached;
    if (visiting.has(id)) return 0;
    visiting.add(id);
    const parents = parentIdsById.get(id) ?? [];
    let stage = 0;
    for (const pid of parents) {
      stage = Math.max(stage, computeStage(pid, visiting) + 1);
    }
    visiting.delete(id);
    stageCache.set(id, stage);
    return stage;
  };

  const stageBuckets = new Map<number, ChecklistItem[]>();
  for (const item of items) {
    const stage = computeStage(item.id, new Set());
    const bucket = stageBuckets.get(stage) ?? [];
    bucket.push(item);
    stageBuckets.set(stage, bucket);
  }

  const stages: ChecklistStageGroup[] = [...stageBuckets.entries()]
    .sort((a, b) => a[0] - b[0])
    .map(([stageIndex, stageItems]) => ({ stageIndex, items: stageItems }));

  const getAllAncestors = (id: string): string[] => {
    const result: string[] = [];
    const visited = new Set<string>();
    const queue = [...(parentIdsById.get(id) ?? [])];
    while (queue.length > 0) {
      const current = queue.shift()!;
      if (visited.has(current) || current === id) continue;
      visited.add(current);
      result.push(current);
      for (const pid of parentIdsById.get(current) ?? []) {
        if (!visited.has(pid)) queue.push(pid);
      }
    }
    return result;
  };

  const getAllDescendants = (id: string): string[] => {
    const result: string[] = [];
    const visited = new Set<string>();
    const queue = [...(childIdsById.get(id) ?? [])];
    while (queue.length > 0) {
      const current = queue.shift()!;
      if (visited.has(current) || current === id) continue;
      visited.add(current);
      result.push(current);
      for (const cid of childIdsById.get(current) ?? []) {
        if (!visited.has(cid)) queue.push(cid);
      }
    }
    return result;
  };

  const buildDependencyPills = (item: ChecklistItem): string[] => {
    const pills: string[] = [];
    const delaySuffix = typeof item.minDelayDays === "number" && item.minDelayDays > 0 ? ` +${item.minDelayDays}天` : "";

    if (item.dependsOnKeys?.length) {
      for (const depKey of item.dependsOnKeys) {
        const target = resolveRef(depKey, item.id);
        const label = target?.title ?? depKey;
        pills.push(`前置：${label}${delaySuffix}`);
      }
    } else if (item.prerequisites?.length) {
      for (const prereq of item.prerequisites) {
        const trimmed = prereq.trim();
        if (!trimmed) continue;
        const alreadyHasDelay = /\+\s*\d+\s*天/u.test(trimmed);
        pills.push(`前置：${trimmed}${alreadyHasDelay ? "" : delaySuffix}`);
      }
    } else if (delaySuffix) {
      pills.push(`最小间隔${delaySuffix}`);
    }
    return pills;
  };

  const hasDagStructure = items.some(
    (item) =>
      Boolean(item.nodeKey?.trim())
      || Boolean(item.dependsOnKeys?.length)
      || (typeof item.minDelayDays === "number" && item.minDelayDays > 0)
      || Boolean(item.gates?.length)
      || Boolean(item.prerequisites?.length),
  );

  return {
    byId,
    stages,
    hasDagStructure,
    getAllAncestors,
    getAllDescendants,
    buildDependencyPills,
  };
}

export function ActionChecklistCard({ block, onDraftTask, onDraftBatch }: Props) {
  const checklist = block.data?.actionChecklist;
  const items = checklist?.items ?? emptyItems;
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [cascadeHint, setCascadeHint] = useState("");

  const dag = useMemo(() => resolveDependencyGraph(items), [items]);

  useEffect(() => {
    setSelected((current) => new Set([...current].filter((id) => items.some((item) => item.id === id))));
    setCascadeHint("");
  }, [items]);

  if (!items.length) return <p>当前没有可执行的结构化农事步骤。</p>;

  const selectedItems = items.filter((item) => selected.has(item.id));
  const tasks = selectedItems.flatMap((item) => {
    if (item.draftTask) return [item.draftTask];
    const fieldId = block.data?.fieldId;
    return fieldId && item.detail ? [{ fieldId, title: item.title, detail: item.detail, scheduledFor: item.scheduledFor }] : [];
  });
  const actionable = tasks.length > 0 && tasks.length === selectedItems.length
    && (tasks.length === 1 ? Boolean(onDraftTask) : Boolean(onDraftBatch));
  const submit = () => {
    if (!actionable) return;
    if (tasks.length === 1) onDraftTask?.(tasks[0]);
    else onDraftBatch?.(tasks);
  };

  const toggle = (id: string) => {
    setSelected((current) => {
      const next = new Set(current);
      if (next.has(id)) {
        next.delete(id);
        const descendants = dag.getAllDescendants(id);
        const removedDescendants: string[] = [];
        for (const descId of descendants) {
          if (next.has(descId)) {
            next.delete(descId);
            const title = dag.byId.get(descId)?.title;
            if (title) removedDescendants.push(title);
          }
        }
        setCascadeHint(
          removedDescendants.length > 0
            ? `已同步取消依赖此步骤的下游节点：${removedDescendants.join("、")}`
            : "",
        );
      } else {
        next.add(id);
        const ancestors = dag.getAllAncestors(id);
        const addedAncestors: string[] = [];
        for (const ancId of ancestors) {
          if (!next.has(ancId)) {
            next.add(ancId);
            const title = dag.byId.get(ancId)?.title;
            if (title) addedAncestors.push(title);
          }
        }
        setCascadeHint(
          addedAncestors.length > 0
            ? `已自动连带勾选前置步骤：${addedAncestors.join("、")}`
            : "",
        );
      }
      return next;
    });
  };

  const renderChecklistItem = (item: ChecklistItem, dagMode: boolean) => {
    const depPills = dagMode ? dag.buildDependencyPills(item) : [];
    const gatePills = dagMode
      ? (item.gates ?? []).map(normalizeGatePill).filter((pill): pill is NormalizedGatePill => pill !== null)
      : [];

    return (
      <li key={item.id} data-selected={selected.has(item.id)} data-node-key={item.nodeKey ?? undefined}>
        <label className="farmap-checklist__select">
          <input
            type="checkbox"
            checked={selected.has(item.id)}
            onChange={() => toggle(item.id)}
            aria-label={`选择 ${item.title}`}
          />
          <span className="farmap-checklist__check" aria-hidden="true"><ListChecks size={14} /></span>
          <span className="farmap-checklist__content">
            <span className="farmap-checklist__heading">
              <strong>{item.title}</strong>
              <span className={`farmap-checklist__priority is-${item.priority}`}>{priorityLabels[item.priority]}</span>
            </span>
            {item.detail && <small>{item.detail}</small>}
            {dagMode ? (
              (depPills.length > 0 || gatePills.length > 0) && (
                <span className="farmap-checklist__pills">
                  {depPills.map((text, idx) => (
                    <span key={`dep-${idx}`} className="farmap-checklist__pill farmap-checklist__pill--dep">
                      <GitBranch size={11} aria-hidden="true" />
                      <span>{text}</span>
                    </span>
                  ))}
                  {gatePills.map((gate, idx) => (
                    <span key={`gate-${idx}`} className={`farmap-checklist__pill farmap-checklist__pill--${gate.kind}`}>
                      {gate.kind === "weather" ? (
                        <CloudSun size={11} aria-hidden="true" />
                      ) : gate.kind === "phenology" ? (
                        <Leaf size={11} aria-hidden="true" />
                      ) : (
                        <ShieldAlert size={11} aria-hidden="true" />
                      )}
                      <span>{gate.text}</span>
                    </span>
                  ))}
                </span>
              )
            ) : (
              item.prerequisites?.length ? (
                <span className="farmap-checklist__preconditions">
                  <CircleAlert size={12} aria-hidden="true" />前置条件：{item.prerequisites.join("；")}
                </span>
              ) : null
            )}
            {item.scheduledFor && (
              <span className="farmap-checklist__schedule">
                <Clock3 size={12} aria-hidden="true" />计划 {item.scheduledFor}
              </span>
            )}
          </span>
        </label>
      </li>
    );
  };

  return (
    <section
      className={`farmap-checklist${dag.hasDagStructure ? " farmap-checklist--dag" : ""}`}
      aria-label={dag.hasDagStructure ? "农事阶段时间轴清单" : "可执行农事步骤清单"}
    >
      {checklist?.note && <p className="farmap-checklist__note">{checklist.note}</p>}

      {dag.hasDagStructure ? (
        <div className="farmap-checklist__stages" role="list" aria-label="农事拓扑阶段">
          {dag.stages.map((stage, idx) => {
            const isParallel = stage.items.length > 1;
            return (
              <div key={stage.stageIndex} className="farmap-checklist__stage" role="listitem">
                <div className="farmap-checklist__stage-header">
                  <span className="farmap-checklist__stage-index">阶段 {stage.stageIndex + 1}</span>
                  {isParallel && <span className="farmap-checklist__stage-parallel">可并行</span>}
                  {idx < dag.stages.length - 1 && (
                    <span className="farmap-checklist__stage-arrow" aria-hidden="true">→</span>
                  )}
                </div>
                <ul className="farmap-checklist__stage-list">
                  {stage.items.map((item) => renderChecklistItem(item, true))}
                </ul>
              </div>
            );
          })}
        </div>
      ) : (
        <ul>{items.map((item) => renderChecklistItem(item, false))}</ul>
      )}

      {cascadeHint && (
        <p className="farmap-checklist__cascade-hint" role="status" aria-live="polite">
          {cascadeHint}
        </p>
      )}

      <div className="farmap-checklist__footer">
        <span aria-live="polite">已选 {selectedItems.length} / {items.length} 项</span>
        <button type="button" className="farmap-block__primary" disabled={!actionable} onClick={submit}>
          转为待审批农事任务
        </button>
      </div>
      {tasks.length < selectedItems.length && <p role="status">部分步骤缺少地块或任务说明，请先补充。</p>}
    </section>
  );
}
