import { CloudRain, Droplets, Leaf, Sun } from "lucide-react";
import type { AgentUiBlock } from "../uiBlocks";

export type SprayWeatherWindow = {
  id: string;
  startsAt: string;
  endsAt?: string;
  score: number;
  wind?: number;
  rain?: number;
  rainProbability?: number;
  temperature?: number;
  humidity?: number;
};

export type WorkSuitabilityLevel = "suitable" | "caution" | "unsuitable" | "unknown";

export type WorkSuitability = {
  level: WorkSuitabilityLevel;
  score?: number;
  reason?: string;
};

export type WorkDayAssessment = {
  date: string;
  spray?: WorkSuitability;
  irrigation?: WorkSuitability;
  harvest?: WorkSuitability;
};
export type WorkTimeSlot = WorkDayAssessment & { startsAt: string };

export type SprayWeatherData = {
  source?: string;
  rainHorizonHours?: number;
  restrictionsVerified: boolean;
  windows: SprayWeatherWindow[];
  workDays?: WorkDayAssessment[];
  operationWindows?: WorkTimeSlot[];
  operationDecision?: string;
  phiDays?: number;
  verifiedProductName?: string;
};

const levelLabels: Record<WorkSuitabilityLevel, string> = {
  suitable: "适宜",
  caution: "谨慎",
  unsuitable: "不宜",
  unknown: "待核验",
};

const operations = [
  { key: "spray" as const, label: "打药", Icon: Droplets },
  { key: "irrigation" as const, label: "施肥灌水", Icon: CloudRain },
  { key: "harvest" as const, label: "采收", Icon: Leaf },
];

function localHour(value: string) {
  return value.replace("T", " ").slice(5, 16);
}

function localDay(value: string) {
  return value.slice(0, 10);
}

function shortDay(value: string) {
  const match = value.match(/^\d{4}-(\d{2})-(\d{2})$/u);
  return match ? `${Number(match[1])}月${Number(match[2])}日` : value;
}

function scoreLevel(score: number): WorkSuitabilityLevel {
  if (score >= 75) return "suitable";
  if (score >= 45) return "caution";
  return "unsuitable";
}

function inferredDays(windows: SprayWeatherWindow[]): WorkDayAssessment[] {
  const grouped = new Map<string, SprayWeatherWindow[]>();
  for (const window of windows) {
    const day = localDay(window.startsAt);
    if (!day) continue;
    const entries = grouped.get(day) ?? [];
    entries.push(window);
    grouped.set(day, entries);
  }
  return [...grouped.entries()].sort(([left], [right]) => left.localeCompare(right)).slice(0, 3).map(([date, entries]) => {
    const best = entries.reduce((current, item) => item.score > current.score ? item : current);
    return {
      date,
      spray: { level: scoreLevel(best.score), score: best.score, reason: `最优气象评分 ${best.score}` },
    };
  });
}

function SuitabilityCell({ assessment }: { assessment?: WorkSuitability }) {
  if (!assessment) return <td data-level="unknown"><span className="farmap-spray-weather__level">待核验</span><small>暂无评估</small></td>;
  return <td data-level={assessment.level}>
    <span className="farmap-spray-weather__level">{levelLabels[assessment.level]}</span>
    {assessment.reason && <small>{assessment.reason}</small>}
  </td>;
}

export function SprayWeatherWindowCard({ block }: { block: AgentUiBlock }) {
  const info = block.data?.sprayWeather;
  if (!info) return <p>暂无可用于评估的逐小时预报。</p>;
  const workDays = info.workDays?.length ? info.workDays.slice(0, 3) : inferredDays(info.windows);
  const slotsByDay = new Map<string, WorkTimeSlot[]>();
  for (const slot of info.operationWindows ?? []) {
    const slots = slotsByDay.get(slot.date) ?? [];
    slots.push(slot);
    slotsByDay.set(slot.date, slots);
  }

  const topWindow = info.windows.length
    ? [...info.windows].sort((a, b) => b.score - a.score)[0]
    : undefined;
  const maxRain = info.windows.length
    ? Math.max(...info.windows.map((w) => w.rain ?? 0))
    : undefined;
  const todaySpray = workDays[0]?.spray;
  const rawScoreLevel = topWindow ? scoreLevel(topWindow.score) : "caution";
  const mappedScoreKpi = rawScoreLevel === "suitable" ? "good" : rawScoreLevel === "unsuitable" ? "bad" : "warn";
  const todayLevel = todaySpray?.level?.toUpperCase();
  const kpiLevel = todayLevel === "SUITABLE" || todayLevel === "RECOMMENDED" ? "good"
    : todayLevel === "UNSUITABLE" || todayLevel === "AVOID" ? "bad"
    : todayLevel === "CAUTION" ? "warn"
    : mappedScoreKpi;
  const kpiRatingLabel = kpiLevel === "good" ? "适宜作业" : kpiLevel === "bad" ? "不宜施药" : "谨慎作业";
  const decisionLabels: Record<string, string> = {
    INSUFFICIENT_DATA: "标签/认证待核验（仅作气象参考）",
    DO_NOT_SPRAY: "不宜施药",
    SPRAY_WITH_CAUTION: "谨慎施药（须核验标签）",
    SAFE_TO_SPRAY: "气象适宜施药",
    BLOCKED: "触发安全红线已拦截",
    CAUTION: "谨慎作业",
    SUITABLE: "适宜作业",
  };
  const decisionText = info.operationDecision
    ? (decisionLabels[info.operationDecision.toUpperCase()] ?? info.operationDecision)
    : undefined;
  const sourceText = info.source
    ? (/open-meteo/i.test(info.source) ? "Open-Meteo 气象" : info.source)
    : undefined;

  return <section className="farmap-spray-weather" aria-label="未来农事作业气象窗口">
    <div className="farmap-spray-weather__kpis" aria-label="今日气象核心结论">
      <div className={`farmap-spray-weather__kpi is-${kpiLevel}`}>
        <span className="farmap-spray-weather__kpi-label">今日施药评级</span>
        <strong>{kpiRatingLabel}{topWindow ? ` · ${topWindow.score}/100` : ""}</strong>
      </div>
      <div className="farmap-spray-weather__kpi">
        <span className="farmap-spray-weather__kpi-label">最佳窗口时段</span>
        <strong>{topWindow ? localHour(topWindow.startsAt) : "待更新"}</strong>
      </div>
      <div className={`farmap-spray-weather__kpi ${maxRain !== undefined && maxRain >= 1 ? "is-warn" : ""}`}>
        <span className="farmap-spray-weather__kpi-label">随后 {info.rainHorizonHours ?? 6}h 降雨峰值</span>
        <strong>{maxRain === undefined ? "缺测" : maxRain === 0 ? "0.0 mm（无雨）" : `${maxRain.toFixed(1)} mm`}</strong>
      </div>
    </div>

    <div className="farmap-spray-weather__notice" data-verified={info.restrictionsVerified}>
      <Sun size={16} aria-hidden="true" />
      <p>{!info.restrictionsVerified
        ? "标签、安全间隔期和认证条件仍待核验；矩阵只反映已提供的气象条件，不能替代施药安全审核。"
        : "气象条件已通过作业窗口评估，现场仍需核对标签、安全间隔期和当时天气。"}</p>
    </div>

    {workDays.length > 0 ? <div className="farmap-spray-weather__matrix-wrap">
      <table className="farmap-spray-weather__matrix">
        <caption>未来三天农事适宜度</caption>
        <thead><tr><th scope="col">日期</th>{operations.map(({ key, label, Icon }) =>
          <th key={key} scope="col"><Icon size={14} aria-hidden="true" />{label}</th>)}</tr></thead>
        <tbody>{workDays.map((day) => <tr key={day.date}>
          <th scope="row"><time dateTime={day.date}>{shortDay(day.date)}</time></th>
          <SuitabilityCell assessment={day.spray} />
          <SuitabilityCell assessment={day.irrigation} />
          <SuitabilityCell assessment={day.harvest} />
        </tr>)}</tbody>
      </table>
    </div> : <p>关键气象字段不足，暂无逐日农事适宜度矩阵。</p>}

    {slotsByDay.size > 0 && <details className="farmap-spray-weather__windows">
      <summary>查看未来 72 小时作业窗口</summary>
      {[...slotsByDay].map(([date, slots]) => <div key={date} className="farmap-spray-weather__matrix-wrap">
        <table className="farmap-spray-weather__matrix farmap-spray-weather__slot-matrix">
          <caption>{shortDay(date)}</caption>
          <thead><tr><th scope="col">作业</th>{slots.map((slot) => <th key={slot.startsAt} scope="col">
            <time dateTime={slot.startsAt}>{slot.startsAt.slice(11, 16)}</time>
          </th>)}</tr></thead>
          <tbody>{operations.map(({ key, label }) => <tr key={key}>
            <th scope="row">{label}</th>
            {slots.map((slot) => <SuitabilityCell key={slot.startsAt} assessment={slot[key]} />)}
          </tr>)}</tbody>
        </table>
      </div>)}
    </details>}

    {info.windows.length > 0 ? <details className="farmap-spray-weather__windows">
      <summary>查看逐小时气象窗口</summary>
      <div className="farmap-spray-weather__table">
        <table>
          <thead><tr><th scope="col">开始时间</th><th scope="col">气象评分</th><th scope="col">风速</th><th scope="col">随后 {info.rainHorizonHours ?? 6} 小时雨量</th></tr></thead>
          <tbody>{info.windows.map((window) => <tr key={window.id}>
            <td>{localHour(window.startsAt)}</td>
            <td><span className={`farmap-spray-weather__score is-${scoreLevel(window.score)}`}>{window.score}</span><span aria-hidden="true"> / 100</span></td>
            <td>{window.wind === undefined ? "缺测" : `${window.wind.toFixed(1)} km/h`}</td>
            <td>{window.rain === undefined ? "缺测" : `${window.rain.toFixed(1)} mm`}</td>
          </tr>)}</tbody>
        </table>
      </div>
    </details> : <p>关键气象字段不足，暂无法评分。</p>}

    {(decisionText || info.phiDays !== undefined || info.verifiedProductName) && <dl className="farmap-spray-weather__decision">
      {decisionText && <div><dt>作业判定</dt><dd>{decisionText}</dd></div>}
      {info.verifiedProductName && <div><dt>已核验药剂</dt><dd>{info.verifiedProductName}</dd></div>}
      {info.phiDays !== undefined && <div><dt>安全间隔期</dt><dd>{info.phiDays} 天</dd></div>}
    </dl>}
    {sourceText && <small>气象来源 {sourceText} · 北京时间</small>}
  </section>;
}
