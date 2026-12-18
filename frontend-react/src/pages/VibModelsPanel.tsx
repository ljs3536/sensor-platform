/**
 * 진동 AI 진단모델 패널 (`/models?domain=vib`, Phase E).
 * - 표본 단위: PIEZO는 패킷 1건, ADXL은 X·Y·Z가 모두 모인 세트 1개.
 * - 특징은 서버(Spring)가 g 환산 Welch PSD(log10)로 만들고, 학습 시점 전처리 설정을 모델에 고정한다.
 * - 점수는 축(채널)별 `거리 / 축 임계치`의 최댓값(배율)이다. 1.0 이상이면 어느 한 축이 정상 범위를 벗어났다는 뜻.
 * - 담당 기능: 표본 목록(최신 자동 추론·축별 배율), 선택 표본으로 모델 학습, 선택 표본 수동 추론,
 *   모델 목록·적용(장치·센서 종류별)·상세(전처리 요약·축 임계치·학습 점수)·임계치·삭제.
 * - 주요 API: `/api/models/vib-samples`, `/api/models/vib-samples/history`, `/api/models?domain=vibration`,
 *   `/api/models/train`, `/api/models/infer`, `/api/devices/{mac}/vib-model`.
 */
import { useEffect, useMemo, useState } from "react";
import { api, qs } from "../api/client";
import type { AiModel, AiModelDetail, ModelStatus, Paged, VibInferDetail, VibSampleRow } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { GraphCard } from "../components/Graph";
import { ALGORITHM_LABEL, TrainAlgorithmFields, useTrainAlgorithm } from "../components/TrainAlgorithm";
import { Empty, ErrorBox, Modal, Pager, useAction, useLoad, useToast } from "../components/ui";
import { deviceLabel, fmtTime, num, today } from "../lib/format";
import { isUltra, sensorKind, useDevices } from "../lib/devices";

type VibType = "PIEZO" | "ADXL";
const STATUS_LABEL: Record<string, string> = { training: "학습 중", ready: "사용 가능", failed: "실패", canceled: "취소됨" };
const MAX_BATCH_INFER = 50;

function verdict(anomaly: boolean | null | undefined) {
  if (anomaly === null || anomaly === undefined) return <span className="muted">-</span>;
  return anomaly ? <span className="error-text">이상</span> : <span className="ok-text">정상</span>;
}

/** 축별 배율 막대(1.0 = 축 임계치). */
export function AxisRatioBars({ detail, compact }: { detail: VibInferDetail | null | undefined; compact?: boolean }) {
  const ch = detail?.channels;
  if (!ch || !Object.keys(ch).length) return <span className="muted small">-</span>;
  const max = Math.max(1.5, ...Object.values(ch).map((c) => c.ratio));
  return (
    <div className="vib-bars" style={{ display: "grid", gap: compact ? 2 : 4, minWidth: compact ? 120 : 220 }}>
      {Object.entries(ch).map(([name, c]) => {
        const w = Math.min(100, (c.ratio / max) * 100);
        const mark = (1 / max) * 100;
        const over = c.ratio >= 1;
        return (
          <div key={name} style={{ display: "grid", gridTemplateColumns: "44px 1fr 48px", alignItems: "center", gap: 6 }} title={`거리 ${num(c.score, 4)} / 축 임계치 ${num(c.threshold, 4)}`}>
            <span className="small">{name}</span>
            <div style={{ position: "relative", height: compact ? 8 : 12, background: "var(--ghost-border, #ddd)", borderRadius: 3 }}>
              <div style={{ width: `${w}%`, height: "100%", borderRadius: 3, background: over ? "#d62728" : "#2e7d32" }} />
              <div style={{ position: "absolute", left: `${mark}%`, top: -2, bottom: -2, width: 2, background: "#333" }} />
            </div>
            <span className={`small num${over ? " error-text" : ""}`}>{num(c.ratio, 2)}</span>
          </div>
        );
      })}
    </div>
  );
}

/** 진동 AI 패널 최상위. 상위 페이지가 AI 상태·학습 배너를 함께 보여 준다. */
export default function VibModelsPanel({ status, onStatusChanged }: { status: ModelStatus | null; onStatusChanged: () => void }) {
  const { devices } = useDevices();
  const vibDevices = devices.filter((d) => !isUltra(sensorKind(d)) && sensorKind(d));
  const [mac, setMac] = useState("");
  const dev = vibDevices.find((d) => d.mac === mac);
  const typeOptions = useMemo<VibType[]>(() => {
    if (!dev) return ["ADXL", "PIEZO"];
    const kinds = new Set<string>([sensorKind(dev), ...Object.keys(dev.kindView || {}).map((k) => k.toUpperCase())]);
    const out = (["ADXL", "PIEZO"] as VibType[]).filter((k) => kinds.has(k));
    return out.length ? out : ["ADXL", "PIEZO"];
  }, [dev]);
  const [type, setType] = useState<VibType>("ADXL");

  useEffect(() => {
    if (!mac && vibDevices.length) setMac(vibDevices[0].mac);
  }, [vibDevices, mac]);
  useEffect(() => {
    if (!typeOptions.includes(type)) setType(typeOptions[0]);
  }, [typeOptions, type]);

  const models = useLoad(
    (signal) =>
      mac
        ? api.get<{ items: AiModel[]; vibActive: Partial<Record<VibType, number>> }>(`/api/models${qs({ mac, domain: "vibration" })}`, { signal })
        : Promise.resolve(null),
    [mac, status?.job?.id ?? 0],
  );
  const typeModels = (models.data?.items || []).filter((m) => m.sensorType === type);
  const activeId = models.data?.vibActive?.[type] ?? null;
  const reloadAll = () => (models.reload(), onStatusChanged());

  return (
    <div className="page">
      <section className="card">
        <div className="row center">
          <label className="field">
            <span>진동 센서</span>
            <select value={mac} style={{ minWidth: 220 }} onChange={(e) => setMac(e.target.value)}>
              {!vibDevices.length && <option value="">볼 수 있는 진동 센서가 없습니다</option>}
              {vibDevices.map((d) => (
                <option key={d.mac} value={d.mac}>
                  {deviceLabel(d.displayName, d.mac)} · {sensorKind(d)}
                </option>
              ))}
            </select>
          </label>
          <label className="field">
            <span>센서 종류</span>
            <select value={type} onChange={(e) => setType(e.target.value as VibType)}>
              {typeOptions.map((t) => (
                <option key={t} value={t}>
                  {t === "ADXL" ? "ADXL 3축 (X·Y·Z 세트)" : "PIEZO 1축 (패킷)"}
                </option>
              ))}
            </select>
          </label>
          <span className="grow" />
          {status?.vibAutoInfer && (
            <span className="chip" title="설비 정지 판정·미완성 세트 대기·이중 알람 연속 횟수는 설정 › 진단모델에서 바꿉니다.">
              진동 자동 추론 {status.vibAutoInfer.enabled ? "켜짐" : "꺼짐"} · 정지 기준 SRSS &lt; {status.vibAutoInfer.minSrssMmS} mm/s
            </span>
          )}
        </div>
        <div className="note small">
          점수는 축별 <b>배율</b>(거리 ÷ 그 축의 임계치) 중 가장 큰 값입니다. 1.0 이상이면 이상입니다. 특징은 학습 때의 필터·창·g 환산 설정으로
          고정되어, 통계 설정을 바꿔도 이 모델의 판정 기준은 바뀌지 않습니다. 알고리즘은 ProtoNet(g 환산 PSD)과 HOKO(g 환산 파형) 중 고릅니다.
        </div>
      </section>
      {!mac ? (
        <section className="card">
          <Empty>진동 센서를 고르세요.</Empty>
        </section>
      ) : (
        <>
          <VibModelsTable mac={mac} type={type} models={typeModels} activeId={activeId} error={models.error} onChanged={reloadAll} />
          <VibSamples
            key={`${mac}|${type}`}
            mac={mac}
            type={type}
            readyModels={typeModels.filter((m) => m.status === "ready")}
            limits={status?.limits}
            onTrained={reloadAll}
          />
        </>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 표본 목록 · 학습 · 수동 추론
function VibSamples({
  mac,
  type,
  readyModels,
  limits,
  onTrained,
}: {
  mac: string;
  type: VibType;
  readyModels: AiModel[];
  limits?: { minTrainPackets: number; maxTrainPackets: number };
  onTrained: () => void;
}) {
  const { canOperate } = useAuth();
  const toast = useToast();
  const [f, setF] = useState({ start: `${today(-7)}T00:00`, end: `${today()}T23:59`, analyzed: "", anomaly: "", hideExcluded: true, page: 1, size: 20 });
  const q = { mac, sensorType: type, ...f, hideExcluded: f.hideExcluded ? 1 : 0 };
  const list = useLoad((signal) => api.get<Paged<VibSampleRow>>(`/api/models/vib-samples${qs(q)}`, { signal }), [JSON.stringify(q)]);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [focus, setFocus] = useState<VibSampleRow | null>(null);
  const [training, setTraining] = useState(false);
  const [modelId, setModelId] = useState(0);
  const [results, setResults] = useState<Record<string, { score: number; anomaly: boolean; detail: VibInferDetail | null; srssMms: number; idle: boolean }>>({});
  const { busy, run } = useAction();
  const rows = list.data?.rows || [];
  const min = limits?.minTrainPackets ?? 5;
  const max = limits?.maxTrainPackets ?? 500;
  const unit = type === "ADXL" ? "세트" : "건";

  useEffect(() => {
    if (!readyModels.find((m) => m.id === modelId)) setModelId(readyModels[0]?.id ?? 0);
  }, [readyModels, modelId]);

  const selectAll = async () => {
    try {
      const res = await api.get<{ total: number; limit: number; ids: [string, string][] }>(`/api/models/vib-samples${qs({ ...q, ids: 1 })}`);
      setSelected(new Set(res.ids.map((r) => r[0])));
      if (res.total > res.limit) toast.info(`조건에 맞는 ${res.total}${unit} 중 최근 ${res.limit}${unit}만 골랐습니다.`);
    } catch (err) {
      toast.error(err);
    }
  };

  const inferSelected = async () => {
    const keys = [...selected].slice(0, MAX_BATCH_INFER);
    const next = { ...results };
    let fail = 0;
    await run(async () => {
      for (const k of keys) {
        try {
          const body = type === "ADXL" ? { modelId, mac, setKey: k } : { modelId, packetId: Number(k) };
          const r = await api.post<{ score: number; anomaly: boolean; detail: VibInferDetail | null; srssMms: number; idle: boolean }>("/api/models/infer", body);
          next[k] = r;
        } catch {
          fail++;
        }
      }
      setResults({ ...next });
      return true;
    }, `${keys.length - fail}${unit} 추론했습니다${fail ? ` (실패 ${fail})` : ""}.`);
  };

  return (
    <div className="model-two-col">
      <section className="card">
        <header className="card-head">
          <h2>{type === "ADXL" ? "ADXL 세트" : "PIEZO 패킷"}</h2>
          <span className="muted small">정상 운전 데이터로 학습합니다. 설비 정지(유휴) 표본은 학습·자동 추론에서 자동으로 빠집니다.</span>
        </header>
        <div className="row">
          <label className="field">
            <span>시작</span>
            <input type="datetime-local" step={1} value={f.start} onChange={(e) => setF({ ...f, start: e.target.value, page: 1 })} />
          </label>
          <label className="field">
            <span>끝</span>
            <input type="datetime-local" step={1} value={f.end} onChange={(e) => setF({ ...f, end: e.target.value, page: 1 })} />
          </label>
          <label className="field">
            <span>자동 추론</span>
            <select value={f.analyzed} onChange={(e) => setF({ ...f, analyzed: e.target.value, page: 1 })}>
              <option value="">전체</option>
              <option value="Y">추론됨</option>
              <option value="N">미추론</option>
            </select>
          </label>
          <label className="field">
            <span>판정</span>
            <select value={f.anomaly} onChange={(e) => setF({ ...f, anomaly: e.target.value, page: 1 })}>
              <option value="">전체</option>
              <option value="Y">이상</option>
              <option value="N">정상</option>
            </select>
          </label>
          <label className="check" title="데이터 분석·통계 화면에서 통계 제외로 표시한 표본(이상·정비·이동 전 데이터)을 목록에서 뺍니다.">
            <input type="checkbox" checked={f.hideExcluded} onChange={(e) => setF({ ...f, hideExcluded: e.target.checked, page: 1 })} />
            통계 제외 데이터 숨기기
          </label>
        </div>
        <ErrorBox error={list.error} onRetry={list.reload} />
        <div className="row center" style={{ margin: "8px 0" }}>
          <span className="muted small">
            전체 {list.data?.total ?? 0}
            {unit} · 선택 {selected.size}
            {unit}
          </span>
          <span className="grow" />
          <button type="button" className="small ghost" onClick={() => void selectAll()}>
            조건 전체 선택
          </button>
          <button type="button" className="small ghost" disabled={!selected.size} onClick={() => setSelected(new Set())}>
            선택 해제
          </button>
          {canOperate && (
            <>
              <button type="button" className="small" disabled={selected.size < min || selected.size > max} title={`학습은 ${min}~${max}${unit}`} onClick={() => setTraining(true)}>
                선택으로 모델 만들기
              </button>
              <select value={modelId} disabled={!readyModels.length} onChange={(e) => setModelId(Number(e.target.value))}>
                {!readyModels.length && <option value={0}>사용 가능한 {type} 모델 없음</option>}
                {readyModels.map((m) => (
                  <option key={m.id} value={m.id}>
                    {m.name}
                  </option>
                ))}
              </select>
              <button type="button" className="small ghost" disabled={busy || !modelId || !selected.size} title={`한 번에 최대 ${MAX_BATCH_INFER}${unit}`} onClick={() => void inferSelected()}>
                선택 추론
              </button>
            </>
          )}
        </div>
        <div className="table-wrap" style={{ maxHeight: 560 }}>
          <table className="data">
            <thead>
              <tr>
                <th />
                <th>수신 시각</th>
                <th>{type === "ADXL" ? "세트" : "패킷"}</th>
                <th className="num">배율</th>
                <th>판정</th>
                <th>축별 배율</th>
                <th>테스트</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => {
                const t = results[r.sampleKey];
                return (
                  <tr key={r.sampleKey} className={`click${focus?.sampleKey === r.sampleKey ? " sel" : ""}`} onClick={() => setFocus(r)}>
                    <td onClick={(e) => e.stopPropagation()}>
                      <input
                        type="checkbox"
                        checked={selected.has(r.sampleKey)}
                        onChange={(e) => {
                          const next = new Set(selected);
                          if (e.target.checked) next.add(r.sampleKey);
                          else next.delete(r.sampleKey);
                          setSelected(next);
                        }}
                      />
                    </td>
                    <td>
                      {fmtTime(r.receivedAt)}
                      {!!r.excluded && (
                        <span className="chip off small" style={{ marginLeft: 6 }} title="통계 제외 규칙에 걸린 표본">
                          통계 제외
                        </span>
                      )}
                    </td>
                    <td className="mono small">{type === "ADXL" ? `${r.xId}/${r.yId}/${r.zId}` : r.packetId}</td>
                    <td className="num">{num(r.score, 2)}</td>
                    <td>{verdict(r.anomaly)}</td>
                    <td>
                      <AxisRatioBars detail={r.detailJson} compact />
                    </td>
                    <td>
                      {t ? (
                        <span title={`SRSS ${num(t.srssMms, 2)} mm/s${t.idle ? " (설비 정지로 판단됨)" : ""}`}>
                          {verdict(t.anomaly)} {num(t.score, 2)}
                          {t.idle && <span className="muted small"> 정지</span>}
                        </span>
                      ) : (
                        <span className="muted">-</span>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          {!rows.length && <Empty>{list.loading ? "불러오는 중…" : `조건에 맞는 ${type} ${unit === "세트" ? "세트(X·Y·Z 모두 수신)" : "패킷"}가 없습니다.`}</Empty>}
        </div>
        <Pager page={list.data?.page || 1} pages={list.data?.pages || 1} onPage={(p) => setF({ ...f, page: p })} />
      </section>
      <VibSampleDetail mac={mac} type={type} row={focus} test={focus ? results[focus.sampleKey] : undefined} />
      {training && (
        <VibTrainModal
          mac={mac}
          type={type}
          keys={[...selected]}
          onClose={() => setTraining(false)}
          onStarted={() => {
            setTraining(false);
            onTrained();
          }}
        />
      )}
    </div>
  );
}

function VibSampleDetail({
  mac,
  type,
  row,
  test,
}: {
  mac: string;
  type: VibType;
  row: VibSampleRow | null;
  test?: { score: number; anomaly: boolean; detail: VibInferDetail | null; srssMms: number; idle: boolean };
}) {
  const hist = useLoad(
    (signal) =>
      row
        ? api.get<{ rows: { id: number; source: string; score: number; threshold: number; anomaly: boolean; detailJson: VibInferDetail | null; createdAt: string; modelName: string }[] }>(
            `/api/models/vib-samples/history${qs(type === "ADXL" ? { mac, setKey: row.setKey } : { packetId: row.packetId })}`,
            { signal },
          )
        : Promise.resolve(null),
    [row?.sampleKey, type],
  );
  if (!row) {
    return (
      <section className="card">
        <Empty>표본을 고르면 축별 이상 기여도와 추론 이력을 보여 줍니다.</Empty>
      </section>
    );
  }
  return (
    <section className="card" style={{ minWidth: 0 }}>
      <header className="card-head">
        <h2>{fmtTime(row.receivedAt)}</h2>
        <span className="muted small">
          {type === "ADXL" ? `세트 ${row.setKey}` : `패킷 ${row.packetId}`} · {row.sampleRate ?? "-"} · {row.sampleCount ?? "-"}샘플
        </span>
      </header>
      {test && (
        <div className="note">
          <b>방금 테스트</b>: {verdict(test.anomaly)} 배율 {num(test.score, 2)} · SRSS {num(test.srssMms, 2)} mm/s{test.idle ? " (설비 정지로 판단되는 표본)" : ""}
          <div style={{ marginTop: 6 }}>
            <AxisRatioBars detail={test.detail} />
          </div>
        </div>
      )}
      <h3 className="small">최근 자동 추론 축별 배율 (1.0 = 축 임계치)</h3>
      <AxisRatioBars detail={row.detailJson} />
      <h3 className="small" style={{ marginTop: 12 }}>
        추론 이력
      </h3>
      <ErrorBox error={hist.error} onRetry={hist.reload} />
      <div className="table-wrap">
        <table className="data">
          <thead>
            <tr>
              <th>시각</th>
              <th>구분</th>
              <th>모델</th>
              <th className="num">배율</th>
              <th>판정</th>
            </tr>
          </thead>
          <tbody>
            {(hist.data?.rows || []).map((h) => (
              <tr key={h.id}>
                <td>{fmtTime(h.createdAt)}</td>
                <td>{h.source === "auto" ? "자동" : "수동"}</td>
                <td>{h.modelName}</td>
                <td className="num">{num(h.score, 2)}</td>
                <td>{verdict(h.anomaly)}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {!hist.loading && !hist.data?.rows.length && <Empty>추론 이력이 없습니다.</Empty>}
      </div>
    </section>
  );
}

function VibTrainModal({ mac, type, keys, onClose, onStarted }: { mac: string; type: VibType; keys: string[]; onClose: () => void; onStarted: () => void }) {
  const [name, setName] = useState("");
  const algo = useTrainAlgorithm();
  const { busy, run } = useAction();
  const toast = useToast();
  return (
    <Modal
      title={`진동 모델 만들기 (${type})`}
      onClose={onClose}
      footer={
        <>
          <button type="button" className="ghost" onClick={onClose}>
            닫기
          </button>
          <button
            type="button"
            disabled={busy || !name.trim()}
            onClick={() =>
              void run(
                () =>
                  api.post<{
                    packetCount: number;
                    excludedIdle: number;
                    excludedBroken: number;
                    bins: number | null;
                    fMaxHz: number | null;
                    samples: number | null;
                    fsHz: number | null;
                  }>("/api/models/train", {
                    mac,
                    sensorType: type,
                    name: name.trim(),
                    ...(type === "ADXL" ? { setKeys: keys } : { packetIds: keys.map(Number) }),
                    ...algo.trainBody(),
                  }),
              ).then((r) => {
                if (r === undefined) return;
                toast.info(
                  `학습을 시작했습니다: ${r.packetCount}${type === "ADXL" ? "세트" : "건"} 사용` +
                    (r.excludedIdle ? ` · 설비 정지 ${r.excludedIdle} 제외` : "") +
                    (r.excludedBroken ? ` · 손상 ${r.excludedBroken} 제외` : "") +
                    (r.bins ? ` · 0~${Math.round(r.fMaxHz || 0)}Hz ${r.bins}칸` : ` · g 파형 ${r.samples}샘플 @ ${Math.round(r.fsHz || 0)}Hz`),
                );
                onStarted();
              })
            }
          >
            학습 시작
          </button>
        </>
      }
    >
      <div className="note">
        {mac} · 정상 {type === "ADXL" ? "세트" : "패킷"} {keys.length}개로 학습합니다. 지금 활성 통계 기준의 필터·창·g 환산 설정이 이 모델에 고정됩니다.
        {type === "ADXL" ? " X·Y·Z 축마다 모델을 따로 학습해 하나로 묶습니다." : ""}
      </div>
      <label className="field">
        <span>모델 이름 (1~60자)</span>
        <input autoFocus maxLength={60} value={name} onChange={(e) => setName(e.target.value)} />
      </label>
      <TrainAlgorithmFields
        state={algo}
        hokoHint="진동은 g로 환산한 원시 파형(DC 제거, 필터 없음)을 입력으로 쓰며, 학습 표본의 Fs가 모두 같고 패킷당 512샘플 이상이어야 합니다."
      />
    </Modal>
  );
}

// ---------------------------------------------------------------- 모델 목록 · 적용 · 상세
function VibModelsTable({
  mac,
  type,
  models,
  activeId,
  error,
  onChanged,
}: {
  mac: string;
  type: VibType;
  models: AiModel[];
  activeId: number | null;
  error: unknown;
  onChanged: () => void;
}) {
  const { canOperate } = useAuth();
  const [detailId, setDetailId] = useState<number | null>(null);
  const { busy, run } = useAction();
  const apply = (modelId: number | null) =>
    run(
      () => api.put(`/api/devices/${encodeURIComponent(mac)}/vib-model`, { sensorType: type, modelId, autoInferEnabled: true }),
      modelId ? `${type} 자동 추론 모델을 바꿨습니다.` : `${type} 진동 자동 추론을 껐습니다.`,
    ).then(onChanged);

  return (
    <section className="card">
      <header className="card-head">
        <h2>{type} 진동 모델</h2>
        <span className="muted small">이 센서 전용 모델 · 적용한 모델이 실시간 자동 추론과 현장 이중 알람(ISO + AI)에 쓰입니다. 진동은 공용 기본 모델이 없습니다.</span>
        <span className="grow" />
        {canOperate && activeId && (
          <button type="button" className="ghost small" disabled={busy} onClick={() => void apply(null)}>
            적용 해제
          </button>
        )}
      </header>
      <ErrorBox error={error} />
      <div className="table-wrap">
        <table className="data">
          <thead>
            <tr>
              <th>이름</th>
              <th>알고리즘</th>
              <th>상태</th>
              <th className="num">학습 표본</th>
              <th>특징</th>
              <th className="num">임계 배율</th>
              <th>학습 완료</th>
              <th>적용</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {models.map((m) => (
              <tr key={m.id} className="click" onClick={() => setDetailId(m.id)}>
                <td>
                  <b>{m.name}</b>
                  {m.error && m.status !== "ready" && <div className="error-text small">{m.error}</div>}
                </td>
                <td>{ALGORITHM_LABEL[m.modelArch || ""] || m.modelArch || "-"}</td>
                <td>{STATUS_LABEL[m.status] || m.status}</td>
                <td className="num">{m.sampleCount || "-"}</td>
                <td className="small muted">{m.preprocess?.summary || "-"}</td>
                <td className="num">{num(m.threshold, 2)}</td>
                <td>{fmtTime(m.trainedAt)}</td>
                <td>{m.id === activeId ? <span className="chip on">적용 중</span> : ""}</td>
                <td onClick={(e) => e.stopPropagation()}>
                  {canOperate && m.id !== activeId && m.status === "ready" && (
                    <button type="button" className="small" disabled={busy} onClick={() => void apply(m.id)}>
                      적용
                    </button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {!models.length && <Empty>{type} 진동 모델이 없습니다. 아래 목록에서 정상 표본을 골라 만드세요.</Empty>}
      </div>
      {detailId && <VibModelDetail id={detailId} onClose={() => setDetailId(null)} onChanged={onChanged} />}
    </section>
  );
}

function VibModelDetail({ id, onClose, onChanged }: { id: number; onClose: () => void; onChanged: () => void }) {
  const { canOperate } = useAuth();
  const detail = useLoad((signal) => api.get<AiModelDetail>(`/api/models/${id}`, { signal }), [id]);
  const [name, setName] = useState("");
  const [threshold, setThreshold] = useState("");
  const { busy, run } = useAction();
  const m = detail.data;
  useEffect(() => {
    if (m) {
      setName(m.name);
      setThreshold(m.threshold === null ? "" : String(m.threshold));
    }
  }, [m]);
  const scores = useMemo(() => {
    if (!m?.trainScores?.length) return [];
    const pts = m.trainScores.map((y, i) => ({ x: i + 1, y }));
    const out = [{ label: "검증 배율", points: pts, color: "#1f77b4" }];
    if (m.threshold) out.push({ label: "임계 배율", points: [{ x: 1, y: m.threshold }, { x: Math.max(2, pts.length), y: m.threshold }], color: "#d62728" });
    return out;
  }, [m]);
  const pre = m?.preprocess;
  const chThr = m?.featureMeta?.channelThresholds;

  return (
    <Modal
      wide
      title={m ? m.name : "진동 모델"}
      onClose={onClose}
      footer={
        m && canOperate ? (
          <>
            <button
              type="button"
              className="danger"
              style={{ marginRight: "auto" }}
              disabled={busy || m.status === "training"}
              onClick={() => {
                if (!window.confirm(`모델 '${m.name}'을(를) 삭제할까요? 추론 이력은 남고, 이 모델을 쓰던 센서는 진동 자동 추론을 하지 않게 됩니다.`)) return;
                void run(() => api.del(`/api/models/${m.id}`), "모델을 삭제했습니다.").then((r) => r !== undefined && (onChanged(), onClose()));
              }}
            >
              모델 삭제
            </button>
            <button type="button" className="ghost" onClick={onClose}>
              닫기
            </button>
          </>
        ) : undefined
      }
    >
      <ErrorBox error={detail.error} onRetry={detail.reload} />
      {m && (
        <>
          <dl className="kv">
            <dt>상태</dt>
            <dd>
              {STATUS_LABEL[m.status] || m.status}
              {m.error ? ` · ${m.error}` : ""}
            </dd>
            <dt>대상</dt>
            <dd>
              {m.mac} · {m.sensorType} · {ALGORITHM_LABEL[m.modelArch || ""] || m.modelArch}
            </dd>
            <dt>학습</dt>
            <dd>
              표본 {m.sampleCount}개 (학습 {m.featureMeta?.trainCount ?? "-"} / 검증 {m.featureMeta?.valCount ?? "-"}) · {m.trainSeconds ? `${m.trainSeconds}초` : "-"} ·{" "}
              {fmtTime(m.trainedAt)}
            </dd>
            <dt>전처리(고정)</dt>
            <dd>
              {pre ? (
                <>
                  {pre.summary}
                  {pre.arch === "vib_hoko" ? (
                    <div className="muted small mono">
                      Count→g {pre.gPerCount ?? "-"} · 필터 없음(DC 제거만) · 통계 기준 #{pre.statProfileId ?? "기본"}(정지 판정 SRSS용)
                    </div>
                  ) : (
                    <>
                      <div className="muted small mono">
                        PSD {JSON.stringify(pre.psd)} · 창 {JSON.stringify(pre.window)} · g/LSB {pre.gPerLsb ?? "-"} · 통계 기준 #{pre.statProfileId ?? "기본"}
                      </div>
                      <div className="muted small mono">필터 {JSON.stringify(pre.filters)}</div>
                    </>
                  )}
                </>
              ) : (
                "-"
              )}
            </dd>
            <dt>축 임계치</dt>
            <dd className="mono">{chThr ? Object.entries(chThr).map(([k, v]) => `${k} ${num(v, 4)}`).join(" · ") : "-"}</dd>
            <dt>추론 통계</dt>
            <dd>
              {m.inferStats.total}건 중 이상 {m.inferStats.anomalies}건 · 마지막 {fmtTime(m.inferStats.lastAt)}
            </dd>
            <dt>적용 센서</dt>
            <dd>{m.appliedDevices.length ? m.appliedDevices.map((d) => d.displayName || d.mac).join(", ") : "없음"}</dd>
          </dl>
          {scores.length > 0 && <GraphCard title="검증 정상 표본 배율" series={scores} xLabel="표본" yLabel="배율" height={220} />}
          {canOperate && (
            <div className="row">
              <label className="field grow">
                <span>이름</span>
                <input maxLength={60} value={name} onChange={(e) => setName(e.target.value)} />
              </label>
              <button
                type="button"
                className="ghost"
                disabled={busy || !name.trim() || name === m.name}
                onClick={() => void run(() => api.patch(`/api/models/${m.id}/name`, { name: name.trim() }), "이름을 바꿨습니다.").then(() => (detail.reload(), onChanged()))}
              >
                이름 저장
              </button>
              {m.status !== "training" && (
                <>
                  <label className="field">
                    <span>임계 배율 (기본 1.0)</span>
                    <input value={threshold} onChange={(e) => setThreshold(e.target.value)} />
                  </label>
                  <button
                    type="button"
                    className="ghost"
                    disabled={busy || !threshold}
                    onClick={() =>
                      void run(() => api.patch(`/api/models/${m.id}/threshold`, { threshold: Number(threshold) }), "임계 배율을 저장했습니다.").then(() => (detail.reload(), onChanged()))
                    }
                  >
                    임계 저장
                  </button>
                </>
              )}
            </div>
          )}
        </>
      )}
    </Modal>
  );
}
