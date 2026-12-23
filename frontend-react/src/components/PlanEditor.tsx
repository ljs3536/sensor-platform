/**
 * 관리자 > 평면도 배치 편집기 컴포넌트 (평면도 배치 권한 `admin.plan`).
 * - 평면도마다 관리 그룹이 있다. 전사 평면도(그룹 없음)는 ADMIN만, 그룹 평면도는 그 그룹을 범위에 둔 사용자가 편집한다.
 *   ADMIN이 아니면 자기 그룹 평면도·전사 평면도·자기 센서가 놓인 평면도가 보이고, 자기 센서만 배치한다.
 * - 담당 기능: 평면도 이미지 등록/교체/이름·정렬순서 수정/삭제, 센서 드래그 앤 드롭 배치, 배치 마커 이동·해제, 일괄 저장.
 * - 주요 연동 API: `GET/POST /api/site/plans`, `PATCH/DELETE /api/site/plans/{id}`,
 *   `PUT /api/site/plans/{id}/image`, `PUT /api/site/placements`, `GET /api/devices?named=true`.
 * - 주요 하위 컴포넌트: `PlanUploadModal`, `PlanRenameModal`, `PlanImageModal`, `SensorKindSvg`.
 */
import { useEffect, useMemo, useRef, useState, type DragEvent, type PointerEvent as RPointerEvent } from "react";
import { api } from "../api/client";
import type { Device, FloorPlan, Group, Placement } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import ScopeGroupSelect, { groupPathName, useScopeGroups } from "./ScopeGroupSelect";
import { SensorKindSvg } from "./SensorIcons";
import { Empty, ErrorBox, Help, Modal, useAction, useLoad, useToast } from "./ui";
import { deviceLabel } from "../lib/format";
import { sensorKind } from "../lib/devices";

/**
 * 평면도 목록과 이름 지정 센서를 불러와 드래그 기반 센서 위치 배치를 편집하는 메인 컴포넌트.
 */
export default function PlanEditor() {
  const toast = useToast();
  const plans = useLoad((signal) => api.get<{ plans: FloorPlan[]; placements: Placement[] }>("/api/site/plans?edit=true", { signal }), []);
  const devices = useLoad((signal) => api.get<{ items: Device[] }>("/api/devices?named=true", { signal }), []);
  const groups = useScopeGroups();
  const groupList = groups.data?.items || [];
  const { isAdmin } = useAuth();
  // 현재 선택된 평면도 ID, 미저장 배치 초안(draft), 변경 여부(dirty), 활성 모달 상태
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

  // 서버에서 평면도/배치 데이터를 다시 받으면 편집 초안을 서버 상태와 동기화한다.
  useEffect(() => {
    if (plans.data) {
      setDraft(plans.data.placements.map((p) => ({ ...p })));
      setDirty(false);
    }
  }, [plans.data]);

  // 선택 중인 평면도가 삭제되었거나 초기 상태이면 첫 번째 평면도를 자동 선택한다.
  useEffect(() => {
    if (planList.length && !planList.some((p) => p.id === selectedId)) {
      setSelectedId(planList[0].id);
    }
  }, [planList, selectedId]);

  const current = planList.find((p) => p.id === selectedId) || null;
  const canEditCurrent = !!current && (isAdmin || !!current.editable);
  const ownerName = (p: FloorPlan) => (p.groupId ? groupPathName(groupList, p.groupId) || "다른 그룹" : "전사");
  const placedOnCurrent = draft.filter((p) => p.planId === current?.id);
  const placementByMac = useMemo(() => new Map(draft.map((p) => [p.mac, p])), [draft]);
  const planNameById = useMemo(() => new Map(planList.map((p) => [p.id, p.name])), [planList]);

  // 화면 포인터 좌표를 도면 크기 기준 0~1 정규화 비율(소수 4자리)로 변환한다.
  const clamp01 = (v: number) => Math.max(0, Math.min(1, Math.round(v * 10000) / 10000));
  const posFromEvent = (clientX: number, clientY: number) => {
    const r = stageRef.current?.getBoundingClientRect();
    if (!r || !r.width || !r.height) return null;
    return { x: clamp01((clientX - r.left) / r.width), y: clamp01((clientY - r.top) / r.height) };
  };

  // 지정 MAC을 현재 평면도의 (x, y) 좌표에 배치하거나 기존 좌표를 갱신한다(다른 평면도에 있던 MAC은 이동됨).
  const placeMac = (mac: string, x: number, y: number) => {
    if (!current) return;
    setDraft((cur) => [...cur.filter((p) => p.mac !== mac), { mac, planId: current.id, x, y }]);
    setDirty(true);
  };

  // 지정 MAC의 배치를 초안에서 제거한다.
  const removeMac = (mac: string) => {
    setDraft((cur) => cur.filter((p) => p.mac !== mac));
    setDirty(true);
  };

  // 우측 센서 목록에서 도면 위로 드롭했을 때 MAC을 해당 위치에 배치한다.
  const onDrop = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    const mac = e.dataTransfer.getData("text/plain");
    const pos = posFromEvent(e.clientX, e.clientY);
    if (mac && pos) placeMac(mac, pos.x, pos.y);
  };

  // 배치된 마커 포인터 드래그 시작/이동/종료 핸들러(삭제 × 버튼 클릭은 제외)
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

  // 전체 평면도의 센서 배치 초안을 단일 PUT 트랜잭션으로 서버에 저장한다.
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

  // 현재 선택된 평면도와 그 위 배치 정보를 서버에서 삭제한다.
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
            <span className="muted small">
              관리: {ownerName(current)}
              <Help>전사 평면도는 관리자만 고칩니다. 그룹 평면도는 그 그룹(하위 포함)을 맡은 사용자가 이름·이미지·삭제를 할 수 있습니다. 센서 배치는 자기가 볼 수 있는 센서만 합니다.</Help>
            </span>
          )}
          {current && canEditCurrent && (
            <>
              <button type="button" className="ghost" onClick={() => setModal("edit")}>
                이름·순서·관리 그룹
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
                  title={`관리: ${ownerName(p)}`}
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
            센서를 평면도로 끌어다 놓고 ‘배치 저장’을 누르세요.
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
          groups={groupList}
          isAdmin={isAdmin}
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
          groups={groupList}
          isAdmin={isAdmin}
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

/** 새 평면도 이름·정렬 순서·이미지 파일을 업로드하는 모달(`POST /api/site/plans`). */
function PlanUploadModal({ groups, isAdmin, onClose, onSaved }: { groups: Group[]; isAdmin: boolean; onClose: () => void; onSaved: () => void }) {
  const [name, setName] = useState("");
  const [groupId, setGroupId] = useState<number | null>(null);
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
      if (groupId) fd.append("groupId", String(groupId));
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
          <button type="button" disabled={busy || !name.trim() || !file || (!isAdmin && !groupId)} onClick={() => void submit()}>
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
        <span>관리 그룹</span>
        <ScopeGroupSelect groups={groups} value={groupId} onChange={setGroupId} noneLabel={isAdmin ? "전사 (관리자만 편집)" : undefined} />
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

/** 기존 평면도의 표시 이름과 정렬 순서를 수정하는 모달(`PATCH /api/site/plans/{id}`). */
function PlanRenameModal({
  plan,
  groups,
  isAdmin,
  onClose,
  onSaved,
}: {
  plan: FloorPlan;
  groups: Group[];
  isAdmin: boolean;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [name, setName] = useState(plan.name);
  const [groupId, setGroupId] = useState<number | null>(plan.groupId ?? null);
  const [sortOrder, setSortOrder] = useState(String(plan.sortOrder));
  const { busy, run } = useAction();

  return (
    <Modal
      title="평면도 이름·순서·관리 그룹"
      onClose={onClose}
      footer={
        <>
          <button type="button" className="ghost" onClick={onClose}>
            취소
          </button>
          <button
            type="button"
            disabled={busy || !name.trim() || (!isAdmin && !groupId)}
            onClick={() =>
              void run(() =>
                api.patch(`/api/site/plans/${plan.id}`, { name: name.trim(), sortOrder: Number(sortOrder) || 0, groupId: groupId ?? 0 }),
              ).then(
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
      <label className="field">
        <span>관리 그룹</span>
        <ScopeGroupSelect groups={groups} value={groupId} onChange={setGroupId} noneLabel={isAdmin ? "전사 (관리자만 편집)" : undefined} />
      </label>
    </Modal>
  );
}

/** 기존 평면도의 배경 이미지 파일만 교체하는 모달(`PUT /api/site/plans/{id}/image`). */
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

/** 업로드 전 브라우저에서 이미지의 원본 가로·세로 픽셀 크기(비율 계산용)를 비동기로 읽는다. */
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
