/**
 * AI 진단모델 페이지 (`/models`, 기존 `model.html` 2-탭 + 모델 관리 이식).
 * - 상단에서 초음파 AI / 진동 AI(`VibModelsPanel`)를 전환하며, 두 도메인 모두 같은 3개 탭·권한을 쓴다. 아래는 초음파 화면이다.
 * - 도메인·탭·센서는 URL(`domain`, `tab`, `mac`)이 기준이라 링크·뒤로 가기가 그대로 동작한다.
 * - 담당 기능: 권한별 하위 탭(`models.data`, `models.infer`, `models.manage`) 가드,
 *   1) 데이터 확인(`DataTab`): 패킷 기간·점수·판정 필터, 패킷별 M·dB 그래프 및 dB 보정 접이식 패널, 체크 패킷으로 학습 시작
 *   2) 추론 테스트(`InferTab`): 준비된 모델로 1건 또는 최대 200건 일괄 수동 추론, 수동 테스트 이력 조회·삭제
 *   3) 모델 관리(`ModelsTab`): 공용/전용 모델 목록, 자동 추론 모델 적용, 상세 모달(`ModelDetailModal`: 학습 점수 차트·이름/임계치/삭제)
 *   4) 상단 AI 서버 헬스·자동 추론 상태 배지 및 학습 진행률 배너(`TrainingBanner`, 2초/15초 가변 폴링)
 * - 주요 연동 API: `/api/models/status`, `/api/models`, `/api/models/{id}`, `/api/models/packets`,
 *   `/api/models/train`, `/api/models/train/{id}/cancel`, `/api/models/infer`, `/api/models/history`,
 *   `/api/devices/{mac}/active-model`.
 * - 주요 하위 컴포넌트: `TrainingBanner`, `PacketFilterBar`, `LayoutBar`, `DataTab`, `PacketView`,
 *   `TrainModal`, `InferTab`, `ModelsTab`, `ModelDetailModal`, `UltraDbEditor`.
 */
import { useEffect, useMemo, useRef, useState } from "react";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import { api, qs } from "../api/client";
import type {
  AiModel,
  AiModelDetail,
  InferHistoryRow,
  ModelStatus,
  PacketRow,
  Paged,
  UltrasonicPacketDetail,
} from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { AxisBar, GraphCard } from "../components/Graph";
import {
  Empty,
  ErrorBox,
  Modal,
  Pager,
  useAction,
  useLoad,
  usePolling,
  useToast,
} from "../components/ui";
import {
  ALGORITHM_LABEL,
  ThresholdText,
  TrainAlgorithmFields,
  useTrainAlgorithm,
} from "../components/TrainAlgorithm";
import { LayoutBar, useModelLayout, type ModelLayout } from "../components/ModelLayout";
import { AutoInferNote, SensorModelTable } from "../components/SensorModelTable";
import UltraDbEditor from "../components/UltraDbEditor";
import VibModelsPanel from "./VibModelsPanel";
import { deviceLabel, fmtTime, num, today } from "../lib/format";
import { isUltra, sensorKind, useDevices } from "../lib/devices";
import { toPoints, type GraphChart } from "../lib/graph";

type Tab = "data" | "infer" | "models";
const ULTRA_CHARTS = [
  { key: "showM", label: "M 그래프" },
  { key: "showDb", label: "dB 그래프" },
] as const;

const STATUS_LABEL: Record<string, string> = {
  training: "학습 중",
  ready: "사용 가능",
  failed: "실패",
  canceled: "취소됨",
};

/**
 * 초음파 AI 진단모델 최상위 페이지 컴포넌트.
 * 역할의 `allowedPages`에 따라 허용된 탭만 노출하고, 학습 작업 진행 중에는 2초 간격으로 상태를 폴링한다.
 */
export default function ModelsPage() {
  const { hasPage } = useAuth();
  const [params, setParams] = useSearchParams();
  const { devices, loading: devicesLoading, reload: reloadDevices } = useDevices();
  const ultra = devices.filter((d) => isUltra(sensorKind(d)));
  // 진단 도메인: 초음파 AI / 진동 AI(별도 패널). 도메인을 오가도 각자 보던 센서를 기억한다.
  const domain = params.get("domain") === "vib" ? "vib" : "ultra";
  const last = useRef<{
    ultra: Record<string, string>;
    vib: Record<string, string>;
  }>({ ultra: {}, vib: {} });
  const mac = domain === "vib" ? "" : params.get("mac") || ultra[0]?.mac || "";
  const allowedTabs: { id: Tab; label: string }[] = [
    ...(hasPage("models.data")
      ? [{ id: "data" as Tab, label: "데이터 확인" }]
      : []),
    ...(hasPage("models.infer")
      ? [{ id: "infer" as Tab, label: "추론 테스트" }]
      : []),
    ...(hasPage("models.manage")
      ? [{ id: "models" as Tab, label: "모델 관리" }]
      : []),
  ];
  const tab: Tab =
    allowedTabs.find((t) => t.id === params.get("tab"))?.id ||
    allowedTabs[0]?.id ||
    "data";
  const status = useLoad(
    (signal) => api.get<ModelStatus>("/api/models/status", { signal }),
    [],
  );
  const models = useLoad(
    (signal) =>
      mac
        ? api.get<{ items: AiModel[]; activeModelId: number | null }>(
            `/api/models?mac=${encodeURIComponent(mac)}`,
            { signal },
          )
        : Promise.resolve(null),
    [mac],
  );
  const reloadModels = () => (models.reload(), reloadDevices(), status.reload());
  const dev = ultra.find((d) => d.mac === mac);
  const [trainIds, setTrainIds] = useState<number[] | null>(null);
  // 모델 상세의 '학습 데이터 보기'(레거시 train_of · model-goto) / '추론 테스트로 이동'
  const trainOf = Number(params.get("trainOf") || 0);
  const goModel = Number(params.get("model") || 0);

  useEffect(() => {
    const keep: Record<string, string> = {};
    for (const k of ["mac", "type"]) {
      const v = params.get(k);
      if (v) keep[k] = v;
    }
    last.current[domain] = keep;
  }, [params, domain]);

  usePolling(
    async () => {
      const s = await api.get<ModelStatus>("/api/models/status");
      const wasTraining = !!status.data?.job;
      status.setData(s);
      if (wasTraining && !s.job) models.reload();
    },
    status.data?.job ? 2000 : 15000,
  );

  const change = (next: { mac?: string; tab?: Tab }) =>
    setParams({ mac: next.mac ?? mac, tab: next.tab ?? tab });

  const ai = status.data?.aiServer;
  const job = status.data?.job;
  const domainSwitch = (
    <div
      className="segmented"
      role="tablist"
      style={{ marginBottom: 5, marginRight: 8, alignSelf: "flex-end" }}
    >
      {(
        [
          ["ultra", "초음파"],
          ["vib", "진동"],
        ] as const
      ).map(([id, label]) => (
        <button
          key={id}
          type="button"
          className={domain === id ? "active" : ""}
          onClick={() =>
            id !== domain &&
            setParams({
              ...(id === "vib" ? { domain: "vib" } : {}),
              ...last.current[id],
              tab,
            })
          }
        >
          {label}
        </button>
      ))}
    </div>
  );
  const aiChip = ai && (
    <span
      className={`chip ${ai.reachable && ai.ok ? "on" : "off"}`}
      style={{ marginBottom: 7 }}
    >
      <span className={`dot ${ai.reachable && ai.ok ? "on" : "off"}`} />
      AI 서버 {ai.reachable ? (ai.ok ? "정상" : "준비 안 됨") : "연결 불가"}
    </span>
  );

  const tabButtons = (onTab: (t: Tab) => void) => (
    <div className="underline-tabs">
      {allowedTabs.map((t) => (
        <button
          key={t.id}
          type="button"
          className={tab === t.id ? "active" : ""}
          onClick={() => onTab(t.id)}
        >
          {t.label}
        </button>
      ))}
    </div>
  );

  if (domain === "vib") {
    return (
      <VibModelsPanel
        tab={tab}
        lead={
          <>
            {domainSwitch}
            {tabButtons((t) =>
              setParams({ domain: "vib", ...last.current.vib, tab: t }),
            )}
          </>
        }
        trail={aiChip}
        banner={
          <>
            <ErrorBox error={status.error} />
            {job && (
              <TrainingBanner job={job} onCanceled={() => status.reload()} />
            )}
          </>
        }
        status={status.data}
        onStatusChanged={status.reload}
      />
    );
  }

  return (
    <div className="page">
      <div className="underline-tabbar">
        {domainSwitch}
        {tabButtons((t) => change({ tab: t }))}
        <select
          value={mac}
          style={{ marginBottom: 5, minWidth: 200 }}
          onChange={(e) => change({ mac: e.target.value })}
        >
          {!ultra.length && (
            <option value="">볼 수 있는 초음파 센서가 없습니다</option>
          )}
          {ultra.map((d) => (
            <option key={d.mac} value={d.mac}>
              {deviceLabel(d.displayName, d.mac)}
            </option>
          ))}
        </select>
        <span className="grow" />
        {aiChip}
        {status.data && (
          <span className="chip" style={{ marginBottom: 7 }}>
            자동 추론 {status.data.autoInferEnabled ? "켜짐" : "꺼짐"}
          </span>
        )}
        {hasPage("settings.models") && (
          <Link
            className="ghost small"
            style={{
              marginBottom: 5,
              padding: "5px 10px",
              borderRadius: 6,
              border: "1px solid var(--ghost-border)",
              textDecoration: "none",
              color: "var(--ghost-text)",
              fontWeight: 650,
            }}
            to="/settings?tab=models"
          >
            설정 › 진단모델
          </Link>
        )}
      </div>
      <ErrorBox error={status.error} />
      {job && (
        <TrainingBanner
          job={job}
          onCanceled={() => (status.reload(), models.reload())}
        />
      )}

      {!mac ? (
        <section className="card">
          <Empty>초음파 센서를 고르세요.</Empty>
        </section>
      ) : tab === "data" ? (
        <>
        {dev && !devicesLoading && <AutoInferNote device={dev} type="ULTRASONIC" status={status.data} />}
        <DataTab
          key={`${mac}|${trainOf}`}
          mac={mac}
          onTrain={(ids) => setTrainIds(ids)}
          limits={status.data?.limits}
          trainOf={
            trainOf
              ? {
                  id: trainOf,
                  name:
                    models.data?.items.find((m) => m.id === trainOf)?.name ||
                    `#${trainOf}`,
                }
              : null
          }
          onClearTrainOf={() => setParams({ mac, tab: "data" })}
        />
        </>
      ) : tab === "infer" ? (
        <InferTab
          key={`${mac}|${goModel}`}
          mac={mac}
          models={models.data?.items || []}
          initialModel={goModel}
          limits={status.data?.limits}
        />
      ) : (
        <>
          <ModelsTab
            mac={mac}
            models={models.data?.items || []}
            activeModelId={models.data?.activeModelId ?? null}
            onChanged={reloadModels}
          />
          <SensorModelTable domain="ultrasonic" devices={ultra} onChanged={reloadModels} />
        </>
      )}
      {trainIds && (
        <TrainModal
          mac={mac}
          ids={trainIds}
          onClose={() => setTrainIds(null)}
          onStarted={() => {
            setTrainIds(null);
            status.reload();
            models.reload();
          }}
        />
      )}
    </div>
  );
}

/**
 * 진행 중인 AI 학습 작업의 경과 시간·예상 진행률 바 및 취소 버튼을 표시하는 상단 배너.
 */
function TrainingBanner({
  job,
  onCanceled,
}: {
  job: AiModel;
  onCanceled: () => void;
}) {
  const { canOperate } = useAuth();
  const { busy, run } = useAction();
  // 경과 시간 / 예상 시간 진행 막대(레거시 학습 진행률). 예상을 넘으면 99%에서 멈추고 '마무리 중'.
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(id);
  }, []);
  const started = new Date(String(job.createdAt).replace(" ", "T")).getTime();
  const elapsed = Number.isFinite(started)
    ? Math.max(0, (now - started) / 1000)
    : 0;
  const est =
    job.trainEstimate && job.trainEstimate > 0 ? job.trainEstimate : 0;
  const pct = est ? Math.min(99, (elapsed / est) * 100) : 0;
  const mmss = (s: number) =>
    `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, "0")}`;
  return (
    <div className="note row center">
      <b>학습 진행 중</b>
      <span>
        {job.name} · {job.mac} · {job.sampleCount}건 · {fmtTime(job.createdAt)}{" "}
        시작
      </span>
      <span
        className="train-progress"
        title={
          est
            ? `예상 ${Math.round(est)}초 기준 추정 진행률`
            : "예상 시간 정보 없음"
        }
      >
        <span className="train-bar">
          <i
            className={est ? "" : "indeterminate"}
            style={est ? { width: `${pct}%` } : undefined}
          />
        </span>
        <span className="small mono">
          {mmss(elapsed)}
          {est
            ? ` / 약 ${mmss(est)} · ${elapsed > est ? "마무리 중" : `${Math.round(pct)}%`}`
            : ""}
        </span>
      </span>
      <span className="spacer grow" />
      {canOperate && (
        <button
          type="button"
          className="danger small"
          disabled={busy}
          onClick={() =>
            void run(
              () => api.post(`/api/models/train/${job.id}/cancel`),
              "학습을 취소했습니다.",
            ).then(onCanceled)
          }
        >
          학습 취소
        </button>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 패킷 조회 공통
interface PacketFilter {
  start: string;
  end: string;
  analyzed: string;
  anomaly: string;
  scoreMin: string;
  scoreMax: string;
  /** Phase F: 통계 제외 규칙에 걸린 패킷 숨기기(기본 켬). */
  hideExcluded: boolean;
  page: number;
  size: number;
}

const initialFilter = (): PacketFilter => ({
  start: `${today(-7)}T00:00`,
  end: `${today()}T23:59`,
  analyzed: "",
  anomaly: "",
  scoreMin: "",
  scoreMax: "",
  hideExcluded: true,
  page: 1,
  size: 20,
});

/** 조회 조건 → 쿼리 객체(점수 범위는 숫자일 때만). */
function filterQuery(f: PacketFilter) {
  const n = (v: string) =>
    v.trim() !== "" && Number.isFinite(Number(v)) ? v.trim() : undefined;
  return {
    start: f.start,
    end: f.end,
    analyzed: f.analyzed,
    anomaly: f.anomaly,
    scoreMin: n(f.scoreMin),
    scoreMax: n(f.scoreMax),
    hideExcluded: f.hideExcluded ? 1 : 0,
    page: f.page,
    size: f.size,
  };
}

/** 패킷 목록 조회용 필터 바(기간 시작/끝, 자동 추론 여부, 정상/이상 판정, 점수 최소/최대, 페이지 크기). */
function PacketFilterBar({
  f,
  onChange,
}: {
  f: PacketFilter;
  onChange: (f: PacketFilter) => void;
}) {
  const [draft, setDraft] = useState({
    scoreMin: f.scoreMin,
    scoreMax: f.scoreMax,
  });
  useEffect(
    () => setDraft({ scoreMin: f.scoreMin, scoreMax: f.scoreMax }),
    [f.scoreMin, f.scoreMax],
  );
  const applyScore = () => onChange({ ...f, ...draft, page: 1 });
  return (
    <div className="row">
      <label className="field">
        <span>시작</span>
        <input
          type="datetime-local"
          step={1}
          value={f.start}
          onChange={(e) => onChange({ ...f, start: e.target.value, page: 1 })}
        />
      </label>
      <label className="field">
        <span>끝</span>
        <input
          type="datetime-local"
          step={1}
          value={f.end}
          onChange={(e) => onChange({ ...f, end: e.target.value, page: 1 })}
        />
      </label>
      <label className="field">
        <span>자동 추론</span>
        <select
          value={f.analyzed}
          onChange={(e) =>
            onChange({ ...f, analyzed: e.target.value, page: 1 })
          }
        >
          <option value="">전체</option>
          <option value="Y">추론됨</option>
          <option value="N">미추론</option>
        </select>
      </label>
      <label className="field">
        <span>판정</span>
        <select
          value={f.anomaly}
          onChange={(e) => onChange({ ...f, anomaly: e.target.value, page: 1 })}
        >
          <option value="">전체</option>
          <option value="Y">이상</option>
          <option value="N">정상</option>
        </select>
      </label>
      <label className="field">
        <span>점수 최소</span>
        <input
          className="w-num"
          value={draft.scoreMin}
          inputMode="decimal"
          onChange={(e) => setDraft({ ...draft, scoreMin: e.target.value })}
          onBlur={applyScore}
          onKeyDown={(e) => e.key === "Enter" && applyScore()}
        />
      </label>
      <label className="field">
        <span>점수 최대</span>
        <input
          className="w-num"
          value={draft.scoreMax}
          inputMode="decimal"
          onChange={(e) => setDraft({ ...draft, scoreMax: e.target.value })}
          onBlur={applyScore}
          onKeyDown={(e) => e.key === "Enter" && applyScore()}
        />
      </label>
      <label
        className="check"
        title="데이터 분석·통계 화면에서 통계 제외로 표시한 패킷(이상·정비·이동 전 데이터)을 목록에서 뺍니다."
      >
        <input
          type="checkbox"
          checked={f.hideExcluded}
          onChange={(e) =>
            onChange({ ...f, hideExcluded: e.target.checked, page: 1 })
          }
        />
        통계 제외 데이터 숨기기
      </label>
      <label className="field">
        <span>쪽 크기</span>
        <select
          value={f.size}
          onChange={(e) =>
            onChange({ ...f, size: Number(e.target.value), page: 1 })
          }
        >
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

/** 이상 판정 불리언(`true`=이상, `false`=정상, `null`=미판정)을 색상 텍스트로 렌더링한다. */
function verdict(anomaly: boolean | null | undefined) {
  if (anomaly === null || anomaly === undefined)
    return <span className="muted">-</span>;
  return anomaly ? (
    <span className="error-text">이상</span>
  ) : (
    <span className="ok-text">정상</span>
  );
}

// ---------------------------------------------------------------- 데이터 확인
/**
 * '데이터 확인' 탭 컴포넌트.
 * 초음파 패킷 목록과 자동 추론 점수를 조회하고, 조건 전체/개별 선택으로 신규 AI 모델 학습을 시작한다.
 * 모델 상세에서 넘어온 `trainOf`가 있으면 해당 모델 학습에 쓰인 패킷만 필터링해 보여 준다.
 */
function DataTab({
  mac,
  onTrain,
  limits,
  trainOf,
  onClearTrainOf,
}: {
  mac: string;
  onTrain: (ids: number[]) => void;
  limits?: { minTrainPackets: number; maxTrainPackets: number };
  trainOf: { id: number; name: string } | null;
  onClearTrainOf: () => void;
}) {
  const { canOperate } = useAuth();
  const toast = useToast();
  // 학습 데이터 보기: 기간 조건 없이 그 모델 학습 패킷만
  const [f, setF] = useState<PacketFilter>(() =>
    trainOf ? { ...initialFilter(), start: "", end: "" } : initialFilter(),
  );
  const q = { mac, ...filterQuery(f), trainOf: trainOf?.id };
  const list = useLoad(
    (signal) =>
      api.get<Paged<PacketRow>>(`/api/models/packets${qs(q)}`, { signal }),
    [JSON.stringify(q)],
  );
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [packetId, setPacketId] = useState<number | null>(null);
  const [lay, setLay] = useModelLayout();

  useEffect(() => setSelected(new Set()), [mac]);

  const selectAll = async () => {
    try {
      const res = await api.get<{
        total: number;
        limit: number;
        ids: [number, string][];
      }>(`/api/models/packets${qs({ ...q, ids: 1 })}`);
      setSelected(new Set(res.ids.map((r) => r[0])));
      if (res.total > res.limit)
        toast.info(
          `조건에 맞는 ${res.total}건 중 최근 ${res.limit}건만 골랐습니다.`,
        );
    } catch (err) {
      toast.error(err);
    }
  };

  const rows = list.data?.rows || [];
  const max = limits?.maxTrainPackets ?? 500;
  const min = limits?.minTrainPackets ?? 5;

  return (
    <div className={`model-two-col${lay.narrow ? " narrow" : ""}`}>
      <section className="card">
        {trainOf && (
          <div className="note row center">
            <b>모델 '{trainOf.name}' 학습에 쓰인 패킷만 보는 중</b>
            <span className="grow" />
            <button
              type="button"
              className="ghost small"
              onClick={onClearTrainOf}
            >
              전체 패킷 보기
            </button>
          </div>
        )}
        <PacketFilterBar f={f} onChange={setF} />
        <ErrorBox error={list.error} onRetry={list.reload} />
        <div className="row center" style={{ margin: "8px 0" }}>
          <span className="muted small">
            전체 {list.data?.total ?? 0}건 · 선택 {selected.size}건
          </span>
          <span className="spacer grow" />
          <button
            type="button"
            className="small ghost"
            onClick={() => void selectAll()}
          >
            조건 전체 선택
          </button>
          <button
            type="button"
            className="small ghost"
            disabled={!selected.size}
            onClick={() => setSelected(new Set())}
          >
            선택 해제
          </button>
          {canOperate && (
            <button
              type="button"
              className="small"
              disabled={selected.size < min || selected.size > max}
              title={`학습은 ${min}~${max}건`}
              onClick={() => onTrain([...selected])}
            >
              선택으로 모델 만들기
            </button>
          )}
        </div>
        <div className="table-wrap" style={{ maxHeight: 560 }}>
          <table className="data">
            <thead>
              <tr>
                <th>
                  <input
                    type="checkbox"
                    title="이 쪽 전체 선택/해제"
                    aria-label="이 쪽 전체 선택/해제"
                    checked={!!rows.length && rows.every((r) => selected.has(r.id))}
                    ref={(el) => {
                      if (el) el.indeterminate = rows.some((r) => selected.has(r.id)) && !rows.every((r) => selected.has(r.id));
                    }}
                    onChange={(e) => {
                      const next = new Set(selected);
                      rows.forEach((r) => (e.target.checked ? next.add(r.id) : next.delete(r.id)));
                      setSelected(next);
                    }}
                  />
                </th>
                <th>수신 시각</th>
                <th className="num">점수</th>
                <th className="num" title="HOKO 모델은 점수를 실제 임계치로 나눈 배율로 보여 주므로 기준이 1입니다.">임계치</th>
                <th>판정</th>
                <th>모델</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr
                  key={r.id}
                  className={`click${packetId === r.id ? " sel" : ""}`}
                  onClick={() => setPacketId(r.id)}
                >
                  <td onClick={(e) => e.stopPropagation()}>
                    <input
                      type="checkbox"
                      checked={selected.has(r.id)}
                      onChange={(e) => {
                        const next = new Set(selected);
                        if (e.target.checked) next.add(r.id);
                        else next.delete(r.id);
                        setSelected(next);
                      }}
                    />
                  </td>
                  <td>
                    {fmtTime(r.receivedAt)}
                    {!!r.excluded && (
                      <span
                        className="chip off small"
                        style={{ marginLeft: 6 }}
                        title="통계 제외 규칙에 걸린 패킷"
                      >
                        통계 제외
                      </span>
                    )}
                  </td>
                  <td className="num">{num(r.score, 4)}</td>
                  <td className="num">{num(r.threshold, 4)}</td>
                  <td>{verdict(r.anomaly)}</td>
                  <td className="muted">{r.modelName || "-"}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {!rows.length && (
            <Empty>
              {list.loading ? "불러오는 중…" : "조건에 맞는 패킷이 없습니다."}
            </Empty>
          )}
        </div>
        <Pager
          page={list.data?.page || 1}
          pages={list.data?.pages || 1}
          onPage={(p) => setF({ ...f, page: p })}
        />
      </section>
      <div className="page" style={{ minWidth: 0 }}>
        <LayoutBar lay={lay} setLay={setLay} charts={ULTRA_CHARTS} />
        <PacketView packetId={packetId} lay={lay} />
      </div>
    </div>
  );
}

/**
 * 선택한 초음파 패킷 1건의 FFT 크기 M · 추정 dB SPL 차트, dB 환산 보정 접이식 패널, 추론 이력을 표시한다.
 */
function PacketView({
  packetId,
  lay,
  showHistory = true,
}: {
  packetId: number | null;
  lay: ModelLayout;
  showHistory?: boolean;
}) {
  const detail = useLoad(
    (signal) =>
      packetId
        ? api.get<UltrasonicPacketDetail>(`/api/models/packets/${packetId}`, {
            signal,
          })
        : Promise.resolve(null),
    [packetId],
  );
  const [charts, setCharts] = useState<Record<string, GraphChart | null>>({});
  const register = (name: string) => (c: GraphChart | null) =>
    setCharts((cur) => (cur[name] === c ? cur : { ...cur, [name]: c }));
  const d = detail.data;
  const h = lay.tall ? 380 : 240;
  const dbFold = (
    <details className="fold">
      <summary>dB 환산 보정 (오프셋 · 주파수별 보정표)</summary>
      <UltraDbEditor compact onSaved={detail.reload} />
    </details>
  );
  if (!packetId) {
    return (
      <>
        <section className="card">
          <Empty>
            패킷을 누르면 FFT 크기 M과 추정 dB SPL, 추론 이력을 보입니다.
          </Empty>
        </section>
        {dbFold}
      </>
    );
  }
  return (
    <div className="page" style={{ minWidth: 0 }}>
      <ErrorBox error={detail.error} onRetry={detail.reload} />
      {d && (
        <>
          <div className="info-line">
            #{d.packetId} · {fmtTime(d.receivedAt)} · {d.info}
          </div>
          {lay.showM && (
            <GraphCard
              title="FFT 크기 M (센서 원본)"
              series={[
                { label: "M", points: toPoints(d.freqKhz, d.magnitude) },
              ]}
              xLabel="주파수 (kHz)"
              yLabel="M"
              height={h}
              onChart={register("M")}
            />
          )}
          {lay.showDb && (
            <GraphCard
              title="추정 dB SPL"
              series={[
                {
                  label: "dB",
                  points: toPoints(d.freqKhz, d.dbSpl),
                  color: "#d62728",
                },
              ]}
              xLabel="주파수 (kHz)"
              yLabel={d.dbLabel}
              height={h}
              onChart={register("dB")}
              footer={d.dbFormula}
            />
          )}
          {(lay.showM || lay.showDb) && (
            <AxisBar
              charts={{
                ...(lay.showM ? { M: charts.M ?? null } : {}),
                ...(lay.showDb ? { dB: charts.dB ?? null } : {}),
              }}
            />
          )}
          {dbFold}
          {showHistory && (
            <section className="card">
              <header className="card-head">
                <h2>이 패킷의 추론 이력</h2>
              </header>
              {d.history.length ? (
                <table className="data">
                  <thead>
                    <tr>
                      <th>시각</th>
                      <th>구분</th>
                      <th>모델</th>
                      <th className="num">점수</th>
                      <th className="num">임계치</th>
                      <th>판정</th>
                    </tr>
                  </thead>
                  <tbody>
                    {d.history.map((h) => (
                      <tr key={h.id}>
                        <td>{fmtTime(h.createdAt)}</td>
                        <td>{h.source === "auto" ? "자동" : "수동"}</td>
                        <td>{h.modelName}</td>
                        <td className="num">{num(h.score, 4)}</td>
                        <td className="num">{num(h.threshold, 4)}</td>
                        <td>{verdict(h.anomaly)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              ) : (
                <Empty>추론 이력이 없습니다.</Empty>
              )}
            </section>
          )}
        </>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 학습
/** 체크한 정상 패킷 ID 목록과 하이퍼파라미터(epochs/lr/support/query/filters)로 AI 학습을 요청하는 모달. */
function TrainModal({
  mac,
  ids,
  onClose,
  onStarted,
}: {
  mac: string;
  ids: number[];
  onClose: () => void;
  onStarted: () => void;
}) {
  const [name, setName] = useState("");
  const algo = useTrainAlgorithm();
  const { busy, run } = useAction();
  return (
    <Modal
      title="모델 만들기"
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
                  api.post("/api/models/train", {
                    mac,
                    name: name.trim(),
                    packetIds: ids,
                    ...algo.trainBody(),
                  }),
                "학습을 시작했습니다. 완료되면 모델 관리에 나타납니다.",
              ).then((r) => r !== undefined && onStarted())
            }
          >
            학습 시작
          </button>
        </>
      }
    >
      <div className="note">
        {mac} · 정상 데이터 {ids.length}건으로 학습합니다. 학습은 서버 전체에서
        한 번에 1개만 진행됩니다.
      </div>
      <label className="field">
        <span>모델 이름 (1~60자)</span>
        <input
          autoFocus
          maxLength={60}
          value={name}
          onChange={(e) => setName(e.target.value)}
        />
      </label>
      <TrainAlgorithmFields
        state={algo}
        hokoHint="초음파는 패킷 1건의 320점 스펙트럼 모양을 입력으로 씁니다."
      />
    </Modal>
  );
}

// ---------------------------------------------------------------- 추론 테스트
const MAX_BATCH_INFER = 200;

/**
 * '추론 테스트' 탭 컴포넌트.
 * 준비 완료(`ready`) 모델 중 하나를 골라 단건 또는 체크한 최대 200건에 대해 순차 수동 추론을 실행하고,
 * 하단에 수동 추론 테스트 이력 조회 및 개별/일괄 삭제 기능을 제공한다.
 */
function InferTab({
  mac,
  models,
  initialModel,
  limits,
}: {
  mac: string;
  models: AiModel[];
  initialModel?: number;
  limits?: { minTrainPackets: number; maxTrainPackets: number };
}) {
  const { canOperate } = useAuth();
  const toast = useToast();
  const ready = models.filter((m) => m.status === "ready");
  const [modelId, setModelId] = useState<number>(initialModel || 0);
  const [f, setF] = useState<PacketFilter>(initialFilter);
  const [tick, setTick] = useState(0);
  const [packetId, setPacketId] = useState<number | null>(null);
  const [lay, setLay] = useModelLayout();
  const q = { mac, ...filterQuery(f) };
  const list = useLoad(
    (signal) =>
      api.get<Paged<PacketRow>>(
        `/api/models/packets${qs({ ...q, manualModel: modelId || undefined })}`,
        { signal },
      ),
    [JSON.stringify(q), modelId, tick],
  );
  void limits;
  const history = useLoad(
    (signal) =>
      api.get<Paged<InferHistoryRow>>(
        `/api/models/history${qs({ mac, domain: "ultrasonic", source: "manual", size: 50 })}`,
        { signal },
      ),
    [mac, tick],
  );
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [progress, setProgress] = useState<{
    done: number;
    total: number;
  } | null>(null);

  useEffect(() => {
    if (!ready.some((m) => m.id === modelId) && ready.length)
      setModelId(ready[0].id);
  }, [ready, modelId]);
  useEffect(() => setSelected(new Set()), [mac]);

  const selectAll = async () => {
    try {
      const res = await api.get<{
        total: number;
        limit: number;
        ids: [number, string][];
      }>(`/api/models/packets${qs({ ...q, ids: 1 })}`);
      const picked = res.ids.slice(0, MAX_BATCH_INFER).map((r) => r[0]);
      setSelected(new Set(picked));
      if (res.total > picked.length)
        toast.info(
          `조건에 맞는 ${res.total}건 중 최근 ${picked.length}건만 골랐습니다(일괄 추론 최대 ${MAX_BATCH_INFER}건).`,
        );
    } catch (err) {
      toast.error(err);
    }
  };

  const runInfer = async (only?: number) => {
    const ids = only ? [only] : [...selected];
    if (!modelId || !ids.length) return;
    if (ids.length > MAX_BATCH_INFER) {
      toast.error(
        new Error(`일괄 추론은 한 번에 최대 ${MAX_BATCH_INFER}건입니다.`),
      );
      return;
    }
    setProgress({ done: 0, total: ids.length });
    let failed = 0;
    for (let i = 0; i < ids.length; i += 1) {
      try {
        await api.post("/api/models/infer", { modelId, packetId: ids[i] });
      } catch (err) {
        failed += 1;
        if (failed === 1) toast.error(err);
      }
      setProgress({ done: i + 1, total: ids.length });
    }
    setProgress(null);
    setTick((t) => t + 1);
    if (!failed) toast.ok(`${ids.length}건 추론을 마쳤습니다.`);
  };

  const removeHistory = async (all: boolean, ids?: number[]) => {
    if (
      !window.confirm(
        all
          ? "이 센서의 수동 테스트 이력을 모두 삭제할까요?"
          : `${ids?.length}건을 삭제할까요?`,
      )
    )
      return;
    try {
      const res = await api.post<{ deleted: number }>(
        "/api/models/history/delete",
        all ? { mac, domain: "ultrasonic", all: true } : { ids },
      );
      toast.ok(`${res.deleted}건을 삭제했습니다.`);
      setTick((t) => t + 1);
    } catch (err) {
      toast.error(err);
    }
  };

  const rows = list.data?.rows || [];
  return (
    <div className={`model-two-col${lay.narrow ? " narrow" : ""}`}>
      <section className="card">
        <div className="row" style={{ marginBottom: 8 }}>
          <label className="field grow">
            <span>테스트 모델</span>
            <select
              value={modelId}
              onChange={(e) => setModelId(Number(e.target.value))}
            >
              {!ready.length && (
                <option value={0}>사용 가능한 모델이 없습니다</option>
              )}
              {ready.map((m) => (
                <option key={m.id} value={m.id}>
                  {m.name} {m.isDefault ? "(공용)" : ""} · 임계치{" "}
                  {num(m.threshold, 4)}
                </option>
              ))}
            </select>
          </label>
          {canOperate && (
            <>
              <button
                type="button"
                className="ghost"
                disabled={!!progress || !modelId || !packetId}
                onClick={() => packetId && void runInfer(packetId)}
                title="목록에서 누른(그래프로 보는) 패킷 1건"
              >
                고른 데이터 1건 추론
              </button>
              <button
                type="button"
                disabled={
                  !!progress ||
                  !modelId ||
                  !selected.size ||
                  selected.size > MAX_BATCH_INFER
                }
                onClick={() => void runInfer()}
              >
                {progress
                  ? `추론 중 ${progress.done}/${progress.total}`
                  : `체크한 ${selected.size}건 일괄 추론`}
              </button>
            </>
          )}
        </div>
        <PacketFilterBar f={f} onChange={setF} />
        <div className="row center" style={{ margin: "6px 0 0" }}>
          <span className="muted small">
            전체 {list.data?.total ?? 0}건 · 체크 {selected.size}건 (최대{" "}
            {MAX_BATCH_INFER})
          </span>
          <span className="grow" />
          <button
            type="button"
            className="small ghost"
            onClick={() => void selectAll()}
          >
            조건 전체 선택
          </button>
          <button
            type="button"
            className="small ghost"
            disabled={!selected.size}
            onClick={() => setSelected(new Set())}
          >
            선택 해제
          </button>
        </div>
        {progress && (
          <div className="progress" style={{ marginTop: 8 }}>
            <i
              style={{ width: `${(progress.done / progress.total) * 100}%` }}
            />
          </div>
        )}
        <div className="table-wrap" style={{ maxHeight: 520, marginTop: 8 }}>
          <table className="data">
            <thead>
              <tr>
                <th>
                  <input
                    type="checkbox"
                    checked={
                      !!rows.length && rows.every((r) => selected.has(r.id))
                    }
                    onChange={(e) => {
                      const next = new Set(selected);
                      rows.forEach((r) =>
                        e.target.checked ? next.add(r.id) : next.delete(r.id),
                      );
                      setSelected(next);
                    }}
                  />
                </th>
                <th>수신 시각</th>
                <th className="num">테스트 점수</th>
                <th>판정</th>
                <th>테스트 시각</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr
                  key={r.id}
                  className={`click${packetId === r.id ? " sel" : ""}`}
                  onClick={() => setPacketId(r.id)}
                >
                  <td onClick={(e) => e.stopPropagation()}>
                    <input
                      type="checkbox"
                      checked={selected.has(r.id)}
                      onChange={(e) => {
                        const next = new Set(selected);
                        if (e.target.checked) next.add(r.id);
                        else next.delete(r.id);
                        setSelected(next);
                      }}
                    />
                  </td>
                  <td>
                    {fmtTime(r.receivedAt)}
                    {!!r.excluded && (
                      <span
                        className="chip off small"
                        style={{ marginLeft: 6 }}
                        title="통계 제외 규칙에 걸린 패킷"
                      >
                        통계 제외
                      </span>
                    )}
                  </td>
                  <td className="num">{num(r.tScore, 4)}</td>
                  <td>{verdict(r.tAnomaly)}</td>
                  <td className="muted">{fmtTime(r.tAt)}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {!rows.length && (
            <Empty>
              {list.loading ? "불러오는 중…" : "조건에 맞는 패킷이 없습니다."}
            </Empty>
          )}
        </div>
        <Pager
          page={list.data?.page || 1}
          pages={list.data?.pages || 1}
          onPage={(p) => setF({ ...f, page: p })}
        />
      </section>
      <div className="page" style={{ minWidth: 0 }}>
        <LayoutBar lay={lay} setLay={setLay} charts={ULTRA_CHARTS} />
        <PacketView packetId={packetId} lay={lay} showHistory={false} />
        <section className="card">
          <header className="card-head">
            <h2>테스트 이력</h2>
            <span className="muted small">{history.data?.total ?? 0}건</span>
            {canOperate && (
              <span className="card-actions">
                <button
                  type="button"
                  className="small danger"
                  disabled={!history.data?.total}
                  onClick={() => void removeHistory(true)}
                >
                  모두 삭제
                </button>
              </span>
            )}
          </header>
          <div className="table-wrap" style={{ maxHeight: 360 }}>
            <table className="data">
              <thead>
                <tr>
                  <th>테스트 시각</th>
                  <th>모델</th>
                  <th className="num">점수</th>
                  <th>판정</th>
                  <th>실행자</th>
                  {canOperate && <th />}
                </tr>
              </thead>
              <tbody>
                {(history.data?.rows || []).map((h) => (
                  <tr key={h.id}>
                    <td>{fmtTime(h.createdAt)}</td>
                    <td>
                      {h.modelName}
                      {h.modelDeleted ? (
                        <span className="muted small"> (삭제됨)</span>
                      ) : null}
                    </td>
                    <td className="num">{num(h.score, 4)}</td>
                    <td>{verdict(h.anomaly)}</td>
                    <td className="muted">{h.createdByName || "-"}</td>
                    {canOperate && (
                      <td>
                        <button
                          type="button"
                          className="small ghost"
                          onClick={() => void removeHistory(false, [h.id])}
                        >
                          삭제
                        </button>
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
            {!history.data?.rows.length && (
              <Empty>수동 테스트 이력이 없습니다.</Empty>
            )}
          </div>
        </section>
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- 모델 관리
/**
 * '모델 관리' 탭 컴포넌트(진단모델 페이지와 `SettingsPage`의 '진단모델' 탭에서 공용으로 사용).
 * 공용 기본 모델과 선택 센서 전용 모델 목록을 표시하고, 실시간 자동 추론 적용 및 상세 모달 열기를 제공한다.
 */
export function ModelsTab({
  mac,
  models,
  activeModelId,
  onChanged,
}: {
  mac: string;
  models: AiModel[];
  activeModelId: number | null;
  onChanged: () => void;
}) {
  const { canOperate, isAdmin } = useAuth();
  const [detailId, setDetailId] = useState<number | null>(null);
  const { busy, run } = useAction();

  const apply = (model: AiModel) =>
    run(
      () =>
        api.put(`/api/devices/${encodeURIComponent(mac)}/active-model`, {
          autoInferEnabled: true,
          activeModelId: model.isDefault ? null : model.id,
        }),
      `${mac}의 자동 추론 모델을 '${model.name}'(으)로 바꿨습니다.`,
    ).then(onChanged);

  return (
    <section className="card">
      <header className="card-head">
        <h2>모델 목록</h2>
        <span className="muted small">
          공용 기본 모델 + 이 센서 전용 모델 · 적용 모델이 실시간 자동 추론에
          쓰입니다.
        </span>
      </header>
      <div className="table-wrap">
        <table className="data">
          <thead>
            <tr>
              <th>이름</th>
              <th>알고리즘</th>
              <th>상태</th>
              <th className="num">학습 데이터</th>
              <th className="num">임계치</th>
              <th>학습 완료</th>
              <th>적용</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {models.map((m) => {
              const active =
                m.isActive ??
                (activeModelId ? activeModelId === m.id : m.isDefault);
              return (
                <tr
                  key={m.id}
                  className="click"
                  onClick={() => setDetailId(m.id)}
                >
                  <td>
                    <b>{m.name}</b>{" "}
                    {m.isDefault && <span className="chip">공용</span>}
                    {m.error && m.status !== "ready" && (
                      <div className="error-text small">{m.error}</div>
                    )}
                  </td>
                  <td>{ALGORITHM_LABEL[m.modelArch || ""] || "ProtoNet"}</td>
                  <td>{STATUS_LABEL[m.status] || m.status}</td>
                  <td className="num">{m.sampleCount || "-"}</td>
                  <td className="num"><ThresholdText model={m} /></td>
                  <td>{fmtTime(m.trainedAt)}</td>
                  <td>
                    {active ? <span className="chip on">적용 중</span> : ""}
                  </td>
                  <td onClick={(e) => e.stopPropagation()}>
                    {canOperate && !active && m.status === "ready" && (
                      <button
                        type="button"
                        className="small"
                        disabled={busy}
                        onClick={() => void apply(m)}
                      >
                        적용
                      </button>
                    )}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
        {!models.length && <Empty>모델이 없습니다.</Empty>}
      </div>
      {detailId && (
        <ModelDetailModal
          id={detailId}
          mac={mac}
          canEdit={canOperate}
          isAdmin={isAdmin}
          onClose={() => setDetailId(null)}
          onChanged={onChanged}
        />
      )}
    </section>
  );
}

/**
 * 단일 AI 모델의 메타데이터·학습 점수 분포 그래프·적용 센서 목록을 확인하고,
 * 이름 변경·임계치 조정·모델 삭제 및 학습 데이터/추론 테스트 바로가기를 제공하는 상세 모달.
 */
function ModelDetailModal({
  id,
  mac,
  canEdit,
  isAdmin,
  onClose,
  onChanged,
}: {
  id: number;
  mac: string;
  canEdit: boolean;
  isAdmin: boolean;
  onClose: () => void;
  onChanged: () => void;
}) {
  const navigate = useNavigate();
  const detail = useLoad(
    (signal) => api.get<AiModelDetail>(`/api/models/${id}`, { signal }),
    [id],
  );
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
    const out = [{ label: "학습 점수", points: pts, color: "#1f77b4" }];
    if (m.threshold)
      out.push({
        label: "임계치",
        points: [
          { x: 1, y: m.threshold },
          { x: pts.length, y: m.threshold },
        ],
        color: "#d62728",
      });
    return out;
  }, [m]);

  const canThreshold =
    canEdit && m && (!m.isDefault || isAdmin) && m.status !== "training";

  return (
    <Modal
      wide
      title={m ? `${m.name}${m.isDefault ? " (공용)" : ""}` : "모델"}
      onClose={onClose}
      footer={
        m && canEdit && !m.isDefault ? (
          <>
            <button
              type="button"
              className="danger"
              style={{ marginRight: "auto" }}
              disabled={busy || m.status === "training"}
              onClick={() => {
                if (
                  !window.confirm(
                    `모델 '${m.name}'을(를) 삭제할까요? 추론 이력은 남고, 이 모델을 쓰던 센서는 기본 모델로 돌아갑니다.`,
                  )
                )
                  return;
                void run(
                  () => api.del(`/api/models/${m.id}`),
                  "모델을 삭제했습니다.",
                ).then((r) => r !== undefined && (onChanged(), onClose()));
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
            <dd>{m.mac === "*" ? "모든 초음파 센서(공용)" : m.mac}</dd>
            <dt>알고리즘</dt>
            <dd>
              {ALGORITHM_LABEL[m.modelArch || ""] || "ProtoNet"}
              {m.preprocess?.summary ? (
                <span className="muted small"> · {m.preprocess.summary}</span>
              ) : null}
              {m.modelArch === "ultra_hoko" && (
                <div className="muted small">
                  점수 = HOKO 점수 ÷ 학습 임계치(배율), 1.0 이상이면 이상
                </div>
              )}
            </dd>
            {m.featureMeta?.channelThresholds && (
              <>
                <dt>임계치</dt>
                <dd>
                  <ThresholdText model={m} />
                </dd>
              </>
            )}
            <dt>학습</dt>
            <dd>
              {m.packetCount || m.sampleCount}건 ·{" "}
              {m.trainSeconds ? `${m.trainSeconds}초` : "-"} ·{" "}
              {fmtTime(m.trainedAt)}
            </dd>
            <dt>설정</dt>
            <dd className="mono">
              {Object.keys(m.params || {}).length
                ? JSON.stringify(m.params)
                : "-"}
            </dd>
            <dt>점수 범위</dt>
            <dd>
              {num(m.scoreMin, 4)} ~ {num(m.scoreMax, 4)} (평균{" "}
              {num(m.scoreMean, 4)})
            </dd>
            <dt>추론 통계</dt>
            <dd>
              {m.inferStats.total}건 중 이상 {m.inferStats.anomalies}건 · 마지막{" "}
              {fmtTime(m.inferStats.lastAt)}
            </dd>
            <dt>적용 센서</dt>
            <dd>
              {m.appliedDevices.length
                ? m.appliedDevices.map((d) => d.displayName || d.mac).join(", ")
                : "없음"}
            </dd>
          </dl>
          {scores.length > 0 && (
            <GraphCard
              title="학습 데이터 점수"
              series={scores}
              xLabel="샘플"
              yLabel="이상 점수"
              height={220}
            />
          )}
          <div className="row">
            {!m.isDefault && m.mac !== "*" && (
              <button
                type="button"
                className="ghost small"
                onClick={() => (
                  onClose(),
                  navigate(
                    `/models?mac=${encodeURIComponent(m.mac)}&tab=data&trainOf=${m.id}`,
                  )
                )}
              >
                학습 데이터 보기
              </button>
            )}
            {m.status === "ready" && (
              <button
                type="button"
                className="ghost small"
                onClick={() => (
                  onClose(),
                  navigate(
                    `/models?mac=${encodeURIComponent(m.mac === "*" ? mac : m.mac)}&tab=infer&model=${m.id}`,
                  )
                )}
              >
                추론 테스트로 이동
              </button>
            )}
          </div>
          {canEdit && (
            <div className="row">
              {!m.isDefault && (
                <>
                  <label className="field grow">
                    <span>이름</span>
                    <input
                      maxLength={60}
                      value={name}
                      onChange={(e) => setName(e.target.value)}
                    />
                  </label>
                  <button
                    type="button"
                    className="ghost"
                    disabled={busy || !name.trim() || name === m.name}
                    onClick={() =>
                      void run(
                        () =>
                          api.patch(`/api/models/${m.id}/name`, {
                            name: name.trim(),
                          }),
                        "이름을 바꿨습니다.",
                      ).then(() => (detail.reload(), onChanged()))
                    }
                  >
                    이름 저장
                  </button>
                </>
              )}
              {canThreshold && (
                <>
                  <label className="field">
                    <span>임계치 (&gt; 0)</span>
                    <input
                      value={threshold}
                      onChange={(e) => setThreshold(e.target.value)}
                    />
                  </label>
                  <button
                    type="button"
                    className="ghost"
                    disabled={busy || !threshold}
                    onClick={() =>
                      void run(
                        () =>
                          api.patch(`/api/models/${m.id}/threshold`, {
                            threshold: Number(threshold),
                          }),
                        "임계치를 저장했습니다.",
                      ).then(() => (detail.reload(), onChanged()))
                    }
                  >
                    임계치 저장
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
