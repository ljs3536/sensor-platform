/**
 * graph.ts(기존 graph.js) 차트를 React 카드로 감싼다.
 * - GraphCard: 카드 제목 줄 범례(누르면 숨기기/보이기) + 캔버스. 데이터만 바뀌면 확대·고정 커서·축 고정이 유지된다.
 * - AxisBar: 그래프 아래 "축 고정" 줄(대상 그래프 선택, X/Y 고정, 최소·최대 입력, 적용, 자동).
 */
import { useEffect, useRef, useState, type ReactNode } from "react";
import {
  applyRange,
  createChart,
  destroyChart,
  getRange,
  isLocked,
  release,
  resetZoom,
  setAxes,
  setAxisType,
  setLock,
  setSeries,
  setTimeAxis,
  toggleDataset,
  type GraphChart,
  type LegendEntry,
  type SeriesSpec,
} from "../lib/graph";

interface GraphCardProps {
  title: ReactNode;
  series: SeriesSpec[];
  xLabel: string;
  yLabel: string;
  logX?: boolean;
  logY?: boolean;
  height?: number;
  /** 카드 제목 오른쪽 끝에 붙일 조작(단위 선택 등). */
  actions?: ReactNode;
  /** 그래프 아래 한 줄 설명. */
  footer?: ReactNode;
  empty?: string;
  onChart?: (chart: GraphChart | null) => void;
  className?: string;
  /** X가 시각(ms)일 때 눈금 글자: "hour"=MM-DD HH:mm, "day"=MM-DD. */
  timeAxis?: "hour" | "day";
}

export function GraphCard({
  title,
  series,
  xLabel,
  yLabel,
  logX = false,
  logY = false,
  height = 320,
  actions,
  footer,
  empty = "표시할 데이터가 없습니다.",
  onChart,
  className,
  timeAxis,
}: GraphCardProps) {
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const chartRef = useRef<GraphChart | null>(null);
  const [legend, setLegend] = useState<LegendEntry[]>([]);
  const onChartRef = useRef(onChart);
  const padded = useRef(false);
  onChartRef.current = onChart;

  useEffect(() => {
    if (!canvasRef.current) return undefined;
    const chart = createChart(canvasRef.current, { onLegend: setLegend, xLabel, yLabel, logX, logY });
    chartRef.current = chart;
    onChartRef.current?.(chart);
    return () => {
      onChartRef.current?.(null);
      destroyChart(chart);
      chartRef.current = null;
    };
    // 차트는 한 번만 만든다. 축·데이터는 아래 effect에서 갱신.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    const chart = chartRef.current;
    if (!chart) return;
    setAxisType(chart, "x", logX);
    setAxisType(chart, "y", logY);
    setAxes(chart, xLabel, yLabel);
    setTimeAxis(chart, !!timeAxis, timeAxis === "hour");
    // 시각 축에 X가 한 값뿐이면(통계 첫날 등) 앞뒤로 한 칸(시간/하루)씩 넓혀 점이 가운데 오게 한다.
    if (timeAxis && !isLocked(chart, "x")) {
      const xs = new Set<number>();
      series.forEach((s) => s.points.forEach((p) => Number.isFinite(p.x) && Number.isFinite(p.y) && xs.add(p.x)));
      const scale = chart.options.scales!.x as { min?: number; max?: number };
      const pad = timeAxis === "hour" ? 3600_000 : 86_400_000;
      if (xs.size === 1) {
        const [only] = [...xs];
        scale.min = only - pad;
        scale.max = only + pad;
        padded.current = true;
      } else if (padded.current) {
        delete scale.min;
        delete scale.max;
        padded.current = false;
      }
    }
    setSeries(chart, series);
  }, [series, xLabel, yLabel, logX, logY, timeAxis]);

  const hasData = series.some((s) => s.points.length > 0);

  return (
    <section className={`card chart-card ${className || ""}`}>
      <header className="card-head">
        <h2>{title}</h2>
        <span className="card-legend">
          {legend.map((item) => (
            <button
              key={item.index}
              type="button"
              className={`legend-item${item.hidden ? " off" : ""}`}
              title="눌러서 숨기기/보이기"
              onClick={() => chartRef.current && toggleDataset(chartRef.current, item.index)}
            >
              <i className={`legend-swatch${item.dashed ? " dashed" : ""}`} style={{ borderColor: item.color }} />
              {item.text}
            </button>
          ))}
        </span>
        {actions && <span className="card-actions">{actions}</span>}
      </header>
      <div className="chart-box" style={{ height }}>
        <canvas ref={canvasRef} />
        {!hasData && <div className="chart-empty">{empty}</div>}
      </div>
      {footer && <div className="chart-foot">{footer}</div>}
    </section>
  );
}

/** 여러 그래프 중 하나를 골라 축을 고정한다(기존 bindAxisBar). */
export function AxisBar({ charts }: { charts: Record<string, GraphChart | null> }) {
  const names = Object.keys(charts).filter((k) => charts[k]);
  const [target, setTarget] = useState(names[0] || "");
  const [lockX, setLockX] = useState(false);
  const [lockY, setLockY] = useState(false);
  const [range, setRangeState] = useState({ xMin: "", xMax: "", yMin: "", yMax: "" });
  const [error, setError] = useState("");

  const chosen = charts[target] || charts[names[0]] || null;

  const sync = () => {
    const plot = chosen;
    if (!plot) return;
    setLockX(isLocked(plot, "x"));
    setLockY(isLocked(plot, "y"));
    const x = getRange(plot, "x");
    const y = getRange(plot, "y");
    const text = (v: number | undefined) => (Number.isFinite(v) ? String(Number((v as number).toPrecision(8))) : "");
    setRangeState({ xMin: text(x.min), xMax: text(x.max), yMin: text(y.min), yMax: text(y.max) });
  };

  useEffect(() => {
    if (!target && names[0]) setTarget(names[0]);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [names.join("|")]);

  useEffect(() => {
    sync();
    const canvas = chosen?.canvas;
    if (!canvas) return undefined;
    const onChange = () => sync();
    canvas.addEventListener("graph-axis-change", onChange);
    return () => canvas.removeEventListener("graph-axis-change", onChange);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [chosen]);

  if (!names.length) return null;

  const apply = () => {
    if (!chosen) return;
    setError("");
    try {
      if (range.xMin.trim() && range.xMax.trim()) applyRange(chosen, "x", range.xMin, range.xMax);
      if (range.yMin.trim() && range.yMax.trim()) applyRange(chosen, "y", range.yMin, range.yMax);
    } catch (err) {
      setError((err as Error).message);
    }
    sync();
  };

  return (
    <div className="axis-bar">
      <label>
        대상
        <select value={target} onChange={(e) => setTarget(e.target.value)}>
          {names.map((name) => (
            <option key={name} value={name}>
              {name}
            </option>
          ))}
        </select>
      </label>
      <label className="check">
        <input
          type="checkbox"
          checked={lockX}
          onChange={(e) => {
            if (chosen) setLock(chosen, "x", e.target.checked);
            sync();
          }}
        />
        X 고정
      </label>
      <label className="check">
        <input
          type="checkbox"
          checked={lockY}
          onChange={(e) => {
            if (chosen) setLock(chosen, "y", e.target.checked);
            sync();
          }}
        />
        Y 고정
      </label>
      <span className="axis-range">
        X
        <input value={range.xMin} onChange={(e) => setRangeState({ ...range, xMin: e.target.value })} placeholder="최소" />
        ~
        <input value={range.xMax} onChange={(e) => setRangeState({ ...range, xMax: e.target.value })} placeholder="최대" />
      </span>
      <span className="axis-range">
        Y
        <input value={range.yMin} onChange={(e) => setRangeState({ ...range, yMin: e.target.value })} placeholder="최소" />
        ~
        <input value={range.yMax} onChange={(e) => setRangeState({ ...range, yMax: e.target.value })} placeholder="최대" />
      </span>
      <button type="button" onClick={apply}>
        적용
      </button>
      <button
        type="button"
        className="ghost"
        onClick={() => {
          if (!chosen) return;
          release(chosen, "x");
          release(chosen, "y");
          sync();
        }}
      >
        자동
      </button>
      <button type="button" className="ghost" onClick={() => chosen && (resetZoom(chosen), sync())}>
        전체 보기
      </button>
      {error && <span className="error-text">{error}</span>}
      <span className="hint">휠: 확대 · 왼쪽 버튼+휠: X만 · 오른쪽 버튼+휠: Y만 · 드래그: 이동 · 클릭: 커서 고정(← →)</span>
    </div>
  );
}
