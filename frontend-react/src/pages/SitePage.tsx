/**
 * 센서 현황 (기존 web_db / web_ultrasonic site.html + site.css + site.js 이식).
 * - 상단: 진동 / 초음파 묶음 한 줄 요약 카드(총 개수 · 상태 칩 · 수신 칩) + live-dot + 새로고침/편집/목록 토글
 * - 좌측: 평면도 탭(문제 배지) + 휠 줌/드래그 패닝 + 배율 무관 고정 크기 SVG 마커 + 하단 범례(ⓘ 판정 기준)
 * - 우측: 접이식 패널(센서 / 최근 알림 탭, 실시간 검색, 확인 처리)
 * - 클릭: 플로팅 정보 카드(센서 사진 · 알림 배너 · 상세 정보 · 바로가기)
 * - 평면도/배치 편집은 설정 > 평면도 배치(/settings?tab=plan)에서 수행
 */
import { useEffect, useMemo, useRef, useState, type PointerEvent as RPointerEvent, type WheelEvent } from "react";
import { Link } from "react-router-dom";
import { api } from "../api/client";
import type { FloorPlan, Placement, SiteEvent, SiteSensor, SiteStatus } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { BatteryBadge, isLowBattery, SensorKindSvg } from "../components/SensorIcons";
import { ErrorBox, useAction, useLoad, usePolling, useToast } from "../components/ui";
import { isUltra, sensorKind } from "../lib/devices";
import { ago, fmtTime, num, STATE_LABEL } from "../lib/format";

type GroupFilter = "" | "vib" | "ultra";
type SideTab = "sensors" | "events";

const PROBLEM_STATES = new Set(["alarm", "lost", "warn", "late"]);
const LEGEND_STATES = ["alarm", "lost", "warn", "late", "caution", "good", "ok", "idle"] as const;
const RULE_TOOLTIP =
  "판정 우선순위: 위험(빨강) > 미수신(진회색) > 경고(주황) > 지연(노랑) > 주의(올리브) > 양호(초록) > 정상(청록) > 확인 불가(연회색)\n" +
  "• 진동: ISO 20816-3 SRSS mm/s RMS 구간 판정\n" +
  "• 초음파: 실시간 AI 추론 점수 ≥ 임계치 시 위험";

function metricText(s: SiteSensor): string {
  if (isUltra(s.lastSensor)) {
    if (s.aiScore === null || s.aiScore === undefined) return "추론 없음";
    return `점수 ${num(s.aiScore, 4)} / ${num(s.aiThreshold, 4)}`;
  }
  if (s.vibeSrssMms === null || s.vibeSrssMms === undefined) return "통계 없음";
  return `${num(s.vibeSrssMms, 2)} mm/s`;
}

export default function SitePage() {
  const { isAdmin, canOperate } = useAuth();
  const toast = useToast();
  const status = useLoad((signal) => api.get<SiteStatus>("/api/site/status", { signal }), []);
  const plans = useLoad((signal) => api.get<{ plans: FloorPlan[]; placements: Placement[] }>("/api/site/plans", { signal }), []);
  const [includeAcked, setIncludeAcked] = useState(false);
  const events = useLoad(
    (signal) => api.get<{ items: SiteEvent[] }>(`/api/site/events?includeAcked=${includeAcked}&limit=100`, { signal }),
    [includeAcked],
  );

  const [groupFilter, setGroupFilter] = useState<GroupFilter>("");
  const [stateFilter, setStateFilter] = useState<string>("");
  const [selectedPlanId, setSelectedPlanId] = useState<number>(0);
  const [sideTab, setSideTab] = useState<SideTab>("sensors");
  const [search, setSearch] = useState("");
  const [listOpen, setListOpen] = useState<boolean>(() => localStorage.getItem("site-list-hidden") !== "1");
  const [updatedAt, setUpdatedAt] = useState<string>("");
  const [selected, setSelected] = useState<{ mac: string; x: number; y: number } | null>(null);

  // 평면도 줌·패닝
  const [zoom, setZoom] = useState(1);
  const [pan, setPan] = useState({ x: 0, y: 0 });
  const [panning, setPanning] = useState(false);
  const panStart = useRef<{ x: number; y: number; ox: number; oy: number } | null>(null);

  const refreshAll = async () => {
    const [s, e] = await Promise.all([
      api.get<SiteStatus>("/api/site/status"),
      api.get<{ items: SiteEvent[] }>(`/api/site/events?includeAcked=${includeAcked}&limit=100`),
    ]);
    status.setData(s);
    events.setData(e);
    setUpdatedAt(new Date().toLocaleTimeString("ko-KR", { hour12: false }));
  };

  useEffect(() => {
    if (status.data) setUpdatedAt(new Date().toLocaleTimeString("ko-KR", { hour12: false }));
  }, [status.data]);

  usePolling(refreshAll, 10000);

  const sensors = status.data?.sensors || [];
  const bySensor = useMemo(() => new Map(sensors.map((s) => [s.mac, s])), [sensors]);
  const planList = plans.data?.plans || [];
  const placements = plans.data?.placements || [];
  const receiver = status.data?.receiver;

  useEffect(() => {
    if (!planList.length) return;
    if (!planList.some((p) => p.id === selectedPlanId)) {
      setSelectedPlanId(planList[0].id);
    }
  }, [planList, selectedPlanId]);

  const toggleList = (next?: boolean) => {
    setListOpen((prev) => {
      const val = next === undefined ? !prev : next;
      localStorage.setItem("site-list-hidden", val ? "0" : "1");
      return val;
    });
  };

  const vibSensors = useMemo(() => sensors.filter((s) => !isUltra(s.lastSensor)), [sensors]);
  const ultraSensors = useMemo(() => sensors.filter((s) => isUltra(s.lastSensor)), [sensors]);

  const matchesFilter = (s: SiteSensor) => {
    if (groupFilter === "vib" && isUltra(s.lastSensor)) return false;
    if (groupFilter === "ultra" && !isUltra(s.lastSensor)) return false;
    if (stateFilter && s.state !== stateFilter) return false;
    return true;
  };

  const toggleChip = (grp: GroupFilter, st: string) => {
    if (groupFilter === grp && stateFilter === st) {
      setGroupFilter("");
      setStateFilter("");
    } else {
      setGroupFilter(grp);
      setStateFilter(st);
    }
  };

  const currentPlan = planList.find((p) => p.id === selectedPlanId) || null;
  const planMarkers = useMemo(
    () => placements.filter((pl) => pl.planId === currentPlan?.id),
    [placements, currentPlan?.id],
  );
  const placementByMac = useMemo(() => new Map(placements.map((pl) => [pl.mac, pl])), [placements]);
  const planNameById = useMemo(() => new Map(planList.map((p) => [p.id, p.name])), [planList]);

  const filteredList = useMemo(() => {
    const q = search.trim().toLowerCase();
    return sensors.filter((s) => {
      if (!matchesFilter(s)) return false;
      if (!q) return true;
      return (
        (s.displayName || "").toLowerCase().includes(q) ||
        s.mac.toLowerCase().includes(q) ||
        (s.location || "").toLowerCase().includes(q)
      );
    });
  }, [sensors, groupFilter, stateFilter, search]);

  const unackedEvents = useMemo(
    () => (events.data?.items || []).filter((e) => !e.ackedAt),
    [events.data],
  );

  const openSensorCard = (mac: string, clientX?: number, clientY?: number) => {
    const pl = placementByMac.get(mac);
    if (pl && pl.planId !== selectedPlanId) {
      setSelectedPlanId(pl.planId);
      setZoom(1);
      setPan({ x: 0, y: 0 });
    }
    const vw = window.innerWidth;
    const vh = window.innerHeight;
    const x = Math.max(12, Math.min(vw - 336, (clientX ?? vw / 2 - 160) + 14));
    const y = Math.max(64, Math.min(vh - 420, (clientY ?? 140) - 20));
    setSelected({ mac, x, y });
  };

  const applyZoom = (next: number) => {
    const clamped = Math.max(1, Math.min(4, Math.round(next * 100) / 100));
    setZoom(clamped);
    if (clamped <= 1) setPan({ x: 0, y: 0 });
  };

  const onWheel = (e: WheelEvent<HTMLDivElement>) => {
    e.preventDefault();
    applyZoom(zoom + (e.deltaY < 0 ? 0.25 : -0.25));
  };

  const onPanDown = (e: RPointerEvent<HTMLDivElement>) => {
    if (zoom <= 1) return;
    if ((e.target as HTMLElement).closest(".sensor-marker, .zoom-tools")) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    panStart.current = { x: e.clientX, y: e.clientY, ox: pan.x, oy: pan.y };
    setPanning(true);
  };

  const onPanMove = (e: RPointerEvent<HTMLDivElement>) => {
    if (!panStart.current) return;
    setPan({
      x: panStart.current.ox + (e.clientX - panStart.current.x),
      y: panStart.current.oy + (e.clientY - panStart.current.y),
    });
  };

  const onPanUp = () => {
    panStart.current = null;
    setPanning(false);
  };

  const selectedSensor = selected ? bySensor.get(selected.mac) || null : null;

  return (
    <div className="site-scope site-main">
      {/* 상단: 진동/초음파 묶음 요약 카드 + 메타 도구 */}
      <section className="site-top">
        <div className="status-tiles">
          <SummaryGroupCard
            title="진동"
            subtitle="ADXL · PIEZO"
            sensors={vibSensors}
            groupKey="vib"
            activeGroup={groupFilter}
            activeState={stateFilter}
            statusStates={["alarm", "warn", "caution", "good"]}
            linkStates={["lost", "late", "ok", "idle"]}
            onToggle={toggleChip}
          />
          <SummaryGroupCard
            title="초음파"
            subtitle="AI 진단"
            sensors={ultraSensors}
            groupKey="ultra"
            activeGroup={groupFilter}
            activeState={stateFilter}
            statusStates={["alarm", "good"]}
            linkStates={["lost", "late", "ok", "idle"]}
            onToggle={toggleChip}
          />
        </div>
        <div className="site-meta">
          <span
            className={`live-dot${receiver?.connected ? " on" : ""}`}
            title={
              receiver
                ? `수신 ${receiver.connected ? "연결됨" : receiver.active ? "재연결 중" : "끊김"} · DB ${receiver.dbOk ? "정상" : "확인 필요"}`
                : "수신 확인 중"
            }
          />
          <span className="hint">{updatedAt ? `갱신 ${updatedAt}` : "불러오는 중…"}</span>
          <button type="button" className="icon-btn" title="지금 새로고침" aria-label="새로고침" onClick={() => void refreshAll()}>
            ↻
          </button>
          {isAdmin && (
            <Link className="icon-btn" to="/settings?tab=plan" title="평면도·센서 배치 편집(설정)" aria-label="배치 편집">
              ⚙
            </Link>
          )}
          <button
            type="button"
            className="icon-btn"
            aria-pressed={listOpen}
            title={listOpen ? "센서 목록 숨기기" : "센서 목록 보이기"}
            aria-label="센서 목록 토글"
            onClick={() => toggleList()}
          >
            ☰
          </button>
        </div>
      </section>

      {receiver && !receiver.connected && (
        <div className="site-banner">
          실시간 수신 연결이 꺼져 있습니다({receiver.active ? "재연결 시도 중" : "연결 끊김"}).{" "}
          {canOperate && <Link to="/monitor">센서 수신 모니터에서 연결 확인 →</Link>}
        </div>
      )}

      <ErrorBox error={status.error || plans.error} onRetry={() => (status.reload(), plans.reload())} />

      {/* 메인: 평면도 + 우측 접이식 목록/알림 */}
      <div className={`site-layout${listOpen ? "" : " list-hidden"}`}>
        <section className="card site-plan-card">
          {planList.length > 0 && (
            <div className="site-tabs" role="tablist">
              {planList.map((p) => {
                const onPlan = placements.filter((pl) => pl.planId === p.id);
                const problemCnt = onPlan.filter((pl) => {
                  const s = bySensor.get(pl.mac);
                  return s && PROBLEM_STATES.has(s.state);
                }).length;
                const worst = onPlan.some((pl) => bySensor.get(pl.mac)?.state === "alarm")
                  ? "alarm"
                  : onPlan.some((pl) => bySensor.get(pl.mac)?.state === "lost")
                    ? "lost"
                    : "warn";
                return (
                  <button
                    key={p.id}
                    type="button"
                    role="tab"
                    className={`site-tab${currentPlan?.id === p.id ? " active" : ""}`}
                    onClick={() => {
                      setSelectedPlanId(p.id);
                      setZoom(1);
                      setPan({ x: 0, y: 0 });
                    }}
                  >
                    <span className="tab-name">{p.name}</span>
                    <small>{onPlan.length}</small>
                    {problemCnt > 0 && <span className={`tab-badge state-c-${worst}`}>{problemCnt}</span>}
                  </button>
                );
              })}
            </div>
          )}

          {!currentPlan ? (
            <div className="site-empty">
              <p>
                <strong>표시할 평면도가 없습니다.</strong>
              </p>
              <p className="hint">
                {isAdmin ? (
                  <>
                    <Link to="/settings?tab=plan">설정 → 평면도 배치</Link>에서 평면도를 올리고 센서를 배치하면 여기에 표시됩니다.
                  </>
                ) : (
                  "할당된 센서가 배치된 평면도가 아직 없습니다. 오른쪽 목록에서 센서 상태를 확인하세요."
                )}
              </p>
            </div>
          ) : (
            <div
              className={`site-plan-wrap${panning ? " panning" : ""}`}
              onWheel={onWheel}
              onPointerDown={onPanDown}
              onPointerMove={onPanMove}
              onPointerUp={onPanUp}
              onClick={(e) => {
                if (!(e.target as HTMLElement).closest(".sensor-marker")) setSelected(null);
              }}
            >
              <div className="zoom-tools">
                <button type="button" title="확대" onClick={() => applyZoom(zoom + 0.25)}>
                  +
                </button>
                <span>{Math.round(zoom * 100)}%</span>
                <button type="button" title="축소" onClick={() => applyZoom(zoom - 0.25)}>
                  −
                </button>
                <button
                  type="button"
                  title="전체 보기"
                  onClick={() => {
                    setZoom(1);
                    setPan({ x: 0, y: 0 });
                  }}
                >
                  ⤢
                </button>
              </div>
              <div
                className="site-plan-stage"
                style={
                  {
                    "--plan-ratio": `${currentPlan.width / Math.max(1, currentPlan.height)}`,
                    "--zoom": zoom,
                    transform: `translate(${pan.x}px, ${pan.y}px) scale(${zoom})`,
                  } as React.CSSProperties
                }
              >
                <img src={`/api/site/plans/${currentPlan.id}/image`} alt={currentPlan.name} draggable={false} />
                <div className="site-markers">
                  {planMarkers.map((pl) => {
                    const s = bySensor.get(pl.mac);
                    if (!s) return null;
                    const dim = !matchesFilter(s);
                    const lowBat = isLowBattery(s.lastBattery);
                    return (
                      <div
                        key={pl.mac}
                        className={`sensor-marker state-c-${s.state}${dim ? " dim" : ""}`}
                        style={{ left: `${pl.x * 100}%`, top: `${pl.y * 100}%` }}
                        title={`${s.displayName || s.mac} (${STATE_LABEL[s.state] || s.state}) · ${metricText(s)}`}
                        onClick={(e) => {
                          e.stopPropagation();
                          openSensorCard(pl.mac, e.clientX, e.clientY);
                        }}
                      >
                        <span className="sensor-icon">
                          <span className="marker-dot">
                            <SensorKindSvg kind={sensorKind(s)} />
                          </span>
                          {lowBat && <span className="marker-battery" title={`배터리 부족 (${s.lastBattery})`}>!</span>}
                        </span>
                        <span className="marker-label">{s.displayName || s.mac}</span>
                      </div>
                    );
                  })}
                </div>
              </div>
            </div>
          )}

          {/* 범례 */}
          <div className="site-legend">
            {LEGEND_STATES.map((st) => (
              <span key={st} className={`state-c-${st}`}>
                <i />
                {STATE_LABEL[st]}
              </span>
            ))}
            <span className="legend-sep" />
            <span className="legend-battery">
              <b>!</b>배터리 부족
            </span>
            <span className="legend-sep" />
            <span className="legend-kind">
              <SensorKindSvg kind="ADXL" /> MEMS
            </span>
            <span className="legend-kind">
              <SensorKindSvg kind="PIEZO" /> PIEZO
            </span>
            <span className="legend-kind">
              <SensorKindSvg kind="ULTRASONIC" /> 초음파
            </span>
            <span className="legend-info" title={RULE_TOOLTIP} tabIndex={0}>
              ⓘ 판정 기준
            </span>
          </div>
        </section>

        {/* 우측 접이식 목록·알림 카드 */}
        <aside className="card site-list-card">
          <div className="list-tabs">
            <button type="button" className={sideTab === "sensors" ? "active" : ""} onClick={() => setSideTab("sensors")}>
              센서 <small>{filteredList.length}</small>
            </button>
            <button type="button" className={sideTab === "events" ? "active" : ""} onClick={() => setSideTab("events")}>
              최근 알림
              {unackedEvents.length > 0 && <span className="event-badge">{unackedEvents.length}</span>}
            </button>
            <button type="button" className="list-close" title="목록 숨기기" onClick={() => toggleList(false)}>
              »
            </button>
          </div>

          {sideTab === "sensors" ? (
            <>
              <input
                type="search"
                className="list-search"
                placeholder="이름·MAC·위치 검색"
                value={search}
                onChange={(e) => setSearch(e.target.value)}
              />
              <ul className="site-list">
                {filteredList.map((s) => {
                  const pl = placementByMac.get(s.mac);
                  const planName = pl ? planNameById.get(pl.planId) : null;
                  const lowBat = isLowBattery(s.lastBattery);
                  return (
                    <li
                      key={s.mac}
                      className={`list-item state-c-${s.state}`}
                      onClick={(e) => openSensorCard(s.mac, e.clientX - 340, e.clientY)}
                    >
                      <span className="list-icon">
                        <span className="marker-dot">
                          <SensorKindSvg kind={sensorKind(s)} />
                        </span>
                        {lowBat && <span className="marker-battery">!</span>}
                      </span>
                      <div className="list-main">
                        <strong>{s.displayName || s.mac}</strong>
                        <small>
                          {metricText(s)} · {ago(s.lastAt)}
                        </small>
                        <small>
                          {s.location || s.mac}
                          {planName ? ` · ${planName}` : ""}
                        </small>
                      </div>
                      <div className="list-side">
                        <span className={`list-state state-c-${s.state}`}>{STATE_LABEL[s.state] || s.state}</span>
                        <BatteryBadge value={s.lastBattery} />
                      </div>
                    </li>
                  );
                })}
                {!filteredList.length && (
                  <li className="list-empty">
                    {status.loading ? "불러오는 중…" : "조건에 맞는 센서가 없습니다."}
                  </li>
                )}
              </ul>
            </>
          ) : (
            <SiteEventsList
              items={events.data?.items || []}
              includeAcked={includeAcked}
              onToggleIncludeAcked={setIncludeAcked}
              canAck={canOperate}
              onAcked={() => {
                events.reload();
                toast.ok("알림을 확인 처리했습니다.");
              }}
              onOpen={(mac) => openSensorCard(mac)}
            />
          )}
        </aside>
      </div>

      {/* 플로팅 센서 정보 카드 */}
      {selected && selectedSensor && (
        <FloatingSensorCard
          sensor={selectedSensor}
          x={selected.x}
          y={selected.y}
          canOperate={canOperate}
          onClose={() => setSelected(null)}
        />
      )}
    </div>
  );
}

function SummaryGroupCard({
  title,
  subtitle,
  sensors,
  groupKey,
  activeGroup,
  activeState,
  statusStates,
  linkStates,
  onToggle,
}: {
  title: string;
  subtitle: string;
  sensors: SiteSensor[];
  groupKey: GroupFilter;
  activeGroup: GroupFilter;
  activeState: string;
  statusStates: string[];
  linkStates: string[];
  onToggle: (g: GroupFilter, st: string) => void;
}) {
  const counts = useMemo(() => {
    const m: Record<string, number> = {};
    for (const s of sensors) m[s.state] = (m[s.state] || 0) + 1;
    return m;
  }, [sensors]);

  const focused = activeGroup === groupKey;
  return (
    <div className={`sum-card${focused ? " focused" : ""}`}>
      <button
        type="button"
        className={`sum-head${focused && !activeState ? " active" : ""}`}
        onClick={() => onToggle(groupKey, "")}
      >
        <strong>{title}</strong>
        <small>{subtitle}</small>
        <span className="sum-total">
          <b>{sensors.length}</b>대
        </span>
      </button>
      <div className="sum-row">
        <span className="sum-label">상태</span>
        {statusStates.map((st) => {
          const n = counts[st] || 0;
          const active = focused && activeState === st;
          return (
            <button
              key={st}
              type="button"
              className={`sum-chip state-c-${st}${n === 0 ? " zero" : ""}${active ? " active" : ""}`}
              onClick={() => onToggle(groupKey, st)}
            >
              <i />
              {STATE_LABEL[st]}
              <b>{n}</b>
            </button>
          );
        })}
      </div>
      <div className="sum-row">
        <span className="sum-label">수신</span>
        {linkStates.map((st) => {
          const n = counts[st] || 0;
          const active = focused && activeState === st;
          return (
            <button
              key={st}
              type="button"
              className={`sum-chip state-c-${st}${n === 0 ? " zero" : ""}${active ? " active" : ""}`}
              onClick={() => onToggle(groupKey, st)}
            >
              <i />
              {STATE_LABEL[st]}
              <b>{n}</b>
            </button>
          );
        })}
      </div>
    </div>
  );
}

function SiteEventsList({
  items,
  includeAcked,
  onToggleIncludeAcked,
  canAck,
  onAcked,
  onOpen,
}: {
  items: SiteEvent[];
  includeAcked: boolean;
  onToggleIncludeAcked: (v: boolean) => void;
  canAck: boolean;
  onAcked: () => void;
  onOpen: (mac: string) => void;
}) {
  const { busy, run } = useAction();
  const [note, setNote] = useState("");
  const unacked = items.filter((i) => !i.ackedAt);

  return (
    <>
      <div className="event-tools">
        <label className="check">
          <input type="checkbox" checked={includeAcked} onChange={(e) => onToggleIncludeAcked(e.target.checked)} />
          <span>확인한 것도 보기</span>
        </label>
        {canAck && unacked.length > 0 && (
          <button
            type="button"
            className="ghost small"
            disabled={busy}
            onClick={() => void run(() => api.post("/api/site/events/ack", { all: true, note })).then(onAcked)}
          >
            모두 확인
          </button>
        )}
      </div>
      {canAck && unacked.length > 0 && (
        <input
          type="text"
          className="list-search"
          placeholder="조치 메모(선택 · 확인 시 저장)"
          value={note}
          maxLength={300}
          onChange={(e) => setNote(e.target.value)}
        />
      )}
      <ul className="site-list">
        {items.map((ev) => (
          <li
            key={ev.id}
            className={`event-item state-c-${ev.state}${ev.ackedAt ? " acked" : ""}`}
            onClick={() => onOpen(ev.mac)}
          >
            <span className="event-time">{fmtTime(ev.changedAt).slice(5, 16)}</span>
            <span className="event-name">{ev.displayName || ev.mac}</span>
            <span className="event-change">
              <i />
              {STATE_LABEL[ev.prevState] || ev.prevState} → <span>{STATE_LABEL[ev.state] || ev.state}</span>
              {ev.ackNote && ` · ${ev.ackNote}`}
            </span>
            {canAck && !ev.ackedAt && (
              <button
                type="button"
                className="event-ack"
                disabled={busy}
                onClick={(e) => {
                  e.stopPropagation();
                  void run(() => api.post("/api/site/events/ack", { ids: [ev.id], note })).then(onAcked);
                }}
              >
                확인
              </button>
            )}
          </li>
        ))}
        {!items.length && <li className="list-empty">최근 상태 변화 알림이 없습니다.</li>}
      </ul>
    </>
  );
}

function FloatingSensorCard({
  sensor,
  x,
  y,
  canOperate,
  onClose,
}: {
  sensor: SiteSensor;
  x: number;
  y: number;
  canOperate: boolean;
  onClose: () => void;
}) {
  const ultra = isUltra(sensor.lastSensor);
  const kind = sensorKind(sensor);
  return (
    <div className={`site-card state-c-${sensor.state}`} style={{ left: x, top: y }}>
      <div className="sc-card-head">
        <span className="list-icon">
          <span className="marker-dot">
            <SensorKindSvg kind={kind} />
          </span>
        </span>
        <strong title={sensor.mac}>{sensor.displayName || sensor.mac}</strong>
        <button type="button" className="card-close" aria-label="닫기" onClick={onClose}>
          ×
        </button>
      </div>
      <div className="card-state">
        <span className="state-chip">{STATE_LABEL[sensor.state] || sensor.state}</span>
        <span className="muted small">{ago(sensor.lastAt)}</span>
      </div>
      {PROBLEM_STATES.has(sensor.state) && (
        <Link className="card-alert" to={`/stats?tab=${ultra ? "ultrasonic" : "vibration"}&mac=${encodeURIComponent(sensor.mac)}`}>
          {ultra
            ? `초음파 이상 감지 (${num(sensor.aiScore, 4)} / 임계 ${num(sensor.aiThreshold, 4)}) · 통계 보기 →`
            : `진동 ${STATE_LABEL[sensor.state]} (${num(sensor.vibeSrssMms, 2)} mm/s) · 통계 보기 →`}
        </Link>
      )}
      {sensor.photoFile && (
        <a className="card-photo" href={`/api/devices/${encodeURIComponent(sensor.mac)}/photo`} target="_blank" rel="noreferrer">
          <img src={`/api/devices/${encodeURIComponent(sensor.mac)}/photo`} alt="센서 사진" />
        </a>
      )}
      <dl>
        <dt>MAC</dt>
        <dd className="mono">{sensor.mac}</dd>
        <dt>종류</dt>
        <dd>{kind || "-"}</dd>
        <dt>설치 위치</dt>
        <dd>{sensor.location || "-"}</dd>
        <dt>배터리</dt>
        <dd>{sensor.lastBattery ? <BatteryBadge value={sensor.lastBattery} /> : "-"}</dd>
        <dt>신호(RSSI)</dt>
        <dd>
          {sensor.lastRssi || "-"} {sensor.lastSsid ? `(${sensor.lastSsid})` : ""}
        </dd>
        <dt>마지막 수신</dt>
        <dd>{fmtTime(sensor.lastAt)}</dd>
        {ultra ? (
          <>
            <dt>AI 모델</dt>
            <dd>{sensor.aiModelName || "기본 모델"}</dd>
            <dt>추론 점수</dt>
            <dd>
              {num(sensor.aiScore, 4)} (임계 {num(sensor.aiThreshold, 4)})
            </dd>
          </>
        ) : (
          <>
            <dt>진동 SRSS</dt>
            <dd>
              {num(sensor.vibeSrssMms, 2)} mm/s (기준 {num(sensor.limitMmS ?? 4.5, 2)})
            </dd>
          </>
        )}
      </dl>
      <div className="card-links">
        <Link className="card-analyze" to={`/analysis?mac=${encodeURIComponent(sensor.mac)}`}>
          자세히 보기
        </Link>
        <Link to={`/stats?tab=${ultra ? "ultrasonic" : "vibration"}&mac=${encodeURIComponent(sensor.mac)}`}>통계</Link>
        {ultra && <Link to={`/models?mac=${encodeURIComponent(sensor.mac)}`}>진단모델</Link>}
        {canOperate && <Link to="/monitor">모니터</Link>}
      </div>
    </div>
  );
}
