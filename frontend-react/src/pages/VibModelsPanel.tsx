/**
 * 진동 AI 진단모델 패널 (`/models?domain=vib`).
 * - 표본 단위: PIEZO는 패킷 1건, ADXL은 X·Y·Z가 모두 모인 세트 1개.
 * - 특징은 서버(Spring)가 g 환산 Welch PSD(log10)로 만들고, 학습 시점 전처리 설정을 모델에 고정한다.
 * - 점수는 축(채널)별 `거리 / 축 임계치`의 최댓값(배율)이다. 1.0 이상이면 어느 한 축이 정상 범위를 벗어났다는 뜻.
 * - 초음파와 같은 3개 탭:
 *   1) 데이터 확인(`VibDataTab`): 표본 목록, 고른 표본의 RAW·FFT 그래프(`VibSampleGraphs`)·축별 배율·추론 이력, 선택 표본으로 모델 학습
 *   2) 추론 테스트(`VibInferTab`): 준비된 모델로 1건 또는 최대 50건 수동 추론, 수동 테스트 이력 조회·삭제
 *   3) 모델 관리(`VibModelsTable`): 모델 목록·적용(장치·센서 종류별)·상세(전처리 요약·축 임계치·학습 점수)·임계치·삭제
 * - 탭·센서·종류는 URL(`tab`, `mac`, `type`, `trainOf`, `model`)에 둔다.
 * - 주요 API: `/api/models/vib-samples`, `/api/models/vib-samples/history`, `/api/models?domain=vibration`,
 *   `/api/models/train`, `/api/models/infer`, `/api/models/history`, `/api/devices/{mac}/vib-model`.
 */
import { useEffect, useMemo, useState, type ReactNode } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { api, qs } from "../api/client";
import type { AiModel, AiModelDetail, InferHistoryRow, ModelStatus, Paged, VibInferDetail, VibrationResult, VibSampleRow } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { AxisBar, GraphCard } from "../components/Graph";
import { LayoutBar, useModelLayout, type ModelLayout } from "../components/ModelLayout";
import { VibAutoInferCard } from "../components/ModelGlobalSettings";
import { AutoInferNote, SensorModelTable } from "../components/SensorModelTable";
import { ALGORITHM_LABEL, ThresholdText, TrainAlgorithmFields, useTrainAlgorithm } from "../components/TrainAlgorithm";
import { Empty, ErrorBox, Help, Modal, Pager, useAction, useLoad, useToast } from "../components/ui";
import { buildOptions, optsFromDefaults, vibFftSeries, vibRawSeries, VibResultInfo, type AnalysisDefaults } from "../components/VibOptions";
import { deviceLabel, fmtTime, num, today } from "../lib/format";
import { isUltra, sensorKind, useDevices } from "../lib/devices";
import { xText, yText, type GraphChart } from "../lib/graph";

type VibType = "PIEZO" | "ADXL";
type VibTab = "data" | "infer" | "models";
const STATUS_LABEL: Record<string, string> = { training: "학습 중", ready: "사용 가능", failed: "실패", canceled: "취소됨" };
const MAX_BATCH_INFER = 50;
const VIB_CHARTS = [
  { key: "showRaw", label: "RAW 그래프" },
  { key: "showFft", label: "FFT 그래프" },
] as const;
const RATIO_NOTE = "배율 = 거리 ÷ 그 축의 임계치(세로선 = 1.0). 가장 큰 축의 배율이 이 표본의 점수입니다.";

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

/** 진동 AI 화면 이동에 쓰는 URL(탭·센서·종류를 모두 URL에 둔다). */
const vibUrl = (q: { mac: string; type?: string | null; tab: VibTab; trainOf?: number; model?: number }) => `/models${qs({ domain: "vib", ...q })}`;

/**
 * 진동 AI 화면 최상위. 초음파와 같은 3개 탭(데이터 확인 / 추론 테스트 / 모델 관리)으로 나눈다.
 * 탭 목록·권한 가드·AI 상태·학습 배너는 상위 `ModelsPage`가 만들어 넘기고, 여기서는 센서·종류 선택과 탭 내용을 맡는다.
 */
export default function VibModelsPanel({
  tab,
  lead,
  trail,
  banner,
  status,
  onStatusChanged,
}: {
  tab: VibTab;
  /** 탭 줄 왼쪽(도메인 전환 + 탭 버튼) */
  lead: ReactNode;
  /** 탭 줄 오른쪽(AI 서버 상태) */
  trail: ReactNode;
  /** 탭 줄 아래(오류 · 학습 진행 배너) */
  banner: ReactNode;
  status: ModelStatus | null;
  onStatusChanged: () => void;
}) {
  const { devices, loading, reload: reloadDevices } = useDevices();
  const [params, setParams] = useSearchParams();
  const vibDevices = devices.filter((d) => !isUltra(sensorKind(d)) && sensorKind(d));
  const dev = vibDevices.find((d) => d.mac === params.get("mac")) || vibDevices[0];
  const mac = dev?.mac || "";
  const typeOptions = useMemo<VibType[]>(() => {
    if (!dev) return ["ADXL", "PIEZO"];
    const kinds = new Set<string>([sensorKind(dev), ...Object.keys(dev.kindView || {}).map((k) => k.toUpperCase())]);
    const out = (["ADXL", "PIEZO"] as VibType[]).filter((k) => kinds.has(k));
    return out.length ? out : ["ADXL", "PIEZO"];
  }, [dev]);
  const type = typeOptions.find((t) => t === params.get("type")) || typeOptions[0];
  const trainOf = Number(params.get("trainOf") || 0);
  const goModel = Number(params.get("model") || 0);

  const models = useLoad(
    (signal) =>
      mac
        ? api.get<{ items: AiModel[]; vibActive: Partial<Record<VibType, number>> }>(`/api/models${qs({ mac, domain: "vibration" })}`, { signal })
        : Promise.resolve(null),
    [mac, status?.job?.id ?? 0],
  );
  const typeModels = (models.data?.items || []).filter((m) => m.mac === mac && m.sensorType === type);
  const activeId = models.data?.vibActive?.[type] ?? null;
  const reloadAll = () => (models.reload(), reloadDevices(), onStatusChanged());

  return (
    <div className="page">
      <div className="underline-tabbar">
        {lead}
        <select value={mac} aria-label="진동 센서" style={{ marginBottom: 5, minWidth: 200 }} onChange={(e) => setParams({ domain: "vib", mac: e.target.value, tab })}>
          {!vibDevices.length && <option value="">{loading ? "불러오는 중…" : "볼 수 있는 진동 센서가 없습니다"}</option>}
          {vibDevices.map((d) => (
            <option key={d.mac} value={d.mac}>
              {deviceLabel(d.displayName, d.mac)} · {sensorKind(d)}
            </option>
          ))}
        </select>
        <select value={type} aria-label="센서 종류" style={{ marginBottom: 5 }} onChange={(e) => setParams({ domain: "vib", mac, type: e.target.value, tab })}>
          {typeOptions.map((t) => (
            <option key={t} value={t}>
              {t === "ADXL" ? "ADXL 3축 (X·Y·Z 세트)" : "PIEZO 1축 (패킷)"}
            </option>
          ))}
        </select>
        <span className="grow" />
        {trail}
        {status?.vibAutoInfer && (
          <span
            className="chip"
            style={{ marginBottom: 7 }}
            title={`설비 정지 기준 SRSS < ${status.vibAutoInfer.minSrssMmS} mm/s. 정지 판정·미완성 세트 대기·이중 알람 연속 횟수는 모델 관리 탭에서 바꿉니다.`}
          >
            자동 추론 {status.vibAutoInfer.enabled ? "켜짐" : "꺼짐"}
          </span>
        )}
      </div>
      {banner}
      <ErrorBox error={models.error} onRetry={models.reload} />
      {!mac ? (
        <section className="card">
          <Empty>{loading ? "불러오는 중…" : "진동 센서를 고르세요."}</Empty>
        </section>
      ) : tab === "data" ? (
        <>
          {dev && !loading && <AutoInferNote device={dev} type={type} status={status} />}
        <VibDataTab
          key={`${mac}|${type}|${trainOf}`}
          mac={mac}
          type={type}
          limits={status?.limits}
          trainOf={trainOf ? { id: trainOf, name: typeModels.find((m) => m.id === trainOf)?.name || `#${trainOf}` } : null}
          onClearTrainOf={() => setParams({ domain: "vib", mac, type, tab: "data" })}
          onTrained={reloadAll}
        />
        </>
      ) : tab === "infer" ? (
        <VibInferTab key={`${mac}|${type}|${goModel}`} mac={mac} type={type} readyModels={typeModels.filter((m) => m.status === "ready")} initialModel={goModel} />
      ) : (
        <>
          <VibAutoInferCard onChanged={onStatusChanged} />
          <VibModelsTable key={`${mac}|${type}`} mac={mac} type={type} models={typeModels} activeId={activeId} onChanged={reloadAll} />
          <SensorModelTable domain="vibration" devices={vibDevices} onChanged={reloadAll} />
        </>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 표본 목록 공통(데이터 확인 · 추론 테스트)
interface SampleFilter {
  start: string;
  end: string;
  analyzed: string;
  anomaly: string;
  /** 통계 제외 규칙에 걸린 표본 숨기기(기본 켬). */
  hideExcluded: boolean;
  page: number;
  size: number;
}

const initialFilter = (): SampleFilter => ({ start: `${today(-7)}T00:00`, end: `${today()}T23:59`, analyzed: "", anomaly: "", hideExcluded: true, page: 1, size: 20 });

const unitOf = (type: VibType) => (type === "ADXL" ? "세트" : "건");

/** 표본 목록 조회 + 체크 선택 상태. `extra`는 탭별 추가 조회 조건, `maxPick`은 '조건 전체 선택' 상한. */
function useVibSamples(mac: string, type: VibType, initial: SampleFilter, extra: { trainOf?: number; manualModel?: number }, maxPick?: number) {
  const toast = useToast();
  const [f, setF] = useState<SampleFilter>(initial);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [focus, setFocus] = useState<VibSampleRow | null>(null);
  const q = { mac, sensorType: type, ...f, hideExcluded: f.hideExcluded ? 1 : 0, ...extra };
  const list = useLoad((signal) => api.get<Paged<VibSampleRow>>(`/api/models/vib-samples${qs(q)}`, { signal }), [JSON.stringify(q)]);
  const rows = list.data?.rows || [];

  const toggle = (keys: string[], on: boolean) => {
    const next = new Set(selected);
    keys.forEach((k) => (on ? next.add(k) : next.delete(k)));
    setSelected(next);
  };
  const selectAll = async () => {
    try {
      const res = await api.get<{ total: number; limit: number; ids: [string, string][] }>(`/api/models/vib-samples${qs({ ...q, ids: 1 })}`);
      const picked = res.ids.slice(0, maxPick ?? res.ids.length).map((r) => r[0]);
      setSelected(new Set(picked));
      if (res.total > picked.length) toast.info(`조건에 맞는 ${res.total}${unitOf(type)} 중 최근 ${picked.length}${unitOf(type)}만 골랐습니다.`);
    } catch (err) {
      toast.error(err);
    }
  };
  return {
    f,
    setF,
    list,
    rows,
    selected,
    toggle,
    clear: () => setSelected(new Set()),
    selectAll,
    // 목록을 다시 읽으면 고른 표본도 새 값(테스트 점수 등)으로 보인다.
    focus: focus && (rows.find((r) => r.sampleKey === focus.sampleKey) || focus),
    setFocus,
  };
}
type VibSampleList = ReturnType<typeof useVibSamples>;

/** 표본 목록 조회용 필터 바(기간, 자동 추론 여부, 판정, 통계 제외 숨기기, 쪽 크기). */
function VibFilterBar({ f, onChange }: { f: SampleFilter; onChange: (f: SampleFilter) => void }) {
  const set = (part: Partial<SampleFilter>) => onChange({ ...f, ...part, page: 1 });
  return (
    <div className="row">
      <label className="field">
        <span>시작</span>
        <input type="datetime-local" step={1} value={f.start} onChange={(e) => set({ start: e.target.value })} />
      </label>
      <label className="field">
        <span>끝</span>
        <input type="datetime-local" step={1} value={f.end} onChange={(e) => set({ end: e.target.value })} />
      </label>
      <label className="field">
        <span>자동 추론</span>
        <select value={f.analyzed} onChange={(e) => set({ analyzed: e.target.value })}>
          <option value="">전체</option>
          <option value="Y">추론됨</option>
          <option value="N">미추론</option>
        </select>
      </label>
      <label className="field">
        <span>판정</span>
        <select value={f.anomaly} onChange={(e) => set({ anomaly: e.target.value })}>
          <option value="">전체</option>
          <option value="Y">이상</option>
          <option value="N">정상</option>
        </select>
      </label>
      <label className="check" title="데이터 분석·통계 화면에서 통계 제외로 표시한 표본(이상·정비·이동 전 데이터)을 목록에서 뺍니다.">
        <input type="checkbox" checked={f.hideExcluded} onChange={(e) => set({ hideExcluded: e.target.checked })} />
        통계 제외 데이터 숨기기
      </label>
      <label className="field">
        <span>쪽 크기</span>
        <select value={f.size} onChange={(e) => set({ size: Number(e.target.value) })}>
          {[10, 20, 50, 100].map((n) => (
            <option key={n} value={n}>
              {n}
            </option>
          ))}
        </select>
      </label>
    </div>
  );
}

/** 표본 표(체크·수신 시각은 공통, 나머지 열은 탭이 `columns`로 정한다) + 페이지 이동. */
function VibSampleTable({ type, s, columns }: { type: VibType; s: VibSampleList; columns: { head: string; num?: boolean; cell: (r: VibSampleRow) => ReactNode }[] }) {
  return (
    <>
      <ErrorBox error={s.list.error} onRetry={s.list.reload} />
      <div className="table-wrap" style={{ maxHeight: 560, marginTop: 8 }}>
        <table className="data">
          <thead>
            <tr>
              <th>
                <input
                  type="checkbox"
                  title="이 쪽 전체"
                  checked={!!s.rows.length && s.rows.every((r) => s.selected.has(r.sampleKey))}
                  onChange={(e) => s.toggle(s.rows.map((r) => r.sampleKey), e.target.checked)}
                />
              </th>
              <th>수신 시각</th>
              {columns.map((c) => (
                <th key={c.head} className={c.num ? "num" : undefined}>
                  {c.head}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {s.rows.map((r) => (
              <tr key={r.sampleKey} className={`click${s.focus?.sampleKey === r.sampleKey ? " sel" : ""}`} onClick={() => s.setFocus(r)}>
                <td onClick={(e) => e.stopPropagation()}>
                  <input type="checkbox" checked={s.selected.has(r.sampleKey)} onChange={(e) => s.toggle([r.sampleKey], e.target.checked)} />
                </td>
                <td>
                  {fmtTime(r.receivedAt)}
                  {!!r.excluded && (
                    <span className="chip off small" style={{ marginLeft: 6 }} title="통계 제외 규칙에 걸린 표본">
                      통계 제외
                    </span>
                  )}
                </td>
                {columns.map((c) => (
                  <td key={c.head} className={c.num ? "num" : undefined}>
                    {c.cell(r)}
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
        </table>
        {!s.rows.length && <Empty>{s.list.loading ? "불러오는 중…" : `조건에 맞는 ${type === "ADXL" ? "ADXL 세트(X·Y·Z 모두 수신)가" : "PIEZO 패킷이"} 없습니다.`}</Empty>}
      </div>
      <Pager page={s.list.data?.page || 1} pages={s.list.data?.pages || 1} onPage={(p) => s.setF({ ...s.f, page: p })} />
    </>
  );
}

function SampleHead({ row }: { row: VibSampleRow }) {
  return (
    <header className="card-head">
      <h2>{fmtTime(row.receivedAt)}</h2>
      <span className="muted small">
        {row.sampleRate ?? "-"} · {row.sampleCount ?? "-"}샘플
      </span>
    </header>
  );
}

/** 고른 표본의 RAW·FFT 그래프. 데이터 분석 화면과 같은 계산 API를 서버에 저장된 기본 설정으로 부른다. */
function VibSampleGraphs({ type, row, lay }: { type: VibType; row: VibSampleRow; lay: ModelLayout }) {
  const defaults = useLoad((signal) => api.get<AnalysisDefaults>("/api/analysis/defaults", { signal }), []);
  const d = defaults.data;
  const calc = useLoad(
    (signal) => {
      if (!d) return Promise.resolve(null);
      const packetIds = type === "ADXL" ? [row.xId, row.yId, row.zId] : [row.packetId];
      return api.post<VibrationResult>("/api/analysis/vibration", { packetIds, options: buildOptions(d, type, optsFromDefaults(d, type)) }, { signal });
    },
    [row.sampleKey, d],
  );
  const [charts, setCharts] = useState<Record<string, GraphChart | null>>({});
  const register = (name: string) => (c: GraphChart | null) => setCharts((cur) => (cur[name] === c ? cur : { ...cur, [name]: c }));
  const error = defaults.error || calc.error;
  // 계산에 실패했을 때 앞 표본의 그래프가 남아 있으면 지금 표본으로 오해하므로 숨긴다.
  const result = error ? null : calc.data;
  const raw = useMemo(() => vibRawSeries(result), [result]);
  const fft = useMemo(() => vibFftSeries(result), [result]);
  const height = lay.tall ? 380 : 240;
  if (!lay.showRaw && !lay.showFft) return null;
  return (
    <>
      <ErrorBox error={error} onRetry={defaults.error ? defaults.reload : calc.reload} />
      {!result && !error && (
        <section className="card">
          <Empty>계산 중…</Empty>
        </section>
      )}
      {result && (
        <>
          <VibResultInfo result={result} compact />
          {lay.showRaw && <GraphCard title="RAW" series={raw} xLabel={xText(result.x_label)} yLabel={yText(result.y_label)} height={height} onChart={register("RAW")} />}
          {lay.showFft && (
            <GraphCard
              title={result.psd?.on ? "PSD (Welch)" : "FFT"}
              series={fft}
              xLabel={xText(result.fft_x_label)}
              yLabel={yText(result.fft_label)}
              logX={!!result.fft_log_x}
              logY={!!result.fft_log_y}
              height={height}
              onChart={register("FFT")}
            />
          )}
          <AxisBar charts={{ ...(lay.showRaw ? { RAW: charts.RAW ?? null } : {}), ...(lay.showFft ? { FFT: charts.FFT ?? null } : {}) }} />
        </>
      )}
    </>
  );
}

// ---------------------------------------------------------------- 데이터 확인
/** '데이터 확인' 탭: 표본 목록과 자동 추론 결과를 보고, 정상 표본을 골라 모델을 만든다. */
function VibDataTab({
  mac,
  type,
  limits,
  trainOf,
  onClearTrainOf,
  onTrained,
}: {
  mac: string;
  type: VibType;
  limits?: { minTrainPackets: number; maxTrainPackets: number };
  trainOf: { id: number; name: string } | null;
  onClearTrainOf: () => void;
  onTrained: () => void;
}) {
  const { canOperate } = useAuth();
  const [training, setTraining] = useState(false);
  // 학습 데이터 보기: 기간 조건 없이 그 모델 학습 표본만
  const [initial] = useState(() => (trainOf ? { ...initialFilter(), start: "", end: "" } : initialFilter()));
  const s = useVibSamples(mac, type, initial, { trainOf: trainOf?.id });
  const min = limits?.minTrainPackets ?? 5;
  const max = limits?.maxTrainPackets ?? 500;
  const unit = unitOf(type);
  const [lay, setLay] = useModelLayout();

  return (
    <div className={`model-two-col${lay.narrow ? " narrow" : ""}`}>
      <section className="card">
        {trainOf && (
          <div className="note row center">
            <b>모델 '{trainOf.name}' 학습에 쓰인 표본만 보는 중</b>
            <span className="grow" />
            <button type="button" className="ghost small" onClick={onClearTrainOf}>
              전체 표본 보기
            </button>
          </div>
        )}
        <VibFilterBar f={s.f} onChange={s.setF} />
        <div className="row center" style={{ margin: "8px 0 0" }}>
          <span className="muted small">
            전체 {s.list.data?.total ?? 0}
            {unit} · 선택 {s.selected.size}
            {unit}
          </span>
          <span className="grow" />
          <button type="button" className="small ghost" onClick={() => void s.selectAll()}>
            조건 전체 선택
          </button>
          <button type="button" className="small ghost" disabled={!s.selected.size} onClick={s.clear}>
            선택 해제
          </button>
          {canOperate && (
            <button
              type="button"
              className="small"
              disabled={s.selected.size < min || s.selected.size > max}
              title={`학습은 ${min}~${max}${unit}. 정상 운전 데이터로 고르세요. 설비 정지 표본은 학습에서 자동으로 빠집니다.`}
              onClick={() => setTraining(true)}
            >
              선택으로 모델 만들기
            </button>
          )}
        </div>
        <VibSampleTable
          type={type}
          s={s}
          columns={[
            { head: "배율", num: true, cell: (r) => num(r.score, 2) },
            { head: "판정", cell: (r) => verdict(r.anomaly) },
            { head: "모델", cell: (r) => <span className="muted">{r.modelName || "-"}</span> },
          ]}
        />
      </section>
      <div className="page" style={{ minWidth: 0 }}>
        <LayoutBar lay={lay} setLay={setLay} charts={VIB_CHARTS} />
        <VibSampleDetail mac={mac} type={type} row={s.focus} lay={lay} />
      </div>
      {training && (
        <VibTrainModal
          mac={mac}
          type={type}
          keys={[...s.selected]}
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

/** 고른 표본의 RAW·FFT 그래프, 최근 자동 추론 축별 배율, 추론 이력(자동·수동). */
function VibSampleDetail({ mac, type, row, lay }: { mac: string; type: VibType; row: VibSampleRow | null; lay: ModelLayout }) {
  const hist = useLoad(
    (signal) =>
      row
        ? api.get<{ rows: { id: number; source: string; score: number; threshold: number; anomaly: boolean; createdAt: string; modelName: string }[] }>(
            `/api/models/vib-samples/history${qs(type === "ADXL" ? { mac, setKey: row.setKey } : { packetId: row.packetId })}`,
            { signal },
          )
        : Promise.resolve(null),
    [row?.sampleKey, type],
  );
  if (!row) {
    return (
      <section className="card">
        <Empty>표본을 누르면 RAW·FFT 그래프와 축별 배율, 추론 이력을 보여 줍니다.</Empty>
      </section>
    );
  }
  return (
    <>
      <VibSampleGraphs type={type} row={row} lay={lay} />
      <section className="card" style={{ minWidth: 0 }}>
      <SampleHead row={row} />
      {row.detailJson && (
        <>
          <h3 className="small">최근 자동 추론 축별 배율</h3>
          <AxisRatioBars detail={row.detailJson} />
          <div className="muted small">{RATIO_NOTE}</div>
        </>
      )}
      <h3 className="small" style={{ marginTop: 12 }}>
        이 표본의 추론 이력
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
    </>
  );
}

// ---------------------------------------------------------------- 추론 테스트
/** '추론 테스트' 탭: 준비된 모델로 1건 또는 체크한 표본(최대 50)을 수동 추론하고, 수동 테스트 이력을 조회·삭제한다. */
function VibInferTab({ mac, type, readyModels, initialModel }: { mac: string; type: VibType; readyModels: AiModel[]; initialModel: number }) {
  const { canOperate } = useAuth();
  const toast = useToast();
  const [picked, setPicked] = useState(initialModel);
  const modelId = (readyModels.find((m) => m.id === picked) || readyModels[0])?.id ?? 0;
  const [initial] = useState(initialFilter);
  const s = useVibSamples(mac, type, initial, { manualModel: modelId || undefined }, MAX_BATCH_INFER);
  // SRSS·설비 정지 여부는 추론 응답에만 있어, 이 화면에서 방금 돌린 결과만 기억한다.
  const [runInfo, setRunInfo] = useState<Record<string, { srssMms: number; idle: boolean }>>({});
  const [progress, setProgress] = useState<{ done: number; total: number } | null>(null);
  const history = useLoad(
    (signal) => api.get<Paged<InferHistoryRow>>(`/api/models/history${qs({ mac, domain: "vibration", source: "manual", size: 50 })}`, { signal }),
    [mac],
  );
  const unit = unitOf(type);
  const focus = s.focus;
  const [lay, setLay] = useModelLayout();
  const info = focus ? runInfo[`${modelId}|${focus.sampleKey}`] : undefined;

  const runInfer = async (keys: string[]) => {
    if (!modelId || !keys.length || keys.length > MAX_BATCH_INFER) return;
    setProgress({ done: 0, total: keys.length });
    const next: typeof runInfo = {};
    let failed = 0;
    for (let i = 0; i < keys.length; i += 1) {
      const k = keys[i];
      try {
        next[`${modelId}|${k}`] = await api.post<{ srssMms: number; idle: boolean }>("/api/models/infer", type === "ADXL" ? { modelId, mac, setKey: k } : { modelId, packetId: Number(k) });
      } catch (err) {
        failed += 1;
        if (failed === 1) toast.error(err);
      }
      setProgress({ done: i + 1, total: keys.length });
    }
    setProgress(null);
    setRunInfo((cur) => ({ ...cur, ...next }));
    s.list.reload();
    history.reload();
    if (!failed) toast.ok(`${keys.length}${unit} 추론을 마쳤습니다.`);
    else if (failed < keys.length) toast.info(`${keys.length - failed}${unit} 추론, ${failed}${unit} 실패했습니다.`);
  };

  const removeHistory = async (id?: number) => {
    if (!window.confirm(id ? "이 테스트 이력을 삭제할까요?" : "이 센서의 진동 수동 테스트 이력을 모두 삭제할까요? (ADXL·PIEZO 모두)")) return;
    try {
      const res = await api.post<{ deleted: number }>("/api/models/history/delete", id ? { ids: [id] } : { mac, domain: "vibration", all: true });
      toast.ok(`${res.deleted}건을 삭제했습니다.`);
      s.list.reload();
      history.reload();
    } catch (err) {
      toast.error(err);
    }
  };

  return (
    <div className={`model-two-col${lay.narrow ? " narrow" : ""}`}>
      <section className="card">
        <div className="row" style={{ marginBottom: 8 }}>
          <label className="field grow">
            <span>테스트 모델</span>
            <select value={modelId} onChange={(e) => setPicked(Number(e.target.value))}>
              {!readyModels.length && <option value={0}>사용 가능한 {type} 모델이 없습니다</option>}
              {readyModels.map((m) => (
                <option key={m.id} value={m.id}>
                  {m.name} · {ALGORITHM_LABEL[m.modelArch || ""] || m.modelArch} · 임계 배율 {num(m.threshold, 2)}
                </option>
              ))}
            </select>
          </label>
          {canOperate && (
            <>
              <button type="button" className="ghost" disabled={!!progress || !modelId || !focus} onClick={() => focus && void runInfer([focus.sampleKey])} title="목록에서 누른 표본 1개">
                고른 데이터 1{unit} 추론
              </button>
              <button
                type="button"
                disabled={!!progress || !modelId || !s.selected.size || s.selected.size > MAX_BATCH_INFER}
                title={`한 번에 최대 ${MAX_BATCH_INFER}${unit}`}
                onClick={() => void runInfer([...s.selected])}
              >
                {progress ? `추론 중 ${progress.done}/${progress.total}` : `체크한 ${s.selected.size}${unit} 일괄 추론`}
              </button>
            </>
          )}
        </div>
        <VibFilterBar f={s.f} onChange={s.setF} />
        <div className="row center" style={{ margin: "8px 0 0" }}>
          <span className="muted small">
            전체 {s.list.data?.total ?? 0}
            {unit} · 체크 {s.selected.size}
            {unit} (최대 {MAX_BATCH_INFER})
          </span>
          <span className="grow" />
          <button type="button" className="small ghost" onClick={() => void s.selectAll()}>
            조건 전체 선택
          </button>
          <button type="button" className="small ghost" disabled={!s.selected.size} onClick={s.clear}>
            선택 해제
          </button>
        </div>
        {progress && (
          <div className="progress" style={{ marginTop: 8 }}>
            <i style={{ width: `${(progress.done / progress.total) * 100}%` }} />
          </div>
        )}
        <VibSampleTable
          type={type}
          s={s}
          columns={[
            { head: "테스트 배율", num: true, cell: (r) => num(r.tScore, 2) },
            { head: "판정", cell: (r) => verdict(r.tAnomaly) },
            { head: "테스트 시각", cell: (r) => <span className="muted">{fmtTime(r.tAt)}</span> },
          ]}
        />
      </section>
      <div className="page" style={{ minWidth: 0 }}>
        <LayoutBar lay={lay} setLay={setLay} charts={VIB_CHARTS} />
        {focus && <VibSampleGraphs type={type} row={focus} lay={lay} />}
        <section className="card">
          {!focus ? (
            <Empty>표본을 누르면 RAW·FFT 그래프와 고른 모델의 축별 테스트 결과를 보여 줍니다.</Empty>
          ) : (
            <>
              <SampleHead row={focus} />
              {focus.tAt ? (
                <>
                  <p style={{ margin: "0 0 8px" }}>
                    {verdict(focus.tAnomaly)} · 배율 <b>{num(focus.tScore, 2)}</b> (임계 {num(focus.tThreshold, 2)}) · {fmtTime(focus.tAt)}
                    {info && (
                      <span className="muted small">
                        {" "}
                        · SRSS {num(info.srssMms, 2)} mm/s{info.idle ? " (설비 정지로 판단되는 표본)" : ""}
                      </span>
                    )}
                  </p>
                  <AxisRatioBars detail={focus.tDetail} />
                  <div className="muted small">{RATIO_NOTE}</div>
                </>
              ) : (
                <Empty>이 모델로 테스트한 결과가 없습니다.</Empty>
              )}
            </>
          )}
        </section>
        <section className="card">
          <header className="card-head">
            <h2>테스트 이력</h2>
            <span className="muted small">{history.data?.total ?? 0}건</span>
            {canOperate && (
              <span className="card-actions">
                <button type="button" className="small danger" disabled={!history.data?.total} onClick={() => void removeHistory()}>
                  모두 삭제
                </button>
              </span>
            )}
          </header>
          <ErrorBox error={history.error} onRetry={history.reload} />
          <div className="table-wrap" style={{ maxHeight: 360 }}>
            <table className="data">
              <thead>
                <tr>
                  <th>테스트 시각</th>
                  <th>종류</th>
                  <th>모델</th>
                  <th className="num">배율</th>
                  <th>판정</th>
                  <th>축별 배율</th>
                  <th>실행자</th>
                  {canOperate && <th />}
                </tr>
              </thead>
              <tbody>
                {(history.data?.rows || []).map((h) => (
                  <tr key={h.id}>
                    <td>{fmtTime(h.createdAt)}</td>
                    <td className="small">{h.setKey ? "ADXL" : "PIEZO"}</td>
                    <td>
                      {h.modelName}
                      {h.modelDeleted ? <span className="muted small"> (삭제됨)</span> : null}
                    </td>
                    <td className="num">{num(h.score, 2)}</td>
                    <td>{verdict(h.anomaly)}</td>
                    <td>
                      <AxisRatioBars detail={h.detailJson} compact />
                    </td>
                    <td className="muted">{h.createdByName || "-"}</td>
                    {canOperate && (
                      <td>
                        <button type="button" className="small ghost" onClick={() => void removeHistory(h.id)}>
                          삭제
                        </button>
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
            {!history.loading && !history.data?.rows.length && <Empty>수동 테스트 이력이 없습니다.</Empty>}
          </div>
        </section>
      </div>
    </div>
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
        {mac} · 정상 {type === "ADXL" ? "세트" : "패킷"} {keys.length}개로 학습합니다.
        <Help>
          <p>지금 활성 통계 기준의 필터·창·g 환산 설정이 이 모델에 고정됩니다.</p>
          {type === "ADXL" && <p>X·Y·Z 축마다 모델을 따로 학습해 하나로 묶습니다.</p>}
        </Help>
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
  onChanged,
}: {
  mac: string;
  type: VibType;
  models: AiModel[];
  activeId: number | null;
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
        <h2>
          {type} 진동 모델
          <Help>이 센서 전용 모델입니다. 적용한 모델이 실시간 자동 추론과 현장 이중 알람(ISO + AI)에 쓰입니다. 진동은 공용 기본 모델이 없습니다.</Help>
        </h2>
        <span className="grow" />
        {canOperate && activeId && (
          <button type="button" className="ghost small" disabled={busy} onClick={() => void apply(null)}>
            적용 해제
          </button>
        )}
      </header>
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
                <td className="num"><ThresholdText model={m} /></td>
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
        {!models.length && <Empty>{type} 진동 모델이 없습니다. '데이터 확인' 탭에서 정상 표본을 골라 만드세요.</Empty>}
      </div>
      {detailId && <VibModelDetail id={detailId} onClose={() => setDetailId(null)} onChanged={onChanged} />}
    </section>
  );
}

function VibModelDetail({ id, onClose, onChanged }: { id: number; onClose: () => void; onChanged: () => void }) {
  const { canOperate, hasPage } = useAuth();
  const detail = useLoad((signal) => api.get<AiModelDetail>(`/api/models/${id}`, { signal }), [id]);
  const [name, setName] = useState("");
  const [threshold, setThreshold] = useState("");
  const { busy, run } = useAction();
  const navigate = useNavigate();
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
          <div className="muted small">
            판정 기준은 학습 때 설정으로 고정됩니다.
            <Help>특징은 학습 때의 필터·창·g 환산 설정으로 고정되어, 통계 설정을 바꿔도 이 모델의 판정 기준은 바뀌지 않습니다.</Help>
          </div>
          <div className="row">
            {hasPage("models.data") && (
              <button type="button" className="ghost small" onClick={() => (onClose(), navigate(vibUrl({ mac: m.mac, type: m.sensorType, tab: "data", trainOf: m.id })))}>
                학습 데이터 보기
              </button>
            )}
            {m.status === "ready" && hasPage("models.infer") && (
              <button type="button" className="ghost small" onClick={() => (onClose(), navigate(vibUrl({ mac: m.mac, type: m.sensorType, tab: "infer", model: m.id })))}>
                추론 테스트로 이동
              </button>
            )}
          </div>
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
