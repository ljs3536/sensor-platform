/**
 * 센서 수신 모니터 (기존 web_db / web_ultrasonic index.html + monitor.js 이식).
 * - 최상단: 브로커 연결 바(Broker · Port · 구독 Topic · QoS · 연결/연결 해제 + CSV 저장 + CONNECTED/DISCONNECTED 배지)
 * - 중단(2열): 좌 수신 MAC 칩 그리드(체크=명령 대상, 클릭=그래프 대상) / 우 센서 명령(ADXL·PIEZO·초음파, 미리보기·retain 탭)
 * - 하단(2열): 최신 그래프(진동 RAW/FFT + IFFT 검증, 초음파 M/추정 dB SPL) + 축 조절 바
 * - 최하단: 구조화 수신 로그(MAC 필터 · 화면 멈춤 · 비우기)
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

  // 상단 연결 바 폼(연결 중에는 서버 실제 값으로 동기화·잠금)
  const [conn, setConn] = useState({ host: "mosquitto", port: "1883", topic: "V/#,D/#", qos: "1", csv_enabled: true });
  const [connInit, setConnInit] = useState(false);
  const connAct = useAction();

  const load = async () => {
    try {
      const res = await api.get<MonitorState>(`/api/monitor/state${device ? `?device=${encodeURIComponent(device)}` : ""}`);
      setState(res);
      setError(null);
      if (!connInit || res.connected || res.active) {
        setConn({
          host: res.host || "mosquitto",
          port: String(res.port || 1883),
          topic: res.topic || "V/#,D/#",
          qos: String(res.qos ?? 1),
          csv_enabled: !!res.csv_enabled,
        });
        setConnInit(true);
      }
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

  const activeTarget = device || state?.target || "";
  const logs = (state?.logs || []).filter((l) => !logMac || !l.mac || l.mac === logMac);
  const connLocked = !isAdmin || !!(state?.connected || state?.active);
  const linkClass = state?.connected ? "on" : state?.active ? "wait" : "off";
  const linkText = state?.connected ? "CONNECTED" : state?.active ? "CONNECTING" : "DISCONNECTED";

  return (
    <div className="page">
      {/* 1. 브로커 연결 바 (기존 mon-conn) */}
      <section className="card mon-conn">
        <div className="conn-bar">
          <div className="conn-fields">
            <label className="field">
              <span>Broker</span>
              <input value={conn.host} disabled={connLocked} onChange={(e) => setConn({ ...conn, host: e.target.value })} />
            </label>
            <label className="field">
              <span>Port</span>
              <input className="w-port" type="number" value={conn.port} disabled={connLocked} onChange={(e) => setConn({ ...conn, port: e.target.value })} />
            </label>
            <label className="field">
              <span>구독 Topic(s)</span>
              <input className="w-topic" value={conn.topic} disabled={connLocked} onChange={(e) => setConn({ ...conn, topic: e.target.value })} />
            </label>
            <label className="field">
              <span>QoS</span>
              <select value={conn.qos} disabled={connLocked} onChange={(e) => setConn({ ...conn, qos: e.target.value })}>
                <option value="0">0</option>
                <option value="1">1</option>
                <option value="2">2</option>
              </select>
            </label>
            {isAdmin && (
              <>
                <button
                  type="button"
                  disabled={connAct.busy || !!state?.connected}
                  onClick={() =>
                    void connAct
                      .run(
                        () => api.post("/api/monitor/connect", { ...conn, port: Number(conn.port), qos: Number(conn.qos) }),
                        "브로커에 연결했습니다.",
                      )
                      .then(() => void load())
                  }
                >
                  연결
                </button>
                <button
                  type="button"
                  className="ghost"
                  disabled={connAct.busy || (!state?.connected && !state?.active)}
                  onClick={() =>
                    void connAct.run(() => api.post("/api/monitor/disconnect"), "연결을 해제했습니다.").then(() => void load())
                  }
                >
                  연결 해제
                </button>
              </>
            )}
          </div>
          <div className="conn-state">
            <label className="check">
              <input
                type="checkbox"
                checked={conn.csv_enabled}
                disabled={connLocked}
                onChange={(e) => setConn({ ...conn, csv_enabled: e.target.checked })}
              />
              <span>CSV 저장</span>
            </label>
            <span className={`pill ${linkClass}`}>{linkText}</span>
          </div>
        </div>
        <div className="conn-notes">
          <span className="hint">구독 Topic은 콤마로 여러 개 지정 · 설정 Topic S/# 자동 구독</span>
          {state && (
            <span className="hint">
              수신 <b>{state.messages}</b>건 · DB <b>{state.db_ok ? "정상" : "장애(스풀 저장 중)"}</b>
              {state.spool_pending_files ? ` · 스풀 ${state.spool_pending_files}개` : ""}
              {state.csv_enabled ? ` · CSV ${state.csv_saved}건` : ""}
            </span>
          )}
        </div>
      </section>

      <ErrorBox error={error} onRetry={() => void load()} />

      {/* 2. 수신 MAC 칩 그리드 + 센서 명령 (기존 mon-grid 2열) */}
      <div className="mon-top-grid">
        <section className="card">
          <div className="mon-title">
            <h2>
              수신 MAC <small>dvicMacAddr</small>
            </h2>
            <div className="mon-title-tools">
              <span className="muted small">{checked.size}개 선택</span>
              <button type="button" className="ghost small" onClick={() => setChecked(new Set(macs))}>
                전체 선택
              </button>
              <button type="button" className="ghost small" onClick={() => setChecked(new Set())}>
                선택 해제
              </button>
            </div>
          </div>
          <div className="mac-chips-grid">
            {macs.map((mac) => {
              const arrival = state?.arrivals[mac];
              const name = state?.names[mac];
              const sel = activeTarget === mac;
              const isChecked = checked.has(mac);
              return (
                <div
                  key={mac}
                  className={`mac-chip-card${name ? " named" : ""}${sel ? " active" : ""}`}
                  title={mac}
                  onClick={() => setDevice(mac)}
                >
                  <input
                    type="checkbox"
                    checked={isChecked}
                    onClick={(e) => e.stopPropagation()}
                    onChange={(e) => {
                      const next = new Set(checked);
                      if (e.target.checked) next.add(mac);
                      else next.delete(mac);
                      setChecked(next);
                    }}
                  />
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <div className="row center" style={{ gap: 6, flexWrap: "nowrap" }}>
                      <span className="mono" style={{ fontWeight: 700, fontSize: 12 }}>
                        {mac}
                      </span>
                      {name && (
                        <span className="mac-chip-name" title={name}>
                          {name}
                        </span>
                      )}
                    </div>
                    <div className="muted" style={{ fontSize: 11 }}>
                      {state?.configs[mac] ? configText(state.configs[mac]) : "설정 미확인"}
                    </div>
                  </div>
                  <div className="right" style={{ display: "flex", flexDirection: "column", alignItems: "flex-end", gap: 2 }}>
                    <span className="mac-chip-count">{arrival?.count ?? 0}</span>
                    <span className="muted" style={{ fontSize: 10 }}>
                      {arrival?.last ? arrival.last.slice(11, 19) : ""}
                    </span>
                  </div>
                </div>
              );
            })}
            {!macs.length && (
              <div className="empty" style={{ gridColumn: "1 / -1", border: "1px dashed var(--card-border)", borderRadius: 8 }}>
                아직 수신된 MAC이 없습니다. 연결하면 데이터가 들어온 MAC이 여기에 나타납니다.
              </div>
            )}
          </div>
          <p className="hint" style={{ margin: 0 }}>
            MAC 칩을 클릭하면 아래 그래프에 표시되고, 체크한 MAC 전체(최대 100대)가 센서 명령 대상입니다.
          </p>
        </section>

        <CommandPanel
          targets={[...checked].sort()}
          activeTarget={activeTarget}
          profiles={state?.profiles || {}}
          retainState={activeTarget ? state?.retain_state[activeTarget] : undefined}
          savedConfig={activeTarget ? state?.configs[activeTarget] : undefined}
        />
      </div>

      {/* 3. 최신 그래프 (풀 폭 2열) */}
      <LatestGraphs state={state} />

      {/* 4. 수신 로그 */}
      <section className="card">
        <div className="mon-title" style={{ marginBottom: 8 }}>
          <h2>
            수신 로그 <small>{logs.length}줄</small>
          </h2>
          <div className="mon-title-tools">
            <select value={logMac} onChange={(e) => setLogMac(e.target.value)} style={{ height: 28 }}>
              <option value="">전체 MAC</option>
              {macs.map((m) => (
                <option key={m} value={m}>
                  {state?.names[m] ? `${state.names[m]} (${m})` : m}
                </option>
              ))}
            </select>
            <label className="check">
              <input type="checkbox" checked={paused} onChange={(e) => setPaused(e.target.checked)} />
              <span>화면 멈춤</span>
            </label>
            {isAdmin && <ClearLogsButton onDone={() => void load()} />}
          </div>
        </div>
        <div className="log-box" style={{ background: "#12202e", color: "#d7e4f0", height: 200 }}>
          {[...logs].reverse().map((l, i) => (
            <div key={i} className={`log-line ${l.level}`}>
              <span className="at" style={{ color: "#7f9bb8" }}>
                {l.at}
              </span>
              {l.mac && (
                <span className="mac" style={{ color: "#7cc4fa" }}>
                  [{l.mac}]
                </span>
              )}
              {l.text}
            </div>
          ))}
        </div>
      </section>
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
    <button
      type="button"
      className="small ghost"
      disabled={busy}
      onClick={() => void run(() => api.post("/api/monitor/logs/clear"), "로그를 비웠습니다.").then(onDone)}
    >
      로그 비우기
    </button>
  );
}

function LatestGraphs({ state }: { state: MonitorState | null }) {
  const [charts, setCharts] = useState<Record<string, GraphChart | null>>({});
  const [db, setDb] = useState(true);
  const latest = state?.latest;
  const target = state?.target || "";
  const register = (name: string) => (c: GraphChart | null) => setCharts((cur) => (cur[name] === c ? cur : { ...cur, [name]: c }));

  if (!latest) {
    return (
      <section className="card">
        <div className="empty">{target ? `${target}의 최신 데이터가 아직 없습니다.` : "위 목록에서 그래프로 볼 센서를 선택하세요."}</div>
      </section>
    );
  }

  if (latest.kind === "ultrasonic") {
    const u = latest as UltraView;
    const mag: SeriesSpec[] = [{ label: target, points: toPoints(u.x, u.y), color: "#1f77b4" }];
    const level: SeriesSpec[] = [{ label: target, points: toPoints(u.x, u.db_y), color: "#d62728" }];
    return (
      <div className="page">
        <div className="row center">
          <b>{state?.names[target] ? `${state.names[target]} (${target})` : target}</b>
          <span className="muted small">초음파 · 수신 {u.received_at}</span>
          <span className="grow" />
          <label className="check">
            <input type="checkbox" checked={db} onChange={(e) => setDb(e.target.checked)} />
            추정 dB SPL 함께 보기
          </label>
        </div>
        <div className={`grid ${db ? "two" : ""}`}>
          <GraphCard title="FFT 크기 M (센서 원본)" series={mag} xLabel={xText(u.x_label)} yLabel={yText(u.y_label)} height={300} onChart={register("M")} />
          {db && (
            <GraphCard
              title="추정 dB SPL"
              series={level}
              xLabel={xText(u.x_label)}
              yLabel={u.db_label}
              height={300}
              onChart={register("dB")}
              footer={u.db_formula}
            />
          )}
        </div>
        <AxisBar charts={db ? charts : { M: charts.M ?? null }} />
      </div>
    );
  }

  const computed = state?.latest_vibration_computed as VibrationResult | undefined;
  return <VibrationGraphs target={target} targetName={state?.names[target]} receivedAt={latest.received_at} computed={computed} register={register} charts={charts} />;
}

function VibrationGraphs({
  target,
  targetName,
  receivedAt,
  computed,
  register,
  charts,
}: {
  target: string;
  targetName?: string;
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
    <div className="page">
      <div className="row center">
        <b>{targetName ? `${targetName} (${target})` : target}</b>
        <span className="muted small">
          {computed?.sensorType || "진동"} · 수신 {receivedAt}
        </span>
        {computed?.srss?.text && <span className="chip">{computed.srss.text}</span>}
        <span className="grow" />
        <button
          type="button"
          className="ghost small"
          disabled={busy}
          onClick={() => void run(async () => setCheck(await api.post<Record<string, unknown>>("/api/monitor/fft-check", { device: target })))}
        >
          IFFT 검증
        </button>
      </div>
      {!computed && <div className="note">진동 계산 서버(compute-ai)에 연결할 수 없어 그래프를 그리지 못했습니다. 수집은 계속됩니다.</div>}
      <div className="grid two">
        <GraphCard title="RAW" series={raw} xLabel={xText(computed?.x_label)} yLabel={yText(computed?.y_label)} height={300} onChart={register("RAW")} footer={computed?.info} />
        <GraphCard title="FFT" series={fft} xLabel={xText(computed?.fft_x_label)} yLabel={yText(computed?.fft_label)} height={300} onChart={register("FFT")} />
      </div>
      <AxisBar charts={charts} />
      {check && (
        <Modal title="IFFT 검증" onClose={() => setCheck(null)}>
          <FftCheck data={check} />
        </Modal>
      )}
    </div>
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

function CommandPanel({
  targets,
  activeTarget,
  profiles,
  retainState,
  savedConfig,
}: {
  targets: string[];
  activeTarget: string;
  profiles: Record<string, string[]>;
  retainState?: { state: string; at?: string; detail?: string };
  savedConfig?: Record<string, unknown>;
}) {
  const toast = useToast();
  const [sensor, setSensor] = useState<SensorKind>("ULTRASONIC");
  const [jsonTab, setJsonTab] = useState<"send" | "retain">("send");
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
      setJsonTab("send");
      setPreview(await api.post("/api/monitor/command/preview", body("apply")));
    });

  const send = (action: string, confirmText?: string) =>
    run(async () => {
      if (!targets.length) throw new Error("명령을 보낼 센서를 왼쪽 목록에서 체크하세요.");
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
      <div className="mon-title">
        <h2>
          센서 명령 <small>S/{"{MAC}"} retain · 대상 {targets.length}대</small>
        </h2>
        <div className="segmented">
          {(["ULTRASONIC", "ADXL", "PIEZO"] as SensorKind[]).map((k) => (
            <button key={k} type="button" className={sensor === k ? "active" : ""} onClick={() => setSensor(k)}>
              {k === "ULTRASONIC" ? "초음파" : k === "ADXL" ? "MEMS" : "PIEZO"}
            </button>
          ))}
        </div>
      </div>

      {sensor === "ULTRASONIC" ? (
        <div className="cmd-grid">
          <label className="field">
            <span>MODE</span>
            <select value={form.ultra_mode} onChange={set("ultra_mode")}>
              <option value="0">0 운영</option>
              <option value="1">1 데이터 수집</option>
            </select>
          </label>
          {form.ultra_mode === "1" && (
            <label className="field">
              <span>COMMPATH</span>
              <select value={form.ultra_commpath} onChange={set("ultra_commpath")}>
                <option value="0">0 MQTT</option>
                <option value="1">1 MQTT + 시리얼</option>
              </select>
            </label>
          )}
          <label className="field">
            <span>주기(초){form.ultra_mode === "0" ? " · 60↑" : ""}</span>
            <input type="number" min={0} value={form.ultra_period} onChange={set("ultra_period")} />
          </label>
        </div>
      ) : (
        <div className="cmd-grid">
          <label className="field">
            <span>SENSORTYPE</span>
            <select value={form.sensor_type} onChange={set("sensor_type")}>
              {sensor === "PIEZO" ? (
                <>
                  <option value="1">1 일반</option>
                  <option value="3">3 수집(collection)</option>
                </>
              ) : (
                <>
                  <option value="2">2 일반</option>
                  <option value="4">4 수집(collection)</option>
                </>
              )}
            </select>
          </label>
          <label className="field">
            <span>주기(초)</span>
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
          <label className="check" style={{ alignSelf: "end", height: 30 }}>
            <input type="checkbox" checked={form.custom} onChange={(e) => setForm({ ...form, custom: e.target.checked })} />
            <span>Fs·N 직접 입력</span>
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
        </div>
      )}

      <div className="cmd-actions">
        {sensor === "ULTRASONIC" ? (
          <button type="button" className="go" disabled={busy || !targets.length} onClick={() => void send("apply", `${targets.length}대에 MODE ${form.ultra_mode} 명령을 보낼까요?`)}>
            설정 적용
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
        <button type="button" className="ghost" disabled={busy} onClick={() => void doPreview()}>
          JSON 미리보기
        </button>
        <button type="button" className="ghost" disabled={busy || !targets.length} onClick={() => void send("query")}>
          현재 설정 조회
        </button>
        <button type="button" className="ghost" disabled={busy || !targets.length} onClick={() => void send("clear", `${targets.length}대의 retain을 삭제할까요?`)}>
          retain 삭제
        </button>
      </div>

      {/* 보낼 JSON / 현재 retain 탭 (기존 monitor-json.js) */}
      <div className="cmd-section">
        <div className="row center" style={{ justifyContent: "space-between", marginBottom: 6 }}>
          <div className="json-tabs">
            <button type="button" className={jsonTab === "send" ? "active" : ""} onClick={() => setJsonTab("send")}>
              보낼 JSON
            </button>
            <button type="button" className={jsonTab === "retain" ? "active" : ""} onClick={() => setJsonTab("retain")}>
              현재 retain ({activeTarget || "-"})
            </button>
          </div>
          {preview && jsonTab === "send" && (
            <span className="muted small">
              {preview.bytes} / 1024 B {preview.note ? `· ${preview.note}` : ""}
            </span>
          )}
        </div>
        {jsonTab === "send" ? (
          <pre className="json-view-dark">
            {preview ? JSON.stringify(preview.payload, null, 2) : "‘JSON 미리보기’를 누르면 전송할 JSON과 바이트 크기를 확인할 수 있습니다."}
          </pre>
        ) : (
          <>
            {retainState && (
              <div className="retain-badge">
                <b data-state={retainState.state}>
                  {retainState.state === "present" ? "retain 있음" : retainState.state === "wait" ? "자동 삭제 대기" : retainState.state}
                </b>
                <span>{retainState.at || ""}</span>
              </div>
            )}
            <pre className="json-view-dark">
              {savedConfig ? JSON.stringify(savedConfig, null, 2) : "선택된 센서의 retain 설정 기록이 없습니다."}
            </pre>
          </>
        )}
      </div>

      {result && (
        <div className="cmd-result" style={{ marginTop: 8 }}>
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
