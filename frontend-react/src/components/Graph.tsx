/**
 * `lib/graph.ts`의 Chart.js 인터랙티브 차트를 React 컴포넌트로 감싸는 래퍼 모듈.
 * - 담당 기능: 카드형 그래프 컨테이너(`GraphCard`)와 다중 그래프 공용 축 범위 제어 바(`AxisBar`).
 * - 주요 연동 모듈: `lib/graph.ts`(`createChart`, `setSeries`, `setLock`, `applyRange`, `release`, `resetZoom` 등).
 * - GraphCard: 카드 제목 줄 범례(누르면 숨기기/보이기) + 캔버스. 데이터만 바뀌면 확대·고정 커서·축 고정이 유지된다.
 * - AxisBar: 그래프 아래 "축 고정" 줄(대상 그래프 선택, X/Y 고정, 최소·최대 입력, 적용, 자동).
 */
import { useEffect, useRef, useState, type ReactNode } from "react";
import { Help } from "./ui";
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

/** `GraphCard` 컴포넌트 Props. */
interface GraphCardProps {
  /** 카드 상단 제목 */
  title: ReactNode;
  /** 차트에 표시할 시리즈 목록 */
  series: SeriesSpec[];
  /** X축 제목 */
  xLabel: string;
  /** Y축 제목 */
  yLabel: string;
  /** X축 로그 스케일 여부 */
  logX?: boolean;
  /** Y축 로그 스케일 여부 */
  logY?: boolean;
  /** 캔버스 영역 높이(px, 기본 320) */
  height?: number;
  /** 카드 제목 오른쪽 끝에 붙일 조작(단위 선택 등). */
  actions?: ReactNode;
  /** 그래프 아래 한 줄 설명. */
  footer?: ReactNode;
  /** 데이터가 비어 있을 때 캔버스 위에 띄울 안내 문구 */
  empty?: string;
  /** 차트 생성·파괴 시 인스턴스를 부모(`AxisBar` 연동용)로 전달하는 콜백 */
  onChart?: (chart: GraphChart | null) => void;
  className?: string;
  /** X가 시각(ms)일 때 눈금 글자: "hour"=MM-DD HH:mm, "day"=MM-DD. */
  timeAxis?: "hour" | "day";
}

/**
 * 제목 줄 인터랙티브 범례와 Chart.js 캔버스를 포함하는 그래프 카드 컴포넌트.
 * 차트 인스턴스는 마운트 시 한 번만 생성하며, props가 바뀔 때는 축 설정과 데이터셋만 갱신해
 * 사용자의 확대/이동 상태와 고정 커서를 유지한다.
 */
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

  // 마운트 시 Chart.js 인스턴스를 1회 생성하고, 언마운트 시 리스너와 인스턴스를 정리한다.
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

  // 축 타입(선형/로그)·제목·시각 눈금·시리즈 데이터 변경 시 차트 인스턴스를 파괴하지 않고 인플레이스 갱신한다.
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

/**
 * 등록된 여러 `GraphChart` 중 하나를 선택해 X/Y 축 잠금 및 최소·최대 범위를 제어하는 도구 바.
 * 캔버스의 `graph-axis-change` 커스텀 이벤트를 구독해 휠 줌·드래그 결과를 입력 칸에 실시간 반영한다.
 */
export function AxisBar({ charts }: { charts: Record<string, GraphChart | null> }) {
  const names = Object.keys(charts).filter((k) => charts[k]);
  const [target, setTarget] = useState(names[0] || "");
  const [lockX, setLockX] = useState(false);
  const [lockY, setLockY] = useState(false);
  const [range, setRangeState] = useState({ xMin: "", xMax: "", yMin: "", yMax: "" });
  const [error, setError] = useState("");

  const chosen = charts[target] || charts[names[0]] || null;

  // 선택된 차트의 현재 축 잠금 상태와 수동 범위 값을 입력 폼 상태로 동기화한다.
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

  // 차트 목록이 처음 준비될 때 첫 번째 차트를 기본 제어 대상으로 지정한다.
  useEffect(() => {
    if (!target && names[0]) setTarget(names[0]);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [names.join("|")]);

  // 대상 차트가 바뀌거나 캔버스에서 확대/드래그/초기화가 일어나면 입력 바 값을 동기화한다.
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

  // 사용자가 입력한 X/Y 최소·최대 범위를 검증 후 차트에 적용한다.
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
      <Help label="그래프 조작법">
        <p>휠: 확대 · 왼쪽 버튼+휠: X만 · 오른쪽 버튼+휠: Y만</p>
        <p>드래그: 이동 · 클릭: 커서 고정(← →)</p>
      </Help>
    </div>
  );
}
