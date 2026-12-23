/**
 * 통계 제외(통합-DB-DDL-설계서 3.5) 공용 UI.
 * 원본 패킷은 그대로 두고 `stat_exclusion` 규칙만 등록·삭제한다. 규칙이 바뀌면 서버가 영향받는 시간 버킷만 다시 계산한다.
 * - {@link ExclusionManageModal}: /stats 제외 관리(기간 등록 · 목록 · 복원)
 * - {@link PacketExclusionToggle}: /analysis 패킷·ADXL 세트 단위 "통계에서 제외" 토글
 * - {@link RelocateResetButton}: /devices "센서 이동 초기화"(이동 시각 이전 데이터 전부 제외)
 */
import { useState } from "react";
import { api, qs } from "../api/client";
import type { ExclusionReason, StatExclusion, StatExclusionList } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { deviceLabel, fmtTime } from "../lib/format";
import { useDevices } from "../lib/devices";
import { Empty, ErrorBox, Help, Modal, useAction, useLoad } from "./ui";

export const REASON_LABEL: Record<ExclusionReason, string> = {
  anomaly: "이상 데이터",
  maintenance: "정비·점검",
  relocated: "센서 이동",
  other: "기타",
};

const SCOPE_LABEL: Record<string, string> = { range: "기간", packet: "패킷 1건", set: "ADXL 세트" };

/** 규칙 대상을 사람이 읽을 문장으로. */
export function exclusionTarget(r: StatExclusion): string {
  if (r.scope === "packet") return `패킷 #${r.packetId}`;
  if (r.scope === "set") return `세트 ${r.setKey}`;
  if (!r.startAt) return `처음 ~ ${fmtTime(r.endAt)} 이전`;
  if (!r.endAt) return `${fmtTime(r.startAt)} 이후 계속`;
  return `${fmtTime(r.startAt)} ~ ${fmtTime(r.endAt)}`;
}

/** 지금 시각(로컬)을 datetime-local 입력 값(YYYY-MM-DDTHH:mm)으로. */
function nowLocal(): string {
  const d = new Date();
  d.setMinutes(d.getMinutes() - d.getTimezoneOffset());
  return d.toISOString().slice(0, 16);
}

/** 규칙 목록 표(복원 = 규칙 삭제). */
function ExclusionTable({ items, onChanged, showDevice }: { items: StatExclusion[]; onChanged: () => void; showDevice: boolean }) {
  const { canOperate } = useAuth();
  const { busy, run } = useAction();
  if (!items.length) return <Empty>등록된 통계 제외 규칙이 없습니다.</Empty>;
  return (
    <div className="table-wrap">
      <table className="data">
        <thead>
          <tr>
            <th>#</th>
            {showDevice && <th>장치</th>}
            <th>범위</th>
            <th>대상</th>
            <th>사유</th>
            <th>메모</th>
            <th>등록</th>
            {canOperate && <th />}
          </tr>
        </thead>
        <tbody>
          {items.map((r) => (
            <tr key={r.id}>
              <td className="mono">{r.id}</td>
              {showDevice && <td>{deviceLabel(r.displayName, r.mac)}</td>}
              <td>{SCOPE_LABEL[r.scope] || r.scope}</td>
              <td className="small">{exclusionTarget(r)}</td>
              <td>{REASON_LABEL[r.reason] || r.reason}</td>
              <td className="small">{r.memo || "-"}</td>
              <td className="small" title={fmtTime(r.createdAt)}>
                {r.createdByName || "-"} · {fmtTime(r.createdAt, false)}
              </td>
              {canOperate && (
                <td>
                  <button
                    type="button"
                    className="ghost small"
                    disabled={busy}
                    onClick={() => {
                      if (!window.confirm(`규칙 #${r.id}을 지우고 원래 통계로 되돌릴까요?`)) return;
                      void run(() => api.del(`/api/stats/exclusions/${r.id}`), "규칙을 지웠습니다. 해당 시간대 통계를 다시 계산합니다.").then(onChanged);
                    }}
                  >
                    복원
                  </button>
                </td>
              )}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

/** /stats 통계 제외 관리 창: 기간 제외 등록 · 규칙 목록 · 복원. */
export function ExclusionManageModal({ onClose, defaultMac = "" }: { onClose: () => void; defaultMac?: string }) {
  const { canOperate } = useAuth();
  const { devices } = useDevices();
  const [filterMac, setFilterMac] = useState(defaultMac);
  const [form, setForm] = useState({ mac: defaultMac, startAt: "", endAt: "", reason: "anomaly" as ExclusionReason, memo: "" });
  const list = useLoad((signal) => api.get<StatExclusionList>(`/api/stats/exclusions${qs({ mac: filterMac })}`, { signal }), [filterMac]);
  const { busy, run } = useAction();

  const add = async () => {
    if (!form.mac) return window.alert("장치를 고르세요.");
    if (!form.startAt && !form.endAt) return window.alert("시작·끝 중 하나 이상을 입력하세요.");
    const res = await run(
      () =>
        api.post<{ targetPackets: number; buckets: number }>("/api/stats/exclusions", {
          scope: "range",
          mac: form.mac,
          startAt: form.startAt,
          endAt: form.endAt,
          reason: form.reason,
          memo: form.memo.trim(),
        }),
    );
    if (res) {
      window.alert(`등록했습니다. 대상 패킷 ${res.targetPackets}건 · 다시 계산할 시간 ${res.buckets}개`);
      setForm({ ...form, startAt: "", endAt: "", memo: "" });
      list.reload();
    }
  };

  return (
    <Modal title="통계 제외 관리" onClose={onClose} wide>
      <p className="muted small">
        원본은 그대로 두고 통계 계산에서만 뺍니다.
        <Help>
          <p>통계(진동 SRSS · 초음파 dB) 계산에서만 빼고 원본 데이터는 지우지 않습니다. 규칙을 지우면(복원) 그 시간대를 다시 계산해 원래 값으로 돌아갑니다.</p>
          <p>패킷·ADXL 세트 단위 제외는 데이터 분석 화면에서 할 수 있습니다.</p>
        </Help>
      </p>
      {canOperate && (
        <section className="card">
          <header className="card-head">
            <h2>기간 제외 등록</h2>
          </header>
          <div className="form-grid">
            <label className="field">
              <span>장치</span>
              <select value={form.mac} onChange={(e) => setForm({ ...form, mac: e.target.value })}>
                <option value="">선택</option>
                {devices.map((d) => (
                  <option key={d.mac} value={d.mac}>
                    {deviceLabel(d.displayName, d.mac)}
                  </option>
                ))}
              </select>
            </label>
            <label className="field">
              <span>사유</span>
              <select value={form.reason} onChange={(e) => setForm({ ...form, reason: e.target.value as ExclusionReason })}>
                {(Object.keys(REASON_LABEL) as ExclusionReason[]).map((k) => (
                  <option key={k} value={k}>
                    {REASON_LABEL[k]}
                  </option>
                ))}
              </select>
            </label>
            <label className="field">
              <span>시작 (비우면 처음부터)</span>
              <input type="datetime-local" value={form.startAt} onChange={(e) => setForm({ ...form, startAt: e.target.value })} />
            </label>
            <label className="field">
              <span>끝 (이 시각 전까지, 비우면 이후 계속)</span>
              <input type="datetime-local" value={form.endAt} onChange={(e) => setForm({ ...form, endAt: e.target.value })} />
            </label>
          </div>
          <label className="field" style={{ marginTop: 8 }}>
            <span>메모 (255자)</span>
            <input maxLength={255} value={form.memo} onChange={(e) => setForm({ ...form, memo: e.target.value })} />
          </label>
          <div className="row" style={{ marginTop: 8 }}>
            <button type="button" disabled={busy} onClick={() => void add()}>
              제외 등록
            </button>
          </div>
        </section>
      )}
      <section className="card">
        <header className="card-head">
          <h2>등록된 규칙</h2>
          <span className="grow" />
          <select value={filterMac} onChange={(e) => setFilterMac(e.target.value)} aria-label="장치 필터">
            <option value="">전체 장치</option>
            {devices.map((d) => (
              <option key={d.mac} value={d.mac}>
                {deviceLabel(d.displayName, d.mac)}
              </option>
            ))}
          </select>
          <button type="button" className="ghost small" onClick={list.reload}>
            새로고침
          </button>
        </header>
        {!!list.data?.pendingBuckets && <div className="note">다시 계산 대기 중인 시간 버킷 {list.data.pendingBuckets}개</div>}
        <ErrorBox error={list.error} onRetry={list.reload} />
        {list.data && <ExclusionTable items={list.data.items} onChanged={list.reload} showDevice={!filterMac} />}
      </section>
    </Modal>
  );
}

/**
 * /analysis 패킷(또는 ADXL 세트) 단위 "통계에서 제외" 토글.
 * 기간 규칙으로 빠져 있으면 해제 버튼 대신 그 규칙을 알려 준다(기간 규칙은 통계 화면에서 관리).
 */
export function PacketExclusionToggle({ packetId, mac, setKey }: { packetId: number; mac: string; setKey?: string | null }) {
  const { canOperate } = useAuth();
  const state = useLoad(
    (signal) => api.get<{ excluded: boolean; items: StatExclusion[] }>(`/api/stats/exclusions/packet/${packetId}`, { signal }),
    [packetId],
  );
  const { busy, run } = useAction();
  const useSet = !!setKey;
  const rules = state.data?.items || [];
  const own = rules.filter((r) => (useSet ? r.scope === "set" && r.setKey === setKey : r.scope === "packet" && r.packetId === packetId));
  const others = rules.filter((r) => !own.includes(r));

  if (state.error) return <span className="muted small">통계 제외 상태를 읽지 못했습니다.</span>;
  if (!state.data) return null;

  const add = () => {
    const reasonText = window.prompt(`${useSet ? "이 ADXL 세트(X·Y·Z)" : "이 패킷"}를 통계에서 뺍니다. 메모(선택):`, "");
    if (reasonText === null) return;
    void run(
      () =>
        api.post("/api/stats/exclusions", useSet ? { scope: "set", mac, setKey, reason: "anomaly", memo: reasonText.trim() } : { scope: "packet", packetId, reason: "anomaly", memo: reasonText.trim() }),
      "통계에서 뺐습니다. 해당 시간대 통계를 다시 계산합니다.",
    ).then(state.reload);
  };
  const remove = () => {
    void run(async () => {
      for (const r of own) await api.del(`/api/stats/exclusions/${r.id}`);
    }, "통계 제외를 해제했습니다.").then(state.reload);
  };

  return (
    <span className="row" style={{ gap: 8 }}>
      {own.length > 0 ? (
        <>
          <span className="chip off">통계 제외됨</span>
          {canOperate && (
            <button type="button" className="ghost small" disabled={busy} onClick={remove}>
              통계에 다시 포함
            </button>
          )}
        </>
      ) : (
        canOperate && (
          <button type="button" className="ghost small" disabled={busy} onClick={add} title="원본은 그대로 두고 진동·초음파 통계 계산에서만 뺍니다.">
            {useSet ? "세트 통계에서 제외" : "통계에서 제외"}
          </button>
        )
      )}
      {others.length > 0 && (
        <span className="muted small" title={others.map((r) => `#${r.id} ${exclusionTarget(r)}`).join("\n")}>
          {others.map((r) => `${SCOPE_LABEL[r.scope]} 규칙 #${r.id}`).join(", ")}로 통계 제외 중
        </span>
      )}
    </span>
  );
}

/** /devices "센서 이동 초기화": 이동 시각 이전 데이터를 통계에서 모두 뺀다(기간 규칙 start=없음, end=이동 시각). */
export function RelocateResetButton({ mac, onDone }: { mac: string; onDone?: () => void }) {
  const { busy, run } = useAction();
  const [open, setOpen] = useState(false);
  const [at, setAt] = useState(nowLocal());
  const [memo, setMemo] = useState("");
  return (
    <>
      <button type="button" className="ghost small" disabled={busy} onClick={() => { setAt(nowLocal()); setOpen(true); }}>
        센서 이동 초기화
      </button>
      {open && (
        <Modal
          title="센서 이동 초기화"
          onClose={() => setOpen(false)}
          footer={
            <>
              <button type="button" className="ghost" onClick={() => setOpen(false)}>
                취소
              </button>
              <button
                type="button"
                disabled={busy || !at}
                onClick={() =>
                  void run(
                    () => api.post(`/api/devices/${encodeURIComponent(mac)}/stats-reset`, { endAt: at, memo: memo.trim() }),
                    "이동 이전 데이터를 통계에서 뺐습니다. 통계를 다시 계산합니다.",
                  ).then((r) => {
                    if (r === undefined) return;
                    setOpen(false);
                    onDone?.();
                  })
                }
              >
                초기화
              </button>
            </>
          }
        >
          <p className="small">
            이동 시각 <b>이전</b> 데이터를 이 센서의 통계에서 모두 뺍니다.
            <Help>
              <p>센서를 다른 위치로 옮겼을 때 씁니다. 진동 SRSS · 초음파 dB/기준선 비교 통계에서 뺍니다.</p>
              <p>원본 데이터는 그대로 남고, 통계 화면의 "통계 제외 관리"에서 규칙을 지우면 되돌릴 수 있습니다.</p>
            </Help>
          </p>
          <label className="field">
            <span>이동 시각</span>
            <input type="datetime-local" value={at} onChange={(e) => setAt(e.target.value)} />
          </label>
          <label className="field" style={{ marginTop: 8 }}>
            <span>메모 (선택)</span>
            <input maxLength={255} value={memo} placeholder="예: 2번 펌프 → 3번 펌프" onChange={(e) => setMemo(e.target.value)} />
          </label>
        </Modal>
      )}
    </>
  );
}
