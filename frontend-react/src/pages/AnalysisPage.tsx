/**
 * 센서 데이터 분석 (기존 web_db studio.html + partials/drawer.html 이식).
 * - 왼쪽 설정 서랍: 📌 왼쪽에 고정(기본) · 접기(아이콘 줄만) · ☰ 메뉴로 띄우기(그래프 위에 겹침) · 닫기.
 *   고른 방식은 브라우저에 기억한다(localStorage 'analysis-drawer').
 * - 위쪽: 센서 종류(PIEZO · MEMS · 초음파) → MAC · 최근 N개/기간 조회 → ◀ 이전 / 다음 ▶ 패킷 이동 → 축 조작.
 * - 계산은 compute-ai에 packetIds만 넘긴다(Spring이 MAC 권한 검증). 서랍 설정을 바꾸면 지금 패킷을 바로 다시 계산한다.
 * - 초음파는 패킷 하나씩 넘겨 보거나, 서랍 '목록'에서 여러 개(최대 20)를 체크해 겹쳐 그린다.
 */
import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { useSearchParams } from "react-router-dom";
import { api, qs } from "../api/client";
import type { AdxlSet, PacketBrief, SetsResponse, UltrasonicItem, VibrationResult } from "../api/types";
import { AxisBar, GraphCard } from "../components/Graph";
import { Empty, ErrorBox, useAction, useLoad } from "../components/ui";
import { deviceLabel, fmtTime } from "../lib/format";
import { isUltra, sensorKind, useDevices } from "../lib/devices";
import { SERIES_COLORS, toPoints, xText, yText, type GraphChart, type SeriesSpec } from "../lib/graph";

type Kind = "PIEZO" | "ADXL" | "ULTRASONIC";
type DrawerTab = "settings" | "list";

const MAX_OVERLAY = 20;
const DRAWER_KEY = "analysis-drawer";
const KIND_LABEL: Record<Kind, string> = { PIEZO: "PIEZO", ADXL: "MEMS", ULTRASONIC: "초음파" };

interface Defaults {
  analysis: Record<string, unknown> & { piezo: Record<string, unknown>; adxl: Record<string, unknown>; psd: Record<string, unknown> };
  options: { windows: string[]; windowCorrections: string[]; psdSegments: string[] };
}

interface FilterOpt {
  raw: boolean;
  fft: boolean;
  freq: string;
}

interface VibOpts {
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
}

const BASE_OPTS: VibOpts = {
  raw_unit: "자동 (g/mg/µg)",
  fft_unit: "자동 (g RMS)",
  window: "Blackman",
  window_correction: "진폭 보정",
  window_n: "전체",
  beta: "8.6",
  vmax: "3.89",
  amax: "4096",
  sensitivity: "100",
  hpf: { raw: false, fft: false, freq: "10" },
  lpf: { raw: false, fft: false, freq: "1000" },
  notch: { raw: false, fft: false, freq: "975" },
  axes: { X: true, Y: true, Z: true, gN: true, SRSS: true },
  psd: false,
  psdSegment: "전체",
  psdOverlap: "50",
  psdTarget: "30",
  logX: false,
  logY: false,
};

/** 서버 기본값(analysis.piezo / analysis.adxl)으로 서랍 값을 채운다. */
function optsFromDefaults(d: Defaults | null, kind: Kind): VibOpts {
  if (!d) return BASE_OPTS;
  const block = (kind === "PIEZO" ? d.analysis.piezo : d.analysis.adxl) as Record<string, unknown>;
  const f = (block.filters || {}) as Record<string, { raw?: boolean; fft?: boolean; freq?: number }>;
  const filt = (k: string, fallback: FilterOpt): FilterOpt => ({
    raw: !!f[k]?.raw,
    fft: !!f[k]?.fft,
    freq: f[k]?.freq != null ? String(f[k].freq) : fallback.freq,
  });
  const s = (v: unknown, fallback: string) => (v === undefined || v === null || v === "" ? fallback : String(v));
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
    lpf: filt("LPF", { ...BASE_OPTS.lpf, freq: kind === "PIEZO" ? "3000" : "1000" }),
    notch: filt("Notch", BASE_OPTS.notch),
    axes: { ...BASE_OPTS.axes, ...axes },
    psd: !!psd.on,
    psdSegment: s(psd.segment, "전체"),
    psdOverlap: s(psd.overlap, "50"),
    psdTarget: s(psd.target, "30"),
    logX: !!d.analysis.fft_log_x,
    logY: !!d.analysis.fft_log_y,
  };
}

/** 서랍 값 → compute-ai 옵션(서버 기본값 위에 덮어쓴다). */
function buildOptions(d: Defaults | null, kind: Kind, o: VibOpts) {
  const base = d?.analysis || ({} as Defaults["analysis"]);
  const key = kind === "PIEZO" ? "piezo" : "adxl";
  const block = { ...((base[key] as Record<string, unknown>) || {}) };
  const filters = JSON.parse(JSON.stringify(block.filters || {})) as Record<string, Record<string, unknown>>;
  const nf = (v: string) => Number(v);
  filters.HPF = { ...(filters.HPF || {}), raw: o.hpf.raw, fft: o.hpf.fft, freq: nf(o.hpf.freq) };
  filters.LPF = { ...(filters.LPF || {}), raw: o.lpf.raw, fft: o.lpf.fft, freq: nf(o.lpf.freq), auto: false };
  filters.Notch = { ...(filters.Notch || {}), raw: o.notch.raw, fft: o.notch.fft, freq: nf(o.notch.freq) };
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
      : { beta: nf(o.beta), axes: o.axes };
  return {
    ...base,
    fft_log_x: o.logX,
    fft_log_y: o.logY,
    psd: { ...((base.psd as Record<string, unknown>) || {}), on: o.psd, segment: o.psdSegment, overlap: nf(o.psdOverlap), target: nf(o.psdTarget) },
    [key]: { ...block, ...common, ...extra },
  };
}

// ---------------------------------------------------------------- 서랍 상태(고정·접기·메뉴)
interface DrawerState {
  mode: "pin" | "menu";
  collapsed: boolean;
  open: boolean;
}

function loadDrawer(): DrawerState {
  try {
    const raw = JSON.parse(localStorage.getItem(DRAWER_KEY) || "null") as Partial<DrawerState> | null;
    if (raw && (raw.mode === "pin" || raw.mode === "menu")) return { mode: raw.mode, collapsed: !!raw.collapsed, open: raw.mode === "pin" };
  } catch {
    /* 저장소를 못 쓰면 기본 */
  }
  return { mode: "pin", collapsed: false, open: true };
}

function useDrawer() {
  const [st, setSt] = useState<DrawerState>(loadDrawer);
  useEffect(() => {
    try {
      localStorage.setItem(DRAWER_KEY, JSON.stringify({ mode: st.mode, collapsed: st.collapsed }));
    } catch {
      /* 기억만 못 할 뿐 */
    }
  }, [st.mode, st.collapsed]);
  return {
    ...st,
    /** 위 ☰ 버튼: 고정이면 접기/펴기, 메뉴면 열기/닫기. */
    toggle: () => setSt((s) => (s.mode === "pin" ? { ...s, collapsed: !s.collapsed } : { ...s, open: !s.open })),
    pin: () => setSt({ mode: "pin", collapsed: false, open: true }),
    menu: () => setSt({ mode: "menu", collapsed: false, open: true }),
    close: () => setSt((s) => (s.mode === "pin" ? { ...s, collapsed: true } : { ...s, open: false })),
    expand: () => setSt((s) => ({ ...s, collapsed: false, open: true })),
  };
}

const Icon = {
  menu: <path d="M4 7h16M4 12h16M4 17h16" />,
  pin: (
    <>
      <circle cx="12" cy="7" r="3" />
      <path d="M12 10v11" />
    </>
  ),
  close: <path d="M6 6l12 12M18 6L6 18" />,
  drawer: <path d="M4 6h16M4 12h10M4 18h16" />,
  expand: <path d="M9 6l6 6-6 6" />,
};

function IconBtn({ icon, title, active, onClick }: { icon: ReactNode; title: string; active?: boolean; onClick: () => void }) {
  return (
    <button type="button" className={`icon-btn${active ? " active" : ""}`} title={title} aria-label={title} aria-pressed={active} onClick={onClick}>
      <svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" strokeWidth={2} strokeLinecap="round">
        {icon}
      </svg>
    </button>
  );
}

/** 그래프 두 개가 화면 높이에 맞게(기존 layout-pin: 화면을 채움). */
function useChartHeight() {
  const calc = () => Math.max(240, Math.floor((window.innerHeight - 360) / 2));
  const [h, setH] = useState(calc);
  useEffect(() => {
    const on = () => setH(calc());
    window.addEventListener("resize", on);
    return () => window.removeEventListener("resize", on);
  }, []);
  return h;
}

// ---------------------------------------------------------------- 페이지
interface Query {
  mac: string;
  mode: "recent" | "range";
  limit: string;
  start: string;
  end: string;
}

type Item = { key: string; ids: number[]; at: string; text: string; sub: string; partial?: boolean };

export default function AnalysisPage() {
  const [params, setParams] = useSearchParams();
  const { devices } = useDevices();
  const drawer = useDrawer();
  const chartH = useChartHeight();
  const defaults = useLoad((signal) => api.get<Defaults>("/api/analysis/defaults", { signal }), []);

  const urlMac = params.get("mac") || "";
  const urlKind = (params.get("kind") || "").toUpperCase();
  const [kind, setKind] = useState<Kind>(
    urlKind === "ULTRASONIC" || params.get("tab") === "ultrasonic" ? "ULTRASONIC" : urlKind === "ADXL" ? "ADXL" : "PIEZO",
  );
  const [query, setQuery] = useState<Query>({ mac: "", mode: "recent", limit: "50", start: "", end: "" });
  const [tick, setTick] = useState(0);
  const [drawerTab, setDrawerTab] = useState<DrawerTab>("settings");
  const [index, setIndex] = useState(0);
  const [goText, setGoText] = useState("1");
  const [opts, setOpts] = useState<VibOpts>(BASE_OPTS);
  const [result, setResult] = useState<VibrationResult | null>(null);
  const [ultra, setUltra] = useState<UltrasonicItem[]>([]);
  const [checked, setChecked] = useState<Set<number>>(new Set());
  const [charts, setCharts] = useState<Record<string, GraphChart | null>>({});
  const { busy, run } = useAction();

  const kindOf = useCallback((d: { lastSensor?: string | null; kindView?: Record<string, boolean> | null }): Kind | "" => {
    const k = sensorKind(d);
    if (isUltra(k)) return "ULTRASONIC";
    if (k.startsWith("PIEZO")) return "PIEZO";
    if (k.startsWith("ADXL") || k.startsWith("MEMS")) return "ADXL";
    return "";
  }, []);
  const macs = useMemo(() => devices.filter((d) => kindOf(d) === kind), [devices, kind, kindOf]);

  // 주소의 mac으로 들어오면 그 센서 종류로 맞춘다(센서 현황·장치 화면의 '분석' 링크).
  useEffect(() => {
    if (!urlMac) return;
    const d = devices.find((x) => x.mac === urlMac);
    const k = d ? kindOf(d) : "";
    if (k) {
      setKind(k);
      setQuery((q) => ({ ...q, mac: urlMac }));
      setTick((t) => t + 1);
    }
  }, [urlMac, devices, kindOf]);

  // 종류를 바꾸면 그 종류의 첫 MAC(목록이 하나면 바로 조회)
  useEffect(() => {
    setQuery((q) => (macs.some((d) => d.mac === q.mac) ? q : { ...q, mac: macs.length === 1 ? macs[0].mac : "" }));
  }, [macs]);

  // 서버 기본값으로 서랍 값 채우기(종류가 바뀔 때마다)
  useEffect(() => {
    setOpts(optsFromDefaults(defaults.data, kind));
  }, [defaults.data, kind]);

  const sets = useLoad(
    (signal) =>
      query.mac
        ? api.get<SetsResponse>(
            `/api/analysis/sets${qs({
              mac: query.mac,
              sensorType: kind,
              start: query.mode === "range" ? query.start : undefined,
              end: query.mode === "range" ? query.end : undefined,
              limit: Math.max(1, Math.min(500, Number(query.limit) || 50)),
            })}`,
            { signal },
          )
        : Promise.resolve(null),
    [query.mac, kind, tick],
  );

  const items: Item[] = useMemo(() => {
    const d = sets.data;
    if (!d) return [];
    if (d.sets)
      return d.sets.map((s: AdxlSet) => ({
        key: s.setKey + s.receivedAt,
        ids: s.packetIds,
        at: s.receivedAt,
        text: s.complete ? "XYZ" : `${s.packetCount}축`,
        sub: s.sampleCount ? `N=${s.sampleCount}` : "",
        partial: !s.complete,
      }));
    return (d.packets || []).map((p: PacketBrief) => ({
      key: String(p.id),
      ids: [p.id],
      at: p.receivedAt,
      text: kind === "ULTRASONIC" ? `tick ${p.tick || "-"}` : p.axis || "-",
      sub: kind === "ULTRASONIC" ? `#${p.id}` : p.sampleCount ? `N=${p.sampleCount}` : "",
    }));
  }, [sets.data, kind]);

  // 새로 조회하면 첫 패킷(최신)부터
  useEffect(() => {
    setIndex(0);
    setGoText("1");
    setResult(null);
    setUltra([]);
    setChecked(new Set());
  }, [sets.data]);

  const current = items[index] || null;
  const optsRef = useRef(opts);
  optsRef.current = opts;

  const compute = useCallback(
    (ids: number[]) =>
      run(async () => {
        if (kind === "ULTRASONIC") {
          if (ids.length > MAX_OVERLAY) throw new Error(`겹쳐 그리기는 최대 ${MAX_OVERLAY}개입니다.`);
          const res = await api.post<{ items: UltrasonicItem[] }>("/api/analysis/ultrasonic", { packetIds: ids });
          setUltra(res.items);
        } else {
          const options = buildOptions(defaults.data, kind, optsRef.current);
          setResult(await api.post<VibrationResult>("/api/analysis/vibration", { packetIds: ids, options }));
        }
      }),
    [run, kind, defaults.data],
  );

  // 패킷을 옮기면 바로 계산
  useEffect(() => {
    if (current) void compute(current.ids);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [current?.key]);

  // 서랍 설정을 바꾸면 0.35초 뒤 지금 패킷을 다시 계산(기존: 바꾸는 즉시 다시 그림)
  const firstOpts = useRef(true);
  useEffect(() => {
    if (firstOpts.current) {
      firstOpts.current = false;
      return;
    }
    if (!current || kind === "ULTRASONIC") return;
    const t = window.setTimeout(() => void compute(current.ids), 350);
    return () => window.clearTimeout(t);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [opts]);

  const move = useCallback(
    (to: number) => {
      if (!items.length) return;
      const next = Math.max(0, Math.min(items.length - 1, to));
      setIndex(next);
      setGoText(String(next + 1));
    },
    [items.length],
  );

  // PageUp/PageDown: 이전·다음 패킷(방향키는 그래프 고정 커서 이동이 쓴다)
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === "INPUT" || tag === "SELECT" || tag === "TEXTAREA") return;
      if (e.key === "PageUp") {
        e.preventDefault();
        move(index - 1);
      } else if (e.key === "PageDown") {
        e.preventDefault();
        move(index + 1);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [index, move]);

  const pickKind = (k: Kind) => {
    setKind(k);
    setResult(null);
    setUltra([]);
    const p = new URLSearchParams(params);
    p.delete("mac");
    p.delete("tab");
    p.set("kind", k);
    setParams(p, { replace: true });
  };

  const register = (name: string) => (c: GraphChart | null) => setCharts((cur) => (cur[name] === c ? cur : { ...cur, [name]: c }));

  // ---- 그래프 시리즈
  const rawSeries: SeriesSpec[] = useMemo(
    () => Object.entries(result?.series || {}).map(([axis, s]) => ({ label: axis, points: toPoints(s.t, s.y) })),
    [result],
  );
  const fftSeries: SeriesSpec[] = useMemo(() => {
    const out: SeriesSpec[] = Object.entries(result?.fft || {}).map(([axis, s]) => ({ label: axis, points: toPoints(s.f, s.y) }));
    if (result?.gn?.ok) out.push({ label: "XYZ 합성 gN", points: toPoints(result.gn.f, result.gn.y), color: "#7f7f7f" });
    if (result?.srss?.ok && result.srss.f && result.srss.y && result.srss.f.length === result.srss.y.length) {
      out.push({ label: "SRSS", points: toPoints(result.srss.f, result.srss.y), color: "#d62728", dashed: true });
    }
    return out;
  }, [result]);
  const ultraLabel = (it: UltrasonicItem) => fmtTime(it.receivedAt).slice(5) + (ultra.length > 1 ? ` #${it.packetId}` : "");
  const magSeries: SeriesSpec[] = ultra.map((it, i) => ({ label: ultraLabel(it), points: toPoints(it.freqKhz, it.magnitude), color: SERIES_COLORS[i % SERIES_COLORS.length] }));
  const dbSeries: SeriesSpec[] = ultra.map((it, i) => ({ label: ultraLabel(it), points: toPoints(it.freqKhz, it.dbSpl), color: SERIES_COLORS[i % SERIES_COLORS.length] }));

  const statusText = !query.mac
    ? "MAC을 고르고 조회하세요."
    : sets.loading
      ? "불러오는 중…"
      : sets.data
        ? `${items.length}${kind === "ADXL" ? "세트" : "개"} 열림 · ${query.mode === "recent" ? `최근 ${query.limit}${kind === "ADXL" ? "세트" : "개"}까지` : "기간 조회"} · 1번이 최신`
        : `${query.mode === "recent" ? `최근 ${query.limit}${kind === "ADXL" ? "세트" : "개"}까지` : "기간 안의 것"}를 엽니다.`;

  const stageClass = drawer.mode === "pin" ? `studio pinned${drawer.collapsed ? " collapsed" : ""}` : "studio";

  return (
    <div className={stageClass}>
      {/* ---------------- 설정 서랍 ---------------- */}
      <aside className={`studio-settings${drawer.open ? "" : " hidden-drawer"}`}>
        <div className="drawer-tools">
          {drawer.collapsed ? (
            <IconBtn icon={Icon.expand} title="서랍 펴기" onClick={drawer.expand} />
          ) : (
            <>
              <IconBtn icon={Icon.menu} title="메뉴로 두기(그래프 위에 띄움)" active={drawer.mode === "menu"} onClick={drawer.menu} />
              <IconBtn icon={Icon.pin} title="왼쪽에 고정" active={drawer.mode === "pin"} onClick={drawer.pin} />
              <span className="grow" />
              <IconBtn icon={Icon.close} title={drawer.mode === "pin" ? "접기" : "닫기"} onClick={drawer.close} />
            </>
          )}
        </div>
        {!drawer.collapsed && (
          <>
            <div className="drawer-tabs">
              <button type="button" className={drawerTab === "settings" ? "active" : ""} onClick={() => setDrawerTab("settings")}>
                설정
              </button>
              <button type="button" className={drawerTab === "list" ? "active" : ""} onClick={() => setDrawerTab("list")}>
                목록 {items.length ? `(${items.length})` : ""}
              </button>
            </div>
            {drawerTab === "settings" ? (
              <SettingsPane kind={kind} opts={opts} setOpts={setOpts} defaults={defaults.data} onReset={() => setOpts(optsFromDefaults(defaults.data, kind))} />
            ) : (
              <ListPane
                kind={kind}
                items={items}
                index={index}
                onPick={move}
                checked={checked}
                setChecked={setChecked}
                busy={busy}
                onOverlay={() => void compute([...checked])}
              />
            )}
          </>
        )}
      </aside>

      {/* ---------------- 그래프 무대 ---------------- */}
      <section className="studio-stage">
        <div className="stage-bar">
          <IconBtn
            icon={Icon.drawer}
            title={drawer.mode === "pin" ? (drawer.collapsed ? "설정 서랍 펴기" : "설정 서랍 접기") : drawer.open ? "설정 서랍 닫기" : "설정 서랍 열기"}
            active={drawer.mode === "pin" ? !drawer.collapsed : drawer.open}
            onClick={drawer.toggle}
          />
          <div className="segmented">
            {(["PIEZO", "ADXL", "ULTRASONIC"] as Kind[]).map((k) => (
              <button key={k} type="button" className={kind === k ? "active" : ""} onClick={() => pickKind(k)}>
                {KIND_LABEL[k]}
              </button>
            ))}
          </div>
          <label className="field">
            <span>MAC</span>
            <select value={query.mac} onChange={(e) => setQuery({ ...query, mac: e.target.value })}>
              <option value="">{macs.length ? "센서를 고르세요" : `${KIND_LABEL[kind]} 센서 없음`}</option>
              {macs.map((d) => (
                <option key={d.mac} value={d.mac}>
                  {deviceLabel(d.displayName, d.mac)}
                </option>
              ))}
            </select>
          </label>
          <label className="field">
            <span>조회</span>
            <select value={query.mode} onChange={(e) => setQuery({ ...query, mode: e.target.value as Query["mode"] })}>
              <option value="recent">최근</option>
              <option value="range">기간</option>
            </select>
          </label>
          <label className="field">
            <span>개수</span>
            <input className="w-num" value={query.limit} inputMode="numeric" onChange={(e) => setQuery({ ...query, limit: e.target.value })} />
          </label>
          {query.mode === "range" && (
            <>
              <label className="field">
                <span>시작</span>
                <input type="datetime-local" value={query.start} onChange={(e) => setQuery({ ...query, start: e.target.value })} />
              </label>
              <label className="field">
                <span>끝</span>
                <input type="datetime-local" value={query.end} onChange={(e) => setQuery({ ...query, end: e.target.value })} />
              </label>
            </>
          )}
          <button type="button" disabled={!query.mac} onClick={() => setTick((t) => t + 1)}>
            조회
          </button>
          <span className="muted small">{statusText}</span>
        </div>

        <div className="nav-row">
          <div className="packet-bar">
            <button type="button" className="ghost" disabled={!items.length || index <= 0 || busy} onClick={() => move(index - 1)} title="PageUp">
              ◀ 이전 패킷
            </button>
            <strong className="packet-label">
              {items.length ? index + 1 : "-"} / {items.length || "-"}
            </strong>
            <button type="button" className="ghost" disabled={!items.length || index >= items.length - 1 || busy} onClick={() => move(index + 1)} title="PageDown">
              다음 패킷 ▶
            </button>
            <label className="inline">
              번호
              <input
                className="w-num"
                value={goText}
                inputMode="numeric"
                onChange={(e) => setGoText(e.target.value)}
                onKeyDown={(e) => e.key === "Enter" && move(Number(goText) - 1)}
              />
            </label>
            <button type="button" className="ghost" disabled={!items.length} onClick={() => move(Number(goText) - 1)}>
              번호 이동
            </button>
            {current && (
              <span className="muted small">
                {fmtTime(current.at)} · {current.text}
                {current.sub ? ` · ${current.sub}` : ""}
                {current.partial ? " · 일부 축만 수신" : ""}
                {busy ? " · 계산 중…" : ""}
              </span>
            )}
          </div>
        </div>
        <AxisBar charts={charts} />

        <ErrorBox error={sets.error || defaults.error} onRetry={sets.error ? sets.reload : defaults.reload} />

        {kind !== "ULTRASONIC" ? (
          result ? (
            <>
              <div className="packet-info">
                {result.srss?.text && <span className="info-chip">{result.srss.text}</span>}
                {result.srss_limit && (
                  <span className="info-chip">
                    한계값 {result.srss_limit.value} mm/s{result.srss_limit.ok ? " (센서별)" : " (기본)"}
                  </span>
                )}
                {result.window_correction && <span className="info-chip">{result.window_correction}</span>}
                <span className="info-line">{result.info}</span>
              </div>
              <div className="studio-charts">
                <GraphCard title="RAW" series={rawSeries} xLabel={xText(result.x_label)} yLabel={yText(result.y_label)} height={chartH} onChart={register("RAW")} />
                <GraphCard
                  title={result.psd?.on ? "PSD (Welch)" : "FFT"}
                  series={fftSeries}
                  xLabel={xText(result.fft_x_label)}
                  yLabel={yText(result.fft_label)}
                  logX={opts.logX}
                  logY={opts.logY}
                  height={chartH}
                  onChart={register(result.psd?.on ? "PSD" : "FFT")}
                />
              </div>
            </>
          ) : (
            <div className="stage-empty">
              <Empty>{busy ? "계산 중…" : query.mac ? "조회하면 가장 최근 패킷부터 RAW·FFT를 그립니다." : "위에서 MAC을 고르고 조회하세요."}</Empty>
            </div>
          )
        ) : ultra.length ? (
          <>
            <div className="packet-info">
              {ultra.length === 1 ? <span className="info-line">{ultra[0].info}</span> : <span className="info-chip">{ultra.length}개 겹쳐 그림</span>}
            </div>
            <div className="studio-charts">
              <GraphCard title="FFT 크기 M (센서 원본)" series={magSeries} xLabel="주파수 (kHz)" yLabel="M" height={chartH} onChart={register("M")} />
              <GraphCard
                title="추정 dB SPL"
                series={dbSeries}
                xLabel="주파수 (kHz)"
                yLabel={ultra[0].dbLabel}
                height={chartH}
                onChart={register("dB")}
                footer={ultra[0].dbFormula}
              />
            </div>
          </>
        ) : (
          <div className="stage-empty">
            <Empty>
              {busy
                ? "계산 중…"
                : query.mac
                  ? "조회하면 가장 최근 패킷부터 그립니다. 여러 개를 겹쳐 보려면 서랍 '목록'에서 체크하세요."
                  : "위에서 MAC을 고르고 조회하세요."}
            </Empty>
          </div>
        )}
      </section>
    </div>
  );
}

// ---------------------------------------------------------------- 서랍: 설정
function SettingsPane({
  kind,
  opts,
  setOpts,
  defaults,
  onReset,
}: {
  kind: Kind;
  opts: VibOpts;
  setOpts: (o: VibOpts) => void;
  defaults: Defaults | null;
  onReset: () => void;
}) {
  if (kind === "ULTRASONIC") {
    return (
      <div className="drawer-page">
        <h3>초음파 설정</h3>
        <p className="hint">
          초음파 H는 센서가 보낸 320점 스펙트럼(FFT 크기 M)과 추정 dB SPL만 표시합니다. RAW·FFT·PSD 설정은 쓰지 않습니다. dB 보정 값은 설정 &gt; 초음파 dB 보정에서
          바꿉니다.
        </p>
      </div>
    );
  }
  const piezo = kind === "PIEZO";
  const set = <K extends keyof VibOpts>(k: K, v: VibOpts[K]) => setOpts({ ...opts, [k]: v });
  const rawUnits = piezo
    ? [
        ["자동 (g/mg/µg)", "자동 가속도 (g/mg/µg)"],
        ["Count", "ADC (Count)"],
        ["mV", "전압 (mV)"],
        ["g", "가속도 (g)"],
        ["mg", "가속도 (mg)"],
        ["µg", "가속도 (µg)"],
      ]
    : [
        ["자동 (g/mg/µg)", "자동 가속도 (g/mg/µg)"],
        ["Count", "ADC (Count)"],
        ["g", "가속도 (g)"],
        ["mg", "가속도 (mg)"],
        ["µg", "가속도 (µg)"],
      ];
  const fftUnits = piezo
    ? [
        ["자동 (g RMS)", "자동 가속도 (g RMS)"],
        ["Count Peak", "ADC (Count Peak)"],
        ["mV Peak", "전압 (mV Peak)"],
        ["g Peak", "가속도 (g Peak)"],
        ["g RMS", "가속도 (g RMS)"],
        ["mm/s RMS", "속도 (mm/s RMS)"],
      ]
    : [
        ["자동 (g RMS)", "자동 가속도 (g RMS)"],
        ["Count Peak", "ADC (Count Peak)"],
        ["g Peak", "가속도 (g Peak)"],
        ["g RMS", "가속도 (g RMS)"],
        ["mm/s RMS", "속도 (mm/s RMS)"],
      ];
  const windows = defaults?.options.windows || ["Blackman", "Hann", "Hamming", "Rectangular"];
  const corrections = defaults?.options.windowCorrections || ["보정 없음", "진폭 보정", "에너지 보정"];
  const segments = defaults?.options.psdSegments || ["전체", "8192", "4096", "2048", "1024", "512", "256", "128"];

  const filterRow = (label: string, key: "hpf" | "lpf" | "notch") => (
    <div className="filter-row">
      <b>{label}</b>
      <label className="check">
        <input type="checkbox" checked={opts[key].raw} onChange={(e) => set(key, { ...opts[key], raw: e.target.checked })} />
        <span>RAW</span>
      </label>
      <label className="check">
        <input type="checkbox" checked={opts[key].fft} onChange={(e) => set(key, { ...opts[key], fft: e.target.checked })} />
        <span>FFT</span>
      </label>
      <input className="w-num" value={opts[key].freq} inputMode="decimal" onChange={(e) => set(key, { ...opts[key], freq: e.target.value })} />
      <small>Hz</small>
    </div>
  );

  return (
    <div className="drawer-page">
      <div className="row center" style={{ justifyContent: "space-between" }}>
        <h3>{piezo ? "PIEZO 설정" : "MEMS 설정"}</h3>
        <button type="button" className="link small" onClick={onReset} title="서버 기본값으로">
          기본값
        </button>
      </div>
      <p className="hint">값을 바꾸면 지금 패킷을 바로 다시 계산합니다(저장하지 않음).</p>

      {!piezo && (
        <fieldset>
          <legend>표시</legend>
          <div className="checks">
            {(["X", "Y", "Z", "gN", "SRSS"] as const).map((a) => (
              <label key={a} className="check">
                <input type="checkbox" checked={opts.axes[a]} onChange={(e) => set("axes", { ...opts.axes, [a]: e.target.checked })} />
                <span>{a}</span>
              </label>
            ))}
          </div>
        </fieldset>
      )}

      <fieldset>
        <legend>단위</legend>
        <label className="field">
          <span>RAW 단위</span>
          <select value={opts.raw_unit} onChange={(e) => set("raw_unit", e.target.value)}>
            {rawUnits.map(([v, t]) => (
              <option key={v} value={v}>
                {t}
              </option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>FFT 단위</span>
          <select value={opts.fft_unit} onChange={(e) => set("fft_unit", e.target.value)}>
            {fftUnits.map(([v, t]) => (
              <option key={v} value={v}>
                {t}
              </option>
            ))}
          </select>
        </label>
        {piezo && (
          <div className="pair three">
            <label className="field">
              <span>Vmax (V)</span>
              <input value={opts.vmax} onChange={(e) => set("vmax", e.target.value)} />
            </label>
            <label className="field">
              <span>Amax</span>
              <input value={opts.amax} onChange={(e) => set("amax", e.target.value)} />
            </label>
            <label className="field">
              <span>감도 mV/g</span>
              <input value={opts.sensitivity} onChange={(e) => set("sensitivity", e.target.value)} />
            </label>
          </div>
        )}
      </fieldset>

      <fieldset>
        <legend>FFT 창</legend>
        <div className="pair">
          <label className="field">
            <span>Window</span>
            <select value={opts.window} onChange={(e) => set("window", e.target.value)}>
              {windows.map((w) => (
                <option key={w}>{w}</option>
              ))}
            </select>
          </label>
          <label className="field">
            <span>Window N</span>
            <select value={opts.window_n} onChange={(e) => set("window_n", e.target.value)}>
              {["전체", "1024", "2048", "4096", "8192"].map((n) => (
                <option key={n}>{n}</option>
              ))}
            </select>
          </label>
        </div>
        <div className="pair">
          <label className="field">
            <span>Window 보정</span>
            <select value={opts.window_correction} onChange={(e) => set("window_correction", e.target.value)}>
              {corrections.map((w) => (
                <option key={w}>{w}</option>
              ))}
            </select>
          </label>
          {!piezo && (
            <label className="field">
              <span>Kaiser β</span>
              <input value={opts.beta} disabled={opts.window !== "Kaiser"} onChange={(e) => set("beta", e.target.value)} />
            </label>
          )}
        </div>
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
            <input type="checkbox" checked={opts.logX} onChange={(e) => set("logX", e.target.checked)} />
            <span>FFT X 로그</span>
          </label>
          <label className="check">
            <input type="checkbox" checked={opts.logY} onChange={(e) => set("logY", e.target.checked)} />
            <span>FFT Y 로그</span>
          </label>
          <label className="check">
            <input type="checkbox" checked={opts.psd} onChange={(e) => set("psd", e.target.checked)} />
            <span>PSD (Welch)</span>
          </label>
        </div>
        <div className="pair">
          <label className="field">
            <span>PSD 구간 N</span>
            <select value={opts.psdSegment} disabled={!opts.psd} onChange={(e) => set("psdSegment", e.target.value)}>
              {segments.map((s) => (
                <option key={s}>{s}</option>
              ))}
            </select>
          </label>
          <label className="field">
            <span>Overlap (%)</span>
            <select value={opts.psdOverlap} disabled={!opts.psd} onChange={(e) => set("psdOverlap", e.target.value)}>
              {["0", "25", "50", "75"].map((s) => (
                <option key={s}>{s}</option>
              ))}
            </select>
          </label>
        </div>
        <label className="field">
          <span>PSD 평균 목표 구간</span>
          <input value={opts.psdTarget} disabled={!opts.psd} inputMode="numeric" onChange={(e) => set("psdTarget", e.target.value)} />
        </label>
        <p className="field-note">켜면 FFT 그래프 자리에 PSD 밀도(단위²/Hz)를 그립니다. 예: N=8192, 구간=512, Overlap=50% → 31구간 중 목표 30구간 사용.</p>
      </fieldset>
    </div>
  );
}

// ---------------------------------------------------------------- 서랍: 목록
function ListPane({
  kind,
  items,
  index,
  onPick,
  checked,
  setChecked,
  busy,
  onOverlay,
}: {
  kind: Kind;
  items: Item[];
  index: number;
  onPick: (i: number) => void;
  checked: Set<number>;
  setChecked: (s: Set<number>) => void;
  busy: boolean;
  onOverlay: () => void;
}) {
  const ultra = kind === "ULTRASONIC";
  if (!items.length) return <Empty>조회하면 여기에 패킷 목록이 나옵니다.</Empty>;
  return (
    <div className="drawer-page list">
      {ultra && (
        <div className="row center" style={{ justifyContent: "space-between" }}>
          <span className="muted small">
            {checked.size}개 체크 (최대 {MAX_OVERLAY})
          </span>
          <span className="row center" style={{ gap: 4 }}>
            <button type="button" className="ghost small" disabled={!checked.size} onClick={() => setChecked(new Set())}>
              해제
            </button>
            <button type="button" className="small" disabled={busy || !checked.size || checked.size > MAX_OVERLAY} onClick={onOverlay}>
              겹쳐 그리기
            </button>
          </span>
        </div>
      )}
      <div className="table-wrap">
        <table className="data">
          <thead>
            <tr>
              {ultra && <th />}
              <th className="num">#</th>
              <th>수신 시각</th>
              <th>{kind === "ADXL" ? "축" : ultra ? "tick" : "축"}</th>
            </tr>
          </thead>
          <tbody>
            {items.map((it, i) => (
              <tr key={it.key} className={`click${i === index ? " sel" : ""}`} onClick={() => onPick(i)} title={it.partial ? "X/Y/Z 중 일부만 수신된 세트" : ""}>
                {ultra && (
                  <td onClick={(e) => e.stopPropagation()}>
                    <input
                      type="checkbox"
                      checked={checked.has(it.ids[0])}
                      onChange={(e) => {
                        const next = new Set(checked);
                        if (e.target.checked) next.add(it.ids[0]);
                        else next.delete(it.ids[0]);
                        setChecked(next);
                      }}
                    />
                  </td>
                )}
                <td className="num">{i + 1}</td>
                <td>{fmtTime(it.at).slice(5)}</td>
                <td>{it.text}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}
