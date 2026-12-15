/**
 * 통계 카드용 작은 선 그래프(기존 dashboard2.html sparkChart · web_ultrasonic dashboard.js makeLineChart 이식).
 * - X는 글자 라벨(시간·날짜), 확대·고정 커서 없이 마우스를 올리면 값만 보인다.
 * - 테마를 바꾸면(sensor-theme 이벤트) 눈금·격자 색을 다시 칠한다.
 */
import { useEffect, useRef } from "react";
import { Chart, type ChartDataset } from "chart.js";
import { chartColors, FONT } from "../lib/graph";

/** 통계 패널 글자·격자 색(기존 dashboard2: --d2-ink-3 · --d2-line). 그래프 카드용 --chart-* 는 Gray 테마에서 어두운 카드 기준이라 쓰지 않는다. */
function panelColors() {
  const css = getComputedStyle(document.documentElement);
  const v = (name: string) => css.getPropertyValue(name).trim();
  const c = chartColors();
  return { text: v("--d2-ink-2") || c.text, tick: v("--d2-ink-3") || c.text, grid: v("--d2-line") || c.grid };
}

export interface MiniSeries {
  label: string;
  data: (number | null)[];
  color: string;
  dashed?: boolean;
  width?: number;
  /** 아래를 옅은 같은 색으로 채움(기존 진동 카드). */
  fill?: boolean;
  /** 점 크기. 기본: 점이 8개 이하이면 2.5, 많으면 0. */
  point?: number;
  /** 툴팁에서 뺀다(기준선 등). */
  quiet?: boolean;
}

function alpha(hex: string, a: number) {
  const n = parseInt(hex.replace("#", ""), 16);
  if (!Number.isFinite(n) || hex.length !== 7) return hex;
  return `rgba(${(n >> 16) & 255}, ${(n >> 8) & 255}, ${n & 255}, ${a})`;
}

export function MiniChart({
  labels,
  series,
  height = 92,
  legend = false,
  unit = "",
  digits = 2,
  delta = false,
  signed = false,
}: {
  labels: string[];
  series: MiniSeries[];
  height?: number;
  legend?: boolean;
  unit?: string;
  digits?: number;
  /** ΔdB 그래프: 0 격자선을 빨갛게, 최소 범위 -3~+3. */
  delta?: boolean;
  /** 툴팁 값에 + 부호. */
  signed?: boolean;
}) {
  const ref = useRef<HTMLCanvasElement>(null);
  const chartRef = useRef<Chart<"line", (number | null)[], string> | null>(null);

  useEffect(() => {
    const canvas = ref.current;
    if (!canvas) return;
    const build = () => {
      chartRef.current?.destroy();
      const c = panelColors();
      const datasets: ChartDataset<"line", (number | null)[]>[] = series.map((s) => ({
        label: s.label,
        data: s.data,
        borderColor: s.color,
        backgroundColor: s.fill ? alpha(s.color, 0.12) : s.color,
        fill: s.fill ? "origin" : false,
        borderWidth: s.width ?? 1.8,
        borderDash: s.dashed ? [4, 4] : [],
        pointRadius: s.point ?? (labels.length <= 8 ? 2.5 : 0),
        pointHoverRadius: 4,
        pointBackgroundColor: s.color,
        tension: 0.25,
        spanGaps: true,
      }));
      chartRef.current = new Chart<"line", (number | null)[], string>(canvas, {
        type: "line",
        data: { labels, datasets },
        options: {
          responsive: true,
          maintainAspectRatio: false,
          animation: false,
          interaction: { mode: "index", intersect: false },
          plugins: {
            legend: {
              display: legend,
              position: "top",
              labels: { boxWidth: 12, boxHeight: 2, font: { size: 10.5, family: FONT }, color: c.text, padding: 6 },
            },
            tooltip: {
              displayColors: series.length > 1,
              filter: (ctx) => !series[ctx.datasetIndex]?.quiet,
              callbacks: {
                label: (ctx) => {
                  const v = ctx.parsed.y;
                  if (v === null || v === undefined || !Number.isFinite(v)) return `${ctx.dataset.label}: -`;
                  const text = v.toFixed(digits);
                  return `${ctx.dataset.label}: ${signed && v > 0 ? "+" : ""}${text}${unit ? ` ${unit}` : ""}`;
                },
              },
            },
          },
          scales: {
            x: {
              ticks: { maxTicksLimit: 4, font: { size: 9.5, family: FONT }, color: c.tick, maxRotation: 0, autoSkip: true },
              grid: { display: false },
              border: { display: false },
            },
            y: {
              ticks: { maxTicksLimit: 4, font: { size: 9.5, family: FONT }, color: c.tick },
              grid: {
                color: (ctx) => (delta && ctx.tick && ctx.tick.value === 0 ? "rgba(220, 38, 38, 0.6)" : c.grid),
              },
              border: { display: false },
              ...(delta ? { suggestedMin: -3, suggestedMax: 3 } : {}),
            },
          },
        },
      });
    };
    build();
    const onTheme = () => requestAnimationFrame(build);
    window.addEventListener("sensor-theme", onTheme);
    return () => {
      window.removeEventListener("sensor-theme", onTheme);
      chartRef.current?.destroy();
      chartRef.current = null;
    };
  }, [labels, series, legend, unit, digits, delta, signed]);

  return (
    <div className="mini-plot" style={{ height }}>
      <canvas ref={ref} />
    </div>
  );
}
