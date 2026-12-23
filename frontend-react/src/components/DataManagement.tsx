/**
 * 관리자 › 데이터 관리 탭(`/admin?tab=data`, ADMIN 전용).
 * - 원본 패킷 보관 기간, ingestor 누적 CSV → DB 일괄 가져오기, 격리 파일 현황(읽기 전용).
 * - 주요 API: `GET/PUT /api/settings/retention`, `GET /api/import/csv/status`, `POST /api/import/csv`, `GET /api/admin/quarantine`.
 */
import { useEffect, useState } from "react";
import { api } from "../api/client";
import type { CsvStatus, QuarantineSummary } from "../api/types";
import { fmtTime } from "../lib/format";
import { Empty, ErrorBox, Help, useAction, useLoad, usePolling } from "./ui";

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
    <>
    <div className="grid two">
      <section className="card">
        <header className="card-head">
          <h2>
            원본 패킷 보관 기간
            <Help>
              <p>기간이 지난 원본 packet은 매일 새벽 배치로 지웁니다. 통계와 추론 이력은 남습니다.</p>
              <p>다만 설정에서 보정 기준을 바꿔 통계를 다시 계산하면 <b>원본이 없는 기간의 통계는 사라지거나 보이지 않게 됩니다.</b></p>
            </Help>
          </h2>
        </header>
        <ErrorBox error={retention.error} onRetry={retention.reload} />
        <p className="hint">기간이 지난 원본은 매일 새벽에 지웁니다.</p>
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
    <QuarantineCard />
    </>
  );
}

/** 격리 레코드의 작업 종류 표시 이름 */
const OP_LABEL: Record<string, string> = {
  packet: "수신 패킷",
  csv_packet: "CSV 패킷",
  sensor_config: "센서 설정",
  app_setting: "전역 설정",
};

/** 바이트 수를 읽기 쉬운 단위로 바꾼다. */
function fmtBytes(n: number): string {
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
  return `${(n / 1024 / 1024).toFixed(1)} MB`;
}

/**
 * ingestor가 DB에 넣지 못하고 격리한 레코드(`/data/spool/quarantine`) 현황 카드(읽기 전용).
 * 건수가 0이 아니면 DB 제약·데이터 오류가 있었다는 뜻이므로, 최근 오류 메시지로 원인을 확인한다.
 */
function QuarantineCard() {
  const q = useLoad((signal) => api.get<QuarantineSummary>("/api/admin/quarantine?limit=20", { signal }), []);
  const s = q.data;
  return (
    <section className="card" style={{ marginTop: 16 }}>
      <header className="card-head">
        <h2>
          격리 파일 (DB 저장 실패 레코드)
          <Help>
            <p>DB가 거부한 패킷·설정과 그 오류 메시지를 ingestor 서버의 격리 폴더에 날짜별 파일로 남긴 기록입니다.{s?.retentionDays ? ` ${s.retentionDays}일이 지난 파일은 자동으로 지워집니다.` : ""}</p>
            <p>센서 설정·전역 설정 오류는 해당 화면에서 다시 저장하면 됩니다.</p>
          </Help>
        </h2>
        <button type="button" className="ghost small" onClick={q.reload}>
          새로고침
        </button>
      </header>
      <ErrorBox error={q.error} onRetry={q.reload} />
      <p className="hint">패킷은 위의 "누적 CSV 가져오기"로 다시 넣을 수 있습니다.</p>
      {s && (
        <>
          <dl className="kv">
            <dt>전체</dt>
            <dd>
              {s.total === 0 ? (
                <span className="chip on">0건</span>
              ) : (
                <span className="chip off">{s.total.toLocaleString()}건</span>
              )}{" "}
              · {fmtBytes(s.bytes)} · 파일 {s.files.length}개
            </dd>
            <dt>종류별</dt>
            <dd>
              {Object.keys(s.byOp).length
                ? Object.entries(s.byOp)
                    .map(([op, n]) => `${OP_LABEL[op] ?? op} ${n.toLocaleString()}`)
                    .join(" · ")
                : "-"}
            </dd>
            <dt>이번 기동 뒤</dt>
            <dd>{s.sinceStart.toLocaleString()}건</dd>
            <dt>자동 삭제</dt>
            <dd>{s.retentionDays ? `${s.retentionDays}일 지난 파일` : "하지 않음"}</dd>
            <dt>폴더</dt>
            <dd className="mono small">{s.dir}</dd>
          </dl>
          {s.files.length > 0 && (
            <div className="table-wrap" style={{ marginTop: 10, maxHeight: 180 }}>
              <table className="data">
                <thead>
                  <tr>
                    <th>파일</th>
                    <th>건수</th>
                    <th>크기</th>
                    <th>마지막 기록</th>
                  </tr>
                </thead>
                <tbody>
                  {s.files.map((f) => (
                    <tr key={f.name}>
                      <td className="mono">{f.name}</td>
                      <td>{f.records.toLocaleString()}</td>
                      <td>{fmtBytes(f.bytes)}</td>
                      <td>{fmtTime(f.modifiedAt)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          <h3 style={{ margin: "14px 0 6px" }}>최근 격리 레코드 {s.recent.length ? `(최근 ${s.recent.length}건)` : ""}</h3>
          {s.recent.length === 0 ? (
            <Empty>격리된 레코드가 없습니다.</Empty>
          ) : (
            <div className="table-wrap" style={{ maxHeight: 360 }}>
              <table className="data">
                <thead>
                  <tr>
                    <th>시각</th>
                    <th>종류</th>
                    <th>MAC</th>
                    <th>오류</th>
                    <th>내용(앞부분)</th>
                  </tr>
                </thead>
                <tbody>
                  {s.recent.map((r, i) => (
                    <tr key={`${r.file}-${i}`}>
                      <td>{fmtTime(r.quarantinedAt)}</td>
                      <td>{OP_LABEL[r.op] ?? r.op}</td>
                      <td className="mono">{r.mac || "-"}</td>
                      <td className="error-text" style={{ whiteSpace: "normal" }}>{r.error}</td>
                      <td className="mono small" style={{ whiteSpace: "normal", wordBreak: "break-all" }}>
                        {JSON.stringify(r.preview)}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </>
      )}
    </section>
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
        <h2>
          누적 CSV 가져오기
          <Help>
            <p>ingestor의 CSV 폴더에 쌓인 수신 기록을 DB로 가져옵니다(source=csv). 이미 있는 패킷은 중복으로 건너뜁니다.</p>
            <p>보관 기간보다 오래된 기록은 가져와도 다음 새벽에 원본이 지워집니다.</p>
          </Help>
        </h2>
      </header>
      <ErrorBox error={status.error} onRetry={status.reload} />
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
