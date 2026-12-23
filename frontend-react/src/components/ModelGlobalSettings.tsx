/**
 * 진단모델 › 모델 관리 탭 맨 위의 전체 설정 카드(모든 센서 공통, 수정은 ADMIN).
 * - 초음파(`DefaultModelCard`): 공용 기본 모델 임계치, 전체 자동 추론 켜기/끄기.
 * - 진동(`VibAutoInferCard`): 전체 자동 추론, 설비 정지 기준, 미완성 세트 대기, AI 이상 연속 횟수.
 * - 주요 API: `PATCH /api/models/{id}/threshold`, `PUT /api/models/auto-infer`, `GET/PUT /api/models/vib-settings`.
 */
import { useEffect, useState } from "react";
import { api } from "../api/client";
import type { AiModel, ModelStatus, VibAutoInferSettings } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { num } from "../lib/format";
import { ErrorBox, Help, useAction, useLoad } from "./ui";

/** 초음파 공용 기본 모델 임계치 인라인 편집 + 전체 자동 추론 스위치(ADMIN 수정). */
export function DefaultModelCard({ model, status, onChanged }: { model: AiModel | null; status: ModelStatus | null; onChanged: () => void }) {
  const { isAdmin } = useAuth();
  const [th, setTh] = useState("");
  const { busy, run } = useAction();
  useEffect(() => setTh(model?.threshold == null ? "" : String(model.threshold)), [model?.id, model?.threshold]);
  const n = Number(th);
  return (
    <section className="card">
      <div className="row center">
        <b>기본 모델(공용)</b>
        {model ? (
          <>
            <span className="muted small">
              {model.name} · 상태 {model.status} · 점수 범위 {num(model.scoreMin, 4)} ~ {num(model.scoreMax, 4)}
            </span>
            <label className="field">
              <span>임계치</span>
              <input className="w-num" value={th} disabled={!isAdmin} inputMode="decimal" onChange={(e) => setTh(e.target.value)} />
            </label>
            {isAdmin && (
              <button
                type="button"
                className="small"
                disabled={busy || th.trim() === "" || !Number.isFinite(n) || n === model.threshold}
                onClick={() => void run(() => api.patch(`/api/models/${model.id}/threshold`, { threshold: n }), "기본 모델 임계치를 저장했습니다.").then(onChanged)}
              >
                임계치 저장
              </button>
            )}
          </>
        ) : (
          <span className="muted small">기본 모델이 없습니다(센서를 고르면 함께 불러옵니다).</span>
        )}
        <span className="grow" />
        {status && (
          <label className="check" title="모든 초음파 센서의 실시간 자동 추론">
            <input
              type="checkbox"
              checked={status.autoInferEnabled}
              disabled={!isAdmin || busy}
              onChange={(e) =>
                void run(() => api.put("/api/models/auto-infer", { enabled: e.target.checked }), e.target.checked ? "자동 추론을 켰습니다." : "자동 추론을 껐습니다.").then(onChanged)
              }
            />
            실시간 자동 추론(전체)
          </label>
        )}
      </div>
    </section>
  );
}

/**
 * 진동 AI 자동 추론·이중 알람 설정(ADMIN 수정). `app_setting.auto_infer_vib`.
 * - minSrssMmS: 이 값 미만 SRSS(mm/s) 표본은 설비 정지로 보고 학습·자동 추론에서 뺀다(0이면 끔).
 * - incompleteGraceS: ADXL 세트가 X·Y·Z를 다 받지 못했을 때 기다리는 시간(초). 지나면 그 세트는 건너뛴다.
 * - alarmStreak: 최근 24시간 연속 이상 판정이 이 횟수 이상이면 현장 상태 'AI 이상'.
 */
export function VibAutoInferCard({ onChanged }: { onChanged: () => void }) {
  const { isAdmin } = useAuth();
  const cur = useLoad((signal) => api.get<VibAutoInferSettings>("/api/models/vib-settings", { signal }), []);
  const [f, setF] = useState<{ enabled: boolean; minSrssMmS: string; incompleteGraceS: string; alarmStreak: string } | null>(null);
  const { busy, run } = useAction();
  useEffect(() => {
    if (cur.data)
      setF({
        enabled: cur.data.enabled,
        minSrssMmS: String(cur.data.minSrssMmS),
        incompleteGraceS: String(cur.data.incompleteGraceS),
        alarmStreak: String(cur.data.alarmStreak),
      });
  }, [cur.data]);
  return (
    <section className="card">
      <header className="card-head">
        <h2>
          진동 AI 자동 추론 · 이중 알람
          <Help>
            <p>모든 진동 센서에 함께 적용됩니다. 센서별 모델은 아래 표에서 지정합니다.</p>
            <p>ISO SRSS 판정과 별개로, 진동 AI가 연속으로 이상이라고 판정하면 현장 상태가 &lsquo;AI 이상&rsquo;이 됩니다(ISO 위험·경고가 더 우선).</p>
          </Help>
        </h2>
      </header>
      <ErrorBox error={cur.error} onRetry={cur.reload} />
      {f && (
        <div className="row">
          <label className="check">
            <input type="checkbox" checked={f.enabled} disabled={!isAdmin} onChange={(e) => setF({ ...f, enabled: e.target.checked })} />
            진동 자동 추론 사용
          </label>
          <label className="field">
            <span>설비 정지 기준 SRSS (mm/s, 0=끔)</span>
            <input type="number" min={0} step={0.1} disabled={!isAdmin} value={f.minSrssMmS} onChange={(e) => setF({ ...f, minSrssMmS: e.target.value })} />
          </label>
          <label className="field">
            <span>미완성 ADXL 세트 대기 (초)</span>
            <input type="number" min={0} max={3600} disabled={!isAdmin} value={f.incompleteGraceS} onChange={(e) => setF({ ...f, incompleteGraceS: e.target.value })} />
          </label>
          <label className="field">
            <span>AI 이상 연속 횟수</span>
            <input type="number" min={1} max={20} disabled={!isAdmin} value={f.alarmStreak} onChange={(e) => setF({ ...f, alarmStreak: e.target.value })} />
          </label>
          {isAdmin && (
            <button
              type="button"
              disabled={busy}
              onClick={() =>
                void run(
                  () =>
                    api.put("/api/models/vib-settings", {
                      enabled: f.enabled,
                      minSrssMmS: Number(f.minSrssMmS),
                      incompleteGraceS: Number(f.incompleteGraceS),
                      alarmStreak: Number(f.alarmStreak),
                    }),
                  "진동 AI 설정을 저장했습니다.",
                ).then(() => (cur.reload(), onChanged()))
              }
            >
              저장
            </button>
          )}
        </div>
      )}
    </section>
  );
}
