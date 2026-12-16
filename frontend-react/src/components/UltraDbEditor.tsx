/**
 * 초음파 추정 dB SPL 환산 보정 편집기 컴포넌트.
 * - 담당 기능: dB 오프셋 및 주파수(kHz)별 직선 보간 보정표 조회·편집, 공장 기본값 불러오기, 관리자 저장.
 * - 주요 연동 API: `GET /api/analysis/ultrasonic-db`, `PUT /api/analysis/ultrasonic-db`.
 * - 주요 사용처: `pages/SettingsPage.tsx`(초음파 dB 보정 탭), `pages/ModelsPage.tsx`(패킷 그래프 하단 접이식 패널).
 * 저장(ADMIN)하면 ingestor가 바로 다시 읽고 초음파 통계를 다시 집계한다.
 */
import { useEffect, useState } from "react";
import { api } from "../api/client";
import { useAuth } from "../auth/AuthContext";
import { ErrorBox, useAction, useLoad } from "./ui";

/** `GET /api/analysis/ultrasonic-db` 응답 타입(현재 설정·공장 기본값·환산 수식·계산 서버 가용성). */
interface UltraDb {
  config: { offset_db: number; corrections: [number, number][] };
  factory: { offset_db: number; corrections: [number, number][] };
  formula: string;
  unit: string;
  computeAvailable?: boolean;
}

/**
 * 초음파 dB SPL 오프셋과 주파수별 보정 테이블을 조회·수정하는 컴포넌트.
 * - `onSaved`: 저장 성공 후 호출할 후처리 콜백(예: 패킷 그래프 재조회)
 * - `compact`: 접이식 패널 안에서 표 높이를 제한하는 축소 레이아웃 여부
 */
export default function UltraDbEditor({ onSaved, compact }: { onSaved?: () => void; compact?: boolean }) {
  const { isAdmin } = useAuth();
  const data = useLoad((signal) => api.get<UltraDb>("/api/analysis/ultrasonic-db", { signal }), []);
  // 편집 중인 오프셋과 [주파수 kHz, 보정 dB] 문자열 쌍 목록
  const [offset, setOffset] = useState("");
  const [rows, setRows] = useState<[string, string][]>([]);
  const { busy, run } = useAction();

  // 서버 설정 또는 공장 기본값을 입력 폼 상태로 복사한다.
  const load = (cfg: UltraDb["config"]) => {
    setOffset(String(cfg.offset_db));
    setRows(cfg.corrections.map(([k, d]) => [String(k), String(d)]));
  };
  // 초기 응답 수신 시 현재 저장된 보정값을 폼에 채운다.
  useEffect(() => {
    if (data.data) load(data.data.config);
  }, [data.data]);

  // 빈 주파수 행을 제외하고 숫자로 직렬화해 저장 요청을 전송한다(ADMIN 전용).
  const save = () =>
    run(async () => {
      const body = { offset_db: Number(offset), corrections: rows.filter(([k]) => k.trim()).map(([k, d]) => [Number(k), Number(d || 0)]) };
      await api.put("/api/analysis/ultrasonic-db", body);
      data.reload();
      onSaved?.();
    }, "dB 보정을 저장했습니다. 수신 화면과 초음파 통계에 반영합니다(재집계).");

  return (
    <div className={compact ? "ultradb compact" : "ultradb"}>
      <ErrorBox error={data.error} onRetry={data.reload} />
      {data.data && (
        <>
          <div className="note">{data.data.formula}</div>
          {data.data.computeAvailable === false && <div className="error-box">계산 서버에 연결할 수 없어 저장된 값을 보여 줍니다. 저장은 계산 서버가 살아 있어야 합니다.</div>}
          <div className="row" style={{ marginTop: 8 }}>
            <label className="field">
              <span>오프셋 (dB)</span>
              <input value={offset} disabled={!isAdmin} onChange={(e) => setOffset(e.target.value)} />
            </label>
          </div>
          <div className="table-wrap" style={{ marginTop: 8, maxWidth: 420, maxHeight: compact ? 220 : undefined }}>
            <table className="data">
              <thead>
                <tr>
                  <th>주파수 (kHz)</th>
                  <th>보정 (dB)</th>
                  {isAdmin && <th />}
                </tr>
              </thead>
              <tbody>
                {rows.map((r, i) => (
                  <tr key={i}>
                    <td>
                      <input value={r[0]} disabled={!isAdmin} onChange={(e) => setRows(rows.map((x, j) => (j === i ? [e.target.value, x[1]] : x)))} />
                    </td>
                    <td>
                      <input value={r[1]} disabled={!isAdmin} onChange={(e) => setRows(rows.map((x, j) => (j === i ? [x[0], e.target.value] : x)))} />
                    </td>
                    {isAdmin && (
                      <td>
                        <button type="button" className="small ghost" onClick={() => setRows(rows.filter((_, j) => j !== i))}>
                          삭제
                        </button>
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {isAdmin ? (
            <div className="row" style={{ marginTop: 8 }}>
              <button type="button" className="ghost" onClick={() => setRows([...rows, ["", "0"]])}>
                점 추가
              </button>
              <button type="button" className="ghost" onClick={() => load(data.data!.factory)}>
                공장 기본값 불러오기
              </button>
              <span className="spacer grow" />
              <button type="button" disabled={busy} onClick={() => void save()}>
                저장
              </button>
            </div>
          ) : (
            <p className="hint">보정 값 저장은 관리자만 할 수 있습니다.</p>
          )}
          <p className="hint">주파수 사이 보정값은 직선 보간합니다. 저장하면 ingestor가 바로 다시 읽고, 초음파 통계를 다시 집계합니다.</p>
        </>
      )}
    </div>
  );
}
