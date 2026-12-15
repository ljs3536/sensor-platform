/**
 * 실시간 수신 모니터(ADMIN·OPERATOR). 서버가 할당 MAC만 남긴 state를 1.5초마다 읽는다.
 * - 수신 센서 목록(도착 수·마지막 수신·설정·retain) / 그래프 대상 선택
 * - 최신 그래프: 초음파 M·추정 dB SPL, 진동 RAW·FFT(spring이 compute-ai 프레임 API 결과를 캐시)
 * - 다중 MAC 명령(최대 100대, 1대라도 권한 없으면 서버가 전체 403) + 전송 전 미리보기(1024바이트 검증)
 * - 구조화 로그(MAC 필터), 진동 IFFT 검증(fft-check)
 * - ADMIN: 브로커 연결·해제, 로그 비우기
 */
import { useEffect, useMemo, useState } from "react";
import { api, errorText } from "../api/client";
import type { CommandResult, MonitorState, UltraView, VibrationResult } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { AxisBar, GraphCard } from "../components/Graph";
import { ErrorBox, Modal, useAction, usePolling, useToast } from "../components/ui";
import { toPoints, xText, yText, type GraphChart, type SeriesSpec } from "../lib/graph";

type SensorKind = "ADXL" | "PIEZO" | "ULTRASONIC";

export default function MonitorPage() {
  const { isAdmin } = useAuth();
  const [state, setState] = useState<MonitorState | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [device, setDevice] = useState("");
  const [paused, setPaused] = useState(false);
  const [checked, setChecked] = useState<Set<string>>(new Set());
  const [logMac, setLogMac] = useState("");
  const [connectOpen, setConnectOpen] = useState(false);

  const load = async () => {
    try {
      const res = await api.get<MonitorState>(`/api/monitor/state${device ? `?device=${encodeURIComponent(device)}` : ""}`);
      setState(res);
      setError(null);
    } catch (err) {
      setError(err);
    }
  };

  useEffect(() => {
    void load();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [device]);
  usePolling(load, 1500, !paused);

  const macs = useMemo(() => {
    const all = new Set<string>([...(state?.graph_devices || []), ...(state?.devices || [])]);
    return [...all].sort();
  }, [state]);

  const logs = (state?.logs || []).filter((l) => !logMac || !l.mac || l.mac === logMac);

  return (
    <div className="page">
      <div className="page-head">
        <h1>수신 모니터</h1>
        {state && (
          <span className={`chip ${state.connected ? "on" : "off"}`}>
            <span className={`dot ${state.connected ? "on" : "off"}`} />
            {state.connected ? "연결됨" : state.active ? "재연결 중" : "연결 안 됨"} · {state.host}:{state.port} · {state.topic} · QoS {state.qos}
          </span>
        )}
        {state && (
          <span className="muted small">
            수신 {state.messages}건 · DB {state.db_ok ? "정상" : "장애(스풀 저장 중)"}
            {state.spool_pending_files ? ` · 스풀 ${state.spool_pending_files}개` : ""}
          </span>
        )}
        <span className="spacer" />
        <label className="check">
          <input type="checkbox" checked={paused} onChange={(e) => setPaused(e.target.checked)} />
          화면 멈춤
        </label>
        {isAdmin && (
          <button type="button" className="ghost" onClick={() => setConnectOpen(true)}>
            브로커 연결
          </button>
        )}
      </div>
      <ErrorBox error={error} onRetry={() => void load()} />

      <div className="mon-grid">
        <div className="page" style={{ minWidth: 0 }}>
          <LatestGraphs state={state} />
        </div>
        <div className="page">
          <section className="card">
            <header className="card-head">
              <h2>수신 센서</h2>
              <span className="muted small">{macs.length}대 · 체크 = 명령 대상</span>
              <span className="card-actions">
                <button type="button" className="small ghost" onClick={() => setChecked(new Set(macs))}>
                  전체
                </button>
                <button type="button" className="small ghost" onClick={() => setChecked(new Set())}>
                  해제
                </button>
              </span>
            </header>
            <div className="mac-list">
              {macs.map((mac) => {
                const arrival = state?.arrivals[mac];
                const retain = state?.retain_state[mac];
                const cfg = state?.configs[mac];
                const sel = (device || state?.target) === mac;
                return (
                  <div key={mac} className={`mac-row${sel ? " sel" : ""}`} onClick={() => setDevice(mac)}>
                    <input
                      type="checkbox"
                      checked={checked.has(mac)}
                      onClick={(e) => e.stopPropagation()}
                      onChange={(e) => {
                        const next = new Set(checked);
                        if (e.target.checked) next.add(mac);
                        else next.delete(mac);
                        setChecked(next);
                      }}
                    />
                    <div style={{ minWidth: 0 }}>
                      <div className="mono" title={mac}>
                        {state?.names[mac] ? `${state.names[mac]} · ` : ""}
                        {mac}
                      </div>
                      <div className="sub">
                        {cfg ? configText(cfg) : "설정 미확인"}
                        {retain ? ` · retain ${retain.state === "present" ? "있음" : retain.state}` : ""}
                      </div>
                    </div>
                    <div className="sub right">
                      {arrival ? `${arrival.count}건` : "-"}
                      <br />
                      {arrival?.last || ""}
                    </div>
                  </div>
                );
              })}
              {!macs.length && <div className="empty">수신된 센서가 없습니다.</div>}
            </div>
          </section>
          <CommandPanel targets={[...checked].sort()} profiles={state?.profiles || {}} />
          <section className="card">
            <header className="card-head">
              <h2>수신 로그</h2>
              <select value={logMac} onChange={(e) => setLogMac(e.target.value)}>
                <option value="">전체</option>
                {macs.map((m) => (
                  <option key={m} value={m}>
                    {m}
                  </option>
                ))}
              </select>
              {isAdmin && (
                <span className="card-actions">
                  <ClearLogsButton onDone={() => void load()} />
                </span>
              )}
            </header>
            <div className="log-box">
              {[...logs].reverse().map((l, i) => (
                <div key={i} className={`log-line ${l.level}`}>
                  <span className="at">{l.at}</span>
                  {l.mac && <span className="mac">{l.mac}</span>}
                  {l.text}
                </div>
              ))}
            </div>
          </section>
        </div>
      </div>
      {connectOpen && state && <ConnectModal state={state} onClose={() => setConnectOpen(false)} onDone={() => void load()} />}
    </div>
  );
}

function configText(cfg: Record<string, unknown>): string {
  if ("MODE" in cfg) return `초음파 MODE ${cfg.MODE} · ${cfg.SENSING_PERIOD ?? "-"}초`;
  if ("SENSORTYPE" in cfg) return `SENSORTYPE ${cfg.SENSORTYPE} · ${cfg.SENSING_PERIOD ?? "-"}초`;
  return Object.entries(cfg)
    .slice(0, 3)
    .map(([k, v]) => `${k}=${v}`)
    .join(" ");
}

function ClearLogsButton({ onDone }: { onDone: () => void }) {
  const { busy, run } = useAction();
  return (
    <button type="button" className="small ghost" disabled={busy} onClick={() => void run(() => api.post("/api/monitor/logs/clear"), "로그를 비웠습니다.").then(onDone)}>
      비우기
    </button>
  );
}

// ---------------------------------------------------------------- 최신 그래프
function LatestGraphs({ state }: { state: MonitorState | null }) {
  const [charts, setCharts] = useState<Record<string, GraphChart | null>>({});
  const [db, setDb] = useState(true);
  const latest = state?.latest;
  const target = state?.target || "";
  const register = (name: string) => (c: GraphChart | null) => setCharts((cur) => (cur[name] === c ? cur : { ...cur, [name]: c }));

  if (!latest) {
    return (
      <section className="card">
        <div className="empty">{target ? `${target}의 최신 데이터가 아직 없습니다.` : "그래프로 볼 센서를 고르세요."}</div>
      </section>
    );
  }

  if (latest.kind === "ultrasonic") {
    const u = latest as UltraView;
    const mag: SeriesSpec[] = [{ label: target, points: toPoints(u.x, u.y), color: "#1f77b4" }];
    const level: SeriesSpec[] = [{ label: target, points: toPoints(u.x, u.db_y), color: "#d62728" }];
    return (
      <>
        <div className="row center">
          <b>{target}</b>
          <span className="muted">수신 {u.received_at}</span>
          <span className="spacer" />
          <label className="check">
            <input type="checkbox" checked={db} onChange={(e) => setDb(e.target.checked)} />
            추정 dB SPL 함께 보기
          </label>
        </div>
        <GraphCard title="FFT 크기 M (센서 원본)" series={mag} xLabel={xText(u.x_label)} yLabel={yText(u.y_label)} height={280} onChart={register("M")} />
        {db && (
          <GraphCard
            title="추정 dB SPL"
            series={level}
            xLabel={xText(u.x_label)}
            yLabel={u.db_label}
            height={280}
            onChart={register("dB")}
            footer={u.db_formula}
          />
        )}
        <AxisBar charts={db ? charts : { M: charts.M ?? null }} />
      </>
    );
  }

  const computed = state?.latest_vibration_computed as VibrationResult | undefined;
  return <VibrationGraphs target={target} receivedAt={latest.received_at} computed={computed} register={register} charts={charts} />;
}

function VibrationGraphs({
  target,
  receivedAt,
  computed,
  register,
  charts,
}: {
  target: string;
  receivedAt: string;
  computed: VibrationResult | undefined;
  register: (name: string) => (c: GraphChart | null) => void;
  charts: Record<string, GraphChart | null>;
}) {
  const [check, setCheck] = useState<Record<string, unknown> | null>(null);
  const { busy, run } = useAction();
  const raw: SeriesSpec[] = Object.entries(computed?.series || {}).map(([axis, s]) => ({ label: axis, points: toPoints(s.t, s.y) }));
  const fft: SeriesSpec[] = Object.entries(computed?.fft || {}).map(([axis, s]) => ({ label: axis, points: toPoints(s.f, s.y) }));
  return (
    <>
      <div className="row center">
        <b>{target}</b>
        <span className="muted">
          {computed?.sensorType || "진동"} · 수신 {receivedAt}
        </span>
        {computed?.srss?.text && <span className="chip">{computed.srss.text}</span>}
        <span className="spacer" />
        <button
          type="button"
          className="ghost"
          disabled={busy}
          onClick={() => void run(async () => setCheck(await api.post<Record<string, unknown>>("/api/monitor/fft-check", { device: target })))}
        >
          IFFT 검증
        </button>
      </div>
      {!computed && <div className="note">진동 계산 서버(compute-ai)에 연결할 수 없어 그래프를 그리지 못했습니다. 수집은 계속됩니다.</div>}
      <GraphCard title="RAW" series={raw} xLabel={xText(computed?.x_label)} yLabel={yText(computed?.y_label)} height={260} onChart={register("RAW")} footer={computed?.info} />
      <GraphCard title="FFT" series={fft} xLabel={xText(computed?.fft_x_label)} yLabel={yText(computed?.fft_label)} height={260} onChart={register("FFT")} />
      <AxisBar charts={charts} />
      {check && (
        <Modal title="IFFT 검증" onClose={() => setCheck(null)}>
          <FftCheck data={check} />
        </Modal>
      )}
    </>
  );
}

function FftCheck({ data }: { data: Record<string, unknown> }) {
  const lines: string[] = [];
  if (!data.ok) {
    lines.push(String(data.message || "선택된 RAW 데이터가 없습니다."), "이 경우는 PASS로 처리하지 않습니다.");
  } else {
    lines.push(data.passed ? "IFFT PASS" : "IFFT FAIL", "최대 절대 오차는 각 축 줄의 최대 오차입니다.");
    ((data.steps as string[]) || []).forEach((s) => lines.push(s));
    ((data.axes as { text: string }[]) || []).forEach((a) => lines.push(a.text));
  }
  return (
    <>
      {data.note ? <div className="note">{String(data.note)}</div> : null}
      <pre className="payload">{lines.join("\n")}</pre>
    </>
  );
}

// ---------------------------------------------------------------- 명령
function CommandPanel({ targets, profiles }: { targets: string[]; profiles: Record<string, string[]> }) {
  const toast = useToast();
  const [sensor, setSensor] = useState<SensorKind>("ULTRASONIC");
  const [form, setForm] = useState({
    period: "600",
    profile: "",
    custom: false,
    custom_rate: "",
    custom_count: "",
    g_range: "16",
    piezo_gain: "30",
    sensor_type: "2",
    ultra_mode: "0",
    ultra_commpath: "0",
    ultra_period: "600",
  });
  const [preview, setPreview] = useState<{ payload: unknown; bytes: number; note: string } | null>(null);
  const [result, setResult] = useState<CommandResult | null>(null);
  const { busy, run } = useAction();

  const labels = profiles[sensor] || [];
  useEffect(() => {
    setForm((f) => ({ ...f, sensor_type: sensor === "PIEZO" ? "1" : "2", profile: "" }));
    setPreview(null);
  }, [sensor]);

  const body = (action: string) => {
    if (sensor === "ULTRASONIC") {
      return { action, sensorType: sensor, macs: targets, ultra_mode: form.ultra_mode, ultra_commpath: form.ultra_commpath, ultra_period: form.ultra_period };
    }
    return {
      action,
      sensorType: sensor,
      macs: targets,
      period: Number(form.period),
      profile: form.profile || undefined,
      custom: form.custom,
      custom_rate: form.custom_rate,
      custom_count: form.custom_count,
      g_range: form.g_range,
      piezo_gain: form.piezo_gain,
      sensor_type: form.sensor_type,
    };
  };

  const doPreview = () =>
    run(async () => {
      setPreview(await api.post("/api/monitor/command/preview", body("apply")));
    });

  const send = (action: string, confirmText?: string) =>
    run(async () => {
      if (!targets.length) throw new Error("명령을 보낼 센서를 목록에서 체크하세요.");
      if (confirmText && !window.confirm(confirmText)) return;
      const res = await api.post<CommandResult>("/api/monitor/command", body(action));
      setResult(res);
      const failed = res.results.filter((r) => !r.ok).length;
      if (failed) toast.error(new Error(`${res.results.length}대 중 ${failed}대 전송 실패`));
      else toast.ok(`${res.results.length}대에 전송했습니다.`);
    });

  const set = (key: keyof typeof form) => (e: { target: { value: string } }) => setForm({ ...form, [key]: e.target.value });

  return (
    <section className="card">
      <header className="card-head">
        <h2>센서 명령</h2>
        <span className="muted small">대상 {targets.length}대 (최대 100대)</span>
      </header>
      <div className="row" style={{ marginBottom: 8 }}>
        <div className="segmented">
          {(["ULTRASONIC", "ADXL", "PIEZO"] as SensorKind[]).map((k) => (
            <button key={k} type="button" className={sensor === k ? "active" : ""} onClick={() => setSensor(k)}>
              {k === "ULTRASONIC" ? "초음파" : k === "ADXL" ? "MEMS" : "PIEZO"}
            </button>
          ))}
        </div>
      </div>
      {sensor === "ULTRASONIC" ? (
        <div className="form-grid">
          <label className="field">
            <span>MODE</span>
            <select value={form.ultra_mode} onChange={set("ultra_mode")}>
              <option value="0">0 · 운영</option>
              <option value="1">1 · 데이터 수집</option>
            </select>
          </label>
          {form.ultra_mode === "1" && (
            <label className="field">
              <span>COMMPATH</span>
              <select value={form.ultra_commpath} onChange={set("ultra_commpath")}>
                <option value="0">0 · MQTT</option>
                <option value="1">1 · MQTT + 시리얼</option>
              </select>
            </label>
          )}
          <label className="field">
            <span>측정 주기(초){form.ultra_mode === "0" ? " · 60 이상" : ""}</span>
            <input type="number" min={0} value={form.ultra_period} onChange={set("ultra_period")} />
          </label>
        </div>
      ) : (
        <div className="form-grid">
          <label className="field">
            <span>SENSORTYPE</span>
            <select value={form.sensor_type} onChange={set("sensor_type")}>
              {sensor === "PIEZO" ? (
                <>
                  <option value="1">1 · 일반</option>
                  <option value="3">3 · 수집(collection)</option>
                </>
              ) : (
                <>
                  <option value="2">2 · 일반</option>
                  <option value="4">4 · 수집(collection)</option>
                </>
              )}
            </select>
          </label>
          <label className="field">
            <span>측정 주기(초)</span>
            <input type="number" min={0} value={form.period} onChange={set("period")} />
          </label>
          <label className="field">
            <span>Fs + N</span>
            <select value={form.profile} disabled={form.custom} onChange={set("profile")}>
              <option value="">기본({labels[labels.length - 1] || "-"})</option>
              {labels.map((l) => (
                <option key={l} value={l}>
                  {l}
                </option>
              ))}
            </select>
          </label>
          <label className="check">
            <input type="checkbox" checked={form.custom} onChange={(e) => setForm({ ...form, custom: e.target.checked })} />
            직접 입력
          </label>
          {form.custom && (
            <>
              <label className="field">
                <span>Fs (Hz)</span>
                <input value={form.custom_rate} onChange={set("custom_rate")} />
              </label>
              <label className="field">
                <span>N (16~65536)</span>
                <input value={form.custom_count} onChange={set("custom_count")} />
              </label>
            </>
          )}
          {sensor === "ADXL" ? (
            <label className="field">
              <span>G Range</span>
              <select value={form.g_range} onChange={set("g_range")}>
                {["2", "4", "8", "16"].map((g) => (
                  <option key={g} value={g}>
                    ±{g} g
                  </option>
                ))}
              </select>
            </label>
          ) : (
            <label className="field">
              <span>PIEZO GAIN</span>
              <input value={form.piezo_gain} onChange={set("piezo_gain")} />
            </label>
          )}
        </div>
      )}
      <div className="row" style={{ marginTop: 8 }}>
        <button type="button" className="ghost" disabled={busy} onClick={() => void doPreview()}>
          미리보기
        </button>
        {sensor === "ULTRASONIC" ? (
          <button type="button" className="go" disabled={busy || !targets.length} onClick={() => void send("apply", `${targets.length}대에 MODE ${form.ultra_mode} 명령을 보낼까요?`)}>
            적용
          </button>
        ) : (
          <>
            <button type="button" className="go" disabled={busy || !targets.length} onClick={() => void send("start", `${targets.length}대에 START를 보낼까요?`)}>
              START
            </button>
            <button type="button" disabled={busy || !targets.length} onClick={() => void send("apply")}>
              설정 적용
            </button>
            <button type="button" className="danger" disabled={busy || !targets.length} onClick={() => void send("stop", `${targets.length}대를 STOP 할까요?`)}>
              STOP
            </button>
          </>
        )}
        <button type="button" className="ghost" disabled={busy || !targets.length} onClick={() => void send("query")}>
          설정 조회
        </button>
        <button
          type="button"
          className="ghost"
          disabled={busy || !targets.length}
          onClick={() => void send("clear", `${targets.length}대의 retain 명령을 삭제할까요?`)}
        >
          retain 삭제
        </button>
      </div>
      {preview && (
        <div style={{ marginTop: 8 }}>
          <pre className="payload">{JSON.stringify(preview.payload)}</pre>
          <span className="muted small">
            {preview.bytes} / 1024 바이트{preview.note ? ` · ${preview.note}` : ""}
          </span>
        </div>
      )}
      {result && (
        <div className="cmd-result" style={{ marginTop: 8 }}>
          {result.payload && <pre className="payload">{result.payload}</pre>}
          {result.results.map((r) => (
            <span key={r.mac} className={r.ok ? "ok-text" : "error-text"}>
              {r.ok ? "✓" : "✗"} {r.mac} {r.error ? `· ${errorText(r.error)}` : ""}
            </span>
          ))}
        </div>
      )}
    </section>
  );
}

// ---------------------------------------------------------------- 브로커 연결(ADMIN)
function ConnectModal({ state, onClose, onDone }: { state: MonitorState; onClose: () => void; onDone: () => void }) {
  const [form, setForm] = useState({
    host: state.host || "mosquitto",
    port: String(state.port || 1883),
    topic: state.topic || "V/#,D/#",
    qos: String(state.qos ?? 1),
    csv_enabled: !!state.csv_enabled,
  });
  const { busy, run } = useAction();
  return (
    <Modal
      title="MQTT 브로커 연결"
      onClose={onClose}
      footer={
        <>
          <button
            type="button"
            className="danger"
            style={{ marginRight: "auto" }}
            disabled={busy || !state.connected}
            onClick={() => void run(() => api.post("/api/monitor/disconnect"), "연결을 끊었습니다.").then(() => (onDone(), onClose()))}
          >
            연결 해제
          </button>
          <button type="button" className="ghost" onClick={onClose}>
            닫기
          </button>
          <button
            type="button"
            disabled={busy}
            onClick={() =>
              void run(
                () => api.post("/api/monitor/connect", { ...form, port: Number(form.port), qos: Number(form.qos) }),
                "브로커에 연결했습니다.",
              ).then((r) => r !== undefined && (onDone(), onClose()))
            }
          >
            연결
          </button>
        </>
      }
    >
      <div className="form-grid">
        <label className="field">
          <span>호스트</span>
          <input value={form.host} onChange={(e) => setForm({ ...form, host: e.target.value })} />
        </label>
        <label className="field">
          <span>포트</span>
          <input type="number" value={form.port} onChange={(e) => setForm({ ...form, port: e.target.value })} />
        </label>
        <label className="field">
          <span>구독 토픽(쉼표 구분)</span>
          <input value={form.topic} onChange={(e) => setForm({ ...form, topic: e.target.value })} />
        </label>
        <label className="field">
          <span>QoS</span>
          <select value={form.qos} onChange={(e) => setForm({ ...form, qos: e.target.value })}>
            <option value="0">0</option>
            <option value="1">1 (권장)</option>
            <option value="2">2</option>
          </select>
        </label>
        <label className="check">
          <input type="checkbox" checked={form.csv_enabled} onChange={(e) => setForm({ ...form, csv_enabled: e.target.checked })} />
          CSV 동시 저장
        </label>
      </div>
      <div className="note">연결 설정은 ingestor가 저장해 재기동 후 자동 연결에 씁니다. 감사 로그에 기록됩니다.</div>
    </Modal>
  );
}
