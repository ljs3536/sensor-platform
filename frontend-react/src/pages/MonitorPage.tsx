/**
 * 실시간 센서 수신 모니터 및 원격 제어 페이지 (`/monitor`, 기존 `index.html` + `monitor.js` 이식).
 * - 담당 기능:
 *   1) 브로커 연결 바(ADMIN): MQTT Broker/Port/구독 Topic/QoS/CSV 저장 설정 및 연결·해제, DB·스풀 상태 표시
 *   2) 수신 MAC 칩 그리드: WebSocket(끊기면 1.5초 폴링) 기반 수신 건수·시각·retain 수집 대기 상태 표시, 클릭=그래프 대상, 체크=명령 대상
 *   3) 센서 명령 패널(`CommandPanel`): 초음파·MEMS·PIEZO 프로토콜 명령 생성, JSON 미리보기/직접 수정/전송, 현재 retain 조회
 *   4) 그래프 장치 선택(최근 수신 / 데이터가 들어온 MAC)과 최신 실시간 그래프(`LatestGraphs`, `VibrationGraphs`, `MonitorViewPanel`): 초음파 M/dB 또는 진동 RAW/FFT/PSD + IFFT 검증
 *   5) 구조화 수신 로그(떠 있는 창 `FloatingWindow`: 이동·크기 조절·접기): MAC 필터, 화면 멈춤(화면 갱신 일시 정지), 로그 비우기(ADMIN)
 * - 주요 연동 API: `GET /api/monitor/state`, `POST /api/monitor/connect`, `POST /api/monitor/disconnect`,
 *   `POST /api/monitor/command`, `POST /api/monitor/command/preview`, `GET/POST /api/monitor/view`,
 *   `POST /api/monitor/fft-check`, `POST /api/monitor/logs/clear`, `PATCH/DELETE /api/devices/{mac}`.
 * - 주요 하위 컴포넌트: `CommandPanel`, `LatestGraphs`, `VibrationGraphs`, `MonitorViewPanel`, `FftCheck`, `ClearLogsButton`.
 */
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { api, errorText } from "../api/client";
import type { CommandResult, MonitorState, UltraView, VibrationResult } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { FloatingWindow } from "../components/FloatingWindow";
import { AxisBar, GraphCard } from "../components/Graph";
import { ErrorBox, Help, Modal, useAction, useLoad, usePolling, useToast } from "../components/ui";
import {
  buildOptions,
  optsFromSaved,
  VibResultInfo,
  VibSettingsFields,
  vibFftSeries,
  vibRawSeries,
  type AnalysisDefaults,
  type VibKind,
  type VibOpts,
} from "../components/VibOptions";
import { toPoints, xText, yText, type GraphChart, type SeriesSpec } from "../lib/graph";
import { notifyMonitorViewSaved, useMonitorSocket, type MonitorSocketMessage } from "../lib/useMonitorSocket";

type SensorKind = "ADXL" | "PIEZO" | "ULTRASONIC";

/**
 * 실시간 MQTT 수신 상태와 센서 원격 제어 UI를 통합 제공하는 모니터 페이지 컴포넌트.
 * `/ws/monitor` WebSocket으로 서버가 밀어 주는 스냅샷·그래프·칩·로그를 반영한다.
 * 소켓이 끊긴 동안은 1.5초 주기 `/api/monitor/state` 폴링으로 돌아간다. '화면 멈춤' 체크 시 둘 다 반영을 멈춘다.
 */
export default function MonitorPage() {
  const { isAdmin } = useAuth();
  // 최신 모니터 스냅샷, 오류, 그래프 대상 MAC, 폴링 일시 정지, 명령 대상 체크 Set, 로그 필터, 미수신 MAC 수동 입력
  const [state, setState] = useState<MonitorState | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [device, setDevice] = useState("");
  const [paused, setPaused] = useState(false);
  const [checked, setChecked] = useState<Set<string>>(new Set());
  const [logMac, setLogMac] = useState("");
  const [manualMac, setManualMac] = useState("");

  // 상단 연결 바 폼(연결 중에는 서버 실제 값으로 동기화·잠금)
  const [conn, setConn] = useState({ host: "mosquitto", port: "1883", topic: "V/#,D/#", qos: "1", csv_enabled: true });
  const [connInit, setConnInit] = useState(false);
  const connAct = useAction();

  // 전체 스냅샷 반영 + 연결 바 폼 동기화(REST 폴링·WebSocket 공용)
  const applyState = (res: MonitorState) => {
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
  };

  // 선택 대상 MAC의 최신 상태·그래프·로그 스냅샷을 서버에서 조회한다(소켓이 없을 때의 폴백).
  const load = async () => {
    try {
      applyState(await api.get<MonitorState>(`/api/monitor/state${device ? `?device=${encodeURIComponent(device)}` : ""}`));
    } catch (err) {
      setError(err);
    }
  };

  const pausedRef = useRef(paused);
  pausedRef.current = paused;
  const onSocket = (msg: MonitorSocketMessage) => {
    if (pausedRef.current) return;
    if (msg.type === "state" && msg.data) {
      applyState(msg.data as unknown as MonitorState);
    } else if (msg.type === "graph" && msg.data) {
      setState((prev) => (prev ? ({ ...prev, ...(msg.data as Partial<MonitorState>) } as MonitorState) : prev));
    } else if (msg.type === "events") {
      setState((prev) => (prev ? mergeEvents(prev, msg) : prev));
    } else if (msg.type === "unavailable") {
      setError(new Error(msg.message || "수신 서버 상태를 가져오지 못했습니다."));
    }
  };
  const socket = useMonitorSocket(device, true, onSocket);
  const live = socket.status === "open";

  useEffect(() => {
    if (!live) void load();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [device]);
  // 화면 멈춤을 풀면 최신 스냅샷부터 다시 받는다.
  useEffect(() => {
    if (!paused) socket.resync();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [paused]);
  usePolling(load, 1500, !paused && !live);

  const macs = useMemo(() => {
    const all = new Set<string>([...(state?.graph_devices || []), ...(state?.devices || [])]);
    return [...all].sort();
  }, [state]);

  const graphMacs = useMemo(() => [...(state?.graph_devices || [])].sort(), [state]);
  const activeTarget = device || state?.target || "";
  const logs = (state?.logs || []).filter((l) => !logMac || !l.mac || l.mac === logMac);
  const lastLog = logs[logs.length - 1];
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
            <span className={`pill ${live ? "on" : "wait"}`} title={live ? "서버가 실시간으로 밀어 줌(WebSocket)" : "1.5초 주기 조회(WebSocket 재연결 중)"}>
              {live ? "LIVE" : "POLL"}
            </span>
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
        <section className="card mon-mac-card">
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
                    {state?.collect_pending?.[mac] && (
                      <span className="collect-badge" title="MODE 1 수집: 센서 데이터를 정해진 수만큼 받으면 retain을 자동 삭제합니다">
                        수집 retain 자동 삭제 대기 {state.collect_pending[mac].packets}/{state.collect_pending[mac].need}
                      </span>
                    )}
                  </div>
                  <div className="right" style={{ display: "flex", flexDirection: "column", alignItems: "flex-end", gap: 2 }}>
                    <span className="mac-chip-count">{arrival?.count ?? 0}</span>
                    <span className="muted" style={{ fontSize: 10, whiteSpace: "nowrap" }} title="마지막 수신 시각">
                      {arrival?.last || ""}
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
            MAC 칩 클릭: 그래프 표시 · 체크: 명령 대상
            <Help>MAC 칩을 클릭하거나 아래 '그래프 장치'에서 고르면 그래프에 표시됩니다. 체크한 MAC 전체(최대 100대)가 센서 명령 대상입니다.</Help>
          </p>
        </section>

        <CommandPanel
          targets={[...new Set([...checked, ...parseMacs(manualMac)])].sort()}
          manualMac={manualMac}
          setManualMac={setManualMac}
          activeTarget={activeTarget}
          activeName={activeTarget ? state?.names[activeTarget] || "" : ""}
          profiles={state?.profiles || {}}
          retainState={activeTarget ? state?.retain_state[activeTarget] : undefined}
          savedConfig={activeTarget ? state?.configs[activeTarget] : undefined}
          collectPending={state?.collect_pending || {}}
          isAdmin={isAdmin}
          onNamed={() => void load()}
        />
      </div>

      {/* 3. 최신 그래프 (풀 폭 2열). 그래프 장치: 데이터가 들어온 MAC 중에서 고르며, '최근 수신'은 마지막에 수신한 MAC을 따라간다. */}
      <section className="card">
        <div className="row center">
          <label className="row center" style={{ gap: 8 }}>
            <b>그래프 장치</b>
            <select value={device} style={{ minWidth: 280 }} onChange={(e) => setDevice(e.target.value)}>
              <option value="">최근 수신{!device && state?.target ? ` · ${state.target}` : ""}</option>
              {graphMacs.map((m) => (
                <option key={m} value={m}>
                  {state?.names[m] ? `${state.names[m]} (${m})` : m}
                  {state?.arrivals[m]?.last ? ` · ${state.arrivals[m].last}` : ""}
                </option>
              ))}
              {device && !graphMacs.includes(device) && <option value={device}>{device} · 수신 데이터 없음</option>}
            </select>
          </label>
          <span className="muted small">데이터가 들어온 센서 {graphMacs.length}대</span>
        </div>
      </section>
      {device && state && !graphMacs.includes(device) ? (
        <section className="card">
          <div className="empty">{device}에서 받은 데이터가 아직 없습니다. 데이터가 들어오면 그래프가 나타납니다.</div>
        </section>
      ) : (
        <LatestGraphs state={state} />
      )}

      {/* 4. 수신 로그: 스크롤 위치와 상관없이 보는 떠 있는 창 */}
      <FloatingWindow
        storageKey="monitor-log-window"
        title={
          <>
            수신 로그 <small className="muted">{logs.length}줄</small>
          </>
        }
        summary={lastLog ? `${lastLog.at} ${lastLog.text}` : ""}
        expandedTools={
          <>
            <select value={logMac} aria-label="로그 MAC" onChange={(e) => setLogMac(e.target.value)}>
              <option value="">전체 MAC</option>
              {macs.map((m) => (
                <option key={m} value={m}>
                  {state?.names[m] ? `${state.names[m]} (${m})` : m}
                </option>
              ))}
            </select>
            {isAdmin && <ClearLogsButton onDone={() => void load()} />}
          </>
        }
        tools={
          <label className="check">
            <input type="checkbox" checked={paused} onChange={(e) => setPaused(e.target.checked)} />
            <span>화면 멈춤</span>
          </label>
        }
      >
        <LogBox key={logMac} logs={logs} />
      </FloatingWindow>
    </div>
  );
}

/**
 * 수신 로그 본문. 오래된 것부터 아래로 쌓고, 맨 아래를 보고 있으면 새 로그를 따라 내려간다.
 * 위로 올려 지난 로그를 보는 동안에는 스크롤을 움직이지 않는다(맨 아래로 내리면 다시 따라간다).
 */
function LogBox({ logs }: { logs: MonitorState["logs"] }) {
  const ref = useRef<HTMLDivElement>(null);
  const follow = useRef(true);
  useLayoutEffect(() => {
    const el = ref.current;
    if (el && follow.current) el.scrollTop = el.scrollHeight;
  }, [logs]);
  // 창 크기를 바꿔도 맨 아래를 유지한다.
  useEffect(() => {
    const el = ref.current;
    if (!el) return undefined;
    const ob = new ResizeObserver(() => {
      if (follow.current) el.scrollTop = el.scrollHeight;
    });
    ob.observe(el);
    return () => ob.disconnect();
  }, []);
  return (
    <div
      ref={ref}
      className="log-box"
      style={{ background: "#12202e", color: "#d7e4f0" }}
      onScroll={(e) => {
        const el = e.currentTarget;
        follow.current = el.scrollHeight - el.scrollTop - el.clientHeight < 24;
      }}
    >
      {logs.map((l, i) => (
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
  );
}

/** "AA..., BB..." 처럼 쉼표·공백으로 적은 MAC 목록(미수신 센서 직접 입력). */
function parseMacs(text: string): string[] {
  return text
    .split(/[\s,;]+/)
    .map((m) => m.trim().toUpperCase().replace(/[:-]/g, ""))
    .filter((m) => m.length > 0);
}

/** 센서의 retain 설정 객체에서 요약 한 줄 텍스트(모드/센서타입·주기 등)를 생성한다. */
function configText(cfg: Record<string, unknown>): string {
  if ("MODE" in cfg) return `초음파 MODE ${cfg.MODE} · ${cfg.SENSING_PERIOD ?? "-"}초`;
  if ("SENSORTYPE" in cfg) return `SENSORTYPE ${cfg.SENSORTYPE} · ${cfg.SENSING_PERIOD ?? "-"}초`;
  return Object.entries(cfg)
    .slice(0, 3)
    .map(([k, v]) => `${k}=${v}`)
    .join(" ");
}

/** 관리자용 수신 로그 버퍼 비우기 버튼 컴포넌트(`POST /api/monitor/logs/clear`). */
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

/**
 * 선택된 대상 MAC의 최신 수신 데이터 종류(초음파 vs 진동)에 따라 적절한 실시간 그래프 섹션을 렌더링한다.
 */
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
  return (
    <VibrationGraphs
      target={target}
      targetName={state?.names[target]}
      receivedAt={latest.received_at}
      computed={computed}
      register={register}
      charts={charts}
      kind={computed?.sensorType === "PIEZO" ? "PIEZO" : "ADXL"}
    />
  );
}

const SHARED_KEYS: (keyof VibOpts)[] = ["psd", "psdSegment", "psdOverlap", "psdTarget", "logX", "logY"];

/**
 * 실시간 진동 그래프 설정(레거시 POST /api/monitor/view): 단위·창·필터·PSD·로그 축(보정값은 읽기 전용, 항상 공식 기준).
 * 사용자별로 서버에 저장되고, 이후 모니터 그래프 계산에 바로 쓰인다(분석 화면 서랍과 같은 칸).
 */
function MonitorViewPanel({ kind, factor }: { kind: VibKind; factor?: string }) {
  const defaults = useLoad((signal) => api.get<AnalysisDefaults>("/api/analysis/defaults", { signal }), []);
  const saved = useLoad((signal) => api.get<{ options: Record<string, unknown> }>("/api/monitor/view", { signal }), []);
  const [view, setView] = useState<Record<VibKind, VibOpts> | null>(null);
  const toast = useToast();
  const first = useRef(true);

  useEffect(() => {
    if (!defaults.data || !saved.data || view) return;
    const s = saved.data.options || {};
    setView({ PIEZO: optsFromSaved(defaults.data, "PIEZO", s), ADXL: optsFromSaved(defaults.data, "ADXL", s) });
  }, [defaults.data, saved.data, view]);

  // 바꾸면 0.6초 뒤 저장 → 다음 상태 조회부터 새 옵션으로 계산
  useEffect(() => {
    if (!view || !defaults.data) return;
    if (first.current) {
      first.current = false;
      return;
    }
    const timer = window.setTimeout(() => {
      const shown = view[kind];
      const options = { ...buildOptions(defaults.data, "ADXL", view.ADXL), piezo: buildOptions(defaults.data, "PIEZO", view.PIEZO).piezo };
      Object.assign(options, {
        fft_log_x: shown.logX,
        fft_log_y: shown.logY,
        fft_avg: false,
        psd: { on: shown.psd, segment: shown.psdSegment, overlap: Number(shown.psdOverlap), target: Number(shown.psdTarget) },
      });
      api
        .post("/api/monitor/view", { options })
        .then(() => notifyMonitorViewSaved())
        .catch((err) => toast.error(err));
    }, 600);
    return () => window.clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [view]);

  const setOpts = (o: VibOpts) => {
    if (!view) return;
    const other: VibKind = kind === "PIEZO" ? "ADXL" : "PIEZO";
    const synced = { ...view[other] } as VibOpts;
    SHARED_KEYS.forEach((k) => {
      (synced as unknown as Record<string, unknown>)[k] = o[k];
    });
    setView({ ...view, [kind]: o, [other]: synced } as Record<VibKind, VibOpts>);
  };
  const reset = () => {
    if (!defaults.data) return;
    setView({ PIEZO: optsFromSaved(defaults.data, "PIEZO", {}), ADXL: optsFromSaved(defaults.data, "ADXL", {}) });
  };

  return (
    <details className="mon-view">
      <summary>실시간 그래프 설정 · {kind === "PIEZO" ? "PIEZO" : "MEMS"} (단위 · 필터 · 창 · PSD · 로그 축)</summary>
      {view ? (
        <div className="drawer-page">
          <div className="row center" style={{ justifyContent: "space-between" }}>
            <span className="hint">
              내 계정에만 저장됩니다.
              <Help>다음 수신 그래프부터 적용되고 다른 사용자 화면에는 영향이 없습니다. 보정값은 저장하지 않고 항상 설정의 공식 기준을 씁니다.</Help>
            </span>
            <button type="button" className="ghost small" onClick={reset}>
              기본값
            </button>
          </div>
          <VibSettingsFields kind={kind} opts={view[kind]} setOpts={setOpts} defaults={defaults.data} windowFactor={factor} lockCalibration />
        </div>
      ) : (
        <div className="empty">설정을 불러오는 중…</div>
      )}
    </details>
  );
}

/**
 * 실시간 진동(RAW · FFT/PSD) 그래프 2열 카드, 사용자별 뷰 설정 접이식 패널, IFFT 검증 모달을 렌더링한다.
 */
function VibrationGraphs({
  target,
  targetName,
  receivedAt,
  computed,
  register,
  charts,
  kind,
}: {
  target: string;
  targetName?: string;
  receivedAt: string;
  computed: VibrationResult | undefined;
  register: (name: string) => (c: GraphChart | null) => void;
  charts: Record<string, GraphChart | null>;
  kind: VibKind;
}) {
  const [check, setCheck] = useState<Record<string, unknown> | null>(null);
  const { busy, run } = useAction();
  const raw: SeriesSpec[] = vibRawSeries(computed);
  const fft: SeriesSpec[] = vibFftSeries(computed);
  return (
    <div className="page">
      <div className="row center">
        <b>{targetName ? `${targetName} (${target})` : target}</b>
        <span className="muted small">
          {computed?.sensorType || "진동"} · 수신 {receivedAt}
        </span>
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
      <MonitorViewPanel kind={kind} factor={computed?.window_factor} />
      {!computed && <div className="note">진동 신호 계산 결과를 불러오지 못해 그래프를 그리지 못했습니다. 수집은 계속됩니다.</div>}
      {computed && <VibResultInfo result={computed} />}
      <div className="grid two">
        <GraphCard title="RAW" series={raw} xLabel={xText(computed?.x_label)} yLabel={yText(computed?.y_label)} height={300} onChart={register("RAW")} />
        <GraphCard
          title={computed?.psd?.on ? "PSD (Welch)" : "FFT"}
          series={fft}
          xLabel={xText(computed?.fft_x_label)}
          yLabel={yText(computed?.fft_label)}
          logX={!!computed?.fft_log_x}
          logY={!!computed?.fft_log_y}
          height={300}
          onChart={register("FFT")}
        />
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

/** `POST /api/monitor/fft-check` IFFT 역변환 오차 검증 결과를 PASS/FAIL 요약 텍스트로 표시한다. */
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

/**
 * MQTT retain(`S/{MAC}`) 센서 설정 명령 생성·미리보기·전송 및 JSON 직접 편집/retain 조회 패널.
 * 초음파(`MODE`, `COMMPATH`, `SENSING_PERIOD`)와 진동(`SENSORTYPE`, `Fs+N`, `G Range`/`PIEZO GAIN`) 폼을 지원한다.
 */
function CommandPanel({
  targets,
  manualMac,
  setManualMac,
  activeTarget,
  activeName,
  profiles,
  retainState,
  savedConfig,
  collectPending,
  isAdmin,
  onNamed,
}: {
  targets: string[];
  manualMac: string;
  setManualMac: (v: string) => void;
  activeTarget: string;
  activeName: string;
  profiles: Record<string, string[]>;
  retainState?: { state: string; at?: string; detail?: string };
  savedConfig?: Record<string, unknown>;
  collectPending: MonitorState["collect_pending"];
  isAdmin: boolean;
  onNamed: () => void;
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
  const [sendText, setSendText] = useState("");
  const [result, setResult] = useState<CommandResult | null>(null);
  const [nameText, setNameText] = useState(activeName);
  const { busy, run } = useAction();
  useEffect(() => setNameText(activeName), [activeTarget, activeName]);

  // 보낼 JSON 칸: 직접 고칠 수 있다. 바이트는 줄바꿈 없는 JSON + 종료 문자 기준.
  let sendParsed: Record<string, unknown> | null = null;
  let sendError = "";
  if (sendText.trim()) {
    try {
      const v = JSON.parse(sendText) as unknown;
      if (v && typeof v === "object" && !Array.isArray(v) && Object.keys(v as object).length) sendParsed = v as Record<string, unknown>;
      else sendError = "비어 있지 않은 JSON 객체여야 합니다.";
    } catch (err) {
      sendError = `JSON 형식 오류: ${(err as Error).message}`;
    }
  }
  const sendBytes = sendParsed ? new TextEncoder().encode(JSON.stringify(sendParsed)).length + 1 : 0;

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
      const res = await api.post<{ payload: unknown; bytes: number; note: string }>("/api/monitor/command/preview", body("apply"));
      setPreview(res);
      setSendText(JSON.stringify(res.payload, null, 2));
    });

  const sendRaw = () =>
    run(async () => {
      if (!targets.length) throw new Error("명령을 보낼 센서를 체크하거나 MAC을 직접 입력하세요.");
      if (!sendParsed) throw new Error(sendError || "보낼 JSON을 먼저 입력하세요.");
      if (sendBytes > 1024) throw new Error(`JSON이 ${sendBytes} B로 1024 B를 넘습니다.`);
      if (!window.confirm(`${targets.length}대에 아래 JSON을 그대로 retain 전송할까요?\n${JSON.stringify(sendParsed)}`)) return;
      const res = await api.post<CommandResult>("/api/monitor/command", { action: "raw", macs: targets, raw: sendParsed, label: "JSON 직접 전송" });
      setResult(res);
      const failed = res.results.filter((r) => !r.ok).length;
      if (failed) toast.error(new Error(`${res.results.length}대 중 ${failed}대 전송 실패`));
      else toast.ok(`${res.results.length}대에 JSON을 전송했습니다.`);
    });

  const copyRetain = () => {
    if (!savedConfig) {
      toast.error(new Error("선택된 센서의 현재 retain 기록이 없습니다."));
      return;
    }
    setSendText(JSON.stringify(savedConfig, null, 2));
    setPreview(null);
    setJsonTab("send");
  };

  const saveName = () =>
    run(async () => {
      if (!activeTarget) throw new Error("이름을 붙일 센서를 왼쪽 목록에서 클릭하세요.");
      const name = nameText.trim();
      if (name) await api.patch(`/api/devices/${encodeURIComponent(activeTarget)}`, { displayName: name });
      else await api.del(`/api/devices/${encodeURIComponent(activeTarget)}/name`);
      toast.ok(name ? `${activeTarget} 이름을 '${name}'(으)로 저장했습니다.` : `${activeTarget} 이름을 지웠습니다.`);
      onNamed();
    });

  const send = (action: string, confirmText?: string) =>
    run(async () => {
      if (!targets.length) throw new Error("명령을 보낼 센서를 왼쪽 목록에서 체크하거나 MAC을 직접 입력하세요.");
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
              <option value="0">0 정지 (STOP 3단계)</option>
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

      <div className="cmd-grid" style={{ marginTop: 6 }}>
        <label className="field" style={{ gridColumn: "1 / -1" }}>
          <span>MAC 직접 입력 (아직 수신되지 않은 센서 · 쉼표로 여러 개)</span>
          <input value={manualMac} placeholder="예: 0080E1AABBCC, 0080E1DDEEFF" onChange={(e) => setManualMac(e.target.value)} />
        </label>
        {isAdmin && (
          <div className="row center" style={{ gridColumn: "1 / -1", gap: 6 }}>
            <label className="field grow">
              <span>표시 이름 · {activeTarget || "그래프 대상 센서를 클릭하세요"}</span>
              <input value={nameText} disabled={!activeTarget} maxLength={100} placeholder="예: 1호기 펌프 모터" onChange={(e) => setNameText(e.target.value)} />
            </label>
            <button type="button" className="ghost self-end" disabled={busy || !activeTarget || nameText.trim() === activeName} onClick={() => void saveName()}>
              이름 저장
            </button>
          </div>
        )}
      </div>

      <div className="cmd-actions">
        {sensor === "ULTRASONIC" ? (
          <button type="button" className="go" disabled={busy || !targets.length} onClick={() => void send("apply", `${targets.length}대에 MODE ${form.ultra_mode} 명령을 보낼까요?`)}>
            설정 적용
          </button>
        ) : (
          <>
            <button
              type="button"
              className="go"
              disabled={busy || !targets.length || form.sensor_type === "0"}
              onClick={() => void send("start", `${targets.length}대에 START를 보낼까요?`)}
            >
              START
            </button>
            <button
              type="button"
              disabled={busy || !targets.length}
              onClick={() => void (form.sensor_type === "0" ? send("stop", `SENSORTYPE 0: ${targets.length}대를 STOP(정지 → retain 삭제 → 일반) 할까요?`) : send("apply"))}
            >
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
          {jsonTab === "send" && sendParsed && (
            <span className={`small ${sendBytes > 1024 ? "error-text" : "muted"}`}>
              {sendBytes} / 1024 B {preview?.note ? `· ${preview.note}` : ""}
            </span>
          )}
        </div>
        {jsonTab === "send" ? (
          <>
            <textarea
              className={`json-edit${sendError ? " bad" : ""}`}
              value={sendText}
              spellCheck={false}
              placeholder="‘JSON 미리보기’를 누르거나 ‘현재 retain → 보낼 JSON’으로 채운 뒤 직접 고칠 수 있습니다."
              onChange={(e) => setSendText(e.target.value)}
            />
            {sendError && <p className="error-text small">{sendError}</p>}
            <div className="row" style={{ gap: 6, marginTop: 6 }}>
              <button type="button" className="ghost small" disabled={busy || !sendParsed || !targets.length} onClick={() => void sendRaw()}>
                이 JSON 그대로 전송
              </button>
              <button type="button" className="ghost small" disabled={!savedConfig} onClick={copyRetain}>
                현재 retain → 보낼 JSON
              </button>
              <button type="button" className="ghost small" disabled={!sendText} onClick={() => setSendText("")}>
                비우기
              </button>
            </div>
          </>
        ) : (
          <>
            {activeTarget && collectPending[activeTarget] && (
              <div className="collect-badge" style={{ marginBottom: 6 }}>
                MODE 1 수집 중 · 센서 데이터 {collectPending[activeTarget].packets}/{collectPending[activeTarget].need}건 받으면 retain 자동 삭제 (시작{" "}
                {collectPending[activeTarget].since || "-"})
              </div>
            )}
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

const MAX_LOGS = 300;

/** WebSocket `events`(패킷 칩 요약·로그)를 현재 스냅샷에 합친다. 전체 스냅샷은 서버가 주기적으로 다시 보낸다. */
function mergeEvents(prev: MonitorState, msg: MonitorSocketMessage): MonitorState {
  const chips = msg.chips || [];
  const logs = (msg.logs || []) as unknown as MonitorState["logs"];
  if (!chips.length && !logs.length) return prev;
  const arrivals = { ...prev.arrivals };
  const devices = [...prev.devices];
  let messages = prev.messages;
  for (const c of chips) {
    const mac = String(c.mac || "");
    if (!mac) continue;
    arrivals[mac] = { count: Number(c.count ?? arrivals[mac]?.count ?? 0), last: String(c.last ?? arrivals[mac]?.last ?? "") };
    if (!devices.includes(mac)) devices.push(mac);
    if (typeof c.messages === "number") messages = Math.max(messages, c.messages);
  }
  const merged = logs.length ? [...prev.logs, ...logs].slice(-MAX_LOGS) : prev.logs;
  return { ...prev, arrivals, devices, messages, logs: merged };
}
