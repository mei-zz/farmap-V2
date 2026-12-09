/**
 * Deterministic agronomy card, safety redline, snippet & plot dosage engine for FarMap Knowledge Center.
 * Converts dense Chinese agronomy chunks into scannable commercial cards without inventing ungrounded facts.
 */

export interface FormulaRow {
  label: string;
  soilOrScene: string;
  formula: string;
  dosage: string;
  perTreeKg?: number;
  perMuKg?: number;
  dilutionRatio?: number;
}

export interface SafetyRedline {
  level: "danger" | "warn";
  tag: string;
  text: string;
}

export interface RemedyChip {
  agent: string;
  ratio?: string;
}

export const DOSAGE_SAFETY_DISCLAIMER = "实际施药以农药登记标签及安全红线为准";

export type AgronomyCardKind =
  | "prescription"
  | "disease_control"
  | "field_steps"
  | "phenology_guide"
  | "snippet";

export interface ParsedAgronomyCard {
  kind: AgronomyCardKind;
  headline: string;
  snippet: string;
  period?: string;
  purpose?: string;
  formulas: FormulaRow[];
  pests: string[];
  remedies: RemedyChip[];
  steps: string[];
  safetyRedlines: SafetyRedline[];
  ambiguousDosage?: boolean;
}

export interface PlotPreset {
  key: string;
  label: string;
  areaMu: number;
  trees: number;
}

export const WUSHAN_PLOT_PRESETS: PlotPreset[] = [
  { key: "L-01", label: "L-01 示范核心区", areaMu: 18, trees: 720 },
  { key: "L-02", label: "L-02 东坡早熟区", areaMu: 24, trees: 960 },
  { key: "L-03", label: "L-03 西坡主产区", areaMu: 32, trees: 1280 },
  { key: "L-04", label: "L-04 高山晚熟区", areaMu: 15, trees: 600 },
];

export const PLUM_PHENOLOGY_STAGES: Array<{
  key: string;
  label: string;
  season: string;
  query: string;
  months: number[];
}> = [
  { key: "dormancy", label: "休眠期", season: "12–1月", query: "休眠期", months: [12, 1] },
  { key: "bud_break", label: "萌动期", season: "2月", query: "萌动期", months: [2] },
  { key: "white_bud", label: "露白期", season: "3月初", query: "露白期", months: [] },
  { key: "full_bloom", label: "盛花期", season: "3月中", query: "盛花期", months: [3] },
  { key: "petal_fall", label: "谢花期", season: "3月底", query: "谢花期", months: [] },
  { key: "young_fruit", label: "幼果期", season: "4月", query: "幼果期", months: [4] },
  { key: "pit_hardening", label: "硬核期", season: "5月", query: "硬核期", months: [5] },
  { key: "fruit_swelling", label: "果实膨大期", season: "6月", query: "果实膨大期", months: [6] },
  { key: "harvest", label: "采收期", season: "7月", query: "采收期", months: [7] },
  { key: "post_harvest", label: "采后期", season: "8–10月", query: "采后期", months: [8, 9, 10] },
  { key: "leaf_fall", label: "落叶期", season: "11月", query: "落叶期", months: [11] },
];

export function getCurrentPlumStageKey(currentPhenology?: string | null): string {
  if (currentPhenology && currentPhenology.trim()) {
    const found = PLUM_PHENOLOGY_STAGES.find(
      (s) => currentPhenology.includes(s.label) || s.label.includes(currentPhenology.trim()),
    );
    if (found) return found.key;
  }
  const month = new Date().getMonth() + 1;
  const byMonth = PLUM_PHENOLOGY_STAGES.find((s) => s.months.includes(month));
  return byMonth?.key ?? "dormancy";
}

export function normalizeAgronomyText(raw?: string): string {
  if (!raw) return "";
  return raw
    .replace(/[∽∞―～]/g, "~")
    .replace(/％/g, "%")
    .replace(/\s+/g, " ")
    .trim();
}

function cleanLeadingFragment(text: string): string {
  let out = text.replace(/^[，,、。；;：:）)】\s]+/, "").trim();
  if (/^(?:的|了|和|与|及|或)/.test(out) && out.length > 22) {
    const comma = out.indexOf("，");
    if (comma > 0 && comma < 18) out = out.slice(comma + 1).trim();
  }
  return out;
}

function splitChineseSentences(text: string): string[] {
  return text
    .replace(/\s+/g, " ")
    .trim()
    .split(/(?<=[。！？；;!?])/)
    .map((s) => s.trim())
    .filter(Boolean);
}

/**
 * Extracts a clean, sentence-aligned snippet around the query terms (never mid-word).
 */
export function extractMatchedSnippet(raw?: string, query?: string, maxLen = 108): string {
  if (!raw) return "";
  const clean = normalizeAgronomyText(raw);
  if (!clean) return "";
  const sentences = splitChineseSentences(clean);
  const terms = Array.from(
    new Set(
      (query ?? "")
        .split(/[\s,，。；;、/]+/)
        .map((t) => t.trim())
        .filter((t) => t.length >= 2),
    ),
  );

  if (terms.length > 0) {
    let bestIdx = -1;
    let bestScore = 0;
    for (let i = 0; i < sentences.length; i++) {
      let score = 0;
      for (const t of terms) {
        if (sentences[i].includes(t)) score += t.length;
      }
      if (score > bestScore) {
        bestScore = score;
        bestIdx = i;
      }
    }
    if (bestIdx >= 0) {
      let out = sentences[bestIdx];
      if (out.length < 52 && bestIdx + 1 < sentences.length) {
        out = `${out} ${sentences[bestIdx + 1]}`;
      }
      out = cleanLeadingFragment(out);
      return out.length > maxLen ? `${out.slice(0, maxLen).replace(/[，,、；;：:\s]+$/, "")}…` : out;
    }
  }

  let first = sentences[0] ?? clean;
  if (first.length < 45 && sentences.length > 1) {
    first = `${first} ${sentences[1]}`;
  }
  first = cleanLeadingFragment(first);
  return first.length > maxLen ? `${first.slice(0, maxLen).replace(/[，,、；;：:\s]+$/, "")}…` : first;
}

function parseNumericDosage(text: string): { perTreeKg?: number; perMuKg?: number; dilutionRatio?: number } {
  const out: { perTreeKg?: number; perMuKg?: number; dilutionRatio?: number } = {};
  const treeKg = text.match(/(\d+(?:\.\d+)?)\s*(?:[-~–～]\s*(\d+(?:\.\d+)?))?\s*(?:kg|公斤|千克)\s*[/／每]?\s*株/i);
  if (treeKg) {
    const a = Number(treeKg[1]);
    const b = treeKg[2] ? Number(treeKg[2]) : a;
    out.perTreeKg = Number(((a + b) / 2).toFixed(2));
  } else {
    const treeJin = text.match(/(\d+(?:\.\d+)?)\s*(?:[-~–～]\s*(\d+(?:\.\d+)?))?\s*斤\s*[/／每]?\s*株/);
    if (treeJin) {
      const a = Number(treeJin[1]) * 0.5;
      const b = treeJin[2] ? Number(treeJin[2]) * 0.5 : a;
      out.perTreeKg = Number(((a + b) / 2).toFixed(2));
    }
  }
  const muKg = text.match(/(\d+(?:\.\d+)?)\s*(?:[-~–～]\s*(\d+(?:\.\d+)?))?\s*(?:kg|公斤|千克)\s*[/／每]?\s*亩/i);
  if (muKg) {
    const a = Number(muKg[1]);
    const b = muKg[2] ? Number(muKg[2]) : a;
    out.perMuKg = Number(((a + b) / 2).toFixed(2));
  }
  const dil = text.match(/(\d{2,4})\s*(?:[-~–～]\s*(\d{2,4}))?\s*倍液?/);
  if (dil) {
    const a = Number(dil[1]);
    const b = dil[2] ? Number(dil[2]) : a;
    out.dilutionRatio = Math.round((a + b) / 2);
  }
  return out;
}

function extractSafetyRedlines(text: string): SafetyRedline[] {
  const sentences = splitChineseSentences(text);
  const found: SafetyRedline[] = [];
  const seen = new Set<string>();

  const pushUnique = (level: "danger" | "warn", tag: string, rawSentence: string) => {
    const trimmed = rawSentence.length > 68 ? `${rawSentence.slice(0, 68)}…` : rawSentence;
    const key = `${tag}:${trimmed.slice(0, 18)}`;
    if (!seen.has(key) && found.length < 2) {
      seen.add(key);
      found.push({ level, tag, text: trimmed });
    }
  };

  for (const s of sentences) {
    if (/安全间隔|采前\s*\d+\s*天|停药|禁止使用|严禁/.test(s)) {
      pushUnique("danger", "安全间隔期 / 禁用红线", s);
    } else if (/不可与|不能与|忌与|混配|混用|药害|石硫合剂.*间隔/.test(s)) {
      pushUnique("danger", "混配禁忌", s);
    } else if (/高温|烈日|花期.*(?:避|慎|禁|不)|雨天|大风|伤根|切忌|注意(?:事项)?[：:]/.test(s)) {
      pushUnique("warn", "田间作业提醒", s);
    }
  }
  return found;
}

function extractRemedies(text: string): { chips: RemedyChip[]; ambiguous: boolean } {
  const chips: RemedyChip[] = [];
  const seen = new Set<string>();
  let ambiguous = false;
  const knownAgents = [
    "石硫合剂",
    "代森锰锌",
    "吡唑醚菌酯",
    "苯醚甲环唑",
    "戊唑醇",
    "嘧菌酯",
    "噻唑锌",
    "中生菌素",
    "春雷霉素",
    "农用链霉素",
    "吡虫啉",
    "啶虫脒",
    "阿维菌素",
    "高效氯氟氰菊酯",
    "哒螨灵",
    "螺螨酯",
    "磷酸二氢钾",
    "氨基酸叶面肥",
    "腐熟有机肥",
    "高钾水溶肥",
    "钙镁硼水溶肥",
  ];

  // Clause-level isolation prevents cross-agent ratio misbinding (e.g., "10%苯醚甲环唑1500倍液，或43%戊唑醇3000倍液")
  const clauses = text
    .split(/[，,。；;、\n]+|(?:或者|以及|(?<![不未无])或)/)
    .map((c) => c.trim())
    .filter(Boolean);

  const primaryRatioRe =
    /(?:波美\s*\d+(?:\.\d+)?(?:\s*[-~–～]\s*\d+(?:\.\d+)?)?\s*度|\d+(?:\.\d+)?(?:\s*[-~–～]\s*\d+(?:\.\d+)?)?\s*(?:倍液?|g\/亩|kg\/亩|mL\/亩|kg\/株|公斤\/株))/i;
  const foliarPctRe = /(?<!\d)(0\.\d+|[1-4](?:\.\d+)?)(?:\s*[-~–～]\s*(?:0\.\d+|[1-4](?:\.\d+)?))?\s*%/;

  for (const clause of clauses) {
    if (chips.length >= 5) break;
    const hits: Array<{ agent: string; start: number; end: number }> = [];
    for (const agent of knownAgents) {
      const idx = clause.indexOf(agent);
      if (idx >= 0) {
        hits.push({ agent, start: idx, end: idx + agent.length });
      }
    }
    if (!hits.length) continue;
    hits.sort((a, b) => a.start - b.start);

    // Check if multiple agents share one clause with a single trailing ratio (ambiguous binding)
    if (hits.length >= 2) {
      const betweenText = clause.slice(hits[0].end, hits[1].start);
      const afterLast = clause.slice(hits[hits.length - 1].end, hits[hits.length - 1].end + 28);
      if (!primaryRatioRe.test(betweenText) && primaryRatioRe.test(afterLast)) {
        ambiguous = true;
        for (const h of hits) {
          if (!seen.has(h.agent) && chips.length < 5) {
            seen.add(h.agent);
            chips.push({ agent: h.agent });
          }
        }
        continue;
      }
    }

    for (let i = 0; i < hits.length; i += 1) {
      const hit = hits[i];
      if (seen.has(hit.agent) || chips.length >= 5) continue;
      seen.add(hit.agent);
      const nextStart = i + 1 < hits.length ? hits[i + 1].start : clause.length;
      const forwardSlice = clause.slice(hit.end, Math.min(nextStart, hit.end + 28));
      const backwardSlice = clause.slice(Math.max(i > 0 ? hits[i - 1].end : 0, hit.start - 14), hit.start);

      // Prefer explicit dilution/rate AFTER the agent within the same clause; ignore formulation a.i.% (e.g. "10%苯醚甲环唑", "43%戊唑醇")
      let ratio = forwardSlice.match(primaryRatioRe)?.[0]?.replace(/\s+/g, "");
      if (!ratio) {
        ratio = backwardSlice.match(primaryRatioRe)?.[0]?.replace(/\s+/g, "");
      }
      if (!ratio) {
        const pctAfter = forwardSlice.match(foliarPctRe)?.[0]?.replace(/\s+/g, "");
        const pctBefore = backwardSlice.match(foliarPctRe)?.[0]?.replace(/\s+/g, "");
        ratio = pctAfter ?? pctBefore;
      }
      chips.push({ agent: hit.agent, ratio });
    }
  }
  return { chips, ambiguous };
}

function extractActionSteps(text: string): string[] {
  const markerRe = /(?:^|\s)(?:\d+[、.．]|（\d+）|\(\d+\)|[①②③④⑤])/;
  const firstIdx = text.search(markerRe);
  if (firstIdx < 0) return [];
  const sliced = text.slice(firstIdx).trim();
  const parts = sliced
    .split(/(?=(?:^|\s)(?:\d+[、.．]|（\d+）|\(\d+\)|[①②③④⑤]))/)
    .map((s) =>
      cleanLeadingFragment(
        s
          .trim()
          .replace(/^(?:\d+[、.．]|（\d+）|\(\d+\)|[①②③④⑤])[、.．\s]*/, "")
          .trim(),
      ),
    )
    .filter((s) => s.length >= 8);
  if (parts.length < 2) return [];
  return parts.slice(0, 4).map((s) => {
    const first = splitChineseSentences(s)[0] ?? s;
    return first.length > 64 ? `${first.slice(0, 64)}…` : first;
  });
}

export function parseAgronomyCard(raw?: string, query?: string): ParsedAgronomyCard {
  const snippet = extractMatchedSnippet(raw, query, 108);
  if (!raw || raw.trim().length < 20) {
    return {
      kind: "snippet",
      headline: snippet || "已命中相关农艺条款。",
      snippet,
      formulas: [],
      pests: [],
      remedies: [],
      steps: [],
      safetyRedlines: [],
    };
  }
  const text = normalizeAgronomyText(raw);

  const periodRaw = text.match(/(?:施肥时期|施用时期|防治时期|喷药时期)[：:]\s*([^。；;\s]{2,18})/)?.[1]?.trim();
  const periodMatch = periodRaw && !/^(?:识别|管理|特征|方法|要点|技术|说明)/.test(periodRaw) ? [periodRaw, periodRaw] : null;
  const purposeMatch = text.match(/(?:施肥目的|采后喷雾的作用|防治目的|修剪目的|管理目标)[：:\s]*([^。]{4,56})/);

  // 1. Extract structured Formula 1 / Formula 2 blocks
  const formulas: FormulaRow[] = [];
  const formulaRegex = /配方\s*(\d+)[：:\s]*([\s\S]*?)(?=配方\s*\d+[：:\s]|采后喷雾|病虫防治|主要病虫害|$)/g;
  let m: RegExpExecArray | null;
  while ((m = formulaRegex.exec(text)) !== null) {
    const idx = m[1];
    const body = m[2].trim().replace(/[。；;]+$/, "");
    if (!body) continue;
    const parts = body.split(/用量[：:\s]*/);
    const left = (parts[0] ?? "").trim().replace(/[。；;]+$/, "");
    const dosage = (parts[1] ?? "").trim().replace(/[。；;]+$/, "");
    const soilMatch = left.match(/(紫色土果园|黄泥土果园|沙壤土果园|黏土果园|幼树|投产树|成年树)/);
    const soilOrScene = soilMatch ? soilMatch[1] : `方案 ${idx}`;
    const formulaText = left.replace(/^.*?(?:选择|选用|推荐)\s*/, "").trim() || left;
    const num = parseNumericDosage(`${formulaText} ${dosage}`);
    formulas.push({
      label: `配方 ${idx}`,
      soilOrScene,
      formula: formulaText.length > 84 ? `${formulaText.slice(0, 84)}…` : formulaText,
      dosage: dosage
        ? dosage.length > 68
          ? `${dosage.slice(0, 68)}…`
          : dosage
        : "按果园树龄与长势适量施用",
      ...num,
    });
  }

  // 2. Extract major pests/diseases
  const pests: string[] = [];
  const pestLine = text.match(/主要病虫害[：:]\s*([^。；;]{4,80})/);
  if (pestLine?.[1]) {
    pestLine[1]
      .replace(/等病虫害.*$/, "")
      .split(/[、，,\s]+/)
      .map((s) => s.trim())
      .filter((s) => s.length >= 2 && s.length <= 12 && !/^(?:识别|防治|症状|规律|特点|管理|方法)$/.test(s))
      .slice(0, 6)
      .forEach((s) => {
        if (!pests.includes(s)) pests.push(s);
      });
  } else {
    const knownPests = ["褐腐病", "细菌性穿孔病", "流胶病", "炭疽病", "食心虫", "蚜虫", "红蜘蛛", "桑白蚧", "缩叶病"];
    for (const p of knownPests) {
      if (text.includes(p) && !pests.includes(p)) pests.push(p);
    }
  }

  const { chips: remedies, ambiguous: ambiguousRemedyBinding } = extractRemedies(text);
  const steps = extractActionSteps(text);
  const safetyRedlines = extractSafetyRedlines(text);

  let kind: AgronomyCardKind = "snippet";
  if (formulas.length > 0) {
    kind = "prescription";
  } else if (pests.length > 0 && (remedies.length > 0 || /防治|喷药|杀菌|杀虫/.test(text))) {
    kind = "disease_control";
  } else if (steps.length >= 2) {
    kind = "field_steps";
  } else if (periodMatch || purposeMatch) {
    kind = "phenology_guide";
  }

  // Build crisp 1-line conclusion headline (<= 68 chars)
  let headline = snippet;
  if (purposeMatch?.[1]) {
    headline = purposeMatch[1].trim();
  } else if (kind === "prescription" && formulas[0]) {
    headline = `${formulas[0].soilOrScene}推荐：${formulas[0].formula}`;
  } else if (kind === "disease_control" && pests.length > 0) {
    const agentStr = remedies.slice(0, 2).map((r) => (r.ratio ? `${r.agent}(${r.ratio})` : r.agent)).join("、");
    headline = agentStr
      ? `重点防控 ${pests.slice(0, 3).join("、")}，推荐 ${agentStr}`
      : `重点防控 ${pests.slice(0, 3).join("、")}，注意农艺与药剂协同防治`;
  } else if (kind === "field_steps" && steps[0]) {
    headline = steps[0];
  }
  if (headline.length > 68) {
    headline = `${headline.slice(0, 68).replace(/[，,、；;：:\s]+$/, "")}…`;
  }

  return {
    kind,
    headline,
    snippet,
    period: periodMatch?.[1]?.trim(),
    purpose: purposeMatch?.[1]?.trim(),
    formulas,
    pests,
    remedies,
    steps,
    safetyRedlines,
    ambiguousDosage: ambiguousRemedyBinding,
  };
}

export interface PlotEstimateResult {
  summary: string;
  detail: string;
  disclaimer: string;
}

/**
 * Deterministic real-time dosage estimator for a selected plot (areaMu & tree count).
 * Strictly uses extracted numeric standards from the chunk; never fabricates unknown rates.
 */
export function calculatePlotDosage(
  card: ParsedAgronomyCard,
  areaMu: number,
  trees: number,
): PlotEstimateResult | null {
  const safeMu = Math.max(1, areaMu);
  const safeTrees = Math.max(1, trees);

  const fWithTree = card.formulas.find((f) => typeof f.perTreeKg === "number" && f.perTreeKg > 0);
  if (fWithTree?.perTreeKg) {
    const totalKg = Math.round(fWithTree.perTreeKg * safeTrees);
    return {
      summary: `预计总肥量 ≈ ${totalKg.toLocaleString()} kg（${(totalKg / 50).toFixed(1)} 袋/50kg）`,
      detail: `按 ${fWithTree.soilOrScene} 均值 ${fWithTree.perTreeKg} kg/株 × ${safeTrees} 株（${safeMu} 亩）估算`,
      disclaimer: DOSAGE_SAFETY_DISCLAIMER,
    };
  }

  const fWithMu = card.formulas.find((f) => typeof f.perMuKg === "number" && f.perMuKg > 0);
  if (fWithMu?.perMuKg) {
    const totalKg = Math.round(fWithMu.perMuKg * safeMu);
    return {
      summary: `预计总用量 ≈ ${totalKg.toLocaleString()} kg`,
      detail: `按 ${fWithMu.perMuKg} kg/亩 × ${safeMu} 亩估算`,
      disclaimer: DOSAGE_SAFETY_DISCLAIMER,
    };
  }

  // Skip auto-dosage when clause-level agent-to-dilution binding is ambiguous
  if (card.ambiguousDosage) {
    return null;
  }

  // Check dilution ratio in formulas or clearly bound remedies (standard orchard spray 60 L water / mu)
  let ratio = card.formulas.find((f) => f.dilutionRatio)?.dilutionRatio;
  let agentName = "推荐药剂";
  if (!ratio) {
    const bound = card.remedies
      .map((r) => {
        const m = r.ratio?.match(/(\d{2,4})(?:[-~–～](\d{2,4}))?\s*倍/);
        if (!m) return null;
        return {
          agent: r.agent,
          ratio: Math.round((Number(m[1]) + Number(m[2] ?? m[1])) / 2),
        };
      })
      .filter((x): x is { agent: string; ratio: number } => Boolean(x && x.ratio >= 50));
    if (bound.length > 0) {
      ratio = bound[0].ratio;
      agentName = bound[0].agent;
    }
  }
  if (ratio && ratio >= 50) {
    const waterL = safeMu * 60;
    const agentMl = Math.round((waterL * 1000) / ratio);
    const agentDisplay = agentMl >= 1000 ? `${(agentMl / 1000).toFixed(2)} L` : `${agentMl} mL`;
    return {
      summary: `${agentName}原液 ≈ ${agentDisplay} · 兑水量 ≈ ${waterL.toLocaleString()} L`,
      detail: `按 ${agentName} ${ratio} 倍液、脆李果园常规喷雾 60 L/亩 × ${safeMu} 亩估算`,
      disclaimer: DOSAGE_SAFETY_DISCLAIMER,
    };
  }

  return null;
}

/** Backwards-compatible alias */
export const parseAgronomyPrescription = (raw?: string) => {
  const card = parseAgronomyCard(raw);
  return card.kind === "snippet" ? null : card;
};
