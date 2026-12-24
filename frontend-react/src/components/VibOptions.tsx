/**
 * 진동(PIEZO · MEMS) 그래프 변환 옵션 폼 및 계산 결과 표시 공용 모듈.
 * 기존 web_db `partials/drawer.html` + `static/filters.js` 이식.
 * - 담당 기능: RAW/FFT 단위, 창함수(Window·N·Kaiser β·보정), HPF/LPF/Notch 필터 및 전달함수 수식 안내,
 *   FFT 선형 평균, 로그 축, Welch PSD, MEMS 1 LSB 및 주파수·감도 보정 설정 UI와
 *   계산 결과 시리즈 변환(`vibFftSeries`) 및 요약/PSD 판정 표시(`VibResultInfo`).
 * - 주요 사용처: `pages/AnalysisPage.tsx`(데이터 분석 서랍), `pages/MonitorPage.tsx`(실시간 그래프 설정).
 */
import type { ReactNode } from "react";
import { Help } from "./ui";
import type { VibrationResult } from "../api/types";
import { toPoints, type SeriesSpec } from "../lib/graph";

/** 진동 분석 대상 센서 종류(`PIEZO` 단축 또는 `ADXL` 3축 MEMS). */
export type VibKind = "PIEZO" | "ADXL";

/** HPF · LPF · Notch 개별 필터 설정 상태. */
export interface FilterOpt {
  /** RAW 시계열에 필터 적용 여부 */
  raw: boolean;
  /** FFT/PSD 스펙트럼에 필터 적용 여부 */
  fft: boolean;
  /** 차단 주파수(HPF/LPF) 또는 중심 주파수(Notch) (Hz) */
  freq: string;
  /** 필터 차수(HPF/LPF) 또는 노치 폭 Hz(Notch) */
  extra: string;
  /** LPF 전용: 켜면 차단 주파수를 Nyquist(Fs/2)로 간주해 필터를 우회 */
  auto?: boolean;
}

/** MEMS(ADXL) 주파수·감도 3구간 보정 파라미터 폼 상태. */
export interface CorrectionOpt {
  frequency_enabled: boolean;
  sensitivity_enabled: boolean;
  frequency_divisor: string;
  low_hz: string;
  high_hz: string;
  low_sensitivity: string;
  mid_intercept: string;
  mid_slope: string;
  high_sensitivity: string;
}

/** 진동 분석 서랍 및 실시간 모니터 뷰의 전체 옵션 상태 모델. */
export interface VibOpts {
  raw_unit: string;
  fft_unit: string;
  window: string;
  window_correction: string;
  window_n: string;
  beta: string;
  vmax: string;
  amax: string;
  sensitivity: string;
  hpf: FilterOpt;
  lpf: FilterOpt;
  notch: FilterOpt;
  axes: { X: boolean; Y: boolean; Z: boolean; gN: boolean; SRSS: boolean };
  psd: boolean;
  psdSegment: string;
  psdOverlap: string;
  psdTarget: string;
  logX: boolean;
  logY: boolean;
  avg: boolean;
  avgCount: string;
  gPerLsb: string;
  corr: CorrectionOpt;
}

/** `GET /api/analysis/defaults` 서버 기본 설정 및 선택지 응답 타입. */
export interface AnalysisDefaults {
  analysis: Record<string, unknown> & {
    piezo: Record<string, unknown>;
    adxl: Record<string, unknown>;
    psd: Record<string, unknown>;
  };
  mems?: {
    correction: Record<string, unknown>;
    g_per_lsb: number;
    factoryCorrection: Record<string, unknown>;
    factoryGPerLsb: number;
  };
  /** 저장된 초음파 dB 공식 기준. */
  ultrasonicDb?: {
    config: { offset_db: number; corrections: [number, number][] };
  };
  options: {
    windows: string[];
    windowCorrections: string[];
    psdSegments: string[];
  };
}

/** PIEZO 센서에서 지원하는 FFT 창함수 목록. */
export const PIEZO_WINDOWS = ["Blackman", "Hann", "Hamming", "Rectangular"];
/** FFT 선형 평균(Linear Averaging) 선택 개수 목록. */
export const AVG_COUNTS = ["2", "4", "8", "16", "32", "64", "128", "전체"];

/** 서버 기본값 수신 전 폴백으로 사용하는 MEMS 보정 기본값. */
const BASE_CORR: CorrectionOpt = {
  frequency_enabled: true,
  sensitivity_enabled: true,
  frequency_divisor: "1.014",
  low_hz: "60",
  high_hz: "360",
  low_sensitivity: "0.99",
  mid_intercept: "1.07",
  mid_slope: "0.0005",
  high_sensitivity: "0.89",
};

/** 서버 기본값 로드 전 초기 폼 상태로 사용하는 진동 옵션 기본 객체. */
export const BASE_OPTS: VibOpts = {
  raw_unit: "자동 (g/mg/µg)",
  fft_unit: "자동 (g RMS)",
  window: "Blackman",
  window_correction: "진폭 보정",
  window_n: "전체",
  beta: "8.6",
  vmax: "3.89",
  amax: "4096",
  sensitivity: "100",
  hpf: { raw: false, fft: false, freq: "10", extra: "4" },
  lpf: { raw: false, fft: false, freq: "1000", extra: "4", auto: true },
  notch: { raw: false, fft: false, freq: "975", extra: "20" },
  axes: { X: true, Y: true, Z: true, gN: true, SRSS: true },
  psd: false,
  psdSegment: "전체",
  psdOverlap: "50",
  psdTarget: "30",
  logX: false,
  logY: false,
  avg: false,
  avgCount: "16",
  gPerLsb: "0.00390625",
  corr: BASE_CORR,
};

const s = (v: unknown, fallback: string) =>
  v === undefined || v === null || v === "" ? fallback : String(v);

/** 서버 JSON 객체에서 문자열 기반 `CorrectionOpt` 폼 상태를 추출한다. */
export function corrFrom(
  raw: Record<string, unknown> | undefined | null,
): CorrectionOpt {
  const c = raw || {};
  return {
    frequency_enabled:
      c.frequency_enabled === undefined ? true : !!c.frequency_enabled,
    sensitivity_enabled:
      c.sensitivity_enabled === undefined ? true : !!c.sensitivity_enabled,
    frequency_divisor: s(c.frequency_divisor, BASE_CORR.frequency_divisor),
    low_hz: s(c.low_hz, BASE_CORR.low_hz),
    high_hz: s(c.high_hz, BASE_CORR.high_hz),
    low_sensitivity: s(c.low_sensitivity, BASE_CORR.low_sensitivity),
    mid_intercept: s(c.mid_intercept, BASE_CORR.mid_intercept),
    mid_slope: s(c.mid_slope, BASE_CORR.mid_slope),
    high_sensitivity: s(c.high_sensitivity, BASE_CORR.high_sensitivity),
  };
}

/** 폼의 `CorrectionOpt` 문자열 값을 백엔드 계산 API 전송용 숫자·불리언 JSON으로 변환한다. */
export function corrToJson(c: CorrectionOpt) {
  return {
    frequency_enabled: c.frequency_enabled,
    sensitivity_enabled: c.sensitivity_enabled,
    frequency_divisor: Number(c.frequency_divisor),
    low_hz: Number(c.low_hz),
    high_hz: Number(c.high_hz),
    low_sensitivity: Number(c.low_sensitivity),
    mid_intercept: Number(c.mid_intercept),
    mid_slope: Number(c.mid_slope),
    high_sensitivity: Number(c.high_sensitivity),
  };
}

/** 서버 기본값(analysis.piezo / analysis.adxl)으로 옵션을 채운다. */
export function optsFromDefaults(
  d: AnalysisDefaults | null,
  kind: VibKind,
): VibOpts {
  if (!d) return BASE_OPTS;
  const block = (
    kind === "PIEZO" ? d.analysis.piezo : d.analysis.adxl
  ) as Record<string, unknown>;
  const f = (block.filters || {}) as Record<
    string,
    {
      raw?: boolean;
      fft?: boolean;
      freq?: number;
      extra?: number;
      auto?: boolean;
    }
  >;
  const filt = (k: string, fallback: FilterOpt): FilterOpt => ({
    raw: !!f[k]?.raw,
    fft: !!f[k]?.fft,
    freq: s(f[k]?.freq, fallback.freq),
    extra: s(f[k]?.extra, fallback.extra),
    ...(k === "LPF"
      ? { auto: f[k]?.auto === undefined ? true : !!f[k]?.auto }
      : {}),
  });
  const psd = (d.analysis.psd || {}) as Record<string, unknown>;
  const axes = (block.axes || {}) as Partial<VibOpts["axes"]>;
  return {
    ...BASE_OPTS,
    raw_unit: s(block.raw_unit, BASE_OPTS.raw_unit),
    fft_unit: s(block.fft_unit, BASE_OPTS.fft_unit),
    window: s(block.window, BASE_OPTS.window),
    window_correction: s(block.window_correction, BASE_OPTS.window_correction),
    window_n: s(block.window_n, "전체"),
    beta: s(block.beta, BASE_OPTS.beta),
    vmax: s(block.vmax, BASE_OPTS.vmax),
    amax: s(block.amax, BASE_OPTS.amax),
    sensitivity: s(block.sensitivity, BASE_OPTS.sensitivity),
    hpf: filt("HPF", BASE_OPTS.hpf),
    lpf: filt("LPF", {
      ...BASE_OPTS.lpf,
      freq: kind === "PIEZO" ? "3000" : "1000",
    }),
    notch: filt("Notch", BASE_OPTS.notch),
    axes: { ...BASE_OPTS.axes, ...axes },
    psd: !!psd.on,
    psdSegment: s(psd.segment, "전체"),
    psdOverlap: s(psd.overlap, "50"),
    psdTarget: s(psd.target, "30"),
    logX: !!d.analysis.fft_log_x,
    logY: !!d.analysis.fft_log_y,
    avg: !!d.analysis.fft_avg,
    avgCount: s(d.analysis.fft_avg_count, "16"),
    gPerLsb: s(
      d.analysis.adxl?.g_per_lsb ?? d.mems?.g_per_lsb,
      BASE_OPTS.gPerLsb,
    ),
    corr: corrFrom(
      (d.analysis.adxl?.correction as Record<string, unknown>) ||
        d.mems?.correction,
    ),
  };
}

/** 보정값(PIEZO 환산 계수 / MEMS 1 LSB·보정)만 공식 기준으로 되돌린다. 단위·필터 등 보기 설정은 그대로. */
export function resetCalibration(
  o: VibOpts,
  d: AnalysisDefaults | null,
  kind: VibKind,
): VibOpts {
  const base = optsFromDefaults(d, kind);
  return {
    ...o,
    vmax: base.vmax,
    amax: base.amax,
    sensitivity: base.sensitivity,
    gPerLsb: base.gPerLsb,
    corr: base.corr,
  };
}

/** 서랍의 보정값이 공식 기준과 다른지(숫자로 비교). */
export function calibrationChanged(
  o: VibOpts,
  d: AnalysisDefaults | null,
  kind: VibKind,
): boolean {
  if (!d) return false;
  const base = optsFromDefaults(d, kind);
  const diff = (a: string, b: string) =>
    a.trim() === "" || Number(a) !== Number(b);
  if (kind === "PIEZO")
    return (
      diff(o.vmax, base.vmax) ||
      diff(o.amax, base.amax) ||
      diff(o.sensitivity, base.sensitivity)
    );
  return (
    diff(o.gPerLsb, base.gPerLsb) ||
    (Object.keys(base.corr) as (keyof CorrectionOpt)[]).some((k) => {
      const a = o.corr[k];
      const b = base.corr[k];
      return typeof a === "boolean" || typeof b === "boolean"
        ? a !== b
        : diff(a, b);
    })
  );
}

/** 옵션 → 서버 분석 옵션 객체(서버 기본값 위에 덮어쓴다). */
export function buildOptions(
  d: AnalysisDefaults | null,
  kind: VibKind,
  o: VibOpts,
) {
  const base = d?.analysis || ({} as AnalysisDefaults["analysis"]);
  const key = kind === "PIEZO" ? "piezo" : "adxl";
  const block = { ...((base[key] as Record<string, unknown>) || {}) };
  const nf = (v: string) => Number(v);
  const filters = {
    HPF: {
      raw: o.hpf.raw,
      fft: o.hpf.fft,
      freq: nf(o.hpf.freq),
      extra: nf(o.hpf.extra),
    },
    LPF: {
      raw: o.lpf.raw,
      fft: o.lpf.fft,
      freq: nf(o.lpf.freq),
      extra: nf(o.lpf.extra),
      auto: !!o.lpf.auto,
    },
    Notch: {
      raw: o.notch.raw,
      fft: o.notch.fft,
      freq: nf(o.notch.freq),
      extra: nf(o.notch.extra),
    },
  };
  const common = {
    raw_unit: o.raw_unit,
    fft_unit: o.fft_unit,
    window: o.window,
    window_correction: o.window_correction,
    window_n: o.window_n,
    filters,
  };
  const extra =
    kind === "PIEZO"
      ? { vmax: nf(o.vmax), amax: nf(o.amax), sensitivity: nf(o.sensitivity) }
      : {
          beta: nf(o.beta),
          axes: o.axes,
          g_per_lsb: nf(o.gPerLsb),
          correction: corrToJson(o.corr),
        };
  return {
    ...base,
    fft_log_x: o.logX,
    fft_log_y: o.logY,
    fft_avg: o.avg,
    fft_avg_count: o.avgCount,
    psd: {
      ...((base.psd as Record<string, unknown>) || {}),
      on: o.psd,
      segment: o.psdSegment,
      overlap: nf(o.psdOverlap),
      target: nf(o.psdTarget),
    },
    [key]: { ...block, ...common, ...extra },
  };
}

/** 저장된 옵션 객체(모니터 view 등) → 서랍 값. 없는 칸은 기본값. */
export function optsFromSaved(
  d: AnalysisDefaults | null,
  kind: VibKind,
  saved: Record<string, unknown> | null | undefined,
): VibOpts {
  if (!saved || !Object.keys(saved).length) return optsFromDefaults(d, kind);
  const merged: AnalysisDefaults = {
    options: d?.options || {
      windows: [],
      windowCorrections: [],
      psdSegments: [],
    },
    mems: d?.mems,
    analysis: {
      ...(d?.analysis || { psd: {} }),
      ...(saved as AnalysisDefaults["analysis"]),
      // 저장된 보기 옵션에는 보정값이 없다 → 블록 안에서 합쳐 보정값은 서버의 공식 기준을 쓴다.
      piezo: {
        ...d?.analysis.piezo,
        ...(saved.piezo as Record<string, unknown> | undefined),
      },
      adxl: {
        ...d?.analysis.adxl,
        ...(saved.adxl as Record<string, unknown> | undefined),
      },
    },
  };
  return optsFromDefaults(merged, kind);
}

// ---------------------------------------------------------------- 필터 계산식(filters.js refreshFilterNote)
/** 각 필터(HPF/LPF/Notch)의 서버 `spectral_filter`에 대응하는 주파수 응답 수식 문자열을 생성한다(켜짐 상태는 체크박스로 보이므로 넣지 않음). */
function filterNote(name: "HPF" | "LPF" | "Notch", f: FilterOpt): string {
  const hz = Number(f.freq);
  const val = Number(f.extra);
  let eq: string;
  if (name === "LPF" && f.auto) eq = "Fs/2 = Nyquist → 필터 우회";
  else if (!Number.isFinite(hz) || !Number.isFinite(val))
    eq = "수치 입력을 확인하세요";
  else if (name === "HPF") eq = `|H(f)|=1/√(1+(${hz}/f)^(2×${val})), f>0`;
  else if (name === "LPF") eq = `|H(f)|=1/√(1+(f/${hz})^(2×${val}))`;
  else eq = `H(f)=1−exp(−(f−${hz})²/(2σ²)), σ=${val}/(2√(2ln2))`;
  return eq;
}

const RAW_UNITS: Record<VibKind, [string, string][]> = {
  PIEZO: [
    ["자동 (g/mg/µg)", "자동 가속도 (g/mg/µg)"],
    ["Count", "ADC (Count)"],
    ["mV", "전압 (mV)"],
    ["g", "가속도 (g)"],
    ["mg", "가속도 (mg)"],
    ["µg", "가속도 (µg)"],
  ],
  ADXL: [
    ["자동 (g/mg/µg)", "자동 가속도 (g/mg/µg)"],
    ["Count", "ADC (Count)"],
    ["g", "가속도 (g)"],
    ["mg", "가속도 (mg)"],
    ["µg", "가속도 (µg)"],
  ],
};
const FFT_UNITS: Record<VibKind, [string, string][]> = {
  PIEZO: [
    ["자동 (g RMS)", "자동 가속도 (g RMS)"],
    ["Count Peak", "ADC (Count Peak)"],
    ["mV Peak", "전압 (mV Peak)"],
    ["g Peak", "가속도 (g Peak)"],
    ["g RMS", "가속도 (g RMS)"],
    ["mm/s RMS", "속도 (mm/s RMS)"],
  ],
  ADXL: [
    ["자동 (g RMS)", "자동 가속도 (g RMS)"],
    ["Count Peak", "ADC (Count Peak)"],
    ["g Peak", "가속도 (g Peak)"],
    ["g RMS", "가속도 (g RMS)"],
    ["mm/s RMS", "속도 (mm/s RMS)"],
  ],
};

/** `VibSettingsFields` 컴포넌트 Props. */
export interface VibFieldsProps {
  kind: VibKind;
  opts: VibOpts;
  setOpts: (o: VibOpts) => void;
  defaults: AnalysisDefaults | null;
  /** 서버가 돌려준 실제 Window 보정계수 문구(window_factor). */
  windowFactor?: string;
  /** FFT 평균(Linear Averaging) 칸 보이기(분석 화면). */
  showAvg?: boolean;
  /** PSD 칸 아래 붙일 버튼(속도 RMS 시간 이력 등). */
  psdExtra?: ReactNode;
  /** 보정값(PIEZO 환산 계수 · 1 LSB · MEMS 보정)을 읽기 전용으로 보인다(수신 모니터: 항상 공식 기준). */
  lockCalibration?: boolean;
  onFactoryCorrection?: () => void;
  busy?: boolean;
}

/** 서랍 '설정' 탭 본문. 값을 바꾸면 부모가 다시 계산한다. */
export function VibSettingsFields({
  kind,
  opts,
  setOpts,
  defaults,
  windowFactor,
  showAvg,
  psdExtra,
  lockCalibration,
  onFactoryCorrection,
  busy,
}: VibFieldsProps) {
  const piezo = kind === "PIEZO";
  const set = <K extends keyof VibOpts>(k: K, v: VibOpts[K]) =>
    setOpts({ ...opts, [k]: v });
  const setCorr = <K extends keyof CorrectionOpt>(k: K, v: CorrectionOpt[K]) =>
    setOpts({ ...opts, corr: { ...opts.corr, [k]: v } });
  const windows = piezo
    ? PIEZO_WINDOWS
    : defaults?.options.windows?.length
      ? defaults.options.windows
      : [
          "Rectangular",
          "Hann",
          "Hamming",
          "Blackman",
          "Blackman-Harris",
          "Flat Top",
          "Bartlett",
          "Kaiser",
        ];
  const corrections = defaults?.options.windowCorrections || [
    "보정 없음",
    "진폭 보정",
    "에너지 보정",
  ];
  const segments = defaults?.options.psdSegments || [
    "전체",
    "8192",
    "4096",
    "2048",
    "1024",
    "512",
    "256",
    "128",
  ];

  // HPF / LPF / Notch 개별 필터 블록(RAW·FFT 체크박스, 차단/중심 Hz, 차수/폭, 전달함수 수식)을 렌더링한다.
  const filterRow = (
    name: "HPF" | "LPF" | "Notch",
    key: "hpf" | "lpf" | "notch",
  ) => {
    const f = opts[key];
    const upd = (patch: Partial<FilterOpt>) => set(key, { ...f, ...patch });
    const locked = key === "lpf" && !!f.auto;
    return (
      <div className="filter-block">
        <div className="filter-row">
          <b>
            {name}
            <Help label={`${name} 계산식`}>
              <p>RAW: 원신호 그래프에 적용 · FFT: FFT 그래프에 적용</p>
              <p>{filterNote(name, f)}</p>
            </Help>
          </b>
          <label className="check">
            <input
              type="checkbox"
              checked={f.raw}
              onChange={(e) => upd({ raw: e.target.checked })}
            />
            <span>RAW</span>
          </label>
          <label className="check">
            <input
              type="checkbox"
              checked={f.fft}
              onChange={(e) => upd({ fft: e.target.checked })}
            />
            <span>FFT</span>
          </label>
          {key === "lpf" ? (
            <label
              className="check"
              title="켜면 차단 주파수 = Fs/2(Nyquist) → LPF를 걸지 않고 전 대역 통과"
            >
              <input
                type="checkbox"
                checked={!!f.auto}
                onChange={(e) => upd({ auto: e.target.checked })}
              />
              <span>자동 Fs/2</span>
            </label>
          ) : (
            <span />
          )}
        </div>
        <div className="pair">
          <label className="field">
            <span>{key === "notch" ? "중심 Hz" : "차단 Hz"}</span>
            <input
              value={f.freq}
              inputMode="decimal"
              readOnly={locked}
              className={locked ? "locked" : ""}
              onChange={(e) => upd({ freq: e.target.value })}
            />
          </label>
          <label className="field">
            <span>{key === "notch" ? "폭 Hz" : "차수"}</span>
            <input
              value={f.extra}
              inputMode="decimal"
              onChange={(e) => upd({ extra: e.target.value })}
            />
          </label>
        </div>
      </div>
    );
  };

  return (
    <>
      {showAvg && (
        <fieldset>
          <legend>FFT 평균 (Linear Averaging)</legend>
          <div className="pair">
            <label className="check">
              <input
                type="checkbox"
                checked={opts.avg}
                onChange={(e) => set("avg", e.target.checked)}
              />
              <span>FFT 평균</span>
              <p className="field-note">
                <Help>
                  <p>지금 패킷부터 이전 패킷까지 개수만큼 평균합니다.</p>
                  <p>
                    목록 아래쪽(더 오래된 쪽)으로 개수만큼 모아 주파수 칸별로
                    평균합니다. 목록 끝이면 최근 쪽으로 채웁니다.
                  </p>
                  <p>
                    Fs·N이 다른 패킷은 빼고 사유를 표시합니다. PSD가 켜져 있으면
                    이 범위를 PSD 누적 범위로 씁니다.
                  </p>
                </Help>
              </p>
            </label>
            <label className="field">
              <span>평균 개수</span>
              <select
                value={opts.avgCount}
                onChange={(e) => set("avgCount", e.target.value)}
              >
                {AVG_COUNTS.map((c) => (
                  <option key={c}>{c}</option>
                ))}
              </select>
            </label>
          </div>
        </fieldset>
      )}

      {!piezo && (
        <fieldset>
          <legend>표시 축</legend>
          <div className="checks">
            {(["X", "Y", "Z", "gN", "SRSS"] as const).map((a) => (
              <label key={a} className="check">
                <input
                  type="checkbox"
                  checked={opts.axes[a]}
                  onChange={(e) =>
                    set("axes", { ...opts.axes, [a]: e.target.checked })
                  }
                />
                <span>{a}</span>
                {a === "gN" && (
                  <Help label="gN 설명">gN = √(X²+Y²+Z²) 합성 스펙트럼</Help>
                )}
                {a === "SRSS" && (
                  <Help label="SRSS 설명">
                    세 축 에너지 합 가로선. 단위가 mm/s RMS면 장치 한계 가로선도
                    표시합니다.
                  </Help>
                )}
              </label>
            ))}
          </div>
        </fieldset>
      )}

      <fieldset>
        <legend>단위</legend>
        <label className="field">
          <span>RAW 단위</span>
          <select
            value={opts.raw_unit}
            onChange={(e) => set("raw_unit", e.target.value)}
          >
            {RAW_UNITS[kind].map(([v, t]) => (
              <option key={v} value={v}>
                {t}
              </option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>FFT 단위</span>
          <select
            value={opts.fft_unit}
            onChange={(e) => set("fft_unit", e.target.value)}
          >
            {FFT_UNITS[kind].map(([v, t]) => (
              <option key={v} value={v}>
                {t}
              </option>
            ))}
          </select>
        </label>
        {piezo ? (
          <div className="pair three">
            <label className="field">
              <span>Vmax (V)</span>
              <input
                value={opts.vmax}
                disabled={lockCalibration}
                onChange={(e) => set("vmax", e.target.value)}
              />
            </label>
            <label className="field">
              <span>Amax</span>
              <input
                value={opts.amax}
                disabled={lockCalibration}
                onChange={(e) => set("amax", e.target.value)}
              />
            </label>
            <label className="field">
              <span>감도 mV/g</span>
              <input
                value={opts.sensitivity}
                disabled={lockCalibration}
                onChange={(e) => set("sensitivity", e.target.value)}
              />
            </label>
          </div>
        ) : (
          <div className="pair">
            <label className="field">
              <span>1 LSB = (g)</span>
              <input
                value={opts.gPerLsb}
                inputMode="decimal"
                disabled={lockCalibration}
                onChange={(e) => set("gPerLsb", e.target.value)}
              />
            </label>
            <span />
          </div>
        )}
      </fieldset>

      <fieldset>
        <legend>FFT 창</legend>
        <div className="pair">
          <label className="field">
            <span>Window</span>
            <select
              value={windows.includes(opts.window) ? opts.window : "Blackman"}
              onChange={(e) => set("window", e.target.value)}
            >
              {windows.map((w) => (
                <option key={w}>{w}</option>
              ))}
            </select>
          </label>
          <label className="field">
            <span>Window N</span>
            <select
              value={opts.window_n}
              onChange={(e) => set("window_n", e.target.value)}
            >
              {["전체", "1024", "2048", "4096", "8192"].map((n) => (
                <option key={n}>{n}</option>
              ))}
            </select>
          </label>
        </div>
        <div className="pair">
          <label className="field">
            <span>Window 보정</span>
            <select
              value={opts.window_correction}
              onChange={(e) => set("window_correction", e.target.value)}
            >
              {corrections.map((w) => (
                <option key={w}>{w}</option>
              ))}
            </select>
          </label>
          {!piezo && (
            <label className="field">
              <span>Kaiser β</span>
              <input
                value={opts.beta}
                disabled={opts.window !== "Kaiser"}
                onChange={(e) => set("beta", e.target.value)}
              />
            </label>
          )}
        </div>
        <p className="field-note window-factor">
          {windowFactor || "보정계수: 데이터 대기"}
        </p>
      </fieldset>

      <fieldset>
        <legend>필터</legend>
        {filterRow("HPF", "hpf")}
        {filterRow("LPF", "lpf")}
        {filterRow("Notch", "notch")}
      </fieldset>

      <fieldset>
        <legend>FFT 표시 · PSD</legend>
        <div className="checks">
          <label className="check">
            <input
              type="checkbox"
              checked={opts.logX}
              onChange={(e) => set("logX", e.target.checked)}
            />
            <span>FFT X 로그</span>
          </label>
          <label className="check">
            <input
              type="checkbox"
              checked={opts.logY}
              onChange={(e) => set("logY", e.target.checked)}
            />
            <span>FFT Y 로그</span>
          </label>
          <label className="check">
            <input
              type="checkbox"
              checked={opts.psd}
              onChange={(e) => set("psd", e.target.checked)}
            />
            <span>PSD (Welch)</span>
            <Help label="PSD 설명">
              켜면 FFT 그래프 자리에 PSD 밀도(단위²/Hz)를 그립니다. 예: N=8192,
              구간=512, Overlap=50% → 패킷당 31구간 중 목표 30구간 사용.
              {showAvg
                ? " 목표에 못 미치면 'FFT 평균'을 켜서 여러 패킷을 누적하세요."
                : ""}
            </Help>
          </label>
        </div>
        <div className="pair">
          <label className="field">
            <span>PSD 구간 N</span>
            <select
              value={opts.psdSegment}
              disabled={!opts.psd}
              onChange={(e) => set("psdSegment", e.target.value)}
            >
              {segments.map((x) => (
                <option key={x}>{x}</option>
              ))}
            </select>
          </label>
          <label className="field">
            <span>Overlap (%)</span>
            <select
              value={opts.psdOverlap}
              disabled={!opts.psd}
              onChange={(e) => set("psdOverlap", e.target.value)}
            >
              {["0", "25", "50", "75"].map((x) => (
                <option key={x}>{x}</option>
              ))}
            </select>
          </label>
        </div>
        <label className="field">
          <span>PSD 평균 목표 구간</span>
          <input
            value={opts.psdTarget}
            disabled={!opts.psd}
            inputMode="numeric"
            onChange={(e) => set("psdTarget", e.target.value)}
          />
        </label>
        {psdExtra}
      </fieldset>

      {!piezo && (
        <fieldset>
          <legend>MEMS 주파수 · 감도 보정</legend>
          <div className="pair">
            <label className="check">
              <input
                type="checkbox"
                checked={opts.corr.frequency_enabled}
                disabled={lockCalibration}
                onChange={(e) => setCorr("frequency_enabled", e.target.checked)}
              />
              <span>주파수 보정</span>
              <Help label="주파수 보정 설명">표시 주파수 = f / 나눗수</Help>
            </label>
            <label className="field">
              <span>f 나눗수</span>
              <input
                value={opts.corr.frequency_divisor}
                disabled={lockCalibration || !opts.corr.frequency_enabled}
                onChange={(e) => setCorr("frequency_divisor", e.target.value)}
              />
            </label>
          </div>
          <label className="check">
            <input
              type="checkbox"
              checked={opts.corr.sensitivity_enabled}
              disabled={lockCalibration}
              onChange={(e) => setCorr("sensitivity_enabled", e.target.checked)}
            />
            <span>Sensitivity 보정</span>
            <Help label="Sensitivity 보정 설명">
              <p>
                S(f) = 저주파 S (f ≤ 저주파 경계) · 중간 상수 − f×중간 기울기 ·
                고주파 S (f &gt; 고주파 경계)
              </p>
              <p>보정 진폭 = g / S(f)</p>
            </Help>
          </label>
          <div className="pair">
            <label className="field">
              <span>저주파 경계 Hz</span>
              <input
                value={opts.corr.low_hz}
                disabled={lockCalibration || !opts.corr.sensitivity_enabled}
                onChange={(e) => setCorr("low_hz", e.target.value)}
              />
            </label>
            <label className="field">
              <span>고주파 경계 Hz</span>
              <input
                value={opts.corr.high_hz}
                disabled={lockCalibration || !opts.corr.sensitivity_enabled}
                onChange={(e) => setCorr("high_hz", e.target.value)}
              />
            </label>
          </div>
          <div className="pair">
            <label className="field">
              <span>저주파 S</span>
              <input
                value={opts.corr.low_sensitivity}
                disabled={lockCalibration || !opts.corr.sensitivity_enabled}
                onChange={(e) => setCorr("low_sensitivity", e.target.value)}
              />
            </label>
            <label className="field">
              <span>중간 상수</span>
              <input
                value={opts.corr.mid_intercept}
                disabled={lockCalibration || !opts.corr.sensitivity_enabled}
                onChange={(e) => setCorr("mid_intercept", e.target.value)}
              />
            </label>
          </div>
          <div className="pair">
            <label className="field">
              <span>중간 기울기</span>
              <input
                value={opts.corr.mid_slope}
                disabled={lockCalibration || !opts.corr.sensitivity_enabled}
                onChange={(e) => setCorr("mid_slope", e.target.value)}
              />
            </label>
            <label className="field">
              <span>고주파 S</span>
              <input
                value={opts.corr.high_sensitivity}
                disabled={lockCalibration || !opts.corr.sensitivity_enabled}
                onChange={(e) => setCorr("high_sensitivity", e.target.value)}
              />
            </label>
          </div>
          {onFactoryCorrection && (
            <div className="row" style={{ gap: 6 }}>
              <button
                type="button"
                className="ghost small"
                disabled={busy}
                onClick={onFactoryCorrection}
              >
                기본값 넣어 보기
              </button>
            </div>
          )}
        </fieldset>
      )}
    </>
  );
}

// ---------------------------------------------------------------- 결과 표시(분석 · 모니터 공용)
/** 진동 축별 고정 색(기존 web_db와 같음). 순서가 아니라 축 이름으로 정해, 일부 축만 켜도 색이 바뀌지 않는다. */
export const VIB_COLORS: Record<string, string> = {
  X: "#1f77b4",
  Y: "#2ca02c",
  Z: "#d62728",
  PIEZO: "#1377a6",
  gN: "#17a2b8",
  SRSS: "#9467bd",
  limit: "#b45309",
};

/** RAW 파형 그래프 시리즈(축별 고정 색). */
export function vibRawSeries(
  result: VibrationResult | null | undefined,
): SeriesSpec[] {
  return Object.entries(result?.series || {}).map(([axis, s]) => ({
    label: axis,
    points: toPoints(s.t, s.y),
    color: VIB_COLORS[axis],
  }));
}

/** FFT(또는 PSD) 그래프 시리즈: 축별 곡선 + gN + SRSS 가로선 + 장치 SRSS 한계 가로선. */
export function vibFftSeries(
  result: VibrationResult | null | undefined,
): SeriesSpec[] {
  if (!result) return [];
  const out: SeriesSpec[] = Object.entries(result.fft || {}).map(
    ([axis, s]) => ({
      label: axis,
      points: toPoints(s.f, s.y),
      color: VIB_COLORS[axis],
    }),
  );
  if (result.gn?.ok && result.gn.f?.length)
    out.push({
      label: result.psd?.on ? "XYZ 합성 PSD" : "gN (XYZ 합성)",
      points: toPoints(result.gn.f, result.gn.y),
      color: VIB_COLORS.gN,
    });
  if (
    result.srss?.ok &&
    result.srss.f?.length &&
    result.srss.f.length === result.srss.y?.length
  ) {
    out.push({
      label: "SRSS",
      points: toPoints(result.srss.f, result.srss.y),
      color: VIB_COLORS.SRSS,
      dashed: true,
      width: 2,
    });
  }
  if (result.srss_limit?.ok && result.srss_limit.f?.length) {
    out.push({
      label: `SRSS 한계 ${result.srss_limit.value}`,
      points: toPoints(result.srss_limit.f, result.srss_limit.y),
      color: VIB_COLORS.limit,
      dashed: true,
      width: 2,
    });
  }
  return out;
}

/** 그래프 위 정보 칩 + PSD 결과(요약·판정·연산 단계·경고) + 계산식 접기. */
export function VibResultInfo({
  result,
  compact,
}: {
  result: VibrationResult;
  compact?: boolean;
}) {
  const psd = result.psd;
  return (
    <div className="vib-result">
      <div className="packet-info">
        {result.srss?.text && !psd?.on && (
          <span className="info-chip">{result.srss.text}</span>
        )}
        {result.srss_limit?.value != null && !psd?.on && (
          <span className="info-chip">
            장치 SRSS 한계 {result.srss_limit.value} mm/s RMS
            {result.srss_limit.ok ? "" : " (mm/s RMS 선택 시 가로선)"}
          </span>
        )}
        {result.window_factor && (
          <span className="info-chip">
            {result.window_correction} · {result.window_factor}
          </span>
        )}
        <span className="info-line">{result.info}</span>
      </div>
      {psd?.on && (
        <section className={`psd-result ${psd.state || "none"}`}>
          <div className="psd-summary">
            <strong>PSD RMS 요약 / 장치별 한계값 판정</strong>
            <span className="info-chip">{psd.srss || "XYZ 합성 SRSS: -"}</span>
            <span className="info-chip">{psd.limit || "한계값: -"}</span>
            <span className={`psd-judge ${psd.state || "none"}`}>
              {psd.judgement ||
                (psd.error ? `PSD 오류: ${psd.error}` : "판정: -")}
            </span>
          </div>
          {(psd.warnings || []).map((w) => (
            <p
              key={w}
              className={`psd-warn${w.startsWith("⚠") ? " warn" : ""}`}
            >
              {w}
            </p>
          ))}
          {psd.steps && (
            <details className="fold">
              <summary>PSD 연산 단계 · 현재 설정과 결과값</summary>
              <pre>{psd.steps}</pre>
            </details>
          )}
        </section>
      )}
      {!compact && (result.formula || result.avg_status) && (
        <details className="fold">
          <summary>계산식{result.avg_status ? " · 평균 상태" : ""}</summary>
          <pre>
            {[result.formula, result.avg_status].filter(Boolean).join("\n")}
          </pre>
        </details>
      )}
    </div>
  );
}
