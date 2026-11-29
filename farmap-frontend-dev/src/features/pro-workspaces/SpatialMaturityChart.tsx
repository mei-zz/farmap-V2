import { useEffect, useMemo, useRef } from "react";
import * as echarts from "echarts/core";
import type { ECharts } from "echarts/core";
import { BarChart, LineChart } from "echarts/charts";
import { GridComponent, TooltipComponent } from "echarts/components";
import { CanvasRenderer } from "echarts/renderers";
import type { EChartsOption } from "echarts";
import type { MaturityObservation } from "@/features/maturity/service";

echarts.use([BarChart, LineChart, GridComponent, TooltipComponent, CanvasRenderer]);

type Props = {
  cropLabel: string;
  observations: MaturityObservation[];
  scopeLabel: string;
};

const BUCKETS = [
  { key: "UNRIPE", label: "青果", color: "#a7f3d0" },
  { key: "TURNING", label: "转色", color: "#34d399" },
  { key: "RIPE", label: "采收峰", color: "#10b981" },
  { key: "OVER_RIPE", label: "过熟", color: "#f87171" },
] as const;

export function SpatialMaturityChart({ cropLabel, observations, scopeLabel }: Props) {
  const hostRef = useRef<HTMLDivElement | null>(null);

  const stats = useMemo(() => {
    const counts: Record<string, number> = { UNRIPE: 0, TURNING: 0, RIPE: 0, OVER_RIPE: 0 };
    let unknownOrMixed = 0;
    for (const obs of observations) {
      const stage = obs.stage ?? "UNKNOWN";
      if (stage === "OVERRIPE") counts.OVER_RIPE += 1;
      else if (stage in counts) counts[stage] += 1;
      else unknownOrMixed += 1;
    }
    const recognized = Object.values(counts).reduce((a, b) => a + b, 0);
    const ripeRatio = recognized > 0 ? Math.round((counts.RIPE / recognized) * 100) : 0;
    return { counts, recognized, unknownOrMixed, ripeRatio };
  }, [observations]);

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
            return `${p?.name ?? ""}：${p?.value ?? 0} 帧`;
          },
        },
        xAxis: {
          type: "category",
          data: BUCKETS.map((b) => b.label),
          axisLine: { lineStyle: { color: "#e5eae6" } },
          axisTick: { show: false },
          axisLabel: { color: "#5c6d63", fontSize: 11 },
        },
        yAxis: {
          type: "value",
          minInterval: 1,
          axisLabel: { color: "#829087", fontSize: 10 },
          splitLine: { lineStyle: { color: "#eef2ee" } },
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
            lineStyle: { color: "#26352d", width: 2 },
            itemStyle: { color: "#ffffff", borderColor: "#26352d", borderWidth: 2 },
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

  return (
    <section className="fm-inspector-card" aria-label="成熟度分布统计">
      <div className="fm-inspector-card__head">
        <strong>{cropLabel || "果园"}成熟度分布 ({scopeLabel})</strong>
        <span className="fm-inspector-badge">
          {stats.recognized > 0 ? `采收峰 ${stats.ripeRatio}% · ${stats.recognized}帧` : "暂无样本"}
        </span>
      </div>
      {stats.recognized > 0 ? (
        <>
          <div ref={hostRef} className="fm-inspector-chart" role="img" aria-label={`${cropLabel || "果园"}成熟度分布图`} />
          {stats.unknownOrMixed > 0 && (
            <small className="fm-inspector-footnote">
              另有 {stats.unknownOrMixed} 帧画面为混合或暂无法辨识阶段。
            </small>
          )}
        </>
      ) : (
        <div className="fm-inspector-empty">
          暂无可判读的成熟度样本画面；点击下方“向 AI 咨询”可发起实时巡检。
        </div>
      )}
    </section>
  );
}
