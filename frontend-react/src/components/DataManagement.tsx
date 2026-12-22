/**
 * 관리자 › 데이터 관리 탭(`/admin?tab=data`, ADMIN 전용).
 * - 원본 패킷 보관 기간, ingestor 누적 CSV → DB 일괄 가져오기.
 * - 주요 API: `GET/PUT /api/settings/retention`, `GET /api/import/csv/status`, `POST /api/import/csv`.
 */
import { useEffect, useState } from "react";
import { api } from "../api/client";
import type { CsvStatus } from "../api/types";
import { ErrorBox, useAction, useLoad, usePolling } from "./ui";

/** 데이터 관리 탭: 원본 패킷 보관 일수(0=영구)와 누적 CSV 가져오기(ADMIN 전용). */
export default function DataManagement() {
  const retention = useLoad((signal) => api.get<{ days: number }>("/api/settings/retention", { signal }), []);
  const [days, setDays] = useState("");
  const { busy, run } = useAction();
  useEffect(() => {
    if (retention.data) setDays(String(retention.data.days));
  }, [retention.data]);
  const save = () => {
    const next = Number(days);
    const cur = retention.data?.days ?? 0;
    // 0은 영구 보관이므로, 0이 아니면서 지금(영구 포함)보다 짧으면 줄이는 것이다.
    const shorter = next > 0 && (cur === 0 || next < cur);
    const ask = `보관 기간을 ${cur === 0 ? "영구" : `${cur}일`}에서 ${next}일로 줄이면 더 오래된 원본이 다음 새벽에 지워집니다. 지워진 기간의 통계는 다시 계산할 수 없습니다. 계속할까요?`;
    if (shorter && !window.confirm(ask)) return;
    void run(() => api.put("/api/settings/retention", { days: next }), "보관 기간을 저장했습니다.").then(retention.reload);
  };
  return (
    <div className="grid two">
      <section className="card">
        <header className="card-head">
          <h2>원본 패킷 보관 기간</h2>
        </header>
        <ErrorBox error={retention.error} onRetry={retention.reload} />
        <p className="hint">기간이 지난 원본 packet은 매일 새벽 배치로 지웁니다. 0이면 지우지 않습니다. 통계와 추론 이력은 남지만, 설정에서 보정 기준을 바꿔 통계를 다시 계산하면 <b>원본이 없는 기간의 통계는 사라지거나 화면에 보이지 않게 됩니다.</b></p>
        <div className="row">
          <label className="field">
            <span>일수 (0 = 영구)</span>
            <input type="number" min={0} value={days} onChange={(e) => setDays(e.target.value)} />
          </label>
          <button
            type="button"
            disabled={busy || days === "" || Number(days) < 0}
            onClick={save}
          >
            저장
          </button>
        </div>
      </section>
      <CsvCard />
    </div>
  );
}

/** ingestor CSV 폴더 스캔 현황 조회, 일괄 DB 가져오기 시작 및 2초 간격 진행률 폴링 카드. */
function CsvCard() {
  const status = useLoad((signal) => api.get<CsvStatus>("/api/import/csv/status", { signal }), []);
  const { busy, run } = useAction();
  usePolling(async () => status.setData(await api.get<CsvStatus>("/api/import/csv/status")), 2000, !!status.data?.running);
  const s = status.data;
  return (
    <section className="card">
      <header className="card-head">
        <h2>누적 CSV 가져오기</h2>
      </header>
      <ErrorBox error={status.error} onRetry={status.reload} />
      <p className="hint">ingestor의 CSV 폴더에 쌓인 수신 기록을 DB로 가져옵니다(source=csv). 이미 있는 패킷은 중복으로 건너뜁니다. 보관 기간보다 오래된 기록은 가져와도 다음 새벽에 원본이 지워집니다.</p>
      {s && (
        <>
          <dl className="kv">
            <dt>폴더</dt>
            <dd>{s.scan ? `파일 ${s.scan.files}개 · 폴더 ${s.scan.folders}개 · ${s.scan.mb} MB` : "-"}</dd>
            <dt>상태</dt>
            <dd>
              {s.running ? `진행 중 (${s.phase})` : s.finished_at ? `완료 ${s.finished_at}` : "대기"}
              {s.error && <span className="error-text"> · {s.error}</span>}
            </dd>
            {s.result && (
              <>
                <dt>결과</dt>
                <dd className="mono small">{JSON.stringify(s.result)}</dd>
              </>
            )}
          </dl>
          {s.running && s.total > 0 && (
            <div className="progress" style={{ marginTop: 8 }}>
              <i style={{ width: `${(s.done / s.total) * 100}%` }} />
            </div>
          )}
          <div className="row" style={{ marginTop: 8 }}>
            <button
              type="button"
              disabled={busy || s.running}
              onClick={() => {
                if (!window.confirm("CSV 가져오기를 시작할까요? 데이터가 많으면 오래 걸립니다.")) return;
                void run(() => api.post("/api/import/csv"), "가져오기를 시작했습니다.").then(status.reload);
              }}
            >
              가져오기 시작
            </button>
          </div>
        </>
      )}
    </section>
  );
}
