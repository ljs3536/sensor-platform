/**
 * 센서 현황: 상태 요약 · 평면도(자동 필터) · 센서 목록 · 상태 변화 알림.
 * ADMIN은 평면도 추가·이미지 교체·이름 변경·삭제와 센서 드래그 배치(PUT /api/site/placements 단일 트랜잭션)를 한다.
 */
import { useEffect, useMemo, useRef, useState, type DragEvent, type PointerEvent as RPointerEvent } from "react";
import { Link } from "react-router-dom";
import { api } from "../api/client";
import type { Device, FloorPlan, Placement, SiteEvent, SiteSensor, SiteStatus } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { ErrorBox, Empty, Modal, StateBadge, Tabs, useAction, useLoad, usePolling, useToast } from "../components/ui";
import { ago, deviceLabel, fmtTime, num, STATE_LABEL, STATE_ORDER } from "../lib/format";
import { isUltra, sensorKind } from "../lib/devices";

type View = "plan" | "list";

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
  const events = useLoad((signal) => api.get<{ items: SiteEvent[] }>("/api/site/events?limit=100", { signal }), []);
  const [view, setView] = useState<View>("plan");
  const [filter, setFilter] = useState<string>("");
  const [detail, setDetail] = useState<SiteSensor | null>(null);

  usePolling(async () => {
    const [s, e] = await Promise.all([
      api.get<SiteStatus>("/api/site/status"),
      api.get<{ items: SiteEvent[] }>("/api/site/events?limit=100"),
    ]);
    status.setData(s);
    events.setData(e);
  }, 10000);

  const sensors = status.data?.sensors || [];
  const bySensor = useMemo(() => new Map(sensors.map((s) => [s.mac, s])), [sensors]);
  const counts = status.data?.counts.state || {};
  const shown = filter ? sensors.filter((s) => s.state === filter) : sensors;
  const receiver = status.data?.receiver;

  useEffect(() => {
    if (!plans.loading && !plans.data?.plans.length && view === "plan" && !isAdmin) setView("list");
  }, [plans.loading, plans.data, view, isAdmin]);

  return (
    <div className="page">
      <div className="page-head">
        <h1>센서 현황</h1>
        {receiver && (
          <span className={`chip ${receiver.connected ? "on" : "off"}`} title={receiver.dbOk ? "DB 정상" : "DB 연결 확인 필요"}>
            <span className={`dot ${receiver.connected ? "on" : "off"}`} />
            수신 {receiver.connected ? "연결됨" : receiver.active ? "재연결 중" : "끊김"}
            {!receiver.dbOk && " · DB 확인"}
          </span>
        )}
        <span className="spacer" />
        <Tabs<View>
          value={view}
          onChange={setView}
          tabs={[
            { id: "plan", label: "평면도" },
            { id: "list", label: "센서 목록" },
          ]}
        />
        <button type="button" className="ghost" onClick={() => (status.reload(), plans.reload(), events.reload())}>
          새로고침
        </button>
      </div>
      <ErrorBox error={status.error} onRetry={status.reload} />

      <div className="summary-row">
        <div className={`summary-tile${!filter ? " active" : ""}`} onClick={() => setFilter("")}>
          <b>{status.data?.counts.total ?? "-"}</b>
          <span>전체</span>
        </div>
        {STATE_ORDER.filter((s) => counts[s]).map((s) => (
          <div key={s} className={`summary-tile${filter === s ? " active" : ""}`} onClick={() => setFilter(filter === s ? "" : s)}>
            <b>{counts[s]}</b>
            <span>
              <StateBadge state={s} />
            </span>
          </div>
        ))}
      </div>

      <div className="split wide-left" style={{ gridTemplateColumns: "minmax(0, 1fr) 360px" }}>
        <div>
          {view === "plan" ? (
            <PlanView
              plans={plans.data?.plans || []}
              placements={plans.data?.placements || []}
              bySensor={bySensor}
              filter={filter}
              isAdmin={isAdmin}
              onOpen={setDetail}
              onChanged={() => plans.reload()}
            />
          ) : (
            <section className="card">
              {shown.length ? (
                <div className="sensor-grid">
                  {shown.map((s) => (
                    <div key={s.mac} className={`sensor-card s-${s.state}`} onClick={() => setDetail(s)}>
                      <div className="row center" style={{ justifyContent: "space-between" }}>
                        <span className="name" title={s.mac}>
                          {s.displayName || s.mac}
                        </span>
                        <StateBadge state={s.state} />
                      </div>
                      <span className="metric">{metricText(s)}</span>
                      <span className="muted small">
                        {sensorKind(s) || "-"} · {s.location || "위치 미지정"} · {ago(s.lastAt)}
                      </span>
                    </div>
                  ))}
                </div>
              ) : (
                <Empty>{status.loading ? "불러오는 중…" : "표시할 센서가 없습니다. 장치 화면에서 표시 이름을 정하면 여기에 나타납니다."}</Empty>
              )}
            </section>
          )}
        </div>
        <EventsPanel
          items={events.data?.items || []}
          canAck={canOperate}
          onAcked={() => {
            events.reload();
            toast.ok("알림을 확인 처리했습니다.");
          }}
          onOpen={(mac) => {
            const s = bySensor.get(mac);
            if (s) setDetail(s);
          }}
        />
      </div>

      {detail && <SensorModal sensor={bySensor.get(detail.mac) || detail} onClose={() => setDetail(null)} />}
    </div>
  );
}

// ---------------------------------------------------------------- 알림
function EventsPanel({
  items,
  canAck,
  onAcked,
  onOpen,
}: {
  items: SiteEvent[];
  canAck: boolean;
  onAcked: () => void;
  onOpen: (mac: string) => void;
}) {
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [note, setNote] = useState("");
  const { busy, run } = useAction();

  const ack = (all: boolean) =>
    run(async () => {
      await api.post("/api/site/events/ack", all ? { all: true, note } : { ids: [...selected], note });
      setSelected(new Set());
      setNote("");
      onAcked();
    });

  return (
    <section className="card">
      <header className="card-head">
        <h2>상태 변화 알림</h2>
        <span className="muted small">미확인 {items.length}건</span>
      </header>
      {items.length ? (
        <div className="table-wrap" style={{ maxHeight: 460 }}>
          <table className="data">
            <tbody>
              {items.map((e) => (
                <tr key={e.id} className={selected.has(e.id) ? "sel" : ""}>
                  {canAck && (
                    <td>
                      <input
                        type="checkbox"
                        checked={selected.has(e.id)}
                        onChange={(ev) => {
                          const next = new Set(selected);
                          if (ev.target.checked) next.add(e.id);
                          else next.delete(e.id);
                          setSelected(next);
                        }}
                      />
                    </td>
                  )}
                  <td>
                    <button type="button" className="link" onClick={() => onOpen(e.mac)}>
                      {e.displayName || e.mac}
                    </button>
                    <div className="muted small">{fmtTime(e.changedAt)}</div>
                  </td>
                  <td>
                    <StateBadge state={e.prevState} /> → <StateBadge state={e.state} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : (
        <Empty>새 알림이 없습니다.</Empty>
      )}
      {canAck && items.length > 0 && (
        <div className="row" style={{ marginTop: 8 }}>
          <input className="grow" placeholder="조치 메모(선택, 300자)" maxLength={300} value={note} onChange={(e) => setNote(e.target.value)} />
          <button type="button" disabled={busy || !selected.size} onClick={() => void ack(false)}>
            선택 확인
          </button>
          <button type="button" className="ghost" disabled={busy} onClick={() => void ack(true)}>
            모두 확인
          </button>
        </div>
      )}
    </section>
  );
}

// ---------------------------------------------------------------- 센서 상세
function SensorModal({ sensor, onClose }: { sensor: SiteSensor; onClose: () => void }) {
  const ultra = isUltra(sensor.lastSensor);
  return (
    <Modal title={deviceLabel(sensor.displayName, sensor.mac)} onClose={onClose}>
      <div className="row center">
        <StateBadge state={sensor.state} />
        <span className="muted">
          {STATE_LABEL[sensor.state]} · {fmtTime(sensor.since)}부터
        </span>
      </div>
      {sensor.photoFile && <img className="photo" src={`/api/devices/${encodeURIComponent(sensor.mac)}/photo`} alt="센서 사진" />}
      <dl className="kv">
        <dt>종류</dt>
        <dd>{sensorKind(sensor) || "-"}</dd>
        <dt>위치</dt>
        <dd>{sensor.location || "-"}</dd>
        <dt>마지막 수신</dt>
        <dd>
          {fmtTime(sensor.lastAt)} ({ago(sensor.lastAt)}) · GW {sensor.lastGw || "-"}
        </dd>
        <dt>연결·경보</dt>
        <dd>
          {sensor.link || "-"} / {sensor.alarm || "-"}
        </dd>
        {ultra ? (
          <>
            <dt>최근 자동 추론</dt>
            <dd>
              {sensor.aiScore === null ? "없음" : `${num(sensor.aiScore, 4)} (임계 ${num(sensor.aiThreshold, 4)}) ${sensor.aiAnomaly ? "· 이상" : "· 정상"}`}
            </dd>
            <dt>모델</dt>
            <dd>
              {sensor.aiModelName || "-"} · {fmtTime(sensor.aiAt)}
            </dd>
          </>
        ) : (
          <>
            <dt>최근 SRSS</dt>
            <dd>
              {sensor.vibeSrssMms === null ? "없음" : `${num(sensor.vibeSrssMms, 3)} mm/s RMS`} · {fmtTime(sensor.vibeHour, false)}
            </dd>
            <dt>평가 구간</dt>
            <dd>
              {sensor.limitMmS
                ? `양호 < ${sensor.goodMmS ?? "-"} · 주의 < ${sensor.cautionMmS ?? "-"} · 위험 ≥ ${sensor.limitMmS} mm/s`
                : "기본(ISO 20816-3)"}
            </dd>
          </>
        )}
        <dt>배터리·RSSI</dt>
        <dd>
          {sensor.lastBattery || "-"} · {sensor.lastRssi || "-"}
        </dd>
      </dl>
      <div className="row">
        <Link to={`/analysis?mac=${encodeURIComponent(sensor.mac)}`}>데이터 분석</Link>
        <Link to={`/stats?tab=${ultra ? "ultrasonic" : "vibration"}&mac=${encodeURIComponent(sensor.mac)}`}>통계</Link>
        {ultra && <Link to={`/models?mac=${encodeURIComponent(sensor.mac)}`}>진단모델</Link>}
      </div>
    </Modal>
  );
}

// ---------------------------------------------------------------- 평면도
function PlanView({
  plans,
  placements,
  bySensor,
  filter,
  isAdmin,
  onOpen,
  onChanged,
}: {
  plans: FloorPlan[];
  placements: Placement[];
  bySensor: Map<string, SiteSensor>;
  filter: string;
  isAdmin: boolean;
  onOpen: (s: SiteSensor) => void;
  onChanged: () => void;
}) {
  const [planId, setPlanId] = useState<number | null>(null);
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState<Placement[]>([]);
  const [planModal, setPlanModal] = useState<"new" | "edit" | null>(null);
  const toast = useToast();
  const { busy, run } = useAction();

  useEffect(() => {
    if (!plans.length) setPlanId(null);
    else if (!planId || !plans.some((p) => p.id === planId)) setPlanId(plans[0].id);
  }, [plans, planId]);

  useEffect(() => {
    if (!editing) setDraft(placements);
  }, [placements, editing]);

  const plan = plans.find((p) => p.id === planId) || null;
  const list = editing ? draft : placements;
  const onPlan = list.filter((p) => p.planId === planId);

  const save = () =>
    run(async () => {
      await api.put("/api/site/placements", { placements: draft.map(({ mac, planId: pid, x, y }) => ({ mac, planId: pid, x, y })) });
      setEditing(false);
      onChanged();
      toast.ok("센서 배치를 저장했습니다.");
    });

  return (
    <section className="card">
      <header className="card-head">
        <h2>평면도</h2>
        {plans.length > 0 && (
          <select value={planId ?? ""} onChange={(e) => setPlanId(Number(e.target.value))}>
            {plans.map((p) => (
              <option key={p.id} value={p.id}>
                {p.name}
              </option>
            ))}
          </select>
        )}
        {isAdmin && (
          <span className="card-actions">
            {editing ? (
              <>
                <span className="muted small">센서를 끌어 놓으세요. 평면도 밖으로 끌면 배치 해제.</span>
                <button type="button" disabled={busy} onClick={() => void save()}>
                  배치 저장
                </button>
                <button type="button" className="ghost" onClick={() => (setEditing(false), setDraft(placements))}>
                  취소
                </button>
              </>
            ) : (
              <>
                <button type="button" className="ghost" onClick={() => setPlanModal("new")}>
                  평면도 추가
                </button>
                {plan && (
                  <>
                    <button type="button" className="ghost" onClick={() => setPlanModal("edit")}>
                      평면도 수정
                    </button>
                    <button type="button" onClick={() => (setDraft(placements), setEditing(true))}>
                      배치 편집
                    </button>
                  </>
                )}
              </>
            )}
          </span>
        )}
      </header>
      {!plan ? (
        <Empty>{isAdmin ? "평면도가 없습니다. '평면도 추가'로 도면 이미지를 올리세요." : "볼 수 있는 평면도가 없습니다."}</Empty>
      ) : (
        <div className={editing ? "split" : ""} style={editing ? { gridTemplateColumns: "minmax(0,1fr) 220px" } : undefined}>
          <PlanStage
            plan={plan}
            items={onPlan}
            bySensor={bySensor}
            filter={filter}
            editing={editing}
            onOpen={onOpen}
            onMove={(mac, x, y) => {
              setDraft((cur) => {
                const rest = cur.filter((p) => p.mac !== mac);
                if (x < 0 || x > 1 || y < 0 || y > 1) return rest;
                return [...rest, { mac, planId: plan.id, x, y }];
              });
            }}
          />
          {editing && <Palette draft={draft} planId={plan.id} plans={plans} onRemove={(mac) => setDraft((c) => c.filter((p) => p.mac !== mac))} />}
        </div>
      )}
      {planModal && (
        <PlanModal
          plan={planModal === "edit" ? plan : null}
          onClose={() => setPlanModal(null)}
          onDone={(id) => {
            setPlanModal(null);
            if (id) setPlanId(id);
            onChanged();
          }}
        />
      )}
    </section>
  );
}

function PlanStage({
  plan,
  items,
  bySensor,
  filter,
  editing,
  onOpen,
  onMove,
}: {
  plan: FloorPlan;
  items: Placement[];
  bySensor: Map<string, SiteSensor>;
  filter: string;
  editing: boolean;
  onOpen: (s: SiteSensor) => void;
  onMove: (mac: string, x: number, y: number) => void;
}) {
  const stageRef = useRef<HTMLDivElement>(null);
  const [drag, setDrag] = useState<{ mac: string; x: number; y: number } | null>(null);

  const rel = (clientX: number, clientY: number) => {
    const rect = stageRef.current!.getBoundingClientRect();
    return { x: (clientX - rect.left) / rect.width, y: (clientY - rect.top) / rect.height };
  };

  const onPointerDown = (mac: string) => (event: RPointerEvent<HTMLDivElement>) => {
    if (!editing) return;
    event.preventDefault();
    (event.target as HTMLElement).setPointerCapture(event.pointerId);
    const p = rel(event.clientX, event.clientY);
    setDrag({ mac, ...p });
  };
  const onPointerMove = (event: RPointerEvent<HTMLDivElement>) => {
    if (!drag) return;
    setDrag({ ...drag, ...rel(event.clientX, event.clientY) });
  };
  const onPointerUp = () => {
    if (!drag) return;
    onMove(drag.mac, round(drag.x), round(drag.y));
    setDrag(null);
  };
  const onDrop = (event: DragEvent<HTMLDivElement>) => {
    const mac = event.dataTransfer.getData("text/mac");
    if (!mac) return;
    event.preventDefault();
    const p = rel(event.clientX, event.clientY);
    onMove(mac, round(p.x), round(p.y));
  };

  return (
    <div
      ref={stageRef}
      className={`plan-stage${editing ? " editing" : ""}`}
      onPointerMove={onPointerMove}
      onPointerUp={onPointerUp}
      onDragOver={(e) => editing && e.preventDefault()}
      onDrop={onDrop}
    >
      <img src={`/api/site/plans/${plan.id}/image?v=${encodeURIComponent(plan.file)}`} alt={plan.name} draggable={false} />
      {items.map((p) => {
        const s = bySensor.get(p.mac);
        if (filter && s?.state !== filter) return null;
        const pos = drag && drag.mac === p.mac ? drag : p;
        const state = s?.state || "idle";
        return (
          <div
            key={p.mac}
            className={`plan-marker${drag?.mac === p.mac ? " dragging" : ""}`}
            style={{ left: `${pos.x * 100}%`, top: `${pos.y * 100}%` }}
            onPointerDown={onPointerDown(p.mac)}
            onClick={() => !editing && s && onOpen(s)}
            title={s ? `${s.displayName || s.mac} · ${STATE_LABEL[state]}` : p.mac}
          >
            <span className={`pin s-${state}`} />
            <span className="label">{s?.displayName || p.mac}</span>
          </div>
        );
      })}
    </div>
  );
}

function round(v: number) {
  return Math.round(v * 10000) / 10000;
}

function Palette({
  draft,
  planId,
  plans,
  onRemove,
}: {
  draft: Placement[];
  planId: number;
  plans: FloorPlan[];
  onRemove: (mac: string) => void;
}) {
  const [devices, setDevices] = useState<Device[]>([]);
  useEffect(() => {
    api.get<{ items: Device[] }>("/api/devices?named=true").then((r) => setDevices(r.items)).catch(() => setDevices([]));
  }, []);
  const where = new Map(draft.map((p) => [p.mac, p.planId]));
  const planName = (id: number) => plans.find((p) => p.id === id)?.name || `#${id}`;
  return (
    <div className="palette">
      <span className="muted small">표시 이름이 있는 센서 {devices.length}대. 평면도로 끌어 놓으세요(다른 평면도에 있으면 옮겨집니다).</span>
      {devices.map((d) => {
        const at = where.get(d.mac);
        return (
          <div
            key={d.mac}
            className={`palette-item${at ? " placed" : ""}`}
            draggable
            onDragStart={(e) => e.dataTransfer.setData("text/mac", d.mac)}
            title={d.mac}
          >
            <span className="grow">
              {d.displayName || d.mac}
              {at && at !== planId && <span className="muted small"> · {planName(at)}</span>}
            </span>
            {at && (
              <button type="button" className="small ghost" onClick={() => onRemove(d.mac)}>
                해제
              </button>
            )}
          </div>
        );
      })}
    </div>
  );
}

function PlanModal({ plan, onClose, onDone }: { plan: FloorPlan | null; onClose: () => void; onDone: (id?: number) => void }) {
  const [name, setName] = useState(plan?.name || "");
  const [sortOrder, setSortOrder] = useState(String(plan?.sortOrder ?? 0));
  const [file, setFile] = useState<File | null>(null);
  const { busy, run } = useAction();

  const imageSize = (f: File) =>
    new Promise<{ width: number; height: number }>((resolve) => {
      const url = URL.createObjectURL(f);
      const img = new Image();
      img.onload = () => {
        resolve({ width: img.naturalWidth || 1000, height: img.naturalHeight || 700 });
        URL.revokeObjectURL(url);
      };
      img.onerror = () => {
        resolve({ width: 1000, height: 700 });
        URL.revokeObjectURL(url);
      };
      img.src = url;
    });

  const submit = () =>
    run(async () => {
      if (!plan) {
        if (!file) throw new Error("평면도 이미지를 고르세요.");
        const size = await imageSize(file);
        const form = new FormData();
        form.set("name", name.trim());
        form.set("width", String(size.width));
        form.set("height", String(size.height));
        form.set("sortOrder", sortOrder || "0");
        form.set("file", file);
        const res = await api.post<FloorPlan>("/api/site/plans", form);
        onDone(res.id);
        return;
      }
      await api.patch(`/api/site/plans/${plan.id}`, { name: name.trim(), sortOrder: Number(sortOrder) || 0 });
      if (file) {
        const size = await imageSize(file);
        const form = new FormData();
        form.set("width", String(size.width));
        form.set("height", String(size.height));
        form.set("file", file);
        await api.put(`/api/site/plans/${plan.id}/image`, form);
      }
      onDone(plan.id);
    }, plan ? "평면도를 수정했습니다." : "평면도를 추가했습니다.");

  const remove = () =>
    run(async () => {
      if (!plan) return;
      if (!window.confirm(`평면도 '${plan.name}'을(를) 삭제할까요? 이 평면도의 센서 배치도 함께 지워집니다.`)) return;
      await api.del(`/api/site/plans/${plan.id}`);
      onDone();
    }, "평면도를 삭제했습니다.");

  return (
    <Modal
      title={plan ? "평면도 수정" : "평면도 추가"}
      onClose={onClose}
      footer={
        <>
          {plan && (
            <button type="button" className="danger" disabled={busy} onClick={() => void remove()} style={{ marginRight: "auto" }}>
              삭제
            </button>
          )}
          <button type="button" className="ghost" onClick={onClose}>
            닫기
          </button>
          <button type="button" disabled={busy || !name.trim() || (!plan && !file)} onClick={() => void submit()}>
            저장
          </button>
        </>
      }
    >
      <label className="field">
        <span>이름 (1~100자)</span>
        <input value={name} maxLength={100} onChange={(e) => setName(e.target.value)} />
      </label>
      <label className="field">
        <span>표시 순서</span>
        <input type="number" value={sortOrder} onChange={(e) => setSortOrder(e.target.value)} />
      </label>
      <label className="field">
        <span>{plan ? "이미지 교체(선택)" : "이미지"} · PNG/JPG/GIF/WebP/SVG, 15MB 이하</span>
        <input type="file" accept="image/png,image/jpeg,image/gif,image/webp,image/svg+xml" onChange={(e) => setFile(e.target.files?.[0] || null)} />
      </label>
    </Modal>
  );
}
