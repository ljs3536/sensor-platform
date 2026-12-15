/**
 * 설정 > 평면도 배치 탭 (기존 web_db / web_ultrasonic settings.html#plan + site.js 편집 모드 이식).
 * - 평면도 추가 / 이미지 교체 / 이름·순서 변경 / 삭제
 * - 오른쪽 센서 팔레트에서 드래그해 평면도 위 배치, 배치된 마커 드래그 이동·× 삭제
 * - '배치 저장'으로 PUT /api/site/placements 단일 트랜잭션 저장
 */
import { useEffect, useMemo, useRef, useState, type DragEvent, type PointerEvent as RPointerEvent } from "react";
import { api } from "../api/client";
import type { Device, FloorPlan, Placement } from "../api/types";
import { SensorKindSvg } from "./SensorIcons";
import { Empty, ErrorBox, Modal, useAction, useLoad, useToast } from "./ui";
import { deviceLabel } from "../lib/format";
import { sensorKind } from "../lib/devices";

export default function PlanEditor() {
  const toast = useToast();
  const plans = useLoad((signal) => api.get<{ plans: FloorPlan[]; placements: Placement[] }>("/api/site/plans", { signal }), []);
  const devices = useLoad((signal) => api.get<{ items: Device[] }>("/api/devices?named=true", { signal }), []);
  const [selectedId, setSelectedId] = useState<number>(0);
  const [draft, setDraft] = useState<Placement[]>([]);
  const [dirty, setDirty] = useState(false);
  const [modal, setModal] = useState<"new" | "edit" | "image" | null>(null);
  const [search, setSearch] = useState("");
  const stageRef = useRef<HTMLDivElement | null>(null);
  const dragging = useRef<string | null>(null);
  const { busy, run } = useAction();

  const planList = plans.data?.plans || [];
  const devList = devices.data?.items || [];
  const byDev = useMemo(() => new Map(devList.map((d) => [d.mac, d])), [devList]);

  useEffect(() => {
    if (plans.data) {
      setDraft(plans.data.placements.map((p) => ({ ...p })));
      setDirty(false);
    }
  }, [plans.data]);

  useEffect(() => {
    if (planList.length && !planList.some((p) => p.id === selectedId)) {
      setSelectedId(planList[0].id);
    }
  }, [planList, selectedId]);

  const current = planList.find((p) => p.id === selectedId) || null;
  const placedOnCurrent = draft.filter((p) => p.planId === current?.id);
  const placementByMac = useMemo(() => new Map(draft.map((p) => [p.mac, p])), [draft]);
  const planNameById = useMemo(() => new Map(planList.map((p) => [p.id, p.name])), [planList]);

  const clamp01 = (v: number) => Math.max(0, Math.min(1, Math.round(v * 10000) / 10000));
  const posFromEvent = (clientX: number, clientY: number) => {
    const r = stageRef.current?.getBoundingClientRect();
    if (!r || !r.width || !r.height) return null;
    return { x: clamp01((clientX - r.left) / r.width), y: clamp01((clientY - r.top) / r.height) };
  };

  const placeMac = (mac: string, x: number, y: number) => {
    if (!current) return;
    setDraft((cur) => [...cur.filter((p) => p.mac !== mac), { mac, planId: current.id, x, y }]);
    setDirty(true);
  };

  const removeMac = (mac: string) => {
    setDraft((cur) => cur.filter((p) => p.mac !== mac));
    setDirty(true);
  };

  const onDrop = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    const mac = e.dataTransfer.getData("text/plain");
    const pos = posFromEvent(e.clientX, e.clientY);
    if (mac && pos) placeMac(mac, pos.x, pos.y);
  };

  const onMarkerDown = (mac: string, e: RPointerEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest(".marker-remove")) return;
    e.stopPropagation();
    e.currentTarget.setPointerCapture(e.pointerId);
    dragging.current = mac;
  };

  const onMarkerMove = (mac: string, e: RPointerEvent<HTMLDivElement>) => {
    if (dragging.current !== mac) return;
    const pos = posFromEvent(e.clientX, e.clientY);
    if (pos) placeMac(mac, pos.x, pos.y);
  };

  const onMarkerUp = (mac: string) => {
    if (dragging.current === mac) dragging.current = null;
  };

  const saveAll = () =>
    run(
      () =>
        api.put("/api/site/placements", {
          placements: draft.map((p) => ({ mac: p.mac, planId: p.planId, x: p.x, y: p.y })),
        }),
      "평면도 배치를 저장했습니다.",
    ).then((r) => {
      if (r !== undefined) plans.reload();
    });

  const deleteCurrent = () => {
    if (!current) return;
    if (!window.confirm(`평면도 '${current.name}'와 해당 배치 정보를 삭제할까요?`)) return;
    void run(() => api.del(`/api/site/plans/${current.id}`), "평면도를 삭제했습니다.").then((r) => {
      if (r !== undefined) plans.reload();
    });
  };

  const filteredDevs = devList.filter((d) => {
    const q = search.trim().toLowerCase();
    if (!q) return true;
    return (d.displayName || "").toLowerCase().includes(q) || d.mac.toLowerCase().includes(q);
  });

  return (
    <div className="site-scope page">
      <ErrorBox error={plans.error || devices.error} onRetry={() => (plans.reload(), devices.reload())} />

      {/* 상단 편집 도구 바 */}
      <section className="card">
        <div className="row center" style={{ gap: 8 }}>
          <button type="button" onClick={() => setModal("new")}>
            + 평면도 추가
          </button>
          {current && (
            <>
              <button type="button" className="ghost" onClick={() => setModal("edit")}>
                이름·순서 변경
              </button>
              <button type="button" className="ghost" onClick={() => setModal("image")}>
                이미지 교체
              </button>
              <button type="button" className="danger" disabled={busy} onClick={deleteCurrent}>
                평면도 삭제
              </button>
            </>
          )}
          <span className="grow" />
          {dirty && <span className="muted small">저장되지 않은 변경사항이 있습니다</span>}
          <button
            type="button"
            className="ghost"
            disabled={!dirty || busy}
            onClick={() => {
              setDraft((plans.data?.placements || []).map((p) => ({ ...p })));
              setDirty(false);
            }}
          >
            되돌리기
          </button>
          <button type="button" className="go" disabled={!dirty || busy} onClick={() => void saveAll()}>
            배치 저장
          </button>
        </div>
      </section>

      <div className="site-layout">
        {/* 좌측 평면도 드래그 영역 */}
        <section className="card site-plan-card">
          {planList.length > 0 && (
            <div className="site-tabs">
              {planList.map((p) => (
                <button
                  key={p.id}
                  type="button"
                  className={`site-tab${current?.id === p.id ? " active" : ""}`}
                  onClick={() => setSelectedId(p.id)}
                >
                  <span className="tab-name">{p.name}</span>
                  <small>{draft.filter((pl) => pl.planId === p.id).length}</small>
                </button>
              ))}
            </div>
          )}

          {!current ? (
            <Empty>등록된 평면도가 없습니다. 위 ‘+ 평면도 추가’ 버튼으로 이미지를 올려 주세요.</Empty>
          ) : (
            <div className="site-plan-wrap" onDragOver={(e) => e.preventDefault()} onDrop={onDrop}>
              <div
                ref={stageRef}
                className="site-plan-stage"
                style={{ "--plan-ratio": `${current.width / Math.max(1, current.height)}` } as React.CSSProperties}
              >
                <img src={`/api/site/plans/${current.id}/image?t=${current.file}`} alt={current.name} draggable={false} />
                <div className="site-markers">
                  {placedOnCurrent.map((pl) => {
                    const dev = byDev.get(pl.mac);
                    return (
                      <div
                        key={pl.mac}
                        className="sensor-marker editing state-c-ok"
                        style={{ left: `${pl.x * 100}%`, top: `${pl.y * 100}%` }}
                        onPointerDown={(e) => onMarkerDown(pl.mac, e)}
                        onPointerMove={(e) => onMarkerMove(pl.mac, e)}
                        onPointerUp={() => onMarkerUp(pl.mac)}
                      >
                        <span className="sensor-icon">
                          <span className="marker-dot">
                            <SensorKindSvg kind={dev ? sensorKind(dev) : "ADXL"} />
                          </span>
                          <button
                            type="button"
                            className="marker-remove"
                            title="배치 해제"
                            onClick={(e) => {
                              e.stopPropagation();
                              removeMac(pl.mac);
                            }}
                          >
                            ×
                          </button>
                        </span>
                        <span className="marker-label">{dev?.displayName || pl.mac}</span>
                      </div>
                    );
                  })}
                </div>
              </div>
            </div>
          )}
          <p className="hint" style={{ marginTop: 8, marginBottom: 0 }}>
            오른쪽 목록의 센서를 평면도 위로 끌어다 놓으면 배치됩니다. 배치된 아이콘은 드래그로 위치를 옮기고 ‘배치 저장’을 누르세요.
          </p>
        </section>

        {/* 우측 배치용 센서 목록 */}
        <aside className="card site-list-card">
          <div className="list-tabs">
            <button type="button" className="active">
              이름 지정 센서 <small>{filteredDevs.length}</small>
            </button>
          </div>
          <input
            type="search"
            className="list-search"
            placeholder="이름·MAC 검색"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
          />
          <ul className="site-list">
            {filteredDevs.map((d) => {
              const pl = placementByMac.get(d.mac);
              const where = pl ? planNameById.get(pl.planId) || `평면도 #${pl.planId}` : "미배치";
              return (
                <li
                  key={d.mac}
                  className={`list-item draggable state-c-${pl ? "ok" : "idle"}`}
                  draggable={!!current}
                  onDragStart={(e) => {
                    e.dataTransfer.setData("text/plain", d.mac);
                    e.dataTransfer.effectAllowed = "move";
                  }}
                >
                  <span className="list-icon">
                    <span className="marker-dot">
                      <SensorKindSvg kind={sensorKind(d)} />
                    </span>
                  </span>
                  <div className="list-main">
                    <strong>{deviceLabel(d.displayName, d.mac)}</strong>
                    <small className="mono">{d.mac}</small>
                  </div>
                  <span className="muted small">{where}</span>
                </li>
              );
            })}
            {!filteredDevs.length && <li className="list-empty">장치 관리 탭에서 표시 이름을 지정한 센서가 여기에 나타납니다.</li>}
          </ul>
        </aside>
      </div>

      {modal === "new" && (
        <PlanUploadModal
          onClose={() => setModal(null)}
          onSaved={() => {
            setModal(null);
            toast.ok("평면도를 추가했습니다.");
            plans.reload();
          }}
        />
      )}
      {modal === "edit" && current && (
        <PlanRenameModal
          plan={current}
          onClose={() => setModal(null)}
          onSaved={() => {
            setModal(null);
            toast.ok("평면도 정보를 수정했습니다.");
            plans.reload();
          }}
        />
      )}
      {modal === "image" && current && (
        <PlanImageModal
          plan={current}
          onClose={() => setModal(null)}
          onSaved={() => {
            setModal(null);
            toast.ok("평면도 이미지를 교체했습니다.");
            plans.reload();
          }}
        />
      )}
    </div>
  );
}

function PlanUploadModal({ onClose, onSaved }: { onClose: () => void; onSaved: () => void }) {
  const [name, setName] = useState("");
  const [sortOrder, setSortOrder] = useState("0");
  const [file, setFile] = useState<File | null>(null);
  const { busy, run } = useAction();

  const submit = () =>
    run(async () => {
      if (!name.trim()) throw new Error("평면도 이름을 입력하세요.");
      if (!file) throw new Error("이미지 파일(PNG/JPG/WebP/SVG, 최대 15MB)을 선택하세요.");
      const dim = await readImageSize(file);
      const fd = new FormData();
      fd.append("name", name.trim());
      fd.append("width", String(dim.width));
      fd.append("height", String(dim.height));
      fd.append("sortOrder", sortOrder || "0");
      fd.append("file", file);
      await api.post("/api/site/plans", fd);
      onSaved();
    });

  return (
    <Modal
      title="평면도 추가"
      onClose={onClose}
      footer={
        <>
          <button type="button" className="ghost" onClick={onClose}>
            취소
          </button>
          <button type="button" disabled={busy || !name.trim() || !file} onClick={() => void submit()}>
            추가
          </button>
        </>
      }
    >
      <label className="field">
        <span>평면도 이름</span>
        <input value={name} maxLength={100} placeholder="예: 1공장 A동" onChange={(e) => setName(e.target.value)} />
      </label>
      <label className="field">
        <span>정렬 순서</span>
        <input type="number" value={sortOrder} onChange={(e) => setSortOrder(e.target.value)} />
      </label>
      <label className="field">
        <span>이미지 파일 (PNG · JPG · WebP · GIF · SVG, 최대 15MB)</span>
        <input type="file" accept="image/*" onChange={(e) => setFile(e.target.files?.[0] || null)} />
      </label>
    </Modal>
  );
}

function PlanRenameModal({ plan, onClose, onSaved }: { plan: FloorPlan; onClose: () => void; onSaved: () => void }) {
  const [name, setName] = useState(plan.name);
  const [sortOrder, setSortOrder] = useState(String(plan.sortOrder));
  const { busy, run } = useAction();

  return (
    <Modal
      title="평면도 이름·순서 변경"
      onClose={onClose}
      footer={
        <>
          <button type="button" className="ghost" onClick={onClose}>
            취소
          </button>
          <button
            type="button"
            disabled={busy || !name.trim()}
            onClick={() =>
              void run(() => api.patch(`/api/site/plans/${plan.id}`, { name: name.trim(), sortOrder: Number(sortOrder) || 0 })).then(
                (r) => r !== undefined && onSaved(),
              )
            }
          >
            저장
          </button>
        </>
      }
    >
      <label className="field">
        <span>평면도 이름</span>
        <input value={name} maxLength={100} onChange={(e) => setName(e.target.value)} />
      </label>
      <label className="field">
        <span>정렬 순서</span>
        <input type="number" value={sortOrder} onChange={(e) => setSortOrder(e.target.value)} />
      </label>
    </Modal>
  );
}

function PlanImageModal({ plan, onClose, onSaved }: { plan: FloorPlan; onClose: () => void; onSaved: () => void }) {
  const [file, setFile] = useState<File | null>(null);
  const { busy, run } = useAction();

  const submit = () =>
    run(async () => {
      if (!file) throw new Error("교체할 이미지 파일을 선택하세요.");
      const dim = await readImageSize(file);
      const fd = new FormData();
      fd.append("width", String(dim.width));
      fd.append("height", String(dim.height));
      fd.append("file", file);
      await api.put(`/api/site/plans/${plan.id}/image`, fd);
      onSaved();
    });

  return (
    <Modal
      title={`평면도 이미지 교체 — ${plan.name}`}
      onClose={onClose}
      footer={
        <>
          <button type="button" className="ghost" onClick={onClose}>
            취소
          </button>
          <button type="button" disabled={busy || !file} onClick={() => void submit()}>
            교체
          </button>
        </>
      }
    >
      <label className="field">
        <span>새 이미지 파일 (최대 15MB)</span>
        <input type="file" accept="image/*" onChange={(e) => setFile(e.target.files?.[0] || null)} />
      </label>
    </Modal>
  );
}

function readImageSize(file: File): Promise<{ width: number; height: number }> {
  return new Promise((resolve) => {
    const url = URL.createObjectURL(file);
    const img = new Image();
    img.onload = () => {
      URL.revokeObjectURL(url);
      resolve({ width: img.naturalWidth || 1000, height: img.naturalHeight || 700 });
    };
    img.onerror = () => {
      URL.revokeObjectURL(url);
      resolve({ width: 1000, height: 700 });
    };
    img.src = url;
  });
}
