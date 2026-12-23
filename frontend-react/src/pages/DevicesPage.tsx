/**
 * 장치 목록 및 상세 프로필 관리 화면 (`SettingsPage`의 '장치 관리' 탭에서 렌더링, `/devices` 리다이렉트 대상).
 * - 담당 기능: 장치 검색·종류/이름/그룹 미배정 필터, 표 인라인 일괄 편집(ADMIN), 신규 MAC 사전 등록(ADMIN),
 *   상세 모달(메타 JSON·표시 여부·종류별 표시·진동 ISO 평가 구간·설치 사진 업로드/삭제·초음파 자동 추론 모델 선택).
 * - 주요 연동 API: `GET /api/devices`, `GET/PATCH /api/devices/{mac}`, `PATCH /api/devices/{mac}/visible`,
 *   `PATCH /api/devices/{mac}/kind-view`, `DELETE /api/devices/{mac}/name`, `PUT /api/devices/{mac}/srss-limit`,
 *   `PUT/DELETE /api/devices/{mac}/photo`, `PUT /api/devices/{mac}/active-model`, `GET /api/models`.
 * - 주요 하위 컴포넌트: `NewDeviceCard`, `DeviceModal`, `ActiveModelCard`.
 */
import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { api, qs } from "../api/client";
import type { AiModel, Device } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import ScopeGroupSelect, { useScopeGroups } from "../components/ScopeGroupSelect";
import { RelocateResetButton } from "../components/StatExclusion";
import { Empty, ErrorBox, Help, Modal, useAction, useLoad, useToast } from "../components/ui";
import { ago, fmtTime } from "../lib/format";
import { isUltra, sensorKind } from "../lib/devices";

/** 센서 종류별 표시(`kindView`) 체크박스 정의. */
const KINDS: [string, string][] = [
  ["ADXL", "MEMS"],
  ["PIEZO", "PIEZO"],
  ["ULTRASONIC", "초음파"],
];

/** 표 인라인 편집 한 줄(바뀐 칸만 저장). */
interface RowEdit {
  displayName: string;
  location: string;
  visible: boolean;
  kindView: Record<string, boolean>;
}

/** 장치 DTO에서 인라인 편집용 초기 행 스냅샷을 추출한다. */
const rowOf = (d: Device): RowEdit => ({
  displayName: d.displayName || "",
  location: d.location || "",
  visible: d.visible,
  kindView: { ...(d.kindView || {}) },
});

/** 두 `kindView` 맵이 3개 센서 종류에 대해 동일한 체크 상태인지 비교한다. */
const sameKinds = (a: Record<string, boolean>, b: Record<string, boolean>) => KINDS.every(([k]) => !!a[k] === !!b[k]);

/**
 * 장치 목록 표와 필터·일괄 편집·사전 등록·상세 모달을 제공하는 장치 관리 컴포넌트.
 */
export default function DevicesPage() {
  const { canOperate } = useAuth();
  // 센서 등록·정보 수정은 조작 기능 허용이 있을 때(이 화면은 장치 관리 권한으로 들어온다). 대상은 소속 그룹 센서.
  const canEdit = canOperate;
  const toast = useToast();
  // 인라인 일괄 편집 상태(editing), MAC별 편집 초안(edits), 저장 중 플래그, 신규 MAC 등록 패널 표시 여부
  const [editing, setEditing] = useState(false);
  const [edits, setEdits] = useState<Record<string, RowEdit>>({});
  const [saving, setSaving] = useState(false);
  const [showAdd, setShowAdd] = useState(false);
  // 목록 조회 필터(이름 등록 여부, 그룹 미배정 여부, 센서 종류, 텍스트 검색어)
  const [named, setNamed] = useState(false);
  const [unassigned, setUnassigned] = useState(false);
  const [type, setType] = useState("");
  const [search, setSearch] = useState("");
  const list = useLoad(
    (signal) =>
      api.get<{ items: Device[] }>(
        `/api/devices${qs({ named: named ? "true" : undefined, sensorType: type, unassigned: unassigned ? "true" : undefined })}`,
        { signal },
      ),
    [named, type, unassigned],
  );
  // 상세 모달에 열려 있는 장치 MAC
  const [open, setOpen] = useState<string | null>(null);
  const q = search.trim().toUpperCase();
  const items = (list.data?.items || []).filter(
    (d) => !q || d.mac.includes(q) || (d.displayName || "").toUpperCase().includes(q) || (d.location || "").toUpperCase().includes(q),
  );
  const byMac = new Map((list.data?.items || []).map((d) => [d.mac, d]));
  // 원본 서버 값과 비교해 실제 변경이 발생한 행만 추린다.
  const dirty = Object.entries(edits).filter(([mac, e]) => {
    const d = byMac.get(mac);
    if (!d) return false;
    const o = rowOf(d);
    return o.displayName !== e.displayName.trim() || o.location !== e.location.trim() || o.visible !== e.visible || !sameKinds(o.kindView, e.kindView);
  });
  const rowEdit = (d: Device) => edits[d.mac] || rowOf(d);
  const change = (d: Device, patch: Partial<RowEdit>) => setEdits((cur) => ({ ...cur, [d.mac]: { ...(cur[d.mac] || rowOf(d)), ...patch } }));

  /** 바뀐 줄만, 바뀐 항목만 보낸다(이름·위치 / 표시 / 종류별 표시). */
  const saveAll = async () => {
    setSaving(true);
    let ok = 0;
    const failed: string[] = [];
    for (const [mac, e] of dirty) {
      const d = byMac.get(mac)!;
      const o = rowOf(d);
      const path = `/api/devices/${encodeURIComponent(mac)}`;
      try {
        if (o.displayName !== e.displayName.trim() || o.location !== e.location.trim()) {
          await api.patch(path, { displayName: e.displayName.trim(), location: e.location.trim() });
        }
        if (o.visible !== e.visible) await api.patch(`${path}/visible`, { visible: e.visible });
        if (!sameKinds(o.kindView, e.kindView)) await api.patch(`${path}/kind-view`, { kindView: e.kindView });
        ok++;
      } catch (err) {
        failed.push(`${mac}: ${err instanceof Error ? err.message : String(err)}`);
      }
    }
    setSaving(false);
    if (failed.length) toast.error(new Error(`${failed.length}건 실패 — ${failed.join(" / ")}`));
    if (ok) toast.info(`장치 ${ok}대를 저장했습니다.`);
    setEdits((cur) => Object.fromEntries(Object.entries(cur).filter(([mac]) => failed.some((f) => f.startsWith(mac)))));
    list.reload();
  };

  return (
    <div className="page">
      <div className="page-head">
        <h1>장치</h1>
        <input placeholder="MAC · 이름 · 위치 검색" value={search} onChange={(e) => setSearch(e.target.value)} />
        <select value={type} onChange={(e) => setType(e.target.value)}>
          <option value="">모든 종류</option>
          <option value="ADXL">MEMS(ADXL)</option>
          <option value="PIEZO">PIEZO</option>
          <option value="ULTRASONIC">초음파</option>
        </select>
        <label className="check">
          <input type="checkbox" checked={named} onChange={(e) => setNamed(e.target.checked)} />
          이름 있는 장치만
        </label>
        {canEdit && (
          <label className="check" title="어느 그룹에도 속하지 않은 장치(신규 MAC 배정용)">
            <input type="checkbox" checked={unassigned} onChange={(e) => setUnassigned(e.target.checked)} />
            그룹 미배정만
          </label>
        )}
        <span className="spacer" />
        <span className="muted">{items.length}대</span>
        {canEdit && (
          <>
            <button type="button" className="ghost" onClick={() => setShowAdd((v) => !v)}>
              {showAdd ? "등록 닫기" : "새 MAC 등록"}
            </button>
            <button
              type="button"
              className={editing ? "" : "ghost"}
              onClick={() => {
                if (editing && dirty.length && !window.confirm(`저장하지 않은 변경 ${dirty.length}건을 버릴까요?`)) return;
                setEditing(!editing);
                setEdits({});
              }}
              title="표에서 이름·위치·표시·종류별 표시를 한꺼번에 고칩니다"
            >
              {editing ? "편집 끝내기" : "표에서 일괄 편집"}
            </button>
          </>
        )}
      </div>
      <ErrorBox error={list.error} onRetry={list.reload} />
      {canEdit && showAdd && (
        <NewDeviceCard
          exists={(mac) => byMac.has(mac)}
          onAdded={(mac) => {
            list.reload();
            setOpen(mac);
          }}
        />
      )}
      {editing && (
        <div className="note row center">
          <span>
            표에서 바로 고친 뒤 저장하세요. 바뀐 장치 <b>{dirty.length}</b>대
          </span>
          <span className="grow" />
          <button type="button" className="ghost small" disabled={!dirty.length || saving} onClick={() => setEdits({})}>
            변경 취소
          </button>
          <button type="button" className="small" disabled={!dirty.length || saving} onClick={() => void saveAll()}>
            {saving ? "저장 중…" : `변경 ${dirty.length}건 저장`}
          </button>
        </div>
      )}
      <section className="card">
        {items.length ? (
          <div className="table-wrap">
            <table className="data">
              <thead>
                <tr>
                  <th>MAC</th>
                  <th>표시 이름</th>
                  <th>위치</th>
                  <th>종류</th>
                  <th>표시</th>
                  {editing && <th>종류별 표시</th>}
                  <th>마지막 수신</th>
                  <th>자동 추론 모델</th>
                  <th>평가 구간(mm/s)</th>
                  <th title="통계 계산에서 빼는 규칙 수">통계 제외</th>
                </tr>
              </thead>
              <tbody>
                {items.map((d) => {
                  const kind = sensorKind(d);
                  if (editing) {
                    const e = rowEdit(d);
                    const changed = dirty.some(([m]) => m === d.mac);
                    return (
                      <tr key={d.mac} className={changed ? "row-dirty" : ""}>
                        <td className="mono">
                          <button type="button" className="link-like" onClick={() => setOpen(d.mac)} title="상세 열기">
                            {d.mac}
                          </button>
                        </td>
                        <td>
                          <input className="cell-input" maxLength={100} value={e.displayName} placeholder="표시 이름" onChange={(ev) => change(d, { displayName: ev.target.value })} />
                        </td>
                        <td>
                          <input className="cell-input" maxLength={100} value={e.location} placeholder="설치 위치" onChange={(ev) => change(d, { location: ev.target.value })} />
                        </td>
                        <td>{kind || "-"}</td>
                        <td>
                          <input type="checkbox" checked={e.visible} onChange={(ev) => change(d, { visible: ev.target.checked })} aria-label="표시" />
                        </td>
                        <td>
                          <span className="row" style={{ gap: 8, flexWrap: "nowrap" }}>
                            {KINDS.map(([k, label]) => (
                              <label key={k} className="check small">
                                <input type="checkbox" checked={!!e.kindView[k]} onChange={(ev) => change(d, { kindView: { ...e.kindView, [k]: ev.target.checked } })} />
                                {label}
                              </label>
                            ))}
                          </span>
                        </td>
                        <td title={fmtTime(d.lastAt)}>{ago(d.lastAt)}</td>
                        <td>{aiCell(d, kind)}</td>
                        <td>{!isUltra(kind) && d.limitMmS ? `${d.goodMmS ?? "-"} / ${d.cautionMmS ?? "-"} / ${d.limitMmS}` : "-"}</td>
                        <td title={d.relocatedAt ? `이동 초기화 ${fmtTime(d.relocatedAt)}` : ""}>{d.exclusionCount ? `${d.exclusionCount}건` : "-"}</td>
                      </tr>
                    );
                  }
                  return (
                    <tr key={d.mac} className="click" onClick={() => setOpen(d.mac)}>
                      <td className="mono">{d.mac}</td>
                      <td>{d.displayName || <span className="muted">-</span>}</td>
                      <td>{d.location || "-"}</td>
                      <td>{kind || "-"}</td>
                      <td>{d.visible ? "표시" : <span className="muted">숨김</span>}</td>
                      <td title={fmtTime(d.lastAt)}>{ago(d.lastAt)}</td>
                      <td>{aiCell(d, kind)}</td>
                      <td>{!isUltra(kind) && d.limitMmS ? `${d.goodMmS ?? "-"} / ${d.cautionMmS ?? "-"} / ${d.limitMmS}` : "-"}</td>
                        <td title={d.relocatedAt ? `이동 초기화 ${fmtTime(d.relocatedAt)}` : ""}>{d.exclusionCount ? `${d.exclusionCount}건` : "-"}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        ) : (
          <Empty>{list.loading ? "불러오는 중…" : "장치가 없습니다."}</Empty>
        )}
      </section>
      {open && <DeviceModal mac={open} onClose={() => setOpen(null)} onChanged={list.reload} />}
    </div>
  );
}

/** 아직 패킷이 없는 센서를 미리 등록(레거시 장치 관리 '새 MAC'): 이름·위치·종류별 표시. */
function NewDeviceCard({ exists, onAdded }: { exists: (mac: string) => boolean; onAdded: (mac: string) => void }) {
  const { isAdmin } = useAuth();
  const groups = useScopeGroups();
  const [groupId, setGroupId] = useState<number | null>(null);
  const [form, setForm] = useState({ mac: "", displayName: "", location: "" });
  const [kinds, setKinds] = useState<Record<string, boolean>>({});
  const { busy, run } = useAction();
  const mac = form.mac.trim().toUpperCase();
  // 서버 규칙(Values.MAC_PATTERN)과 같게: 영대문자·숫자·: _ - 32자 이하
  const valid = /^[0-9A-Z:_-]{4,32}$/.test(mac);
  const dup = valid && exists(mac);
  const add = () =>
    run(async () => {
      const res = await api.patch<Device>(`/api/devices/${encodeURIComponent(mac)}`, {
        displayName: form.displayName.trim(),
        location: form.location.trim(),
        groupId: groupId ?? undefined,
      });
      if (KINDS.some(([k]) => kinds[k])) await api.patch(`/api/devices/${encodeURIComponent(res.mac || mac)}/kind-view`, { kindView: kinds });
      setForm({ mac: "", displayName: "", location: "" });
      setKinds({});
      onAdded(res.mac || mac);
    }, groupId ? "장치를 등록하고 그룹에 넣었습니다." : "장치를 등록했습니다.");
  return (
    <section className="card">
      <header className="card-head">
        <h2>
          새 MAC 사전 등록
          <Help>
            아직 데이터가 들어오지 않은 센서도 미리 이름·위치를 붙여 두면 수신 즉시 그 이름으로 보입니다. 이미 있는 MAC이면 이름·위치만 바뀝니다.
            어느 그룹에도 없는 센서는 고른 그룹에 들어갑니다. 다른 그룹에 배정된 센서는 등록할 수 없습니다.
          </Help>
        </h2>
      </header>
      <div className="row">
        <label className="field">
          <span>MAC</span>
          <input className="mono" value={form.mac} placeholder="AABBCCDDEEFF" onChange={(e) => setForm({ ...form, mac: e.target.value })} />
        </label>
        <label className="field">
          <span>표시 이름</span>
          <input maxLength={100} value={form.displayName} onChange={(e) => setForm({ ...form, displayName: e.target.value })} />
        </label>
        <label className="field">
          <span>설치 위치</span>
          <input maxLength={100} value={form.location} onChange={(e) => setForm({ ...form, location: e.target.value })} />
        </label>
        <label className="field">
          <span>그룹{isAdmin ? " (선택)" : ""}</span>
          <ScopeGroupSelect groups={groups.data?.items || []} value={groupId} onChange={setGroupId} noneLabel={isAdmin ? "(넣지 않음)" : undefined} />
        </label>
        <span className="row center" style={{ gap: 8, alignSelf: "flex-end" }}>
          {KINDS.map(([k, label]) => (
            <label key={k} className="check">
              <input type="checkbox" checked={!!kinds[k]} onChange={(e) => setKinds({ ...kinds, [k]: e.target.checked })} />
              {label}
            </label>
          ))}
        </span>
        <button type="button" style={{ alignSelf: "flex-end" }} disabled={busy || !valid || (!isAdmin && !dup && !groupId)} onClick={() => void add()}>
          {dup ? "이름·위치 갱신" : "등록"}
        </button>
      </div>
      {form.mac && !valid && <span className="error-text">MAC 형식을 확인하세요(예: AABBCCDDEEFF).</span>}
      {dup && <span className="muted small">이미 목록에 있는 MAC입니다.</span>}
    </section>
  );
}

/**
 * 단일 장치의 상세 메타·수신 이력·사진·표시 정보·진동 ISO 평가 구간·초음파 자동 추론 모델을 편집하는 모달.
 */
function DeviceModal({ mac, onClose, onChanged }: { mac: string; onClose: () => void; onChanged: () => void }) {
  const { canOperate } = useAuth();
  const canEdit = canOperate;
  const canLimit = canOperate;
  const detail = useLoad((signal) => api.get<Device>(`/api/devices/${encodeURIComponent(mac)}`, { signal }), [mac]);
  const d = detail.data;
  const kind = d ? sensorKind(d) : "";
  const ultra = isUltra(kind);
  const { busy, run } = useAction();
  const [form, setForm] = useState({ displayName: "", location: "", meta: "{}" });
  const [limit, setLimit] = useState({ limit: "", good: "", caution: "" });
  const [kinds, setKinds] = useState<Record<string, boolean>>({});
  const [photoTick, setPhotoTick] = useState(0);

  useEffect(() => {
    if (!d) return;
    setForm({ displayName: d.displayName || "", location: d.location || "", meta: JSON.stringify(d.meta || {}, null, 1) });
    setLimit({ limit: d.limitMmS ? String(d.limitMmS) : "", good: d.goodMmS ? String(d.goodMmS) : "", caution: d.cautionMmS ? String(d.cautionMmS) : "" });
    setKinds({ ...(d.kindView || {}) });
  }, [d]);

  const done = () => {
    detail.reload();
    onChanged();
  };

  const saveProfile = () =>
    run(async () => {
      let meta: Record<string, unknown>;
      try {
        meta = JSON.parse(form.meta || "{}");
      } catch {
        throw new Error("메타는 JSON 객체여야 합니다.");
      }
      await api.patch(`/api/devices/${encodeURIComponent(mac)}`, { displayName: form.displayName.trim(), location: form.location.trim(), meta });
      done();
    }, "장치 정보를 저장했습니다.");

  const saveLimit = () =>
    run(async () => {
      const n = (v: string) => (v.trim() ? Number(v) : null);
      await api.put(`/api/devices/${encodeURIComponent(mac)}/srss-limit`, { limitMmS: n(limit.limit), goodMmS: n(limit.good), cautionMmS: n(limit.caution) });
      done();
    }, "평가 구간을 저장했습니다.");

  const uploadPhoto = (file: File) =>
    run(async () => {
      const formData = new FormData();
      formData.set("file", file);
      await api.put(`/api/devices/${encodeURIComponent(mac)}/photo`, formData);
      setPhotoTick((t) => t + 1);
      done();
    }, "사진을 올렸습니다.");

  return (
    <Modal title={d ? `${d.displayName || "이름 없음"} · ${mac}` : mac} onClose={onClose} wide>
      <ErrorBox error={detail.error} onRetry={detail.reload} />
      {d && (
        <div className="grid two">
          <div className="page">
            <dl className="kv">
              <dt>종류</dt>
              <dd>{kind || "-"}</dd>
              <dt>저장 패킷</dt>
              <dd>{d.packetCount ?? "-"}건</dd>
              <dt>마지막 수신</dt>
              <dd>
                {fmtTime(d.lastAt)} · GW {d.lastGw || "-"} · 배터리 {d.lastBattery || "-"} · RSSI {d.lastRssi || "-"}
              </dd>
              <dt>센서 설정</dt>
              <dd className="mono small">{d.configPayload ? JSON.stringify(d.configPayload) : "-"}</dd>
              <dt>통계 제외</dt>
              <dd className="row">
                <span>
                  규칙 {d.exclusionCount ?? 0}건{d.relocatedAt ? ` · 마지막 이동 초기화 ${fmtTime(d.relocatedAt)}` : ""}
                </span>
                {canOperate && <RelocateResetButton mac={mac} onDone={done} />}
                <Link className="nav-btn" to={`/stats?tab=${ultra ? "ultrasonic" : "vibration"}&mac=${encodeURIComponent(mac)}`}>규칙 보기</Link>
              </dd>
              <dt>바로가기</dt>
              <dd className="row">
                <Link className="nav-btn" to={`/analysis?mac=${encodeURIComponent(mac)}`}>분석</Link>
                <Link className="nav-btn" to={`/stats?tab=${ultra ? "ultrasonic" : "vibration"}&mac=${encodeURIComponent(mac)}`}>통계</Link>
                {ultra && <Link className="nav-btn" to={`/models?mac=${encodeURIComponent(mac)}`}>진단모델</Link>}
              </dd>
            </dl>
            {d.photoFile ? (
              <img className="photo" src={`/api/devices/${encodeURIComponent(mac)}/photo?v=${photoTick}-${encodeURIComponent(d.photoFile)}`} alt="센서 사진" />
            ) : (
              <div className="note">등록된 사진이 없습니다.</div>
            )}
            {canEdit && (
              <div className="row">
                <label className="field">
                  <span>사진 올리기 (15MB 이하)</span>
                  <input type="file" accept="image/*" disabled={busy} onChange={(e) => e.target.files?.[0] && void uploadPhoto(e.target.files[0])} />
                </label>
                {d.photoFile && (
                  <button
                    type="button"
                    className="danger"
                    disabled={busy}
                    onClick={() => void run(() => api.del(`/api/devices/${encodeURIComponent(mac)}/photo`), "사진을 지웠습니다.").then(done)}
                  >
                    사진 삭제
                  </button>
                )}
              </div>
            )}
          </div>
          <div className="page">
            {canEdit ? (
              <section className="card">
                <header className="card-head">
                  <h2>표시 정보</h2>
                </header>
                <div className="form-grid">
                  <label className="field">
                    <span>표시 이름 (100자)</span>
                    <input maxLength={100} value={form.displayName} onChange={(e) => setForm({ ...form, displayName: e.target.value })} />
                  </label>
                  <label className="field">
                    <span>설치 위치 (100자)</span>
                    <input maxLength={100} value={form.location} onChange={(e) => setForm({ ...form, location: e.target.value })} />
                  </label>
                </div>
                <label className="field" style={{ marginTop: 8 }}>
                  <span>메타(JSON)</span>
                  <textarea rows={3} className="mono" value={form.meta} onChange={(e) => setForm({ ...form, meta: e.target.value })} />
                </label>
                <div className="row" style={{ marginTop: 8 }}>
                  <button type="button" disabled={busy} onClick={() => void saveProfile()}>
                    저장
                  </button>
                  <label className="check">
                    <input
                      type="checkbox"
                      checked={d.visible}
                      disabled={busy}
                      onChange={(e) =>
                        void run(() => api.patch(`/api/devices/${encodeURIComponent(mac)}/visible`, { visible: e.target.checked }), "표시 여부를 바꿨습니다.").then(done)
                      }
                    />
                    현황·통계에 표시
                  </label>
                  {d.displayName && (
                    <button
                      type="button"
                      className="danger"
                      disabled={busy}
                      onClick={() => {
                        if (!window.confirm("표시 이름을 지울까요? 패킷이 없는 장치면 배치·상태도 함께 정리됩니다.")) return;
                        void run(() => api.del(`/api/devices/${encodeURIComponent(mac)}/name`), "표시 이름을 지웠습니다.").then(done);
                      }}
                    >
                      이름 삭제
                    </button>
                  )}
                </div>
                <div className="row" style={{ marginTop: 8 }}>
                  <span className="muted small">종류별 표시</span>
                  {["ADXL", "PIEZO", "ULTRASONIC"].map((k) => (
                    <label key={k} className="check">
                      <input type="checkbox" checked={!!kinds[k]} onChange={(e) => setKinds({ ...kinds, [k]: e.target.checked })} />
                      {k}
                    </label>
                  ))}
                  <button
                    type="button"
                    className="small ghost"
                    disabled={busy}
                    onClick={() => void run(() => api.patch(`/api/devices/${encodeURIComponent(mac)}/kind-view`, { kindView: kinds }), "종류별 표시를 저장했습니다.").then(done)}
                  >
                    저장
                  </button>
                </div>
              </section>
            ) : (
              <dl className="kv">
                <dt>표시 이름</dt>
                <dd>{d.displayName || "-"}</dd>
                <dt>위치</dt>
                <dd>{d.location || "-"}</dd>
              </dl>
            )}
            {!ultra && (
              <section className="card">
                <header className="card-head">
                  <h2>
                    진동 평가 구간 (mm/s RMS)
                    <Help>양호·주의는 둘 다 쓰거나 둘 다 비우고, 양호 &lt; 주의 &lt; 위험이어야 합니다.</Help>
                  </h2>
                </header>
                <p className="hint">비우면 ISO 20816-3 기본값(위험 4.5)을 씁니다.</p>
                <div className="form-grid">
                  {(
                    [
                      ["good", "양호 상한"],
                      ["caution", "주의 상한"],
                      ["limit", "위험 기준"],
                    ] as const
                  ).map(([k, label]) => (
                    <label key={k} className="field">
                      <span>{label}</span>
                      <input value={limit[k]} disabled={!canLimit} onChange={(e) => setLimit({ ...limit, [k]: e.target.value })} />
                    </label>
                  ))}
                </div>
                {canLimit && (
                  <div className="row" style={{ marginTop: 8 }}>
                    <button type="button" disabled={busy} onClick={() => void saveLimit()}>
                      저장
                    </button>
                  </div>
                )}
              </section>
            )}
            {ultra && canOperate && <ActiveModelCard device={d} onSaved={done} />}
            {!ultra && kind && canOperate && <VibModelCard device={d} onSaved={done} />}
          </div>
        </div>
      )}
    </Modal>
  );
}

/** 목록의 'AI' 칸: 초음파는 자동 추론 모델, 진동은 센서 종류별 진동 모델(자동 꺼짐 표시). */
function aiCell(d: Device, kind: string) {
  if (isUltra(kind)) return d.autoInferEnabled ? d.activeModelName || "기본 모델" : "끔";
  const v = d.vibModels || {};
  const parts = (["ADXL", "PIEZO"] as const)
    .filter((t) => v[t])
    .map((t) => `${t} ${v[t]!.modelName || "#" + v[t]!.modelId}${v[t]!.autoInferEnabled ? "" : "(끔)"}`);
  return parts.length ? parts.join(" · ") : "-";
}

/**
 * 진동 센서의 센서 종류(ADXL/PIEZO)별 진동 AI 모델 적용·자동 추론 켜기/끄기 카드.
 * 진동은 공용 기본 모델이 없어, 모델을 고르지 않으면 자동 추론과 AI 이중 알람이 꺼진다.
 */
function VibModelCard({ device, onSaved }: { device: Device; onSaved: () => void }) {
  const models = useLoad((signal) => api.get<{ items: AiModel[] }>(`/api/models?mac=${encodeURIComponent(device.mac)}&domain=vibration`, { signal }), [device.mac]);
  const ready = (models.data?.items || []).filter((m) => m.status === "ready");
  const types = (["ADXL", "PIEZO"] as const).filter((t) => device.vibModels?.[t] || ready.some((m) => m.sensorType === t));
  return (
    <section className="card">
      <header className="card-head">
        <h2>진동 AI 자동 추론</h2>
        <Link className="nav-btn" to={`/models?domain=vib&mac=${encodeURIComponent(device.mac)}`}>
          진동 진단모델
        </Link>
      </header>
      <ErrorBox error={models.error} onRetry={models.reload} />
      {!types.length && !models.loading && <div className="muted small">이 센서로 학습한 진동 모델이 없습니다. 진단모델 › 진동 AI에서 정상 데이터로 먼저 만드세요.</div>}
      {types.map((t) => (
        <VibModelRow key={t} device={device} type={t} models={ready.filter((m) => m.sensorType === t)} onSaved={onSaved} />
      ))}
    </section>
  );
}

function VibModelRow({ device, type, models, onSaved }: { device: Device; type: "ADXL" | "PIEZO"; models: AiModel[]; onSaved: () => void }) {
  const cur = device.vibModels?.[type];
  const [modelId, setModelId] = useState<number>(cur?.modelId || 0);
  const [enabled, setEnabled] = useState(cur ? cur.autoInferEnabled : true);
  const { busy, run } = useAction();
  return (
    <div className="row" style={{ marginBottom: 6 }}>
      <b style={{ width: 52 }}>{type}</b>
      <select value={modelId} onChange={(e) => setModelId(Number(e.target.value))}>
        <option value={0}>사용 안 함</option>
        {models.map((m) => (
          <option key={m.id} value={m.id}>
            {m.name}
          </option>
        ))}
        {cur && !models.some((m) => m.id === cur.modelId) && <option value={cur.modelId}>{cur.modelName || `#${cur.modelId}`}</option>}
      </select>
      <label className="check">
        <input type="checkbox" checked={enabled} disabled={!modelId} onChange={(e) => setEnabled(e.target.checked)} />
        자동 추론
      </label>
      <button
        type="button"
        disabled={busy}
        onClick={() =>
          void run(
            () => api.put(`/api/devices/${encodeURIComponent(device.mac)}/vib-model`, { sensorType: type, modelId: modelId || null, autoInferEnabled: enabled }),
            `${type} 진동 AI 설정을 저장했습니다.`,
          ).then(onSaved)
        }
      >
        저장
      </button>
    </div>
  );
}

/** 초음파 센서의 실시간 자동 추론 켜기/끄기 및 적용 모델(공용 기본 또는 전용 모델)을 설정하는 카드. */
function ActiveModelCard({ device, onSaved }: { device: Device; onSaved: () => void }) {
  const models = useLoad((signal) => api.get<{ items: AiModel[] }>(`/api/models?mac=${encodeURIComponent(device.mac)}`, { signal }), [device.mac]);
  const [enabled, setEnabled] = useState(device.autoInferEnabled);
  const [modelId, setModelId] = useState<number>(device.activeModelId || 0);
  const { busy, run } = useAction();
  const ready = (models.data?.items || []).filter((m) => m.status === "ready");
  return (
    <section className="card">
      <header className="card-head">
        <h2>실시간 자동 추론</h2>
      </header>
      <div className="row">
        <label className="check">
          <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} />
          자동 추론
        </label>
        <select value={modelId} disabled={!enabled} onChange={(e) => setModelId(Number(e.target.value))}>
          <option value={0}>기본 모델(공용)</option>
          {ready
            .filter((m) => !m.isDefault)
            .map((m) => (
              <option key={m.id} value={m.id}>
                {m.name}
              </option>
            ))}
        </select>
        <button
          type="button"
          disabled={busy}
          onClick={() =>
            void run(
              () => api.put(`/api/devices/${encodeURIComponent(device.mac)}/active-model`, { autoInferEnabled: enabled, activeModelId: modelId || null }),
              "자동 추론 설정을 저장했습니다.",
            ).then(onSaved)
          }
        >
          저장
        </button>
      </div>
    </section>
  );
}
