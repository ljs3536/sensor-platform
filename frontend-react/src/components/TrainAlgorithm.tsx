/**
 * 진단모델 학습 알고리즘 선택(ProtoNet | HOKO)과 알고리즘별 학습 설정 입력 — 초음파·진동 학습 모달 공용.
 * - ProtoNet: 1D CNN One-Class ProtoNet(epochs·lr·support·query·filters).
 * - HOKO: 대역 포락선 동역학(다음 구간 예측) 이상 탐지(epochs·lr·batchSize). 진동은 g 파형, 초음파는 320점 스펙트럼 입력.
 * `trainBody()`가 `POST /api/models/train` 본문의 `algorithm`·`params`를 만든다.
 */
import type { AiModel } from "../api/types";
import { num } from "../lib/format";
import { useState } from "react";
import { Help } from "./ui";

export type Algorithm = "protonet" | "hoko";

export const ALGORITHM_LABEL: Record<string, string> = {
  ultra_cnn_protonet: "ProtoNet",
  vib_protonet: "ProtoNet",
  ultra_hoko: "HOKO",
  vib_hoko: "HOKO",
};

const DEFAULTS: Record<Algorithm, Record<string, string>> = {
  protonet: { epochs: "20", lr: "0.00005", support: "5", query: "8", filters: "20" },
  hoko: { epochs: "20", lr: "0.0001", batchSize: "4" },
};

const FIELDS: Record<Algorithm, [string, string][]> = {
  protonet: [
    ["epochs", "Epochs (1~1000)"],
    ["lr", "학습률 (0~1)"],
    ["support", "Support (1~100)"],
    ["query", "Query (1~100)"],
    ["filters", "Filters (1~256)"],
  ],
  hoko: [
    ["epochs", "Epochs (1~1000)"],
    ["lr", "학습률 (0~1)"],
    ["batchSize", "Batch (1~64)"],
  ],
};

export function useTrainAlgorithm() {
  const [algorithm, setAlgorithmRaw] = useState<Algorithm>("protonet");
  const [params, setParams] = useState<Record<string, string>>(DEFAULTS.protonet);
  const setAlgorithm = (a: Algorithm) => {
    setAlgorithmRaw(a);
    setParams(DEFAULTS[a]);
  };
  const trainBody = () => ({
    algorithm,
    params: Object.fromEntries(Object.entries(params).map(([k, v]) => [k, Number(v)])),
  });
  return { algorithm, setAlgorithm, params, setParams, trainBody };
}

export function TrainAlgorithmFields({
  state,
  hokoHint,
}: {
  state: ReturnType<typeof useTrainAlgorithm>;
  hokoHint: string;
}) {
  const { algorithm, setAlgorithm, params, setParams } = state;
  return (
    <>
      <div className="field">
        <span>알고리즘</span>
        <div className="segmented" role="radiogroup">
          {(
            [
              ["protonet", "ProtoNet"],
              ["hoko", "HOKO"],
            ] as const
          ).map(([id, label]) => (
            <button key={id} type="button" className={algorithm === id ? "active" : ""} onClick={() => setAlgorithm(id)}>
              {label}
            </button>
          ))}
        </div>
      </div>
      <div className="hint small">
        {algorithm === "hoko" ? (
          <>
            HOKO: 정상 흐름 예측 기반 판정
            <Help>
              <p>정상 데이터의 대역 포락선 흐름(다음 구간 예측)을 학습하고, 학습된 상태가 정상 분포에서 벗어난 정도로 판정합니다.</p>
              {hokoHint && <p>{hokoHint}</p>}
              <p>점수는 임계치 대비 배율(1.0 이상 = 이상)입니다.</p>
            </Help>
          </>
        ) : (
          <>
            ProtoNet: 정상 중심과의 거리로 판정
            <Help>1D CNN 임베딩이 정상 데이터의 중심(prototype)에서 떨어진 거리로 판정합니다.</Help>
          </>
        )}
      </div>
      <details>
        <summary>학습 설정</summary>
        <div className="form-grid" style={{ marginTop: 8 }}>
          {FIELDS[algorithm].map(([k, label]) => (
            <label key={k} className="field">
              <span>{label}</span>
              <input value={params[k] ?? ""} onChange={(e) => setParams({ ...params, [k]: e.target.value })} />
            </label>
          ))}
        </div>
      </details>
    </>
  );
}

/**
 * 모델 임계치 표시. HOKO와 진동 모델은 점수를 `원점수 ÷ 학습에서 구한 실제 임계치`(배율)로 바꿔 판정하므로
 * 판정 기준이 늘 1.0에서 시작한다. 1만 보이면 고정값으로 오해하므로 실제 임계치를 함께 보여 준다.
 */
export function ThresholdText({ model }: { model: Pick<AiModel, "threshold" | "featureMeta"> }) {
  const real = Object.entries(model.featureMeta?.channelThresholds || {});
  if (!real.length) return <>{num(model.threshold, 4)}</>;
  return (
    <span title="점수는 '원점수 ÷ 실제 임계치'(배율)입니다. 배율이 기준 이상이면 이상으로 판정합니다.">
      {num(model.threshold, 2)}배
      <div className="muted small">실제 {real.map(([ch, v]) => (real.length > 1 ? `${ch} ${num(v, 3)}` : num(v, 3))).join(" · ")}</div>
    </span>
  );
}
