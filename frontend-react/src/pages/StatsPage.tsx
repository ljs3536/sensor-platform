/**
 * 통합 통계. DB(measurement · ultra_stat)를 Spring이 바로 읽으므로 compute-ai가 멈춰도 열린다.
 * - 진동: ISO 20816-3 구간(양호·주의·경고·위험) SRSS mm/s RMS, 센서별 추이
 * - 초음파: 피크·바닥·돌출 dB, 기준 기간 대비 ΔdB(높은 순), 센서별 추이와 기준 기간 초기화/자동
 */
import { useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { api, qs } from "../api/client";
import type { StatsStatus, UltraSensorStats, UltraStats, VibStats, VibStatsItem, VibZones } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { GraphCard } from "../components/Graph";
import { Empty, ErrorBox, Modal, Tabs, useAction, useLoad, usePolling } from "../components/ui";
import { fmtTime, num, signed } from "../lib/format";
import { parseLocal, type SeriesSpec } from "../lib/graph";

type Tab = "vibration" | "ultrasonic";
type Period = "24h" | "7d" | "30d" | "all";

const PERIODS: { id: Period; label: string }[] = [
  { id: "24h", label: "24시간" },
  { id: "7d", label: "7일" },
  { id: "30d", label: "30일" },
  { id: "all", label: "전체" },
];

export default function StatsPage() {
  const [params, setParams] = useSearchParams();
  const { isAdmin } = useAuth();
  const tab: Tab = params.get("tab") === "ultrasonic" ? "ultrasonic" : "vibration";
  const period = (PERIODS.find((p) => p.id === params.get("period"))?.id || "7d") as Period;
  const focus = params.get("mac") || "";
  const status = useLoad((signal) => api.get<StatsStatus>("/api/stats/status", { signal }), []);
  const { busy, run } = useAction();

  usePolling(async () => status.setData(await api.get<StatsStatus>("/api/stats/status")), status.data?.rebuilding ? 3000 : 30000);

  const set = (next: Record<string, string>) => {
    const p = new URLSearchParams(params);
    Object.entries(next).forEach(([k, v]) => (v ? p.set(k, v) : p.delete(k)));
    setParams(p);
  };

  const st = status.data;
  return (
    <div className="page">
      <div className="page-head">
        <h1>통계</h1>
        <Tabs<Tab>
          value={tab}
          onChange={(t) => set({ tab: t, mac: "" })}
          tabs={[
            { id: "vibration", label: "진동 SRSS" },
            { id: "ultrasonic", label: "초음파 dB · ΔdB" },
          ]}
        />
        <div className="segmented">
          {PERIODS.map((p) => (
            <button key={p.id} type="button" className={period === p.id ? "active" : ""} onClick={() => set({ period: p.id })}>
              {p.label}
            </button>
          ))}
        </div>
        <span className="spacer" />
        {st && (
          <span className="muted small">
            집계 {fmtTime(tab === "vibration" ? st.vibrationUpdatedAt : st.ultrasonicUpdatedAt)}
            {st.rebuilding && <b> · 재집계 중({st.rebuildTarget})</b>}
            {!st.computeAvailable && " · 계산 서버 연결 불가(마지막 집계 결과 표시)"}
          </span>
        )}
        {isAdmin && (
          <button
            type="button"
            className="ghost"
            disabled={busy || !!st?.rebuilding || !st?.computeAvailable}
            onClick={() => {
              if (!window.confirm(`${tab === "vibration" ? "진동" : "초음파"} 통계를 처음부터 다시 집계할까요? 데이터가 많으면 오래 걸립니다.`)) return;
              void run(() => api.post("/api/stats/rebuild", { target: tab }), "재집계를 시작했습니다.").then(status.reload);
            }}
          >
            다시 집계
          </button>
        )}
      </div>
      {tab === "vibration" ? (
        <VibrationStats period={period} focus={focus} onFocus={(mac) => set({ mac })} />
      ) : (
        <UltrasonicStats period={period} focus={focus} onFocus={(mac) => set({ mac })} />
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 진동
function zoneOf(v: number | null | undefined, z: VibZones): { key: string; label: string } {
  if (v === null || v === undefined || !Number.isFinite(v)) return { key: "", label: "-" };
  if (v < z.good) return { key: "good", label: "양호" };
  if (v < z.caution) return { key: "caution", label: "주의" };
  if (v < z.limit) return { key: "warn", label: "경고" };
  return { key: "alarm", label: "위험" };
}

const ZONE_COLOR: Record<string, string> = { good: "#2e7d32", caution: "#f9a825", warn: "#e65100", alarm: "#c62828" };

function VibrationStats({ period, focus, onFocus }: { period: Period; focus: string; onFocus: (mac: string) => void }) {
  const data = useLoad((signal) => api.get<VibStats>(`/api/stats/vibration${qs({ period })}`, { signal }), [period]);
  const items = data.data?.items || [];
  const sel = items.find((i) => i.mac === focus) || null;

  return (
    <>
      <ErrorBox error={data.error} onRetry={data.reload} />
      <section className="card">
        <header className="card-head">
          <h2>센서별 SRSS (mm/s RMS)</h2>
          <span className="muted small">
            ISO 20816-3 · 센서별 평가 구간이 없으면 기본(위험 4.5 mm/s 기준 비율) · <Link to="/settings?tab=stat">통계 기준 설정</Link>
          </span>
        </header>
        {items.length ? (
          <div className="table-wrap">
            <table className="data">
              <thead>
                <tr>
                  <th>센서</th>
                  <th>종류</th>
                  <th>구간</th>
                  <th className="num">최근 SRSS</th>
                  <th>기준 대비</th>
                  <th className="num">기간 평균</th>
                  <th className="num">세트 수</th>
                  <th>최근 측정</th>
                </tr>
              </thead>
              <tbody>
                {items.map((i) => {
                  const zone = zoneOf(i.latest_srss_mms, i.zones);
                  const ratio = i.latest_srss_mms ? Math.min(1, i.latest_srss_mms / (i.zones.limit * 1.5)) : 0;
                  return (
                    <tr key={i.mac} className={`click${focus === i.mac ? " sel" : ""}`} onClick={() => onFocus(i.mac)}>
                      <td>
                        <b>{i.display_name || i.mac}</b> <span className="muted small">{i.mac}</span>
                      </td>
                      <td>{i.sensor_type}</td>
                      <td className={`zone-${zone.key}`}>
                        <b>{zone.label}</b>
                      </td>
                      <td className="num">{num(i.latest_srss_mms, 3)}</td>
                      <td>
                        <div className="bar" title={`위험 ${i.zones.limit} mm/s${i.zones.custom ? " (센서별)" : ""}`}>
                          <i style={{ width: `${ratio * 100}%`, background: ZONE_COLOR[zone.key] || "#78909c" }} />
                        </div>
                      </td>
                      <td className="num">{num(i.srss_mms, 3)}</td>
                      <td className="num">{i.set_count ?? 0}</td>
                      <td>{fmtTime(i.latest_at)}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        ) : (
          <Empty>{data.loading ? "불러오는 중…" : "기간 안에 진동 통계가 없습니다."}</Empty>
        )}
      </section>
      {sel && <VibrationTrend item={sel} bucket={data.data?.bucket || "day"} onClose={() => onFocus("")} />}
    </>
  );
}

function VibrationTrend({ item, bucket, onClose }: { item: VibStatsItem; bucket: string; onClose: () => void }) {
  const series = useMemo<SeriesSpec[]>(() => {
    const pts = (key: "srss_mms" | "srss_mms_max" | "x_mms" | "y_mms" | "z_mms") =>
      item.series.map((s) => ({ x: parseLocal(s.t), y: Number(s[key] ?? NaN) })).filter((p) => Number.isFinite(p.x));
    const xs = item.series.map((s) => parseLocal(s.t)).filter(Number.isFinite);
    const line = (y: number) => (xs.length ? [{ x: Math.min(...xs), y }, { x: Math.max(...xs), y }] : []);
    return [
      { label: "SRSS 평균", points: pts("srss_mms"), color: "#1f77b4", width: 2 },
      { label: "SRSS 최대", points: pts("srss_mms_max"), color: "#9467bd", dashed: true },
      { label: "X", points: pts("x_mms"), color: "#17becf", hidden: true },
      { label: "Y", points: pts("y_mms"), color: "#ff7f0e", hidden: true },
      { label: "Z", points: pts("z_mms"), color: "#2ca02c", hidden: true },
      { label: "주의", points: line(item.zones.good), color: ZONE_COLOR.caution, dashed: true, width: 1 },
      { label: "경고", points: line(item.zones.caution), color: ZONE_COLOR.warn, dashed: true, width: 1 },
      { label: "위험", points: line(item.zones.limit), color: ZONE_COLOR.alarm, dashed: true, width: 1 },
    ];
  }, [item]);
  return (
    <GraphCard
      title={`${item.display_name || item.mac} · SRSS 추이`}
      series={series}
      xLabel={bucket === "hour" ? "시각" : "날짜"}
      yLabel="mm/s RMS"
      timeAxis={bucket === "hour" ? "hour" : "day"}
      height={320}
      actions={
        <button type="button" className="small ghost" onClick={onClose}>
          닫기
        </button>
      }
      footer={`구간: 양호 < ${item.zones.good} · 주의 < ${item.zones.caution} · 경고 < ${item.zones.limit} ≤ 위험 (mm/s)${item.zones.custom ? " · 센서별 설정" : ""}`}
    />
  );
}

// ---------------------------------------------------------------- 초음파
function UltrasonicStats({ period, focus, onFocus }: { period: Period; focus: string; onFocus: (mac: string) => void }) {
  const data = useLoad((signal) => api.get<UltraStats>(`/api/stats/ultrasonic${qs({ period })}`, { signal }), [period]);
  const [baselineOpen, setBaselineOpen] = useState(false);
  const d = data.data;
  const sensors = d?.sensors || [];
  const sel = sensors.find((s) => s.mac === focus) || null;

  return (
    <>
      <ErrorBox error={data.error} onRetry={data.reload} />
      <section className="card">
        <header className="card-head">
          <h2>센서별 비교 (ΔdB 높은 순)</h2>
          {d && (
            <span className="muted small">
              센서 {d.totals.sensors}대 · 데이터 있음 {d.totals.with_data}대 · 패킷 {d.totals.packets}건 · 기준 기간 {d.baseline_days}일
            </span>
          )}
          <span className="card-actions">
            <button type="button" className="small ghost" onClick={() => setBaselineOpen(true)}>
              ΔdB 기준 기간
            </button>
          </span>
        </header>
        {sensors.length ? (
          <div className="table-wrap">
            <table className="data">
              <thead>
                <tr>
                  <th>센서</th>
                  <th className="num">피크 dB</th>
                  <th className="num">L10 / L90</th>
                  <th className="num">바닥 dB</th>
                  <th className="num">돌출 dB</th>
                  <th className="num">피크 kHz</th>
                  <th className="num">Δ피크</th>
                  <th className="num">Δ바닥</th>
                  <th>기준 기간</th>
                  <th className="num">패킷</th>
                </tr>
              </thead>
              <tbody>
                {sensors.map((s) => {
                  const v = s.summary;
                  return (
                    <tr key={s.mac} className={`click${focus === s.mac ? " sel" : ""}`} onClick={() => onFocus(s.mac)}>
                      <td>
                        <b>{s.name || s.mac}</b> <span className="muted small">{s.mac}</span>
                      </td>
                      <td className="num">{num(v?.peak_db, 1)}</td>
                      <td className="num">
                        {num(v?.peak_l10, 1)} / {num(v?.peak_l90, 1)}
                      </td>
                      <td className="num">{num(v?.floor_db, 1)}</td>
                      <td className="num">{num(v?.prominence_db, 1)}</td>
                      <td className="num">{num(v?.peak_khz, 1)}</td>
                      <td className={`num ${deltaClass(v?.delta_peak_db)}`}>{signed(v?.delta_peak_db)}</td>
                      <td className={`num ${deltaClass(v?.delta_floor_db)}`}>{signed(v?.delta_floor_db)}</td>
                      <td className="small">{baselineText(s)}</td>
                      <td className="num">{v?.packet_count ?? 0}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        ) : (
          <Empty>{data.loading ? "불러오는 중…" : "볼 수 있는 초음파 센서가 없습니다."}</Empty>
        )}
      </section>
      {sel && d && <UltrasonicTrend sensor={sel} stats={d} onClose={() => onFocus("")} />}
      {baselineOpen && <BaselineModal sensors={sensors} onClose={() => setBaselineOpen(false)} onSaved={data.reload} />}
    </>
  );
}

function deltaClass(v: number | null | undefined) {
  if (v === null || v === undefined) return "";
  if (v >= 3) return "delta-up";
  if (v <= -3) return "delta-down";
  return "";
}

function baselineText(s: UltraSensorStats): string {
  const b = s.baseline;
  if (!b || !b.start) return "수집 전";
  const range = `${fmtTime(b.start, false).slice(5)} ~ ${fmtTime(b.end, false).slice(5)}`;
  return `${b.manual ? "수동" : "자동"} ${range}${b.collecting ? " (수집 중)" : ""}`;
}

function UltrasonicTrend({ sensor, stats, onClose }: { sensor: UltraSensorStats; stats: UltraStats; onClose: () => void }) {
  const [bands, setBands] = useState(false);
  const series = useMemo<SeriesSpec[]>(() => {
    const pts = (key: string) =>
      sensor.series
        .map((s) => ({ x: parseLocal(s.bucket), y: Number((s as Record<string, unknown>)[key] ?? NaN) }))
        .filter((p) => Number.isFinite(p.x));
    const out: SeriesSpec[] = [
      { label: "피크 dB", points: pts("peak_db"), color: "#d62728", width: 2 },
      { label: "L10", points: pts("peak_l10"), color: "#ff7f0e", dashed: true },
      { label: "L90", points: pts("peak_l90"), color: "#bcbd22", dashed: true },
      { label: "바닥 dB", points: pts("floor_db"), color: "#1f77b4", width: 2 },
      { label: "전체 dB", points: pts("overall_db"), color: "#7f7f7f", hidden: true },
    ];
    if (bands) stats.bands.forEach((b, i) => out.push({ label: b.short, points: pts(b.key), color: ["#2ca02c", "#9467bd", "#8c564b", "#e377c2", "#17becf"][i % 5] }));
    const b = sensor.baseline;
    const xs = sensor.series.map((s) => parseLocal(s.bucket)).filter(Number.isFinite);
    if (b && xs.length && b.peak_db !== null) {
      out.push({ label: "기준 피크", points: [{ x: Math.min(...xs), y: b.peak_db }, { x: Math.max(...xs), y: b.peak_db }], color: "#d62728", dashed: true, width: 1 });
    }
    if (b && xs.length && b.floor_db !== null) {
      out.push({ label: "기준 바닥", points: [{ x: Math.min(...xs), y: b.floor_db }, { x: Math.max(...xs), y: b.floor_db }], color: "#1f77b4", dashed: true, width: 1 });
    }
    return out;
  }, [sensor, stats.bands, bands]);
  return (
    <GraphCard
      title={`${sensor.name || sensor.mac} · 추정 dB SPL 추이`}
      series={series}
      xLabel={stats.bucket === "hour" ? "시각" : "날짜"}
      yLabel="추정 dB SPL"
      timeAxis={stats.bucket === "hour" ? "hour" : "day"}
      height={340}
      actions={
        <>
          <label className="check small">
            <input type="checkbox" checked={bands} onChange={(e) => setBands(e.target.checked)} /> 대역별
          </label>
          <button type="button" className="small ghost" onClick={onClose}>
            닫기
          </button>
        </>
      }
      footer={`기준 기간: ${baselineText(sensor)} · 기준 피크 ${num(sensor.baseline?.peak_db, 1)} dB · 기준 바닥 ${num(sensor.baseline?.floor_db, 1)} dB`}
    />
  );
}

function BaselineModal({ sensors, onClose, onSaved }: { sensors: UltraSensorStats[]; onClose: () => void; onSaved: () => void }) {
  const { isAdmin, canOperate } = useAuth();
  const setting = useLoad((signal) => api.get<{ days: number; starts: Record<string, string> }>("/api/stats/ultrasonic/baseline", { signal }), []);
  const [days, setDays] = useState("");
  const { busy, run } = useAction();
  const save = (body: Record<string, unknown>, text: string) =>
    run(() => api.put("/api/stats/ultrasonic/baseline", body), text).then((r) => {
      if (r !== undefined) {
        setting.reload();
        onSaved();
      }
    });
  return (
    <Modal title="ΔdB 기준 기간" onClose={onClose} wide>
      <div className="note">
        ΔdB는 센서마다 정한 기준 기간(첫 수신부터 N일, 또는 수동으로 다시 시작한 시점부터 N일)의 피크·바닥 dB와 비교한 값입니다. 설비 정비 뒤에는 '지금부터 다시'로
        기준을 새로 잡으세요.
      </div>
      {isAdmin && (
        <div className="row">
          <label className="field">
            <span>기준 기간 일수 (1~90, 전체 센서)</span>
            <input type="number" min={1} max={90} placeholder={String(setting.data?.days ?? 7)} value={days} onChange={(e) => setDays(e.target.value)} />
          </label>
          <button type="button" disabled={busy || !days} onClick={() => void save({ days: Number(days) }, "기준 기간 일수를 저장했습니다.")}>
            저장
          </button>
        </div>
      )}
      <div className="table-wrap" style={{ maxHeight: 420 }}>
        <table className="data">
          <thead>
            <tr>
              <th>센서</th>
              <th>기준 기간</th>
              <th>수동 시작</th>
              {canOperate && <th />}
            </tr>
          </thead>
          <tbody>
            {sensors.map((s) => (
              <tr key={s.mac}>
                <td>{s.name || s.mac}</td>
                <td>{baselineText(s)}</td>
                <td>{setting.data?.starts[s.mac] ? fmtTime(setting.data.starts[s.mac]) : "-"}</td>
                {canOperate && (
                  <td>
                    <button type="button" className="small" disabled={busy} onClick={() => void save({ mac: s.mac, action: "reset" }, `${s.mac} 기준을 지금부터 다시 잡습니다.`)}>
                      지금부터 다시
                    </button>{" "}
                    <button
                      type="button"
                      className="small ghost"
                      disabled={busy || !setting.data?.starts[s.mac]}
                      onClick={() => void save({ mac: s.mac, action: "auto" }, `${s.mac} 기준을 자동(첫 수신)으로 되돌렸습니다.`)}
                    >
                      자동으로
                    </button>
                  </td>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </Modal>
  );
}
