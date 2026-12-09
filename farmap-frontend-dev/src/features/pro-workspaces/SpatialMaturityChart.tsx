import { useEffect, useMemo, useRef } from "react";
import * as echarts from "echarts/core";
import type { ECharts } from "echarts/core";
import { BarChart, LineChart } from "echarts/charts";
import { GridComponent, TooltipComponent } from "echarts/components";
import { CanvasRenderer } from "echarts/renderers";
import type { EChartsOption } from "echarts";
import type { MaturityObservation, MaturityStageCounts } from "@/features/maturity/service";

echarts.use([BarChart, LineChart, GridComponent, TooltipComponent, CanvasRenderer]);

type Props = {
  cropLabel: string;
  observations: MaturityObservation[];
  stageCounts?: MaturityStageCounts;
  confidence?: number;
  scopeLabel: string;
};

const BUCKETS = [
  { key: "UNRIPE", label: "青果", color: "#A5CEB3" },
  { key: "TURNING", label: "转色", color: "#3D7A52" },
  { key: "RIPE", label: "采收峰", color: "#D49B42" },
  { key: "OVER_RIPE", label: "过熟", color: "#C86D3B" },
] as const;

export function SpatialMaturityChart({ cropLabel, observations, stageCounts, confidence, scopeLabel }: Props) {
  const hostRef = useRef<HTMLDivElement | null>(null);

  const stats = useMemo(() => {
    const distribution = stageCounts && BUCKETS.some((bucket) => (stageCounts[bucket.key] ?? 0) > 0);
    const counts: Record<string, number> = { UNRIPE: 0, TURNING: 0, RIPE: 0, OVER_RIPE: 0 };
    let unknownOrMixed = 0;
    if (distribution && stageCounts) {
      for (const bucket of BUCKETS) counts[bucket.key] = stageCounts[bucket.key] ?? 0;
    } else {
      for (const obs of observations) {
        const stage = obs.stage === "OVERRIPE" ? "OVER_RIPE" : obs.stage ?? "UNKNOWN";
        if (stage in counts) counts[stage] += 1;
        else unknownOrMixed += 1;
      }
    }
    const recognized = distribution
      ? BUCKETS.reduce((sum, bucket) => sum + (counts[bucket.key] ?? 0), 0)
      : Object.values(counts).reduce((a, b) => a + b, 0);
    const ripeRatio = distribution
      ? Math.round(counts.RIPE ?? 0)
      : recognized > 0 ? Math.round((counts.RIPE / recognized) * 100) : 0;
    return { counts, recognized, unknownOrMixed, ripeRatio, distribution: Boolean(distribution) };
  }, [observations, stageCounts]);

  useEffect(() => {
    const el = hostRef.current;
    if (!el || stats.recognized === 0) return;
    let chart: ECharts | undefined;
    try {
      chart = echarts.init(el, undefined, { renderer: "canvas" });
      const dataValues = BUCKETS.map((b) => stats.counts[b.key] ?? 0);
      const option: EChartsOption = {
        animationDuration: 320,
        grid: { top: 18, right: 12, bottom: 26, left: 32, containLabel: false },
        tooltip: {
          trigger: "axis",
          formatter: (params: unknown) => {
            const first = Array.isArray(params) ? params[0] : params;
            const p = first as { name?: string; value?: number };
            const suffix = stats.distribution ? "%" : " 帧";
            return `${p?.name ?? ""}：${p?.value ?? 0}${suffix}`;
          },
        },
        xAxis: {
          type: "category",
          data: BUCKETS.map((b) => b.label),
          axisLine: { lineStyle: { color: "#E6E2D8" } },
          axisTick: { show: false },
          axisLabel: { color: "#4A554E", fontSize: 11 },
        },
        yAxis: {
          type: "value",
          minInterval: stats.distribution ? 10 : 1,
          max: stats.distribution ? 100 : undefined,
          axisLabel: {
            color: "#7D7A72",
            fontSize: 10,
            formatter: stats.distribution ? "{value}%" : "{value}",
          },
          splitLine: { lineStyle: { color: "#EFECE4" } },
        },
        series: [
          {
            type: "bar",
            barWidth: 26,
            data: BUCKETS.map((b, idx) => ({
              value: dataValues[idx],
              itemStyle: {
                color: b.color,
                borderRadius: [6, 6, 0, 0],
              },
            })),
          },
          {
            type: "line",
            smooth: true,
            symbol: "circle",
            symbolSize: 6,
            lineStyle: { color: "#152820", width: 2 },
            itemStyle: { color: "#FCFBF8", borderColor: "#152820", borderWidth: 2 },
            data: dataValues,
          },
        ],
      };
      chart.setOption(option);
    } catch {
      chart?.dispose();
      return;
    }

    const observer = new ResizeObserver(() => chart?.resize());
    observer.observe(el);
    return () => {
      observer.disconnect();
      chart?.dispose();
    };
  }, [stats]);

  const confidenceText = typeof confidence === "number" && Number.isFinite(confidence)
    ? ` · 置信度 ${Math.round(confidence * 100)}%`
    : "";

  return (
    <section className="fm-inspector-card" aria-label="成熟度分布统计">
      <div className="fm-inspector-card__head">
        <strong>{cropLabel || "果园"}成熟度分布 ({scopeLabel})</strong>
        <span className="fm-inspector-badge">
          {stats.recognized > 0
            ? `采收峰 ${stats.ripeRatio}% · ${stats.distribution ? "加权" : `${stats.recognized}帧`}${confidenceText}`
            : "暂无样本"}
        </span>
      </div>
      {stats.recognized > 0 ? (
        <>
          <div ref={hostRef} className="fm-inspector-chart" role="img" aria-label={`${cropLabel || "果园"}成熟度分布图`} />
          {!stats.distribution && stats.unknownOrMixed > 0 && (
            <small className="fm-inspector-footnote">
              另有 {stats.unknownOrMixed} 帧画面为混合或暂无法辨识阶段。
            </small>
          )}
          {stats.distribution && (
            <small className="fm-inspector-footnote">
              按各机位置信度×画质加权聚合；模糊或逆光画面权重更低。
            </small>
          )}
        </>
      ) : (
        <div className="fm-inspector-empty">
          暂无可判读的成熟度样本画面；点击上方“发起本片区成熟度评估”可发起实时巡检。
        </div>
      )}
    </section>
  );
}
