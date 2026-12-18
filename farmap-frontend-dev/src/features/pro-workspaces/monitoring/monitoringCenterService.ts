import { req } from "@/utils/reqeust";
import { permanence } from "@/utils/permanence";
import type { CurrentWeatherContext } from "@/features/agricultural/context";
import type { CanonicalFarmMapData } from "@/features/farm/mapData";

export interface SignalRuleItem {
  ruleId: string;
  cropCode?: string;
  stageCode?: string;
  signalType: string;
  signalKey: string;
  operator?: string;
  thresholdValue?: number;
  unit?: string;
  judgement: string;
  recommendation?: string;
  priority: number;
}

export interface DiagnosisInboxItem {
  diagnosisId: string;
  farmId?: number;
  fieldId?: string;
  crop?: string;
  status?: string;
  riskLevel?: string;
  confidence?: number;
  title?: string | null;
  summary?: string;
  mode?: string;
  createdAt?: string;
  imageUrl?: string | null;
  imageUrls?: string[];
}

export interface MonitoringTaskItem {
  taskId: string;
  title?: string;
  fieldId?: string;
  diagnosisId?: string;
  status: string;
  priority?: string;
  goal?: string;
  assignee?: string;
  scheduledFor?: string;
  createdAt?: string;
  updatedAt?: string;
}

export interface AccumulatedPoint {
  date: string;
  temperature: number;
  accTemp: number;
}

export interface MonitoringCenterData {
  farmId: number;
  signalRules: SignalRuleItem[];
  diagnoses: DiagnosisInboxItem[];
  tasks: MonitoringTaskItem[];
  taskStats: {
    open: number;
    inProgress: number;
    blocked?: number;
    completed: number;
    cancelled: number;
    total: number;
  };
  accumulatedYoY: {
    cropLabel: string;
    currentYear: number;
    lastYear: number;
    sourceFarmId: number;
    thisYear: AccumulatedPoint[];
    lastYearSeries: AccumulatedPoint[];
    latestThisYear?: number | null;
    latestLastYear?: number | null;
  };
}

export type WindowLevel = "optimal" | "caution" | "avoid";

export interface DailyWorkWindow {
  date: string;
  shortDate: string;
  condition: string;
  tempRange: string;
  rainMm: number;
  rainProb: number;
  spray: WindowLevel;
  fertilize: WindowLevel;
  harvest: WindowLevel;
  note: string;
}

export interface WeatherTaskConflict {
  taskId: string;
  title: string;
  scheduledDate: string;
  reason: string;
  suggestedDate: string;
}

function authHeaders() {
  return { Authorization: `Bearer ${permanence.token.useToken()}` };
}

export async function fetchMonitoringCenter(farmId: number): Promise<MonitoringCenterData> {
  const res = await req.get<{ code?: number; data?: MonitoringCenterData }>(
    `/api/operations/monitoring-center?farmId=${farmId > 0 ? farmId : 7}`,
    authHeaders(),
  );
  if (!res?.data) {
    throw new Error("农情与农事中心数据暂不可用");
  }
  return res.data;
}

export async function rescheduleOperationTask(taskId: string, scheduledFor: string): Promise<void> {
  await req.post(
    `/api/operations/tasks/${encodeURIComponent(taskId)}/schedule`,
    { scheduledFor },
    authHeaders(),
  );
}

type ForecastDayItem = NonNullable<CurrentWeatherContext["forecast"]>[number];

function wmoWeatherCondition(code?: number): string {
  // Mirrors backend WeatherApiService.weatherCondition so fallback data uses the same wording.
  if (code === undefined || code === null || !Number.isFinite(code)) return "天气变化";
  if (code === 0) return "晴";
  if (code <= 3) return "多云";
  if (code === 45 || code === 48) return "雾";
  if (code <= 57) return "毛毛雨";
  if (code <= 67 || (code >= 80 && code <= 82)) return "降雨";
  if (code === 71 || code === 73 || code === 75 || code === 77) return "降雪";
  if (code === 85 || code === 86) return "阵雪";
  if (code === 95 || code === 96 || code === 99) return "雷雨";
  return "天气变化";
}

export function extractFarmCoordinates(mapData?: CanonicalFarmMapData): [number, number] | undefined {
  if (!mapData) return undefined;
  if (typeof mapData.center === "string" && mapData.center.includes(",")) {
    const [lonStr, latStr] = mapData.center.split(",");
    const lon = Number(lonStr?.trim());
    const lat = Number(latStr?.trim());
    if (Number.isFinite(lon) && Number.isFinite(lat) && Math.abs(lon) <= 180 && Math.abs(lat) <= 90) {
      return [lon, lat];
    }
  }
  const firstLoc = mapData.locations?.find(
    (loc) => typeof loc.longitude === "number" && typeof loc.latitude === "number",
  );
  if (firstLoc?.longitude !== undefined && firstLoc?.latitude !== undefined) {
    return [firstLoc.longitude, firstLoc.latitude];
  }
  return undefined;
}

/**
 * Fetches a real 7-day daily forecast from Open-Meteo (the same keyless public
 * provider configured in FarMap backend) using the farm's real GPS center when
 * the backend snapshot only includes live single-day weather.
 */
export async function fetchOpenMeteoSevenDayForecast(
  longitude: number,
  latitude: number,
): Promise<ForecastDayItem[]> {
  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), 6500);
  try {
    const url =
      `https://api.open-meteo.com/v1/forecast` +
      `?latitude=${latitude.toFixed(6)}&longitude=${longitude.toFixed(6)}` +
      `&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_sum,precipitation_probability_max` +
      `&forecast_days=7&timezone=Asia%2FShanghai`;
    const res = await fetch(url, { signal: controller.signal });
    if (!res.ok) return [];
    const payload = (await res.json()) as {
      daily?: {
        time?: string[];
        weather_code?: number[];
        temperature_2m_max?: number[];
        temperature_2m_min?: number[];
        precipitation_sum?: number[];
        precipitation_probability_max?: number[];
      };
    };
    const dates = payload.daily?.time;
    if (!Array.isArray(dates) || dates.length === 0) return [];
    return dates.slice(0, 7).map((date, idx) => {
      const code = payload.daily?.weather_code?.[idx];
      const maxT = payload.daily?.temperature_2m_max?.[idx];
      const minT = payload.daily?.temperature_2m_min?.[idx];
      const precip = payload.daily?.precipitation_sum?.[idx];
      const prob = payload.daily?.precipitation_probability_max?.[idx];
      return {
        date,
        condition: wmoWeatherCondition(code),
        temperatureMax: typeof maxT === "number" && Number.isFinite(maxT) ? String(Math.round(maxT)) : undefined,
        temperatureMin: typeof minT === "number" && Number.isFinite(minT) ? String(Math.round(minT)) : undefined,
        precipitationMm: typeof precip === "number" && Number.isFinite(precip) ? precip : 0,
        precipitationProbability: typeof prob === "number" && Number.isFinite(prob) ? Math.round(prob) : 0,
        weatherCode: typeof code === "number" && Number.isFinite(code) ? code : undefined,
      };
    });
  } catch {
    return [];
  } finally {
    window.clearTimeout(timer);
  }
}

export function formatCropLabel(crop?: string): string {
  const c = (crop || "").trim().toLowerCase();
  if (!c || c === "plum" || c.includes("脆李")) return "巫山脆李";
  if (c === "citrus" || c.includes("柑橘")) return "柑橘";
  if (c === "rice" || c.includes("水稻")) return "水稻";
  return crop || "脆李";
}

export function formatFieldLabel(fieldId?: string): string {
  if (!fieldId) return "全园";
  const f = fieldId.trim();
  if (f === "field-wushan-plum-core-east") return "巫山脆李东坡核心区";
  if (f === "field-wushan-plum-core-west") return "巫山脆李西坡主产区";
  if (/^field-[0-9a-f-]{16,}$/i.test(f)) return "示范监测片区";
  if (f.startsWith("field-wushan-plum-central")) return "L-03 巫山脆李中部监测区";
  if (f.startsWith("field-wushan-plum-east")) return "L-04 巫山脆李东部监测区";
  if (f.startsWith("field-wushan-plum-south")) return "L-05 巫山脆李南部监测区";
  if (f.startsWith("field-wushan-plum-north")) return "L-06 巫山脆李北部监测区";
  if (f.startsWith("field-")) return "示范监测地块";
  return f;
}

export function formatTaskTitle(title?: string): string {
  if (!title) return "农事执行工单";
  return title
    .replace(/field-wushan-plum-core-east/gi, "巫山脆李东坡核心区")
    .replace(/field-wushan-plum-core-west/gi, "巫山脆李西坡主产区")
    .replace(/field-[0-9a-f-]{16,}/gi, "示范监测片区")
    .replace(/Phase\s*G\s*citrus\s*block\s*\d*/gi, "示范柑橘片区")
    .trim();
}

export function formatDiagnosisSummary(summary?: string): string {
  if (!summary) return "已完成视觉与上下文综合诊断，建议结合知识中心标准图鉴进一步确认。";
  return summary
    .replace(/field-wushan-plum-core-east/gi, "巫山脆李东坡核心区")
    .replace(/field-wushan-plum-core-west/gi, "巫山脆李西坡主产区")
    .replace(/field-wushan-plum-[a-z-]+/gi, "巫山脆李监测区")
    .replace(/field-[0-9a-f-]{16,}/gi, "示范监测片区")
    .replace(/（\s*plum\s*）|\(\s*plum\s*\)/gi, "（巫山脆李）")
    .replace(/（\s*citrus\s*）|\(\s*citrus\s*\)/gi, "（柑橘）")
    .replace(/（\s*rice\s*）|\(\s*rice\s*\)/gi, "（水稻）")
    .replace(/\bplum\b/gi, "巫山脆李")
    .replace(/\bcitrus\b/gi, "柑橘")
    .replace(/\brice\b/gi, "水稻")
    .trim();
}

export function formatPriority(priority?: string): { text: string; cls: string } {
  const p = (priority || "").toUpperCase();
  if (p === "HIGH" || p === "URGENT" || p.includes("高")) return { text: "高", cls: "is-avoid" };
  if (p === "LOW" || p.includes("低")) return { text: "低", cls: "is-optimal" };
  return { text: "中", cls: "is-caution" };
}

export function formatAssignee(assignee?: string): string {
  if (!assignee || !assignee.trim()) return "待指派";
  if (/pilot-browser-operator|phase-g-operator/i.test(assignee)) return "巡园运营员";
  return assignee;
}

export function computeDailyWorkWindows(
  weather?: CurrentWeatherContext,
  fallbackWeather?: { temperature?: string | number; condition?: string; humidity?: string | number; windPower?: string },
): DailyWorkWindow[] {
  const forecast = weather?.forecast ?? [];
  if (!forecast.length) {
    const cond = weather?.condition || fallbackWeather?.condition || "多云";
    const rawTemp = weather?.temperature ?? fallbackWeather?.temperature;
    if (rawTemp == null && weather?.status !== "READY") return [];
    const temp = rawTemp != null ? `${String(rawTemp).replace(/°C$/i, "")}°C` : "—";
    const humidity = weather?.humidity ?? fallbackWeather?.humidity;
    const windPower = weather?.windPower ?? fallbackWeather?.windPower;
    const rain24 = typeof weather?.rainfallForecast24h === "number" ? weather.rainfallForecast24h : 0;
    const prob24 = typeof weather?.rainfallProbability24h === "number" ? weather.rainfallProbability24h : 0;
    const hasRain = rain24 >= 1.5 || prob24 >= 55 || /雨|雪|雷/.test(cond);
    const currentTemp = Number(String(rawTemp ?? "").replace(/[^\d.-]/g, ""));
    const freezing = Number.isFinite(currentTemp) && currentTemp <= 0;
    const todayStr = new Date().toISOString().slice(0, 10);
    return [{
      date: todayStr,
      shortDate: "今日实况",
      condition: cond,
      tempRange: `${temp}${humidity ? ` · 湿度 ${humidity}%` : ""}`,
      rainMm: Math.round(rain24 * 10) / 10,
      rainProb: Math.round(prob24),
      spray: hasRain || freezing ? "avoid" : "optimal",
      fertilize: rain24 >= 10 || freezing ? "avoid" : hasRain ? "caution" : "optimal",
      harvest: hasRain || freezing ? "avoid" : "optimal",
      note: freezing
        ? `当前气温 ${temp}，低温冰冻风险，不宜喷药、追肥与采收`
        : hasRain
          ? "实时降水条件，不宜喷药与采收"
          : `风力${windPower || "平稳"}，适宜开展田间管护、清园与施药`,
    }];
  }

  const weekdayNames = ["周日", "周一", "周二", "周三", "周四", "周五", "周六"];

  return forecast.slice(0, 7).map((day, idx) => {
    const rainMm = typeof day.precipitationMm === "number" ? day.precipitationMm : 0;
    const rainProb = typeof day.precipitationProbability === "number" ? day.precipitationProbability : 0;
    const liveCond = idx === 0 ? weather?.condition || fallbackWeather?.condition : undefined;
    const cond = liveCond || day.condition || (rainMm > 0.5 ? "小雨" : "多云");
    const maxT = day.temperatureMax !== undefined ? Number(day.temperatureMax) : NaN;
    const minT = day.temperatureMin !== undefined ? Number(day.temperatureMin) : NaN;
    const hasRain = rainMm >= 1.5 || rainProb >= 55 || /雨|雪|雷/.test(cond);
    const lightRain = !hasRain && (rainMm >= 0.3 || rainProb >= 30);
    const highHeat = Number.isFinite(maxT) && maxT >= 34;
    const freezing = Number.isFinite(minT) && minT <= 0;
    const nearFreezing = Number.isFinite(minT) && minT > 0 && minT <= 2;

    const spray: WindowLevel = hasRain || highHeat || freezing ? "avoid" : lightRain || nearFreezing ? "caution" : "optimal";
    const fertilize: WindowLevel = rainMm >= 10 || /暴雨|大雨/.test(cond) || freezing ? "avoid" : hasRain ? "caution" : "optimal";
    const harvest: WindowLevel = hasRain || freezing ? "avoid" : lightRain || nearFreezing ? "caution" : "optimal";

    const liveWind = idx === 0 ? weather?.windPower || fallbackWeather?.windPower : undefined;
    const liveHumidity = idx === 0 ? weather?.humidity ?? fallbackWeather?.humidity : undefined;

    const note = freezing
      ? `最低气温 ${Math.round(minT)}°C，低温冰冻风险，不宜喷药、追肥与采收${hasRain ? "，并注意清沟防冻" : ""}`
      : hasRain
        ? "预报降水，药液易冲刷，不宜喷药与采收"
        : highHeat
          ? "高温时段易灼伤叶片，建议清晨/傍晚作业"
          : nearFreezing
            ? `最低气温 ${Math.round(minT)}°C，近冰点，施药与采收需谨慎评估`
            : lightRain
              ? "零星降水风险，施药请密切关注云层变化"
              : liveWind
                ? `风力${liveWind}${liveHumidity ? ` · 湿度 ${liveHumidity}%` : ""}，气象平稳，适宜全园打药、追肥与巡园`
                : "气象平稳，适宜全园打药、追肥与巡园";

    let shortDate = day.date.slice(5);
    if (idx === 0) {
      shortDate = `今日 ${day.date.slice(5)}`;
    } else if (idx === 1) {
      shortDate = `明日 ${day.date.slice(5)}`;
    } else {
      const parsed = new Date(`${day.date}T00:00:00`);
      const wd = Number.isNaN(parsed.getTime()) ? "" : weekdayNames[parsed.getDay()];
      shortDate = wd ? `${wd} ${day.date.slice(5)}` : day.date.slice(5);
    }

    const tempRange =
      Number.isFinite(minT) && Number.isFinite(maxT)
        ? `${Math.round(minT)}~${Math.round(maxT)}°C`
        : idx === 0 && (weather?.temperature ?? fallbackWeather?.temperature) != null
          ? `${String(weather?.temperature ?? fallbackWeather?.temperature).replace(/°C$/i, "")}°C`
          : "—";

    return {
      date: day.date,
      shortDate,
      condition: cond,
      tempRange,
      rainMm: Math.round(rainMm * 10) / 10,
      rainProb: Math.round(rainProb),
      spray,
      fertilize,
      harvest,
      note,
    };
  });
}

export function detectWeatherTaskConflicts(
  windows: DailyWorkWindow[],
  tasks: MonitoringTaskItem[],
): WeatherTaskConflict[] {
  if (!windows.length || !tasks.length) return [];
  const winByDate = new Map(windows.map((w) => [w.date, w]));
  const conflicts: WeatherTaskConflict[] = [];

  for (const task of tasks) {
    if (task.status === "COMPLETED" || task.status === "CANCELLED") continue;
    const sched = (task.scheduledFor || "").slice(0, 10);
    if (!sched) continue;
    const w = winByDate.get(sched);
    if (!w) continue;

    const title = task.title || "农事工单";
    const isSpray = /药|喷|防治|杀菌|杀虫|清园/.test(title);
    const isHarvest = /采收|采摘/.test(title);
    const bad = isSpray ? w.spray === "avoid" : isHarvest ? w.harvest === "avoid" : w.fertilize === "avoid";
    if (!bad) continue;

    const nextGood = windows.find(
      (cand) =>
        cand.date > sched &&
        (isSpray ? cand.spray === "optimal" : isHarvest ? cand.harvest === "optimal" : cand.fertilize === "optimal"),
    );
    if (!nextGood) continue;

    conflicts.push({
      taskId: task.taskId,
      title,
      scheduledDate: sched,
      reason: `${sched} ${w.condition}（降水概率 ${w.rainProb}%），不适宜开展「${title}」`,
      suggestedDate: nextGood.date,
    });
  }
  return conflicts;
}

/** Phase 2 preview data (explicitly badged as Demo Preview until scheduled daytime camera snapshots go live). */
export interface GrowthTimelineFrame {
  id: string;
  dateLabel: string;
  stageLabel: string;
  cameraLabel: string;
  metrics: string;
  imageUrl: string;
}

export const GROWTH_TIMELINE_PREVIEW: GrowthTimelineFrame[] = [
  {
    id: "g-bloom",
    dateLabel: "3月16日 · 10:00",
    stageLabel: "盛花期",
    cameraLabel: "L-01 示范核心区 · 03号球机",
    metrics: "花朵开放度 88% · 气温 14.2°C",
    imageUrl: "https://farmap-1317766785.cos.ap-chongqing.myqcloud.com/farmap/reference/phenology/plum/flowering/plum-pheno-flowering-01.jpg",
  },
  {
    id: "g-young",
    dateLabel: "4月18日 · 10:00",
    stageLabel: "幼果期",
    cameraLabel: "L-01 示范核心区 · 03号球机",
    metrics: "平均果径 1.4 cm · 坐果率 76%",
    imageUrl: "https://farmap-1317766785.cos.ap-chongqing.myqcloud.com/farmap/reference/phenology/plum/fruiting/plum-pheno-fruiting-01.jpg",
  },
  {
    id: "g-swell",
    dateLabel: "6月12日 · 10:00",
    stageLabel: "果实膨大期",
    cameraLabel: "L-01 示范核心区 · 03号球机",
    metrics: "平均果径 3.1 cm · 果粉初显",
    imageUrl: "https://farmap-1317766785.cos.ap-chongqing.myqcloud.com/farmap/reference/phenology/plum/fruit_development/plum-pheno-fruit_development-01.jpg",
  },
  {
    id: "g-harvest",
    dateLabel: "7月15日 · 09:30",
    stageLabel: "采收成熟期",
    cameraLabel: "L-01 示范核心区 · 03号球机",
    metrics: "可溶性固形物 13.4% · 适宜采收",
    imageUrl: "https://farmap-1317766785.cos.ap-chongqing.myqcloud.com/farmap/reference/phenology/plum/ripening/plum-pheno-ripening-01.jpg",
  },
];
