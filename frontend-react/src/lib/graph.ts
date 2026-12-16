/**
 * 진동(RAW·FFT·PSD)·초음파(M·dB)·통계 추이용 Chart.js 인터랙티브 그래프 엔진.
 * 기존 web_ultrasonic·web_db `static/graph.js`(GraphView)의 TypeScript 이식.
 * - 주요 연동 모듈: `components/Graph.tsx`(`GraphCard`, `AxisBar`), `lib/theme.tsx`(`repaintCharts`).
 *
 * 조작(기존과 같음):
 * - 휠: X·Y 함께 확대/축소(커서 기준). 왼쪽 버튼을 누른 채 휠: X만, 오른쪽 버튼을 누른 채 휠: Y만.
 * - 왼쪽 드래그: 이동(pointer capture). 축 고정(X/Y)이 켜진 축은 움직이지 않는다.
 * - 클릭(4px 안, 휠 없음): 35px 안의 가장 가까운 점에 고정 커서. 빈 곳 클릭은 해제.
 *   고정한 것은 "선 이름 + X"라 데이터가 바뀌어도 같은 선·같은 X의 새 Y를 보여 준다.
 *   선이 2개 이상 보이면 고정 X에서 모든 선의 값을 한 상자에 보인다.
 * - 키보드 ← → (Shift 10점), Home/End: 마지막으로 커서를 고정한 그래프에서 이웃 점으로 이동.
 * - 우클릭(휠 없이 뗄 때): X축 확대/축소 · 전체 보기 · 커서 해제 메뉴. Esc로 닫기.
 * - X 눈금 사이 세로 점선(midGrid).
 *
 * 바뀐 점: 색을 고정값 대신 CSS 변수(--chart-*)에서 읽어 White/Gray/Dark 테마를 따른다.
 * 창 전역 리스너는 차트마다 등록하고 destroy 때 함께 푼다(React 화면 전환 시 누수 방지).
 */
import {
  Chart,
  LineController,
  LineElement,
  PointElement,
  LinearScale,
  LogarithmicScale,
  CategoryScale,
  BarController,
  BarElement,
  Filler,
  Tooltip,
  Legend,
  type ChartDataset,
  type Plugin,
  type ScaleOptionsByType,
  type TooltipItem,
} from "chart.js";

// Chart.js 트리쉐이킹 등록: 선·막대·선형/로그/카테고리 축 및 툴팁·범례 플러그인
Chart.register(
  LineController,
  LineElement,
  PointElement,
  LinearScale,
  LogarithmicScale,
  CategoryScale,
  BarController,
  BarElement,
  Filler,
  Tooltip,
  Legend,
);

/** 차트 캔버스 텍스트 렌더링에 사용하는 공통 폰트 패밀리. */
export const FONT = '"Malgun Gothic", "Segoe UI", sans-serif';

/** 고정 커서(Pin) 위치 정보: 데이터셋 라벨과 X좌표로 식별해 데이터 갱신 후에도 유지된다. */
export interface Pin {
  label: string;
  x: number;
}

/** GraphView가 Chart.js 인스턴스에 직접 부착해 관리하는 확장 상태 필드. */
export interface GraphState {
  /** 현재 고정된 커서 정보(없으면 null) */
  $pin?: Pin | null;
  /** X축 범위 고정(잠금) 여부 */
  $lockX?: boolean;
  /** Y축 범위 고정(잠금) 여부 */
  $lockY?: boolean;
  /** 포인터 드래그 패닝 진행 상태(시작 좌표 및 드래그 시작 시점의 축 범위) */
  $drag?: { id: number; x: number; y: number; xMin: number; xMax: number; yMin: number; yMax: number } | null;
  /** 마우스 버튼+휠 조합으로 단일 축 확대/축소 중일 때 드래그 패닝을 일시 차단 */
  $axisLock?: boolean;
  /** X축이 시각(ms)일 때 고정 커서·툴팁에 눈금 콜백 문자열을 사용할지 여부 */
  $pinTickText?: boolean;
  /** 차트 파괴 시 이벤트 리스너를 정리하는 해제 함수 */
  $dispose?: () => void;
}

/** 선형 XY 포인트 데이터와 커스텀 인터랙션 상태가 결합된 차트 타입. */
export type GraphChart = Chart<"line", { x: number; y: number }[]> & GraphState;

// ---------------------------------------------------------------- 테마 색
/** 현재 활성 CSS 테마(`--chart-*`)에서 추출한 차트 색상 팔레트. */
export interface ChartColors {
  text: string;
  title: string;
  grid: string;
  axis: string;
  mid: string;
  box: string;
  boxText: string;
  boxMuted: string;
  ring: string;
  dark: boolean;
}

/** 루트 요소의 계산된 CSS 변수(`--chart-*`)를 읽어 테마별 차트 색상을 반환한다. */
export function chartColors(): ChartColors {
  const css = getComputedStyle(document.documentElement);
  const v = (name: string, fallback: string) => css.getPropertyValue(name).trim() || fallback;
  const theme = document.documentElement.getAttribute("data-theme") || "white";
  return {
    text: v("--chart-text", "#3e5164"),
    title: v("--chart-title", "#17324d"),
    grid: v("--chart-grid", "rgba(30, 51, 72, 0.16)"),
    axis: v("--chart-axis", "#7f93a8"),
    mid: v("--chart-mid", "rgba(31, 106, 165, 0.45)"),
    box: v("--chart-box", "rgba(255, 255, 255, 0.93)"),
    boxText: v("--chart-box-text", "#17324d"),
    boxMuted: v("--chart-box-muted", "#5d6e80"),
    ring: v("--chart-ring", "#ffffff"),
    dark: theme === "dark",
  };
}

/** 선 색(기존 화면 색 순서: X 파랑, Y 주황, Z 초록, ...). */
export const SERIES_COLORS = [
  "#1f77b4",
  "#ff7f0e",
  "#2ca02c",
  "#d62728",
  "#9467bd",
  "#8c564b",
  "#e377c2",
  "#17becf",
  "#bcbd22",
  "#7f7f7f",
];

/** 고정 커서(Pin) 기준선 및 강조 점 기본 색상. */
export const PIN_COLOR = "#ff8c00";

// ---------------------------------------------------------------- 숫자 글자
/** 툴팁 숫자: 소수점 4자리. 아주 작거나(<1e-4) 큰(≥1e6) 값은 지수. */
export function tipNumber(value: number): string {
  if (!Number.isFinite(value)) return "-";
  const size = Math.abs(value);
  if (size !== 0 && (size >= 1e6 || size < 1e-4)) return value.toExponential(4);
  return value.toLocaleString("en-US", { maximumFractionDigits: 4 });
}

/** 고정 커서 Y값: 소수점 4자리 고정(끝 0 유지). */
export function pinNumber(value: number): string {
  if (!Number.isFinite(value)) return "-";
  const size = Math.abs(value);
  if (size !== 0 && (size >= 1e6 || size < 1e-4)) return value.toExponential(4);
  return value.toLocaleString("en-US", { minimumFractionDigits: 4, maximumFractionDigits: 4 });
}

/** X값(시간·주파수): 반올림하지 않고 실제 값을 끝자리까지(유효숫자 12자리). */
export function xNumber(value: number): string {
  if (!Number.isFinite(value)) return "-";
  const size = Math.abs(value);
  if (size !== 0 && (size >= 1e9 || size < 1e-6)) return value.toExponential(6);
  const clean = Number(value.toPrecision(12));
  return clean.toLocaleString("en-US", { minimumFractionDigits: 4, maximumFractionDigits: 10 });
}

/** 서버 x축 이름을 화면 문구로. */
export function xText(label: string | undefined | null): string {
  const text = String(label || "");
  if (text.includes("ms")) return "시간 (ms)";
  if (text.startsWith("Time")) return "시간 (s)";
  if (text.includes("kHz")) return "주파수 (kHz)";
  if (text.includes("Hz")) return "주파수 (Hz)";
  if (text === "Packet") return "패킷 번호";
  return text || "X";
}

/** Y축 표시 문구 정규화(빈 값이면 fallback 반환). */
export function yText(label: string | undefined | null, fallback = "값"): string {
  const text = String(label || "").trim();
  return text || fallback;
}

/** 축 제목의 괄호 안 단위(예: `"주파수 (kHz)"` → `"kHz"`)를 추출한다. */
function unitOf(name: string): string {
  const found = /\(([^()]*)\)\s*$/.exec(name);
  return found ? found[1] : name;
}

// ---------------------------------------------------------------- 축·플러그인
/** Chart.js 축 제목 설정 객체를 생성한다. */
function axisTitle(text: string, colors: ChartColors) {
  return {
    display: true,
    text: text || "",
    color: colors.title,
    font: { size: 13, weight: "bold" as const, family: FONT },
    padding: { top: 6, bottom: 4 },
  };
}

/** 선형/로그 축 공통 스케일 옵션 객체를 생성한다. */
function scaleOptions(text: string, colors: ChartColors, type: "linear" | "logarithmic" = "linear") {
  return {
    type,
    title: axisTitle(text, colors),
    ticks: { color: colors.text, font: { size: 11, family: FONT }, maxTicksLimit: 14, autoSkip: true },
    grid: { color: colors.grid, lineWidth: 1 },
    border: { color: colors.axis },
  } as unknown as ScaleOptionsByType<"linear">;
}

/**
 * X축 주요 눈금 사이의 정중앙에 보조 세로 점선을 그리는 Chart.js 플러그인.
 * 선형 X축에서만 동작하며, 파형·스펙트럼의 간격 판독성을 높인다.
 */
const midGrid: Plugin<"line"> = {
  id: "midGrid",
  afterDraw(plot) {
    const area = plot.chartArea;
    const scale = plot.scales.x;
    if (!area || !scale || !scale.ticks || scale.ticks.length < 2 || scale.type !== "linear") return;
    const ctx = plot.ctx;
    ctx.save();
    ctx.beginPath();
    ctx.setLineDash([3, 4]);
    ctx.lineWidth = 1;
    ctx.strokeStyle = chartColors().mid;
    for (let i = 0; i < scale.ticks.length - 1; i += 1) {
      const left = scale.getPixelForValue(scale.ticks[i].value);
      const right = scale.getPixelForValue(scale.ticks[i + 1].value);
      if (!Number.isFinite(left) || !Number.isFinite(right)) continue;
      const mid = (left + right) / 2;
      ctx.moveTo(mid, area.top);
      ctx.lineTo(mid, area.bottom);
    }
    ctx.stroke();
    ctx.restore();
  },
};

type Point = { x: number; y: number } | number[] | number | null;

function pointXY(item: Point, index: number): [number, number] {
  if (item && typeof item === "object" && !Array.isArray(item)) return [Number(item.x), Number(item.y)];
  if (Array.isArray(item)) return [Number(item[0]), Number(item[1])];
  return [index, Number(item)];
}

function axisName(plot: GraphChart, axis: "x" | "y"): string {
  const scale = plot.options.scales?.[axis] as { title?: { display?: boolean; text?: string } } | undefined;
  const title = scale?.title;
  return title && title.display && title.text ? String(title.text) : "";
}

/** 클릭 지점 `(px, py)`에서 반경 `radius` 픽셀 이내의 가장 가까운 표시 데이터 점을 탐색한다. */
function nearestPoint(plot: GraphChart, px: number, py: number, radius = 35) {
  const sx = plot.scales.x;
  const sy = plot.scales.y;
  if (!sx || !sy) return null;
  let best: { distance: number; label: string; x: number } | null = null;
  plot.data.datasets.forEach((dataset, datasetIndex) => {
    if (!plot.isDatasetVisible(datasetIndex) || !dataset.data) return;
    (dataset.data as Point[]).forEach((item, index) => {
      const [x, y] = pointXY(item, index);
      if (!Number.isFinite(x) || !Number.isFinite(y)) return;
      const dx = sx.getPixelForValue(x) - px;
      const dy = sy.getPixelForValue(y) - py;
      const distance = Math.hypot(dx, dy);
      if (distance <= radius && (!best || distance < best.distance)) {
        best = { distance, label: String(dataset.label || ""), x };
      }
    });
  });
  return best as { distance: number; label: string; x: number } | null;
}

function datasetColor(dataset: ChartDataset<"line">): string {
  const color = dataset.borderColor;
  return typeof color === "string" ? color : PIN_COLOR;
}

/** 고정 커서(`pin`)가 가리키는 데이터셋에서 `pin.x`와 가장 가까운 실제 (x, y) 점을 찾는다. */
function pinnedValue(plot: GraphChart, pin: Pin) {
  const datasetIndex = plot.data.datasets.findIndex((d) => String(d.label || "") === pin.label);
  if (datasetIndex < 0 || !plot.isDatasetVisible(datasetIndex)) return null;
  const dataset = plot.data.datasets[datasetIndex];
  let best: { gap: number; x: number; y: number } | null = null;
  (dataset.data as Point[]).forEach((item, index) => {
    const [x, y] = pointXY(item, index);
    if (!Number.isFinite(x) || !Number.isFinite(y)) return;
    const gap = Math.abs(x - pin.x);
    if (!best || gap < best.gap) best = { gap, x, y };
  });
  if (!best) return null;
  const found = best as { gap: number; x: number; y: number };
  return { x: found.x, y: found.y, color: datasetColor(dataset) };
}

interface PinRow {
  label: string;
  color: string;
  x: number;
  y: number;
  pinned: boolean;
}

/** 다중 시리즈가 표시 중일 때 기준 X값(`x`) 근처(표시 폭의 2% 이내)에 있는 모든 표시 선의 값을 Y 내림차순으로 수집한다. */
function valuesAt(plot: GraphChart, x: number, pinLabel: string): PinRow[] {
  const sx = plot.scales.x;
  const range = sx && Number.isFinite(sx.max - sx.min) ? Math.abs(sx.max - sx.min) : Infinity;
  const rows: PinRow[] = [];
  plot.data.datasets.forEach((dataset, datasetIndex) => {
    if (!plot.isDatasetVisible(datasetIndex) || !dataset.data) return;
    let best: { gap: number; x: number; y: number } | null = null;
    (dataset.data as Point[]).forEach((item, index) => {
      const [px, py] = pointXY(item, index);
      if (!Number.isFinite(px) || !Number.isFinite(py)) return;
      const gap = Math.abs(px - x);
      if (!best || gap < best.gap) best = { gap, x: px, y: py };
    });
    const found = best as { gap: number; x: number; y: number } | null;
    if (!found || found.gap > range * 0.02) return;
    const label = String(dataset.label || "");
    rows.push({ label, color: datasetColor(dataset), x: found.x, y: found.y, pinned: label === pinLabel });
  });
  return rows.sort((a, b) => b.y - a.y);
}

/** 우상단에 고정 커서 정보 박스를 그리고 좌표와 테마 색상을 반환한다. */
function drawBox(plot: GraphChart, width: number, height: number) {
  const area = plot.chartArea;
  const colors = chartColors();
  const ctx = plot.ctx;
  const left = Math.max(area.left + 4, area.right - width - 6);
  const top = area.top + 6;
  ctx.fillStyle = colors.box;
  ctx.strokeStyle = PIN_COLOR;
  ctx.lineWidth = 1;
  ctx.fillRect(left, top, width, height);
  ctx.strokeRect(left, top, width, height);
  return { left, top, colors };
}

/** 표시 중인 선이 2개 이상일 때 고정 X 위치의 세로 점선·각 선의 점 마커·비교 값 테이블 박스를 캔버스에 그린다. */
function drawMultiPin(plot: GraphChart, rows: PinRow[], xLabel: string, xUnit: string, yUnit: string) {
  const area = plot.chartArea;
  const colors = chartColors();
  const ctx = plot.ctx;
  const x = (rows.find((row) => row.pinned) || rows[0]).x;
  const px = plot.scales.x.getPixelForValue(x);
  ctx.save();
  if (px >= area.left && px <= area.right) {
    ctx.beginPath();
    ctx.setLineDash([4, 3]);
    ctx.lineWidth = 1;
    ctx.strokeStyle = PIN_COLOR;
    ctx.moveTo(px, area.top);
    ctx.lineTo(px, area.bottom);
    ctx.stroke();
    ctx.setLineDash([]);
    [...rows]
      .sort((a, b) => Number(a.pinned) - Number(b.pinned))
      .forEach((row) => {
        const py = plot.scales.y.getPixelForValue(row.y);
        if (!Number.isFinite(py) || py < area.top || py > area.bottom) return;
        ctx.beginPath();
        ctx.arc(px, py, row.pinned ? 5 : 3.5, 0, Math.PI * 2);
        ctx.fillStyle = row.color;
        ctx.fill();
        ctx.lineWidth = 1.5;
        ctx.strokeStyle = colors.ring;
        ctx.stroke();
      });
  }
  const MAX_ROWS = 12;
  const shown = rows.slice(0, MAX_ROWS);
  const head = `X = ${xLabel}${xUnit ? ` ${xUnit}` : ""}${yUnit ? ` · Y ${yUnit}` : ""}`;
  const values = shown.map((row) => pinNumber(row.y));
  const more = rows.length > shown.length ? `외 ${rows.length - shown.length}개` : "";
  const plain = `12px ${FONT}`;
  const bold = `bold 12px ${FONT}`;
  ctx.font = bold;
  const labelWidth = Math.max(...shown.map((row) => ctx.measureText(row.label).width));
  const valueWidth = Math.max(...values.map((text) => ctx.measureText(text).width));
  const headWidth = ctx.measureText(head).width;
  const swatch = 10;
  const width = Math.max(headWidth, swatch + 6 + labelWidth + 14 + valueWidth) + 14;
  const height = (1 + shown.length + (more ? 1 : 0)) * 16 + 8;
  const { left, top } = drawBox(plot, width, height);
  ctx.textBaseline = "top";
  ctx.fillStyle = colors.boxText;
  ctx.font = bold;
  ctx.fillText(head, left + 7, top + 5);
  shown.forEach((row, index) => {
    const y = top + 5 + (index + 1) * 16;
    ctx.fillStyle = row.color;
    ctx.fillRect(left + 7, y + 2, swatch, swatch);
    ctx.fillStyle = colors.boxText;
    ctx.font = row.pinned ? bold : plain;
    ctx.fillText(row.label, left + 7 + swatch + 6, y);
    ctx.textAlign = "right";
    ctx.fillText(values[index], left + width - 7, y);
    ctx.textAlign = "left";
  });
  if (more) {
    ctx.font = plain;
    ctx.fillStyle = colors.boxMuted;
    ctx.fillText(more, left + 7, top + 5 + (shown.length + 1) * 16);
  }
  ctx.restore();
}

/**
 * 고정 커서(Pin) 렌더링 Chart.js 플러그인.
 * 데이터셋 렌더링 직후 세로 기준선, 강조 마커, 단일/다중 시리즈 수치 박스를 캔버스에 덧그린다.
 */
const pinCursor: Plugin<"line"> = {
  id: "pinCursor",
  afterDatasetsDraw(chart) {
    const plot = chart as GraphChart;
    const pin = plot.$pin;
    const area = plot.chartArea;
    if (!pin || !area) return;
    const visible = plot.data.datasets.filter((_d, i) => plot.isDatasetVisible(i)).length;
    if (visible > 1) {
      const anchor = pinnedValue(plot, pin);
      const rows = valuesAt(plot, anchor ? anchor.x : pin.x, pin.label);
      if (rows.length > 1) {
        const x = (rows.find((row) => row.pinned) || rows[0]).x;
        drawMultiPin(plot, rows, xNumber(x), unitOf(axisName(plot, "x")), unitOf(axisName(plot, "y")));
        return;
      }
    }
    const value = pinnedValue(plot, pin);
    if (!value) return;
    const px = plot.scales.x.getPixelForValue(value.x);
    const py = plot.scales.y.getPixelForValue(value.y);
    if (!Number.isFinite(px) || !Number.isFinite(py)) return;
    const colors = chartColors();
    const ctx = plot.ctx;
    ctx.save();
    if (px >= area.left && px <= area.right) {
      ctx.beginPath();
      ctx.setLineDash([4, 3]);
      ctx.lineWidth = 1;
      ctx.strokeStyle = PIN_COLOR;
      ctx.moveTo(px, area.top);
      ctx.lineTo(px, area.bottom);
      ctx.stroke();
      ctx.setLineDash([]);
      if (py >= area.top && py <= area.bottom) {
        ctx.beginPath();
        ctx.arc(px, py, 4.5, 0, Math.PI * 2);
        ctx.fillStyle = PIN_COLOR;
        ctx.fill();
        ctx.lineWidth = 1.5;
        ctx.strokeStyle = colors.ring;
        ctx.stroke();
      }
    }
    // X가 시각인 그래프($pinTickText)만 눈금 글자를 쓴다. 나머지는 실제 X값을 끝자리까지.
    let xLabel = xNumber(value.x);
    const ticks = (plot.options.scales?.x as { ticks?: { callback?: unknown } } | undefined)?.ticks;
    if (plot.$pinTickText && ticks && typeof ticks.callback === "function") {
      try {
        xLabel = String((ticks.callback as (v: number, i: number, t: { value: number }[]) => unknown).call(plot.scales.x, value.x, 0, [{ value: value.x }]));
      } catch {
        xLabel = xNumber(value.x);
      }
    }
    const xUnit = unitOf(axisName(plot, "x"));
    const yUnit = unitOf(axisName(plot, "y"));
    const lines = [
      `고정 ${pin.label}`,
      `X = ${xLabel}${xUnit ? ` ${xUnit}` : ""}`,
      `Y = ${pinNumber(value.y)}${yUnit ? ` ${yUnit}` : ""}`,
    ];
    ctx.font = `12px ${FONT}`;
    const width = Math.max(...lines.map((line) => ctx.measureText(line).width)) + 14;
    const height = lines.length * 16 + 8;
    const box = drawBox(plot, width, height);
    ctx.fillStyle = box.colors.boxText;
    ctx.textBaseline = "top";
    lines.forEach((line, index) => ctx.fillText(line, box.left + 7, box.top + 5 + index * 16));
    ctx.restore();
  },
};

// ---------------------------------------------------------------- 키보드 커서 이동
/** 마지막으로 커서를 고정한 차트(키보드 ←/→/Home/End 입력 대상). */
let keyPlot: GraphChart | null = null;

/** 고정 커서가 속한 데이터셋의 유효 X값 목록을 오름차순으로 추출한다. */
function pinXs(plot: GraphChart, pin: Pin): number[] {
  const dataset = plot.data.datasets.find((d, i) => String(d.label || "") === pin.label && plot.isDatasetVisible(i));
  if (!dataset) return [];
  const xs: number[] = [];
  (dataset.data as Point[]).forEach((item, index) => {
    const [x, y] = pointXY(item, index);
    if (Number.isFinite(x) && Number.isFinite(y)) xs.push(x);
  });
  return xs.sort((a, b) => a - b);
}

/**
 * 고정 커서를 이웃 데이터 점(`step`) 또는 보이는 구간 양 끝(`home`/`end`)으로 이동한다.
 * X축 고정이 꺼져 있고 새 위치가 현재 보이는 범위를 벗어나면 X축 창을 자동으로 따라 이동시킨다.
 */
function movePin(plot: GraphChart, step: number, edge?: "home" | "end"): boolean {
  const pin = plot.$pin;
  if (!pin) return false;
  const xs = pinXs(plot, pin);
  if (!xs.length) return false;
  const sx = plot.scales.x;
  let target: number;
  if (edge) {
    const shown = xs.filter((x) => x >= sx.min && x <= sx.max);
    const list = shown.length ? shown : xs;
    target = edge === "home" ? list[0] : list[list.length - 1];
  } else {
    let index = 0;
    xs.forEach((x, i) => {
      if (Math.abs(x - pin.x) < Math.abs(xs[index] - pin.x)) index = i;
    });
    let next = Math.min(xs.length - 1, Math.max(0, index + step));
    if (plot.$lockX) {
      while (next !== index && (xs[next] < sx.min || xs[next] > sx.max)) next += next > index ? -1 : 1;
    }
    target = xs[next];
  }
  if (target === pin.x) return true;
  plot.$pin = { label: pin.label, x: target };
  if (!plot.$lockX && Number.isFinite(sx.min) && Number.isFinite(sx.max) && (target < sx.min || target > sx.max)) {
    const width = sx.max - sx.min;
    const min = target < sx.min ? target - width * 0.1 : target - width * 0.9;
    setRange(plot, "x", min, min + width);
  }
  plot.update("none");
  return true;
}

/** 문서 전역 키보드(커서 이동·Esc 메뉴 닫기) 및 외부 클릭 메뉴 닫기 리스너를 한 번만 등록한다. */
let globalBound = false;
function bindGlobal() {
  if (globalBound) return;
  globalBound = true;
  document.addEventListener("keydown", (event) => {
    if (event.key === "Escape") closeMenu();
    if (!keyPlot || event.altKey || event.ctrlKey || event.metaKey) return;
    if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) return;
    const target = event.target as HTMLElement | null;
    if (target && target.closest && target.closest("input, select, textarea, [contenteditable='true']")) return;
    if (!keyPlot.canvas || !keyPlot.canvas.isConnected || !keyPlot.canvas.offsetParent || !keyPlot.$pin) return;
    const step = event.shiftKey ? 10 : 1;
    const moved =
      event.key === "Home"
        ? movePin(keyPlot, 0, "home")
        : event.key === "End"
          ? movePin(keyPlot, 0, "end")
          : movePin(keyPlot, event.key === "ArrowLeft" ? -step : step);
    if (moved) event.preventDefault();
  });
  document.addEventListener("pointerdown", (event) => {
    if (!(event.target as HTMLElement).closest(".graph-menu")) closeMenu();
  });
}

/** 캔버스 클릭 시 가장 가까운 점에 커서를 고정하거나, 빈 공간 클릭 시 고정 커서를 해제한다. */
function clickPin(plot: GraphChart, event: PointerEvent) {
  const rect = plot.canvas.getBoundingClientRect();
  const px = event.clientX - rect.left;
  const py = event.clientY - rect.top;
  const area = plot.chartArea;
  const edge = 8;
  if (!area || px < area.left - edge || px > area.right + edge || py < area.top - edge || py > area.bottom + edge) return;
  const hit = nearestPoint(plot, px, py);
  plot.$pin = hit ? { label: hit.label, x: hit.x } : null;
  keyPlot = hit ? plot : keyPlot === plot ? null : keyPlot;
  const active = document.activeElement as HTMLElement | null;
  if (hit && active && active !== document.body) active.blur();
  plot.update("none");
}

/** 지정된 차트의 고정 커서를 해제하고 화면을 갱신한다. */
export function clearPin(plot: GraphChart | null | undefined) {
  if (!plot || !plot.$pin) return;
  plot.$pin = null;
  if (keyPlot === plot) keyPlot = null;
  plot.update("none");
}

// ---------------------------------------------------------------- 확대·이동
/** 지정 축의 수동 최소/최대 범위를 차트 옵션에 기록한다. */
function setRange(plot: GraphChart, axis: "x" | "y", min: number, max: number) {
  const scale = plot.options.scales![axis] as { min?: number; max?: number };
  scale.min = min;
  scale.max = max;
}

/** 지정 축의 수동 최소/최대 범위를 제거해 Chart.js 자동 눈금으로 되돌린다. */
function clearRange(plot: GraphChart, axis: "x" | "y") {
  const scale = plot.options.scales![axis] as { min?: number; max?: number };
  delete scale.min;
  delete scale.max;
}

/** 커서 좌표(`cursor`)를 기준점으로 선형 또는 로그 스케일의 새 `[min, max]` 범위를 계산한다. */
function span(current: { min: number; max: number; type: string } | undefined, cursor: number, factor: number) {
  if (!current || !Number.isFinite(cursor) || !Number.isFinite(current.min) || !Number.isFinite(current.max)) return null;
  let min = current.min;
  let max = current.max;
  if (current.type === "logarithmic") {
    if (!(min > 0 && max > 0 && cursor > 0)) return null;
    const center = Math.log10(cursor);
    min = 10 ** (center + (Math.log10(min) - center) * factor);
    max = 10 ** (center + (Math.log10(max) - center) * factor);
  } else {
    min = cursor + (min - cursor) * factor;
    max = cursor + (max - cursor) * factor;
  }
  return { min, max };
}

/** 축 잠금(`$lockX`/`$lockY`)을 존중하며 지정된 축(`"x"`, `"y"`, `"xy"`)에 확대/축소를 적용한다. */
function applyZoom(plot: GraphChart, axes: string, cursors: { x?: number; y?: number }, factor: number) {
  let active = axes;
  if (plot.$lockX) active = active.replace("x", "");
  if (plot.$lockY) active = active.replace("y", "");
  for (const axis of ["x", "y"] as const) {
    if (!active.includes(axis)) continue;
    const current = plot.scales[axis];
    const range = span(current && { min: current.min, max: current.max, type: current.type }, cursors[axis] as number, factor);
    if (!range || !Number.isFinite(range.min) || !Number.isFinite(range.max) || range.min === range.max) continue;
    // 다른 축은 지금 범위를 그대로 둔다(자동 눈금이 바뀌지 않게).
    const other = axis === "x" ? "y" : "x";
    const otherScale = plot.scales[other];
    if (otherScale && !(plot.options.scales![other] as { min?: number }).min && Number.isFinite(otherScale.min)) {
      setRange(plot, other, otherScale.min, otherScale.max);
    }
    setRange(plot, axis, range.min, range.max);
  }
  plot.update("none");
}

/** 전체 보기: 축 고정을 풀고 자동 눈금으로. */
export function resetZoom(plot: GraphChart) {
  plot.$lockX = false;
  plot.$lockY = false;
  clearRange(plot, "x");
  clearRange(plot, "y");
  plot.update("none");
  plot.canvas.dispatchEvent(new CustomEvent("graph-axis-change"));
}

/** 열려 있는 우클릭 컨텍스트 메뉴를 모두 DOM에서 제거한다. */
function closeMenu() {
  document.querySelectorAll(".graph-menu").forEach((node) => node.remove());
}

/** 우클릭 위치에 X축 확대/축소 · 전체 보기 · 커서 해제 컨텍스트 메뉴를 띄운다. */
function openMenu(plot: GraphChart, x: number, y: number) {
  closeMenu();
  const menu = document.createElement("div");
  menu.className = "graph-menu";
  const mid = () => (plot.scales.x.min + plot.scales.x.max) / 2;
  const actions: [string, () => void][] = [
    ["X축 확대", () => applyZoom(plot, "x", { x: mid() }, 0.75)],
    ["X축 축소", () => applyZoom(plot, "x", { x: mid() }, 1.35)],
    ["전체 보기", () => resetZoom(plot)],
  ];
  if (plot.$pin) actions.push(["커서 해제", () => clearPin(plot)]);
  actions.forEach(([label, run]) => {
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = label;
    button.addEventListener("click", (event) => {
      event.stopPropagation();
      run();
      closeMenu();
    });
    menu.appendChild(button);
  });
  menu.style.left = `${x}px`;
  menu.style.top = `${y}px`;
  document.body.appendChild(menu);
  const box = menu.getBoundingClientRect();
  if (box.right > window.innerWidth) menu.style.left = `${Math.max(8, x - box.width)}px`;
  if (box.bottom > window.innerHeight) menu.style.top = `${Math.max(8, y - box.height)}px`;
}

/**
 * 캔버스에 포인터 드래그 패닝, 클릭 커서 고정, 휠 줌(양축/단축), 우클릭 메뉴 이벤트를 바인딩한다.
 * 반환된 cleanup 함수는 차트 파괴(`destroyChart`) 시 모든 리스너를 안전하게 해제한다.
 */
function bind(plot: GraphChart): () => void {
  bindGlobal();
  const canvas = plot.canvas;
  const held = new Set<number>();
  let wheeled = false;
  canvas.style.touchAction = "none";
  canvas.style.cursor = "grab";

  const onDown = (event: PointerEvent) => {
    if (event.button !== 0 && event.button !== 2) return;
    held.add(event.button);
    wheeled = false;
    plot.$axisLock = false;
    closeMenu();
    if (event.button === 0) {
      event.preventDefault();
      canvas.setPointerCapture(event.pointerId);
      canvas.style.cursor = "grabbing";
      plot.$drag = {
        id: event.pointerId,
        x: event.clientX,
        y: event.clientY,
        xMin: plot.scales.x.min,
        xMax: plot.scales.x.max,
        yMin: plot.scales.y.min,
        yMax: plot.scales.y.max,
      };
    }
  };
  const onMove = (event: PointerEvent) => {
    const drag = plot.$drag;
    if (!drag || event.pointerId !== drag.id || plot.$axisLock) return;
    const area = plot.chartArea;
    if (!area || !area.width || !area.height) return;
    const dx = event.clientX - drag.x;
    const dy = event.clientY - drag.y;
    if (dx === 0 && dy === 0) return;
    const logX = plot.scales.x.type === "logarithmic";
    const logY = plot.scales.y.type === "logarithmic";
    if (!plot.$lockX && Number.isFinite(drag.xMin) && Number.isFinite(drag.xMax)) {
      if (logX && drag.xMin > 0) {
        const shift = (dx * (Math.log10(drag.xMax) - Math.log10(drag.xMin))) / area.width;
        setRange(plot, "x", 10 ** (Math.log10(drag.xMin) - shift), 10 ** (Math.log10(drag.xMax) - shift));
      } else {
        const shift = (dx * (drag.xMax - drag.xMin)) / area.width;
        setRange(plot, "x", drag.xMin - shift, drag.xMax - shift);
      }
    }
    if (!plot.$lockY && Number.isFinite(drag.yMin) && Number.isFinite(drag.yMax)) {
      if (logY && drag.yMin > 0) {
        const shift = (dy * (Math.log10(drag.yMax) - Math.log10(drag.yMin))) / area.height;
        setRange(plot, "y", 10 ** (Math.log10(drag.yMin) + shift), 10 ** (Math.log10(drag.yMax) + shift));
      } else {
        const shift = (dy * (drag.yMax - drag.yMin)) / area.height;
        setRange(plot, "y", drag.yMin + shift, drag.yMax + shift);
      }
    }
    plot.update("none");
  };
  const onUp = (event: PointerEvent) => {
    const drag = plot.$drag;
    if (drag && drag.id === event.pointerId) {
      plot.$drag = null;
      canvas.style.cursor = "grab";
      const moved = Math.hypot(event.clientX - drag.x, event.clientY - drag.y);
      if (moved < 4 && !wheeled && event.button === 0) clickPin(plot, event);
      else if (moved >= 4) canvas.dispatchEvent(new CustomEvent("graph-axis-change"));
    }
    if (held.has(event.button)) {
      const show = event.button === 2 && !wheeled;
      held.delete(event.button);
      if (!held.size) plot.$axisLock = false;
      if (show) openMenu(plot, event.clientX, event.clientY);
    }
  };
  const onCancel = (event: PointerEvent) => {
    if (plot.$drag && plot.$drag.id === event.pointerId) {
      plot.$drag = null;
      canvas.style.cursor = "grab";
    }
  };
  const onContext = (event: Event) => event.preventDefault();
  const onWheel = (event: WheelEvent) => {
    event.preventDefault();
    const left = held.has(0) || (event.buttons & 1) !== 0;
    const right = held.has(2) || (event.buttons & 2) !== 0;
    if (left || right) {
      wheeled = true;
      plot.$axisLock = true;
    }
    const rect = canvas.getBoundingClientRect();
    const px = event.clientX - rect.left;
    const py = event.clientY - rect.top;
    const factor = event.deltaY < 0 ? 0.82 : 1.22;
    const cursors = { x: plot.scales.x.getValueForPixel(px), y: plot.scales.y.getValueForPixel(py) };
    if (right) applyZoom(plot, "y", cursors, factor);
    else if (left) applyZoom(plot, "x", cursors, factor);
    else applyZoom(plot, "xy", cursors, factor);
    canvas.dispatchEvent(new CustomEvent("graph-axis-change"));
  };

  canvas.addEventListener("pointerdown", onDown, true);
  window.addEventListener("pointermove", onMove);
  window.addEventListener("pointerup", onUp);
  window.addEventListener("pointercancel", onCancel);
  canvas.addEventListener("contextmenu", onContext);
  canvas.addEventListener("wheel", onWheel, { passive: false });
  return () => {
    canvas.removeEventListener("pointerdown", onDown, true);
    window.removeEventListener("pointermove", onMove);
    window.removeEventListener("pointerup", onUp);
    window.removeEventListener("pointercancel", onCancel);
    canvas.removeEventListener("contextmenu", onContext);
    canvas.removeEventListener("wheel", onWheel);
    if (keyPlot === plot) keyPlot = null;
  };
}

// ---------------------------------------------------------------- 차트 생성·축 고정
/** 테마 변경 시 일괄 재도색(`repaintCharts`) 대상이 되는 활성 차트 레지스트리. */
const liveCharts = new Set<GraphChart>();

/** `createChart` 생성 옵션. */
export interface CreateOptions {
  /** 그래프 안 범례를 보일지(카드 제목 줄 범례를 쓰면 false). */
  legend?: boolean;
  /** X축 로그 스케일 사용 여부 */
  logX?: boolean;
  /** Y축 로그 스케일 사용 여부 */
  logY?: boolean;
  /** X축 초기 제목 */
  xLabel?: string;
  /** Y축 초기 제목 */
  yLabel?: string;
  /** 범례 항목이 바뀔 때 호출되는 콜백(카드 제목 줄 커스텀 범례 동기화용). */
  onLegend?: (items: LegendEntry[]) => void;
}

/** 카드 헤더 커스텀 범례 렌더링용 항목 메타데이터. */
export interface LegendEntry {
  index: number;
  text: string;
  color: string;
  hidden: boolean;
  dashed: boolean;
}

/** 차트 업데이트 후 데이터셋 목록·표시 상태 변화를 감지해 `onLegend` 콜백으로 전달하는 플러그인. */
function legendPlugin(onLegend: (items: LegendEntry[]) => void): Plugin<"line"> {
  let last = "";
  return {
    id: "cardLegend",
    afterUpdate(chart) {
      const items = chart.data.datasets.map((d, i) => ({
        index: i,
        text: String(d.label || ""),
        color: datasetColor(d as ChartDataset<"line">),
        hidden: !chart.isDatasetVisible(i),
        dashed: Array.isArray((d as ChartDataset<"line">).borderDash) && ((d as ChartDataset<"line">).borderDash as number[]).length > 0,
      }));
      const key = JSON.stringify(items);
      if (key === last) return;
      last = key;
      onLegend(items);
    },
  };
}

/**
 * 캔버스 요소에 인터랙티브 Chart.js 선 그래프 인스턴스를 생성하고 이벤트 및 활성 레지스트리에 등록한다.
 */
export function createChart(canvas: HTMLCanvasElement, opts: CreateOptions = {}): GraphChart {
  const colors = chartColors();
  const plugins: Plugin<"line">[] = [midGrid, pinCursor];
  if (opts.onLegend) plugins.push(legendPlugin(opts.onLegend));
  const chart = new Chart(canvas, {
    type: "line",
    plugins,
    data: { datasets: [] },
    options: {
      animation: false,
      responsive: true,
      maintainAspectRatio: false,
      parsing: false,
      normalized: true,
      interaction: { mode: "nearest", intersect: false },
      layout: { padding: { top: 2, right: 12, bottom: 2, left: 2 } },
      plugins: {
        legend: {
          display: opts.legend ?? !opts.onLegend,
          position: "top",
          labels: { boxWidth: 12, color: colors.title, font: { size: 12, family: FONT } },
        },
        tooltip: {
          enabled: true,
          callbacks: {
            title(items: TooltipItem<"line">[]) {
              if (!items.length) return "";
              const x = Number(items[0].parsed.x);
              const plot = items[0].chart as GraphChart;
              const cb = (plot.options.scales?.x as { ticks?: { callback?: unknown } } | undefined)?.ticks?.callback;
              if (plot.$pinTickText && typeof cb === "function") return String((cb as (v: number) => unknown)(x));
              return xNumber(x);
            },
            label(item: TooltipItem<"line">) {
              const name = String(item.dataset.label || "");
              const value = tipNumber(Number(item.parsed.y));
              return name ? `${name}: ${value}` : value;
            },
          },
        },
      },
      scales: {
        x: scaleOptions(opts.xLabel ?? "X", colors, opts.logX ? "logarithmic" : "linear"),
        y: scaleOptions(opts.yLabel ?? "Y", colors, opts.logY ? "logarithmic" : "linear"),
      },
      elements: { point: { radius: 0 }, line: { borderWidth: 1.5 } },
    },
  }) as GraphChart;
  chart.$dispose = bind(chart);
  liveCharts.add(chart);
  return chart;
}

/** 차트 이벤트 리스너를 해제하고 활성 레지스트리에서 제거한 뒤 Chart.js 인스턴스를 파괴한다. */
export function destroyChart(chart: GraphChart | null | undefined) {
  if (!chart) return;
  chart.$dispose?.();
  liveCharts.delete(chart);
  chart.destroy();
}

/** 축 제목을 바꾼다(서버 라벨은 xText/yText로 바꿔 넘긴다). */
export function setAxes(chart: GraphChart, xLabel: string, yLabel: string) {
  const colors = chartColors();
  (chart.options.scales!.x as { title: unknown }).title = axisTitle(xLabel, colors);
  (chart.options.scales!.y as { title: unknown }).title = axisTitle(yLabel, colors);
}

/** 축 종류(선형/로그)를 바꾼다. 범위 고정은 푼다. */
export function setAxisType(chart: GraphChart, axis: "x" | "y", log: boolean) {
  const scale = chart.options.scales![axis] as { type?: string };
  const next = log ? "logarithmic" : "linear";
  if (scale.type === next) return;
  scale.type = next;
  clearRange(chart, axis);
  if (axis === "x") chart.$lockX = false;
  else chart.$lockY = false;
}

/** 테마가 바뀌면 열린 모든 차트의 눈금·글자 색을 다시 칠한다. */
export function repaintCharts() {
  const colors = chartColors();
  liveCharts.forEach((chart) => {
    for (const axis of ["x", "y"] as const) {
      const scale = chart.options.scales![axis] as {
        title: { color: string };
        ticks: { color: string };
        grid: { color: string };
        border: { color: string };
      };
      if (scale.title) scale.title.color = colors.title;
      if (scale.ticks) scale.ticks.color = colors.text;
      if (scale.grid) scale.grid.color = colors.grid;
      if (scale.border) scale.border.color = colors.axis;
    }
    const legend = chart.options.plugins?.legend?.labels;
    if (legend) legend.color = colors.title;
    chart.update("none");
  });
}

/** 지정 축의 잠금(고정) 여부를 반환한다. */
export function isLocked(chart: GraphChart, axis: "x" | "y"): boolean {
  return axis === "x" ? !!chart.$lockX : !!chart.$lockY;
}

/** 지정 축에 수동으로 고정된 `{ min, max }` 범위를 반환한다. */
export function getRange(chart: GraphChart, axis: "x" | "y"): { min?: number; max?: number } {
  const scale = chart.options.scales![axis] as { min?: number; max?: number };
  return { min: scale.min, max: scale.max };
}

/** 축 고정 켜기/끄기. 켜면 지금 보이는 범위를 고정한다. */
export function setLock(chart: GraphChart, axis: "x" | "y", locked: boolean) {
  if (axis === "x") chart.$lockX = locked;
  else chart.$lockY = locked;
  if (locked) {
    const scale = chart.scales[axis];
    if (scale && Number.isFinite(scale.min) && Number.isFinite(scale.max)) setRange(chart, axis, scale.min, scale.max);
  }
  chart.update("none");
}

/** 입력한 최소·최대로 축을 고정한다. */
export function applyRange(chart: GraphChart, axis: "x" | "y", min: string | number, max: string | number) {
  const low = Number(min);
  const high = Number(max);
  if (!Number.isFinite(low) || !Number.isFinite(high) || low === high) {
    throw new Error("최소와 최대를 서로 다른 숫자로 입력하세요");
  }
  setRange(chart, axis, Math.min(low, high), Math.max(low, high));
  if (axis === "x") chart.$lockX = true;
  else chart.$lockY = true;
  chart.update("none");
}

/** 축 고정을 풀고 자동 눈금으로. */
export function release(chart: GraphChart, axis: "x" | "y") {
  clearRange(chart, axis);
  if (axis === "x") chart.$lockX = false;
  else chart.$lockY = false;
  chart.update();
}

/** {x[], y[]} 배열 두 개를 Chart.js 점 목록으로(유효하지 않은 값은 null로 끊는다). */
export function toPoints(xs: ArrayLike<number> | undefined | null, ys: ArrayLike<number | null> | undefined | null) {
  const out: { x: number; y: number }[] = [];
  if (!xs || !ys) return out;
  const n = Math.min(xs.length, ys.length);
  for (let i = 0; i < n; i += 1) {
    const x = Number(xs[i]);
    const yv = ys[i];
    const y = yv === null || yv === undefined ? NaN : Number(yv);
    out.push({ x, y: Number.isFinite(y) ? y : (NaN as number) });
  }
  return out;
}

/** `setSeries`에 전달하는 단일 곡선 시리즈 명세. */
export interface SeriesSpec {
  label: string;
  points: { x: number; y: number }[];
  color?: string;
  dashed?: boolean;
  width?: number;
  hidden?: boolean;
  fill?: boolean | string;
  stepped?: boolean;
  /** 점 크기(기본 0 = 선만). 통계 추이처럼 점이 적은 그래프에 쓴다. */
  point?: number;
}

/** 데이터만 바꾼다. 확대·축 고정·고정 커서·숨긴 선은 유지한다. */
export function setSeries(chart: GraphChart, series: SeriesSpec[]) {
  const hidden = new Map<string, boolean>();
  chart.data.datasets.forEach((d, i) => hidden.set(String(d.label), !chart.isDatasetVisible(i)));
  chart.data.datasets = series.map((s, i) => {
    const color = s.color || SERIES_COLORS[i % SERIES_COLORS.length];
    return {
      label: s.label,
      data: s.points,
      borderColor: color,
      backgroundColor: color,
      borderWidth: s.width ?? 1.5,
      borderDash: s.dashed ? [6, 4] : [],
      pointRadius: s.point ?? 0,
      pointHoverRadius: s.point ? s.point + 1.5 : undefined,
      spanGaps: false,
      fill: s.fill ?? false,
      stepped: s.stepped ?? false,
      hidden: hidden.has(s.label) ? hidden.get(s.label) : !!s.hidden,
    } as ChartDataset<"line", { x: number; y: number }[]>;
  });
  chart.update("none");
}

/** "2026-12-15" · "2026-12-15 13:00" · "2026-12-15T13:00:00" → 브라우저 지역 시각 ms(서버·브라우저 모두 KST 전제). */
export function parseLocal(text: string | null | undefined): number {
  const m = /^(\d{4})-(\d{2})-(\d{2})(?:[ T](\d{2})(?::(\d{2}))?(?::(\d{2}))?)?/.exec(String(text || ""));
  if (!m) return NaN;
  return new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]), Number(m[4] || 0), Number(m[5] || 0), Number(m[6] || 0)).getTime();
}

function pad2(n: number) {
  return String(n).padStart(2, "0");
}

/** X축을 시각(ms) 눈금으로. withHour=false면 날짜만. 고정 커서도 같은 글자를 쓴다. */
export function setTimeAxis(chart: GraphChart, on: boolean, withHour = true) {
  const scale = chart.options.scales!.x as {
    ticks: { callback?: unknown; maxTicksLimit?: number };
    afterBuildTicks?: (axis: { min: number; max: number; ticks: { value: number }[] }) => void;
  };
  chart.$pinTickText = on;
  if (!on) {
    delete scale.ticks.callback;
    delete scale.afterBuildTicks;
    return;
  }
  // 눈금을 지역 시각의 자정(일별)·정시(시간별)에 맞춘다. 숫자 축 기본 눈금은 17:20처럼 어중간한 시각에 놓인다.
  scale.afterBuildTicks = (axis) => {
    const { min, max } = axis;
    if (!Number.isFinite(min) || !Number.isFinite(max) || max <= min) return;
    const HOUR = 3600_000;
    const steps = withHour ? [1, 2, 3, 6, 12, 24, 48, 24 * 7] : [24, 48, 24 * 7, 24 * 14, 24 * 30];
    const step = (steps.find((h) => (max - min) / (h * HOUR) <= 10) ?? steps[steps.length - 1]) * HOUR;
    const start = new Date(min);
    if (step >= 24 * HOUR) start.setHours(0, 0, 0, 0);
    else start.setMinutes(0, 0, 0);
    const ticks: { value: number }[] = [];
    for (let t = start.getTime(); t <= max && ticks.length < 400; ) {
      if (t >= min) ticks.push({ value: t });
      const d = new Date(t);
      if (step >= 24 * HOUR) d.setDate(d.getDate() + Math.round(step / (24 * HOUR)));
      else d.setHours(d.getHours() + Math.round(step / HOUR));
      t = d.getTime();
    }
    if (ticks.length >= 2) axis.ticks = ticks;
  };
  scale.ticks.callback = (value: number | string) => {
    const d = new Date(Number(value));
    if (!Number.isFinite(d.getTime())) return "";
    const date = `${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
    return withHour ? `${date} ${pad2(d.getHours())}:${pad2(d.getMinutes())}` : date;
  };
  scale.ticks.maxTicksLimit = 10;
}

/** 지정 인덱스의 데이터셋 표시/숨김 상태를 토글하고 즉시 다시 그린다(카드 범례 클릭용). */
export function toggleDataset(chart: GraphChart, index: number) {
  chart.setDatasetVisibility(index, !chart.isDatasetVisible(index));
  chart.update("none");
}
