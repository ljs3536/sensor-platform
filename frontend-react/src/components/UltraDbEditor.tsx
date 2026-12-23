/**
 * 초음파 추정 dB SPL 환산 보정 편집기 컴포넌트.
 * - 담당 기능: dB 오프셋 및 주파수(kHz)별 직선 보간 보정표 조회·편집, 기본값 불러오기, 관리자 저장.
 * - 주요 연동 API: `GET /api/analysis/ultrasonic-db`, `PUT /api/analysis/ultrasonic-db`.
 * - 주요 사용처: `pages/SettingsPage.tsx`(초음파 dB 보정 탭). 입력 칸(`UltraDbFields`)은 데이터 분석 서랍의 임시 보정에서도 쓴다.
 * 저장(ADMIN)하면 Spring 백엔드에 즉시 반영되고 초음파 통계를 다시 집계한다.
 */
import { useEffect, useState } from "react";
import { api } from "../api/client";
import { useAuth } from "../auth/AuthContext";
import type { StatsStatus } from "../api/types";
import { ErrorBox, Help, useAction, useLoad, usePolling, useToast } from "./ui";

/** `GET /api/analysis/ultrasonic-db` 응답 타입(현재 설정·기본값·환산 수식·검증 가용성). */
export interface UltraDb {
  config: { offset_db: number; corrections: [number, number][] };
  factory: { offset_db: number; corrections: [number, number][] };
  formula: string;
  unit: string;
  computeAvailable?: boolean;
}

/** 입력 칸 값 → 서버 설정. 숫자가 아닌 칸이 있으면 null(빈 주파수 행은 뺀다). */
export function ultraDbConfig(offset: string, rows: [string, string][]): UltraDb["config"] | null {
  const corrections = rows.filter(([k]) => k.trim()).map(([k, d]): [number, number] => [Number(k), Number(d || 0)]);
  if (!offset.trim() || !Number.isFinite(Number(offset)) || corrections.some((r) => !r.every(Number.isFinite))) return null;
  return { offset_db: Number(offset), corrections };
}

/** 오프셋 칸과 주파수별 보정표(설정 탭 · 분석 서랍 공용). */
export function UltraDbFields({
  offset,
  rows,
  onChange,
  disabled,
}: {
  offset: string;
  rows: [string, string][];
  onChange: (offset: string, rows: [string, string][]) => void;
  disabled?: boolean;
}) {
  const cell = (i: number, col: 0 | 1, v: string) =>
    onChange(
      offset,
      rows.map((x, j): [string, string] => (j !== i ? x : col === 0 ? [v, x[1]] : [x[0], v])),
    );
  return (
    <>
      <div className="row" style={{ marginTop: 8 }}>
        <label className="field">
          <span>오프셋 (dB)</span>
          <input value={offset} disabled={disabled} inputMode="decimal" onChange={(e) => onChange(e.target.value, rows)} />
        </label>
      </div>
      <div className="table-wrap" style={{ marginTop: 8, maxWidth: 420 }}>
        <table className="data">
          <thead>
            <tr>
              <th>주파수 (kHz)</th>
              <th>보정 (dB)</th>
              {!disabled && <th />}
            </tr>
          </thead>
          <tbody>
            {rows.map((r, i) => (
              <tr key={i}>
                {([0, 1] as const).map((col) => (
                  <td key={col}>
                    <input
                      value={r[col]}
                      disabled={disabled}
                      inputMode="decimal"
                      aria-label={`${i + 1}번째 ${col ? "보정 dB" : "주파수 kHz"}`}
                      style={{ width: "100%", minWidth: 56 }}
                      onChange={(e) => cell(i, col, e.target.value)}
                    />
                  </td>
                ))}
                {!disabled && (
                  <td>
                    <button type="button" className="small ghost" onClick={() => onChange(offset, rows.filter((_, j) => j !== i))}>
                      삭제
                    </button>
                  </td>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
}

/**
 * 초음파 dB SPL 오프셋과 주파수별 보정 테이블을 조회·수정하는 컴포넌트.
 * 저장하면 모든 초음파 센서의 공식 기준이 바뀌고 통계를 다시 집계하므로 저장 전에 확인한다.
 */
export default function UltraDbEditor() {
  const { isAdmin } = useAuth();
  const data = useLoad((signal) => api.get<UltraDb>("/api/analysis/ultrasonic-db", { signal }), []);
  // 편집 중인 오프셋과 [주파수 kHz, 보정 dB] 문자열 쌍 목록
  const [offset, setOffset] = useState("");
  const [rows, setRows] = useState<[string, string][]>([]);
  const { busy, run } = useAction();
  const toast = useToast();
  // 통계 재집계 중에는 저장을 막는다(서버도 409). 재집계 중일 때만 4초마다 다시 읽는다.
  const status = useLoad((signal) => api.get<StatsStatus>("/api/stats/status", { signal }), []);
  usePolling(async () => status.setData(await api.get<StatsStatus>("/api/stats/status")), 4000, !!status.data?.rebuilding);
  const rebuilding = !!status.data?.rebuilding;

  // 서버 설정 또는 기본값을 입력 폼 상태로 복사한다.
  const load = (cfg: UltraDb["config"]) => {
    setOffset(String(cfg.offset_db));
    setRows(cfg.corrections.map(([k, d]) => [String(k), String(d)]));
  };
  // 초기 응답 수신 시 현재 저장된 보정값을 폼에 채운다.
  useEffect(() => {
    if (data.data) load(data.data.config);
  }, [data.data]);

  // 빈 주파수 행을 제외하고 숫자로 직렬화해 저장 요청을 전송한다(ADMIN 전용).
  const save = () => {
    const body = ultraDbConfig(offset, rows);
    if (!body) {
      toast.error(new Error("오프셋과 보정표에 숫자를 입력하세요."));
      return;
    }
    if (!window.confirm("모든 초음파 센서에 적용되고 초음파 통계를 다시 계산합니다. 저장할까요?")) return;
    void run(async () => {
      await api.put("/api/analysis/ultrasonic-db", body);
      data.reload();
      status.reload();
    }, "dB 보정을 저장했습니다. 수신 화면과 초음파 통계에 반영합니다(재집계).");
  };

  return (
    <div className="ultradb">
      <ErrorBox error={data.error} onRetry={data.reload} />
      {data.data && (
        <>
          <div className="note">{data.data.formula}</div>
          {rebuilding && <span className="chip">재집계 중</span>}
          {data.data.computeAvailable === false && <div className="error-box">보정 설정을 검증할 수 없어 저장된 값을 보여 줍니다.</div>}
          <UltraDbFields offset={offset} rows={rows} onChange={(o, r) => (setOffset(o), setRows(r))} disabled={!isAdmin} />
          {isAdmin ? (
            <div className="row" style={{ marginTop: 8 }}>
              <button type="button" className="ghost" onClick={() => setRows([...rows, ["", "0"]])}>
                점 추가
              </button>
              <button type="button" className="ghost" onClick={() => load(data.data!.factory)}>
                기본값 불러오기
              </button>
              <span className="spacer grow" />
              <button type="button" disabled={busy || rebuilding} title={rebuilding ? "통계를 다시 계산하는 중입니다. 끝난 뒤 저장하세요." : undefined} onClick={save}>
                저장
              </button>
            </div>
          ) : (
            <p className="hint">보정 값 저장은 관리자만 할 수 있습니다.</p>
          )}
          <p className="hint">
            저장하면 초음파 통계를 다시 집계합니다.
            <Help>주파수 사이 보정값은 직선 보간합니다. 저장한 값은 데이터 분석·수신 모니터·통계에 모두 적용됩니다.</Help>
          </p>
        </>
      )}
    </div>
  );
}
