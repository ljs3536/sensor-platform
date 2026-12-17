/**
 * 진단모델 학습 알고리즘 선택(ProtoNet | HOKO)과 알고리즘별 학습 설정 입력 — 초음파·진동 학습 모달 공용.
 * - ProtoNet: 1D CNN One-Class ProtoNet(epochs·lr·support·query·filters).
 * - HOKO: 대역 포락선 동역학(다음 구간 예측) 이상 탐지(epochs·lr·batchSize). 진동은 g 파형, 초음파는 320점 스펙트럼 입력.
 * `trainBody()`가 `POST /api/models/train` 본문의 `algorithm`·`params`를 만든다.
 */
import { useState } from "react";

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
        {algorithm === "hoko"
          ? `HOKO: 정상 데이터의 대역 포락선 흐름(다음 구간 예측)을 학습하고, 학습된 상태가 정상 분포에서 벗어난 정도로 판정합니다. ${hokoHint} 점수는 임계치 대비 배율(1.0 이상 = 이상)입니다.`
          : "ProtoNet: 1D CNN 임베딩이 정상 데이터의 중심(prototype)에서 떨어진 거리로 판정합니다."}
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
