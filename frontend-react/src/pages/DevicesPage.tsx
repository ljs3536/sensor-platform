/**
 * 장치: 목록 · 상세 프로필. ADMIN은 표시 이름·위치·메타·표시 여부·종류별 표시·진동 평가 구간·사진을 고친다.
 * ADMIN·OPERATOR(할당 MAC)는 초음파 실시간 자동 추론 모델을 바꾼다.
 */
import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { api, qs } from "../api/client";
import type { AiModel, Device } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { Empty, ErrorBox, Modal, useAction, useLoad } from "../components/ui";
import { ago, fmtTime } from "../lib/format";
import { isUltra, sensorKind } from "../lib/devices";

export default function DevicesPage() {
  const { isAdmin } = useAuth();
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
  const [open, setOpen] = useState<string | null>(null);
  const q = search.trim().toUpperCase();
  const items = (list.data?.items || []).filter(
    (d) => !q || d.mac.includes(q) || (d.displayName || "").toUpperCase().includes(q) || (d.location || "").toUpperCase().includes(q),
  );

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
        {isAdmin && (
          <label className="check" title="어느 그룹에도 속하지 않은 장치(신규 MAC 배정용)">
            <input type="checkbox" checked={unassigned} onChange={(e) => setUnassigned(e.target.checked)} />
            그룹 미배정만
          </label>
        )}
        <span className="spacer" />
        <span className="muted">{items.length}대</span>
      </div>
      <ErrorBox error={list.error} onRetry={list.reload} />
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
                  <th>마지막 수신</th>
                  <th>자동 추론 모델</th>
                  <th>평가 구간(mm/s)</th>
                </tr>
              </thead>
              <tbody>
                {items.map((d) => {
                  const kind = sensorKind(d);
                  return (
                    <tr key={d.mac} className="click" onClick={() => setOpen(d.mac)}>
                      <td className="mono">{d.mac}</td>
                      <td>{d.displayName || <span className="muted">-</span>}</td>
                      <td>{d.location || "-"}</td>
                      <td>{kind || "-"}</td>
                      <td>{d.visible ? "표시" : <span className="muted">숨김</span>}</td>
                      <td title={fmtTime(d.lastAt)}>{ago(d.lastAt)}</td>
                      <td>{isUltra(kind) ? (d.autoInferEnabled ? d.activeModelName || "기본 모델" : "끔") : "-"}</td>
                      <td>{!isUltra(kind) && d.limitMmS ? `${d.goodMmS ?? "-"} / ${d.cautionMmS ?? "-"} / ${d.limitMmS}` : "-"}</td>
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

function DeviceModal({ mac, onClose, onChanged }: { mac: string; onClose: () => void; onChanged: () => void }) {
  const { isAdmin, canOperate } = useAuth();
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
              <dt>바로가기</dt>
              <dd className="row">
                <Link to={`/analysis?mac=${encodeURIComponent(mac)}`}>분석</Link>
                <Link to={`/stats?tab=${ultra ? "ultrasonic" : "vibration"}&mac=${encodeURIComponent(mac)}`}>통계</Link>
                {ultra && <Link to={`/models?mac=${encodeURIComponent(mac)}`}>진단모델</Link>}
              </dd>
            </dl>
            {d.photoFile ? (
              <img className="photo" src={`/api/devices/${encodeURIComponent(mac)}/photo?v=${photoTick}-${encodeURIComponent(d.photoFile)}`} alt="센서 사진" />
            ) : (
              <div className="note">등록된 사진이 없습니다.</div>
            )}
            {isAdmin && (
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
            {isAdmin ? (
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
                  <h2>진동 평가 구간 (mm/s RMS)</h2>
                </header>
                <p className="hint">비우면 ISO 20816-3 기본값(위험 4.5)을 씁니다. 양호·주의는 둘 다 쓰거나 둘 다 비우고, 양호 &lt; 주의 &lt; 위험이어야 합니다.</p>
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
                      <input value={limit[k]} disabled={!isAdmin} onChange={(e) => setLimit({ ...limit, [k]: e.target.value })} />
                    </label>
                  ))}
                </div>
                {isAdmin && (
                  <div className="row" style={{ marginTop: 8 }}>
                    <button type="button" disabled={busy} onClick={() => void saveLimit()}>
                      저장
                    </button>
                  </div>
                )}
              </section>
            )}
            {ultra && canOperate && <ActiveModelCard device={d} onSaved={done} />}
          </div>
        </div>
      )}
    </Modal>
  );
}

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
