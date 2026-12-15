/**
 * 데이터 분석. 저장된 패킷을 골라 compute-ai에 packetIds만 넘겨 계산한다(Spring이 MAC 권한 검증).
 * - 진동: ADXL은 X/Y/Z 세트 1개, PIEZO는 패킷 1개 → RAW·FFT(또는 PSD)·SRSS
 * - 초음파: 패킷 여러 개(최대 20개 겹쳐 그리기) → FFT 크기 M · 추정 dB SPL
 */
import { useEffect, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { api, qs } from "../api/client";
import type { AdxlSet, PacketBrief, SetsResponse, UltrasonicItem, VibrationResult } from "../api/types";
import { AxisBar, GraphCard } from "../components/Graph";
import { Empty, ErrorBox, Tabs, useAction, useLoad } from "../components/ui";
import { deviceLabel, fmtTime, today } from "../lib/format";
import { isUltra, sensorKind, useDevices } from "../lib/devices";
import { SERIES_COLORS, toPoints, xText, yText, type GraphChart, type SeriesSpec } from "../lib/graph";

type Tab = "vibration" | "ultrasonic";

const MAX_OVERLAY = 20;

interface Defaults {
  analysis: Record<string, unknown> & { piezo: Record<string, unknown>; adxl: Record<string, unknown>; psd: Record<string, unknown> };
  options: { windows: string[]; windowCorrections: string[]; psdSegments: string[] };
}

export default function AnalysisPage() {
  const [params, setParams] = useSearchParams();
  const { devices } = useDevices();
  const initialMac = params.get("mac") || "";
  const initialDev = devices.find((d) => d.mac === initialMac);
  const [tab, setTab] = useState<Tab>(params.get("tab") === "ultrasonic" ? "ultrasonic" : "vibration");

  useEffect(() => {
    if (initialDev) setTab(isUltra(sensorKind(initialDev)) ? "ultrasonic" : "vibration");
  }, [initialDev]);

  const list = devices.filter((d) => (tab === "ultrasonic" ? isUltra(sensorKind(d)) : !isUltra(sensorKind(d)) && sensorKind(d)));

  return (
    <div className="page">
      <div className="page-head">
        <h1>데이터 분석</h1>
        <Tabs<Tab>
          value={tab}
          onChange={(t) => {
            setTab(t);
            setParams({ tab: t });
          }}
          tabs={[
            { id: "vibration", label: "진동 (MEMS · PIEZO)" },
            { id: "ultrasonic", label: "초음파" },
          ]}
        />
      </div>
      {tab === "vibration" ? (
        <VibrationTab devices={list} initialMac={initialMac} />
      ) : (
        <UltrasonicTab devices={list} initialMac={initialMac} />
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 조회 조건
interface Query {
  mac: string;
  start: string;
  end: string;
  limit: number;
}

function QueryBar({
  devices,
  query,
  onChange,
  onSearch,
}: {
  devices: { mac: string; displayName: string; lastSensor: string }[];
  query: Query;
  onChange: (q: Query) => void;
  onSearch: () => void;
}) {
  return (
    <div className="row">
      <label className="field grow">
        <span>센서</span>
        <select value={query.mac} onChange={(e) => onChange({ ...query, mac: e.target.value })}>
          <option value="">센서를 고르세요</option>
          {devices.map((d) => (
            <option key={d.mac} value={d.mac}>
              {deviceLabel(d.displayName, d.mac)} · {d.lastSensor || "-"}
            </option>
          ))}
        </select>
      </label>
      <label className="field">
        <span>시작일</span>
        <input type="date" value={query.start} onChange={(e) => onChange({ ...query, start: e.target.value })} />
      </label>
      <label className="field">
        <span>종료일</span>
        <input type="date" value={query.end} onChange={(e) => onChange({ ...query, end: e.target.value })} />
      </label>
      <label className="field">
        <span>최대</span>
        <select value={query.limit} onChange={(e) => onChange({ ...query, limit: Number(e.target.value) })}>
          {[50, 100, 200, 500].map((n) => (
            <option key={n} value={n}>
              {n}
            </option>
          ))}
        </select>
      </label>
      <button type="button" disabled={!query.mac} onClick={onSearch}>
        조회
      </button>
    </div>
  );
}

function useSets(query: Query, sensorType: string, tick: number) {
  return useLoad(
    (signal) =>
      query.mac
        ? api.get<SetsResponse>(
            `/api/analysis/sets${qs({ mac: query.mac, sensorType, start: query.start, end: query.end, limit: query.limit })}`,
            { signal },
          )
        : Promise.resolve(null),
    [query.mac, sensorType, tick],
  );
}

// ---------------------------------------------------------------- 진동
function VibrationTab({ devices, initialMac }: { devices: { mac: string; displayName: string; lastSensor: string }[]; initialMac: string }) {
  const defaults = useLoad((signal) => api.get<Defaults>("/api/analysis/defaults", { signal }), []);
  const [query, setQuery] = useState<Query>({ mac: "", start: today(-7), end: today(), limit: 100 });
  const [tick, setTick] = useState(0);
  const device = devices.find((d) => d.mac === query.mac);
  const sensorType = (device?.lastSensor || "ADXL").toUpperCase() === "PIEZO" ? "PIEZO" : "ADXL";
  const sets = useSets(query, sensorType, tick);
  const [picked, setPicked] = useState<number[] | null>(null);
  const [result, setResult] = useState<VibrationResult | null>(null);
  const [opts, setOpts] = useState({
    raw_unit: "자동 (g/mg/µg)",
    fft_unit: "자동 (g RMS)",
    window: "Blackman",
    window_correction: "진폭 보정",
    hpf: false,
    hpfHz: "10",
    lpf: false,
    lpfHz: "1000",
    psd: false,
    psdSegment: "전체",
    logX: false,
    logY: false,
  });
  const [charts, setCharts] = useState<Record<string, GraphChart | null>>({});
  const { busy, run } = useAction();

  useEffect(() => {
    if (!query.mac && initialMac && devices.some((d) => d.mac === initialMac)) setQuery((q) => ({ ...q, mac: initialMac }));
  }, [initialMac, devices, query.mac]);

  const compute = (ids: number[]) =>
    run(async () => {
      setPicked(ids);
      const base = defaults.data?.analysis;
      const key = sensorType === "PIEZO" ? "piezo" : "adxl";
      const block = { ...((base?.[key] as Record<string, unknown>) || {}) };
      const filters = JSON.parse(JSON.stringify(block.filters || {})) as Record<string, Record<string, unknown>>;
      filters.HPF = { ...(filters.HPF || {}), raw: opts.hpf, fft: opts.hpf, freq: Number(opts.hpfHz) };
      filters.LPF = { ...(filters.LPF || {}), raw: opts.lpf, fft: opts.lpf, freq: Number(opts.lpfHz), auto: false };
      const options = {
        ...(base || {}),
        fft_log_x: opts.logX,
        fft_log_y: opts.logY,
        psd: { ...((base?.psd as Record<string, unknown>) || {}), on: opts.psd, segment: opts.psdSegment },
        [key]: {
          ...block,
          raw_unit: opts.raw_unit,
          fft_unit: opts.fft_unit,
          window: opts.window,
          window_correction: opts.window_correction,
          filters,
        },
      };
      setResult(await api.post<VibrationResult>("/api/analysis/vibration", { packetIds: ids, options }));
    });

  const rawSeries: SeriesSpec[] = useMemo(
    () => Object.entries(result?.series || {}).map(([axis, s]) => ({ label: axis, points: toPoints(s.t, s.y) })),
    [result],
  );
  const fftSeries: SeriesSpec[] = useMemo(() => {
    const out: SeriesSpec[] = Object.entries(result?.fft || {}).map(([axis, s]) => ({ label: axis, points: toPoints(s.f, s.y) }));
    if (result?.gn?.ok) out.push({ label: "XYZ 합성", points: toPoints(result.gn.f, result.gn.y), color: "#7f7f7f" });
    if (result?.srss?.ok && result.srss.f && result.srss.y && result.srss.f.length === result.srss.y.length) {
      out.push({ label: "SRSS", points: toPoints(result.srss.f, result.srss.y), color: "#d62728", dashed: true });
    }
    return out;
  }, [result]);

  const rawUnits = sensorType === "PIEZO" ? ["자동 (g/mg/µg)", "Count", "mV", "g", "mg", "µg"] : ["자동 (g/mg/µg)", "Count", "g", "mg", "µg"];
  const fftUnits =
    sensorType === "PIEZO"
      ? ["자동 (g RMS)", "Count Peak", "mV Peak", "g Peak", "g RMS", "mm/s RMS"]
      : ["자동 (g RMS)", "Count Peak", "g Peak", "g RMS", "mm/s RMS"];
  const windows = defaults.data?.options.windows || ["Blackman", "Hann", "Hamming", "Rectangular"];
  const corrections = defaults.data?.options.windowCorrections || ["진폭 보정"];
  const segments = defaults.data?.options.psdSegments || ["전체"];
  const register = (name: string) => (c: GraphChart | null) => setCharts((cur) => (cur[name] === c ? cur : { ...cur, [name]: c }));
  const limit = result?.srss_limit;

  return (
    <>
      <section className="card">
        <QueryBar devices={devices} query={query} onChange={setQuery} onSearch={() => setTick((t) => t + 1)} />
        <details style={{ marginTop: 8 }}>
          <summary>계산 옵션</summary>
          <div className="form-grid" style={{ marginTop: 8 }}>
            <label className="field">
              <span>RAW 단위</span>
              <select value={opts.raw_unit} onChange={(e) => setOpts({ ...opts, raw_unit: e.target.value })}>
                {rawUnits.map((u) => (
                  <option key={u}>{u}</option>
                ))}
              </select>
            </label>
            <label className="field">
              <span>FFT 단위</span>
              <select value={opts.fft_unit} onChange={(e) => setOpts({ ...opts, fft_unit: e.target.value })}>
                {fftUnits.map((u) => (
                  <option key={u}>{u}</option>
                ))}
              </select>
            </label>
            <label className="field">
              <span>Window</span>
              <select value={opts.window} onChange={(e) => setOpts({ ...opts, window: e.target.value })}>
                {windows.map((w) => (
                  <option key={w}>{w}</option>
                ))}
              </select>
            </label>
            <label className="field">
              <span>Window 보정</span>
              <select value={opts.window_correction} onChange={(e) => setOpts({ ...opts, window_correction: e.target.value })}>
                {corrections.map((w) => (
                  <option key={w}>{w}</option>
                ))}
              </select>
            </label>
            <label className="field">
              <span>
                <label className="check">
                  <input type="checkbox" checked={opts.hpf} onChange={(e) => setOpts({ ...opts, hpf: e.target.checked })} /> HPF (Hz)
                </label>
              </span>
              <input value={opts.hpfHz} disabled={!opts.hpf} onChange={(e) => setOpts({ ...opts, hpfHz: e.target.value })} />
            </label>
            <label className="field">
              <span>
                <label className="check">
                  <input type="checkbox" checked={opts.lpf} onChange={(e) => setOpts({ ...opts, lpf: e.target.checked })} /> LPF (Hz)
                </label>
              </span>
              <input value={opts.lpfHz} disabled={!opts.lpf} onChange={(e) => setOpts({ ...opts, lpfHz: e.target.value })} />
            </label>
            <label className="check">
              <input type="checkbox" checked={opts.psd} onChange={(e) => setOpts({ ...opts, psd: e.target.checked })} /> PSD(Welch)
            </label>
            <label className="field">
              <span>PSD 세그먼트</span>
              <select value={opts.psdSegment} disabled={!opts.psd} onChange={(e) => setOpts({ ...opts, psdSegment: e.target.value })}>
                {segments.map((s) => (
                  <option key={s}>{s}</option>
                ))}
              </select>
            </label>
            <label className="check">
              <input type="checkbox" checked={opts.logX} onChange={(e) => setOpts({ ...opts, logX: e.target.checked })} /> FFT X 로그
            </label>
            <label className="check">
              <input type="checkbox" checked={opts.logY} onChange={(e) => setOpts({ ...opts, logY: e.target.checked })} /> FFT Y 로그
            </label>
            <button type="button" disabled={!picked || busy} onClick={() => picked && void compute(picked)}>
              옵션으로 다시 계산
            </button>
          </div>
        </details>
      </section>
      <ErrorBox error={sets.error} onRetry={sets.reload} />
      <div className="split">
        <section className="card">
          <header className="card-head">
            <h2>{sensorType === "ADXL" ? "수신 세트 (X/Y/Z)" : "수신 패킷"}</h2>
            <span className="muted small">눌러서 계산</span>
          </header>
          <SetList data={sets.data} picked={picked} onPick={(ids) => void compute(ids)} busy={busy} loading={sets.loading && !!query.mac} />
        </section>
        <div className="page" style={{ minWidth: 0 }}>
          {result ? (
            <>
              <div className="row center">
                {result.srss?.text && <span className="chip">{result.srss.text}</span>}
                {limit && <span className="chip">평가 기준 {limit.value} mm/s{limit.ok ? " (센서별)" : " (기본)"}</span>}
                <span className="info-line">{result.info}</span>
              </div>
              <GraphCard title="RAW" series={rawSeries} xLabel={xText(result.x_label)} yLabel={yText(result.y_label)} height={300} onChart={register("RAW")} />
              <GraphCard
                title={result.psd?.on ? "PSD (Welch)" : "FFT"}
                series={fftSeries}
                xLabel={xText(result.fft_x_label)}
                yLabel={yText(result.fft_label)}
                logX={opts.logX}
                logY={opts.logY}
                height={300}
                onChart={register(result.psd?.on ? "PSD" : "FFT")}
              />
              <AxisBar charts={charts} />
            </>
          ) : (
            <section className="card">
              <Empty>{busy ? "계산 중…" : "왼쪽 목록에서 세트(또는 패킷)를 고르면 RAW·FFT를 계산합니다."}</Empty>
            </section>
          )}
        </div>
      </div>
    </>
  );
}

function SetList({
  data,
  picked,
  onPick,
  busy,
  loading,
}: {
  data: SetsResponse | null;
  picked: number[] | null;
  onPick: (ids: number[]) => void;
  busy: boolean;
  loading: boolean;
}) {
  if (loading) return <Empty>불러오는 중…</Empty>;
  if (!data) return <Empty>센서를 고르고 조회하세요.</Empty>;
  const key = (ids: number[]) => ids.join(",");
  const pickedKey = picked ? key(picked) : "";
  if (data.sets) {
    if (!data.sets.length) return <Empty>기간 안에 수신 세트가 없습니다.</Empty>;
    return (
      <div className="table-wrap" style={{ maxHeight: 640 }}>
        <table className="data">
          <thead>
            <tr>
              <th>수신 시각</th>
              <th>축</th>
              <th className="num">N</th>
            </tr>
          </thead>
          <tbody>
            {data.sets.map((s: AdxlSet) => (
              <tr
                key={s.setKey + s.receivedAt}
                className={`click${pickedKey === key(s.packetIds) ? " sel" : ""}`}
                onClick={() => !busy && onPick(s.packetIds)}
                title={s.complete ? "" : "X/Y/Z 중 일부만 수신된 세트"}
              >
                <td>{fmtTime(s.receivedAt)}</td>
                <td>{s.complete ? "XYZ" : `${s.packetCount}축`}</td>
                <td className="num">{s.sampleCount ?? "-"}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    );
  }
  const packets = data.packets || [];
  if (!packets.length) return <Empty>기간 안에 수신 패킷이 없습니다.</Empty>;
  return (
    <div className="table-wrap" style={{ maxHeight: 640 }}>
      <table className="data">
        <thead>
          <tr>
            <th>수신 시각</th>
            <th>축</th>
            <th className="num">N</th>
          </tr>
        </thead>
        <tbody>
          {packets.map((p: PacketBrief) => (
            <tr key={p.id} className={`click${pickedKey === String(p.id) ? " sel" : ""}`} onClick={() => !busy && onPick([p.id])}>
              <td>{fmtTime(p.receivedAt)}</td>
              <td>{p.axis || "-"}</td>
              <td className="num">{p.sampleCount ?? "-"}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

// ---------------------------------------------------------------- 초음파
function UltrasonicTab({ devices, initialMac }: { devices: { mac: string; displayName: string; lastSensor: string }[]; initialMac: string }) {
  const [query, setQuery] = useState<Query>({ mac: "", start: today(-7), end: today(), limit: 100 });
  const [tick, setTick] = useState(0);
  const sets = useSets(query, "ULTRASONIC", tick);
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [items, setItems] = useState<UltrasonicItem[]>([]);
  const [charts, setCharts] = useState<Record<string, GraphChart | null>>({});
  const { busy, run } = useAction();

  useEffect(() => {
    if (!query.mac && initialMac && devices.some((d) => d.mac === initialMac)) setQuery((q) => ({ ...q, mac: initialMac }));
  }, [initialMac, devices, query.mac]);

  useEffect(() => {
    setSelected(new Set());
    setItems([]);
  }, [query.mac]);

  const packets = sets.data?.packets || [];

  const compute = (ids: number[]) =>
    run(async () => {
      if (!ids.length) throw new Error("패킷을 1개 이상 고르세요.");
      if (ids.length > MAX_OVERLAY) throw new Error(`겹쳐 그리기는 최대 ${MAX_OVERLAY}개입니다.`);
      const res = await api.post<{ items: UltrasonicItem[] }>("/api/analysis/ultrasonic", { packetIds: ids });
      setItems(res.items);
    });

  const label = (it: UltrasonicItem) => fmtTime(it.receivedAt).slice(5) + (items.length > 1 ? ` #${it.packetId}` : "");
  const mag: SeriesSpec[] = items.map((it, i) => ({ label: label(it), points: toPoints(it.freqKhz, it.magnitude), color: SERIES_COLORS[i % SERIES_COLORS.length] }));
  const level: SeriesSpec[] = items.map((it, i) => ({ label: label(it), points: toPoints(it.freqKhz, it.dbSpl), color: SERIES_COLORS[i % SERIES_COLORS.length] }));
  const register = (name: string) => (c: GraphChart | null) => setCharts((cur) => (cur[name] === c ? cur : { ...cur, [name]: c }));

  return (
    <>
      <section className="card">
        <QueryBar devices={devices} query={query} onChange={setQuery} onSearch={() => setTick((t) => t + 1)} />
      </section>
      <ErrorBox error={sets.error} onRetry={sets.reload} />
      <div className="split">
        <section className="card">
          <header className="card-head">
            <h2>수신 패킷</h2>
            <span className="muted small">
              {selected.size}개 선택 (최대 {MAX_OVERLAY})
            </span>
            <span className="card-actions">
              <button type="button" className="small" disabled={busy || !selected.size} onClick={() => void compute([...selected])}>
                겹쳐 그리기
              </button>
            </span>
          </header>
          {!query.mac ? (
            <Empty>센서를 고르고 조회하세요.</Empty>
          ) : !packets.length ? (
            <Empty>{sets.loading ? "불러오는 중…" : "기간 안에 수신 패킷이 없습니다."}</Empty>
          ) : (
            <div className="table-wrap" style={{ maxHeight: 640 }}>
              <table className="data">
                <thead>
                  <tr>
                    <th />
                    <th>수신 시각</th>
                    <th className="num">tick</th>
                  </tr>
                </thead>
                <tbody>
                  {packets.map((p) => (
                    <tr key={p.id} className={`click${selected.has(p.id) ? " sel" : ""}`} onClick={() => void compute([p.id]).then(() => setSelected(new Set([p.id])))}>
                      <td onClick={(e) => e.stopPropagation()}>
                        <input
                          type="checkbox"
                          checked={selected.has(p.id)}
                          onChange={(e) => {
                            const next = new Set(selected);
                            if (e.target.checked) next.add(p.id);
                            else next.delete(p.id);
                            setSelected(next);
                          }}
                        />
                      </td>
                      <td>{fmtTime(p.receivedAt)}</td>
                      <td className="num">{p.tick}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
        <div className="page" style={{ minWidth: 0 }}>
          {items.length ? (
            <>
              {items.length === 1 && <div className="info-line">{items[0].info}</div>}
              <GraphCard title="FFT 크기 M (센서 원본)" series={mag} xLabel="주파수 (kHz)" yLabel="M" height={300} onChart={register("M")} />
              <GraphCard
                title="추정 dB SPL"
                series={level}
                xLabel="주파수 (kHz)"
                yLabel={items[0].dbLabel}
                height={300}
                onChart={register("dB")}
                footer={items[0].dbFormula}
              />
              <AxisBar charts={charts} />
            </>
          ) : (
            <section className="card">
              <Empty>{busy ? "계산 중…" : "패킷을 누르면 바로 그리고, 여러 개를 체크해 겹쳐 그릴 수 있습니다."}</Empty>
            </section>
          )}
        </div>
      </div>
    </>
  );
}
