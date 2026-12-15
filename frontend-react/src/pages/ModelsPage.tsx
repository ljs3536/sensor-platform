/**
 * 진단모델(초음파). 기존 model.html의 2-탭(데이터 확인 · 추론 테스트) + 모델 관리.
 * - 데이터 확인: 수신 패킷 + 자동 추론 결과, 패킷 M·dB 그래프와 추론 이력. 체크한 패킷으로 학습.
 * - 추론 테스트: 고른 모델로 선택 패킷 수동 추론(ai_infer source='manual'), 테스트 이력·삭제.
 * - 모델 관리: 목록·상세(학습 점수)·적용(자동 추론 모델)·이름·임계치·삭제. 학습 진행 표시·취소.
 * 학습·추론·적용은 ADMIN·OPERATOR(할당 MAC), 기본 모델 임계치는 ADMIN만.
 */
import { useEffect, useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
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
import { Empty, ErrorBox, Modal, Pager, useAction, useLoad, usePolling, useToast } from "../components/ui";
import { deviceLabel, fmtTime, num, today } from "../lib/format";
import { isUltra, sensorKind, useDevices } from "../lib/devices";
import { toPoints, type GraphChart } from "../lib/graph";

type Tab = "data" | "infer" | "models";

const STATUS_LABEL: Record<string, string> = { training: "학습 중", ready: "사용 가능", failed: "실패", canceled: "취소됨" };

export default function ModelsPage() {
  const { hasPage } = useAuth();
  const [params, setParams] = useSearchParams();
  const { devices } = useDevices();
  const ultra = devices.filter((d) => isUltra(sensorKind(d)));
  const [mac, setMac] = useState(params.get("mac") || "");
  const allowedTabs: { id: Tab; label: string }[] = [
    ...(hasPage("models.data") ? [{ id: "data" as Tab, label: "데이터 확인" }] : []),
    ...(hasPage("models.infer") ? [{ id: "infer" as Tab, label: "추론 테스트" }] : []),
    ...(hasPage("models.manage") ? [{ id: "models" as Tab, label: "모델 관리" }] : []),
  ];
  const initialTab = allowedTabs.find((t) => t.id === params.get("tab"))?.id || allowedTabs[0]?.id || "data";
  const [tab, setTab] = useState<Tab>(initialTab);
  const status = useLoad((signal) => api.get<ModelStatus>("/api/models/status", { signal }), []);
  const models = useLoad(
    (signal) => (mac ? api.get<{ items: AiModel[]; activeModelId: number | null }>(`/api/models?mac=${encodeURIComponent(mac)}`, { signal }) : Promise.resolve(null)),
    [mac],
  );
  const [trainIds, setTrainIds] = useState<number[] | null>(null);

  useEffect(() => {
    if (!mac && ultra.length) setMac(ultra[0].mac);
  }, [ultra, mac]);

  usePolling(
    async () => {
      const s = await api.get<ModelStatus>("/api/models/status");
      const wasTraining = !!status.data?.job;
      status.setData(s);
      if (wasTraining && !s.job) models.reload();
    },
    status.data?.job ? 2000 : 15000,
  );

  const change = (next: { mac?: string; tab?: Tab }) => {
    const m = next.mac ?? mac;
    const t = next.tab ?? tab;
    if (next.mac !== undefined) setMac(next.mac);
    if (next.tab !== undefined) setTab(next.tab);
    setParams({ mac: m, tab: t });
  };

  const ai = status.data?.aiServer;
  const job = status.data?.job;

  return (
    <div className="page">
      <div className="underline-tabbar">
        <div className="underline-tabs">
          {allowedTabs.map((t) => (
            <button key={t.id} type="button" className={tab === t.id ? "active" : ""} onClick={() => change({ tab: t.id })}>
              {t.label}
            </button>
          ))}
        </div>
        <select value={mac} style={{ marginBottom: 5, minWidth: 200 }} onChange={(e) => change({ mac: e.target.value })}>
          {!ultra.length && <option value="">볼 수 있는 초음파 센서가 없습니다</option>}
          {ultra.map((d) => (
            <option key={d.mac} value={d.mac}>
              {deviceLabel(d.displayName, d.mac)}
            </option>
          ))}
        </select>
        <span className="grow" />
        {ai && (
          <span className={`chip ${ai.reachable && ai.ok ? "on" : "off"}`} style={{ marginBottom: 7 }}>
            <span className={`dot ${ai.reachable && ai.ok ? "on" : "off"}`} />
            AI 서버 {ai.reachable ? (ai.ok ? "정상" : "준비 안 됨") : "연결 불가"}
          </span>
        )}
        {status.data && (
          <span className="chip" style={{ marginBottom: 7 }}>
            자동 추론 {status.data.autoInferEnabled ? "켜짐" : "꺼짐"}
          </span>
        )}
        {hasPage("settings.models") && (
          <Link className="ghost small" style={{ marginBottom: 5, padding: "5px 10px", borderRadius: 6, border: "1px solid var(--ghost-border)", textDecoration: "none", color: "var(--ghost-text)", fontWeight: 650 }} to="/settings?tab=models">
            설정 › 진단모델
          </Link>
        )}
      </div>
      <ErrorBox error={status.error} />
      {job && <TrainingBanner job={job} onCanceled={() => (status.reload(), models.reload())} />}

      {!mac ? (
        <section className="card">
          <Empty>초음파 센서를 고르세요.</Empty>
        </section>
      ) : tab === "data" ? (
        <DataTab mac={mac} onTrain={(ids) => setTrainIds(ids)} limits={status.data?.limits} />
      ) : tab === "infer" ? (
        <InferTab mac={mac} models={models.data?.items || []} />
      ) : (
        <ModelsTab
          mac={mac}
          models={models.data?.items || []}
          activeModelId={models.data?.activeModelId ?? null}
          onChanged={() => (models.reload(), status.reload())}
        />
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

function TrainingBanner({ job, onCanceled }: { job: AiModel; onCanceled: () => void }) {
  const { canOperate } = useAuth();
  const { busy, run } = useAction();
  return (
    <div className="note row center">
      <b>학습 진행 중</b>
      <span>
        {job.name} · {job.mac} · {job.sampleCount}건 · {fmtTime(job.createdAt)} 시작
        {job.trainEstimate ? ` · 예상 ${Math.round(job.trainEstimate)}초` : ""}
      </span>
      <span className="spacer grow" />
      {canOperate && (
        <button
          type="button"
          className="danger small"
          disabled={busy}
          onClick={() => void run(() => api.post(`/api/models/train/${job.id}/cancel`), "학습을 취소했습니다.").then(onCanceled)}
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
  page: number;
  size: number;
}

function PacketFilterBar({ f, onChange }: { f: PacketFilter; onChange: (f: PacketFilter) => void }) {
  return (
    <div className="row">
      <label className="field">
        <span>시작일</span>
        <input type="date" value={f.start} onChange={(e) => onChange({ ...f, start: e.target.value, page: 1 })} />
      </label>
      <label className="field">
        <span>종료일</span>
        <input type="date" value={f.end} onChange={(e) => onChange({ ...f, end: e.target.value, page: 1 })} />
      </label>
      <label className="field">
        <span>자동 추론</span>
        <select value={f.analyzed} onChange={(e) => onChange({ ...f, analyzed: e.target.value, page: 1 })}>
          <option value="">전체</option>
          <option value="Y">추론됨</option>
          <option value="N">미추론</option>
        </select>
      </label>
      <label className="field">
        <span>판정</span>
        <select value={f.anomaly} onChange={(e) => onChange({ ...f, anomaly: e.target.value, page: 1 })}>
          <option value="">전체</option>
          <option value="Y">이상</option>
          <option value="N">정상</option>
        </select>
      </label>
      <label className="field">
        <span>쪽 크기</span>
        <select value={f.size} onChange={(e) => onChange({ ...f, size: Number(e.target.value), page: 1 })}>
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

function verdict(anomaly: boolean | null | undefined) {
  if (anomaly === null || anomaly === undefined) return <span className="muted">-</span>;
  return anomaly ? <span className="error-text">이상</span> : <span className="ok-text">정상</span>;
}

// ---------------------------------------------------------------- 데이터 확인
function DataTab({ mac, onTrain, limits }: { mac: string; onTrain: (ids: number[]) => void; limits?: { minTrainPackets: number; maxTrainPackets: number } }) {
  const { canOperate } = useAuth();
  const toast = useToast();
  const [f, setF] = useState<PacketFilter>({ start: today(-7), end: today(), analyzed: "", anomaly: "", page: 1, size: 20 });
  const list = useLoad(
    (signal) => api.get<Paged<PacketRow>>(`/api/models/packets${qs({ mac, ...f })}`, { signal }),
    [mac, f.start, f.end, f.analyzed, f.anomaly, f.page, f.size],
  );
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [packetId, setPacketId] = useState<number | null>(null);

  useEffect(() => setSelected(new Set()), [mac]);

  const selectAll = async () => {
    try {
      const res = await api.get<{ total: number; limit: number; ids: [number, string][] }>(`/api/models/packets${qs({ mac, ...f, ids: 1 })}`);
      setSelected(new Set(res.ids.map((r) => r[0])));
      if (res.total > res.limit) toast.info(`조건에 맞는 ${res.total}건 중 최근 ${res.limit}건만 골랐습니다.`);
    } catch (err) {
      toast.error(err);
    }
  };

  const rows = list.data?.rows || [];
  const max = limits?.maxTrainPackets ?? 500;
  const min = limits?.minTrainPackets ?? 5;

  return (
    <div className="model-two-col">
      <section className="card">
        <PacketFilterBar f={f} onChange={setF} />
        <ErrorBox error={list.error} onRetry={list.reload} />
        <div className="row center" style={{ margin: "8px 0" }}>
          <span className="muted small">
            전체 {list.data?.total ?? 0}건 · 선택 {selected.size}건
          </span>
          <span className="spacer grow" />
          <button type="button" className="small ghost" onClick={() => void selectAll()}>
            조건 전체 선택
          </button>
          <button type="button" className="small ghost" disabled={!selected.size} onClick={() => setSelected(new Set())}>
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
                <th />
                <th>수신 시각</th>
                <th className="num">점수</th>
                <th className="num">임계치</th>
                <th>판정</th>
                <th>모델</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.id} className={`click${packetId === r.id ? " sel" : ""}`} onClick={() => setPacketId(r.id)}>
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
                  <td>{fmtTime(r.receivedAt)}</td>
                  <td className="num">{num(r.score, 4)}</td>
                  <td className="num">{num(r.threshold, 4)}</td>
                  <td>{verdict(r.anomaly)}</td>
                  <td className="muted">{r.modelName || "-"}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {!rows.length && <Empty>{list.loading ? "불러오는 중…" : "조건에 맞는 패킷이 없습니다."}</Empty>}
        </div>
        <Pager page={list.data?.page || 1} pages={list.data?.pages || 1} onPage={(p) => setF({ ...f, page: p })} />
      </section>
      <PacketView packetId={packetId} />
    </div>
  );
}

function PacketView({ packetId }: { packetId: number | null }) {
  const detail = useLoad(
    (signal) => (packetId ? api.get<UltrasonicPacketDetail>(`/api/models/packets/${packetId}`, { signal }) : Promise.resolve(null)),
    [packetId],
  );
  const [charts, setCharts] = useState<Record<string, GraphChart | null>>({});
  const register = (name: string) => (c: GraphChart | null) => setCharts((cur) => (cur[name] === c ? cur : { ...cur, [name]: c }));
  const d = detail.data;
  if (!packetId) {
    return (
      <section className="card">
        <Empty>패킷을 누르면 FFT 크기 M과 추정 dB SPL, 추론 이력을 보입니다.</Empty>
      </section>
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
          <GraphCard title="FFT 크기 M (센서 원본)" series={[{ label: "M", points: toPoints(d.freqKhz, d.magnitude) }]} xLabel="주파수 (kHz)" yLabel="M" height={240} onChart={register("M")} />
          <GraphCard
            title="추정 dB SPL"
            series={[{ label: "dB", points: toPoints(d.freqKhz, d.dbSpl), color: "#d62728" }]}
            xLabel="주파수 (kHz)"
            yLabel={d.dbLabel}
            height={240}
            onChart={register("dB")}
            footer={d.dbFormula}
          />
          <AxisBar charts={charts} />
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
        </>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 학습
function TrainModal({ mac, ids, onClose, onStarted }: { mac: string; ids: number[]; onClose: () => void; onStarted: () => void }) {
  const [name, setName] = useState("");
  const [p, setP] = useState({ epochs: "20", lr: "0.00005", support: "5", query: "8", filters: "20" });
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
                    params: { epochs: Number(p.epochs), lr: Number(p.lr), support: Number(p.support), query: Number(p.query), filters: Number(p.filters) },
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
        {mac} · 정상 데이터 {ids.length}건으로 학습합니다. 학습은 서버 전체에서 한 번에 1개만 진행됩니다.
      </div>
      <label className="field">
        <span>모델 이름 (1~60자)</span>
        <input autoFocus maxLength={60} value={name} onChange={(e) => setName(e.target.value)} />
      </label>
      <details>
        <summary>학습 설정</summary>
        <div className="form-grid" style={{ marginTop: 8 }}>
          {(
            [
              ["epochs", "Epochs (1~1000)"],
              ["lr", "학습률 (0~1)"],
              ["support", "Support (1~100)"],
              ["query", "Query (1~100)"],
              ["filters", "Filters (1~256)"],
            ] as const
          ).map(([k, label]) => (
            <label key={k} className="field">
              <span>{label}</span>
              <input value={p[k]} onChange={(e) => setP({ ...p, [k]: e.target.value })} />
            </label>
          ))}
        </div>
      </details>
    </Modal>
  );
}

// ---------------------------------------------------------------- 추론 테스트
function InferTab({ mac, models }: { mac: string; models: AiModel[] }) {
  const { canOperate } = useAuth();
  const toast = useToast();
  const ready = models.filter((m) => m.status === "ready");
  const [modelId, setModelId] = useState<number>(0);
  const [f, setF] = useState<PacketFilter>({ start: today(-7), end: today(), analyzed: "", anomaly: "", page: 1, size: 20 });
  const [tick, setTick] = useState(0);
  const list = useLoad(
    (signal) => api.get<Paged<PacketRow>>(`/api/models/packets${qs({ mac, ...f, manualModel: modelId || undefined })}`, { signal }),
    [mac, f.start, f.end, f.analyzed, f.anomaly, f.page, f.size, modelId, tick],
  );
  const history = useLoad(
    (signal) => api.get<Paged<InferHistoryRow>>(`/api/models/history${qs({ mac, source: "manual", size: 50 })}`, { signal }),
    [mac, tick],
  );
  const [selected, setSelected] = useState<Set<number>>(new Set());
  const [progress, setProgress] = useState<{ done: number; total: number } | null>(null);

  useEffect(() => {
    if (!ready.some((m) => m.id === modelId) && ready.length) setModelId(ready[0].id);
  }, [ready, modelId]);
  useEffect(() => setSelected(new Set()), [mac]);

  const runInfer = async () => {
    const ids = [...selected];
    if (!modelId || !ids.length) return;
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
    if (!window.confirm(all ? "이 센서의 수동 테스트 이력을 모두 삭제할까요?" : `${ids?.length}건을 삭제할까요?`)) return;
    try {
      const res = await api.post<{ deleted: number }>("/api/models/history/delete", all ? { mac, all: true } : { ids });
      toast.ok(`${res.deleted}건을 삭제했습니다.`);
      setTick((t) => t + 1);
    } catch (err) {
      toast.error(err);
    }
  };

  const rows = list.data?.rows || [];
  return (
    <div className="model-two-col">
      <section className="card">
        <div className="row" style={{ marginBottom: 8 }}>
          <label className="field grow">
            <span>테스트 모델</span>
            <select value={modelId} onChange={(e) => setModelId(Number(e.target.value))}>
              {!ready.length && <option value={0}>사용 가능한 모델이 없습니다</option>}
              {ready.map((m) => (
                <option key={m.id} value={m.id}>
                  {m.name} {m.isDefault ? "(공용)" : ""} · 임계치 {num(m.threshold, 4)}
                </option>
              ))}
            </select>
          </label>
          {canOperate && (
            <button type="button" disabled={!!progress || !modelId || !selected.size} onClick={() => void runInfer()}>
              {progress ? `추론 중 ${progress.done}/${progress.total}` : `선택 ${selected.size}건 추론`}
            </button>
          )}
        </div>
        <PacketFilterBar f={f} onChange={setF} />
        {progress && (
          <div className="progress" style={{ marginTop: 8 }}>
            <i style={{ width: `${(progress.done / progress.total) * 100}%` }} />
          </div>
        )}
        <div className="table-wrap" style={{ maxHeight: 520, marginTop: 8 }}>
          <table className="data">
            <thead>
              <tr>
                <th>
                  <input
                    type="checkbox"
                    checked={!!rows.length && rows.every((r) => selected.has(r.id))}
                    onChange={(e) => {
                      const next = new Set(selected);
                      rows.forEach((r) => (e.target.checked ? next.add(r.id) : next.delete(r.id)));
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
                <tr key={r.id} className={selected.has(r.id) ? "sel" : ""}>
                  <td>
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
                  <td>{fmtTime(r.receivedAt)}</td>
                  <td className="num">{num(r.tScore, 4)}</td>
                  <td>{verdict(r.tAnomaly)}</td>
                  <td className="muted">{fmtTime(r.tAt)}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {!rows.length && <Empty>{list.loading ? "불러오는 중…" : "조건에 맞는 패킷이 없습니다."}</Empty>}
        </div>
        <Pager page={list.data?.page || 1} pages={list.data?.pages || 1} onPage={(p) => setF({ ...f, page: p })} />
      </section>
      <section className="card">
        <header className="card-head">
          <h2>테스트 이력</h2>
          <span className="muted small">{history.data?.total ?? 0}건</span>
          {canOperate && (
            <span className="card-actions">
              <button type="button" className="small danger" disabled={!history.data?.total} onClick={() => void removeHistory(true)}>
                모두 삭제
              </button>
            </span>
          )}
        </header>
        <div className="table-wrap" style={{ maxHeight: 640 }}>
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
                    {h.modelDeleted ? <span className="muted small"> (삭제됨)</span> : null}
                  </td>
                  <td className="num">{num(h.score, 4)}</td>
                  <td>{verdict(h.anomaly)}</td>
                  <td className="muted">{h.createdByName || "-"}</td>
                  {canOperate && (
                    <td>
                      <button type="button" className="small ghost" onClick={() => void removeHistory(false, [h.id])}>
                        삭제
                      </button>
                    </td>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
          {!history.data?.rows.length && <Empty>수동 테스트 이력이 없습니다.</Empty>}
        </div>
      </section>
    </div>
  );
}

// ---------------------------------------------------------------- 모델 관리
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
      () => api.put(`/api/devices/${encodeURIComponent(mac)}/active-model`, { autoInferEnabled: true, activeModelId: model.isDefault ? null : model.id }),
      `${mac}의 자동 추론 모델을 '${model.name}'(으)로 바꿨습니다.`,
    ).then(onChanged);

  return (
    <section className="card">
      <header className="card-head">
        <h2>모델 목록</h2>
        <span className="muted small">공용 기본 모델 + 이 센서 전용 모델 · 적용 모델이 실시간 자동 추론에 쓰입니다.</span>
      </header>
      <div className="table-wrap">
        <table className="data">
          <thead>
            <tr>
              <th>이름</th>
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
              const active = m.isActive ?? (activeModelId ? activeModelId === m.id : m.isDefault);
              return (
                <tr key={m.id} className="click" onClick={() => setDetailId(m.id)}>
                  <td>
                    <b>{m.name}</b> {m.isDefault && <span className="chip">공용</span>}
                    {m.error && m.status !== "ready" && <div className="error-text small">{m.error}</div>}
                  </td>
                  <td>{STATUS_LABEL[m.status] || m.status}</td>
                  <td className="num">{m.sampleCount || "-"}</td>
                  <td className="num">{num(m.threshold, 4)}</td>
                  <td>{fmtTime(m.trainedAt)}</td>
                  <td>{active ? <span className="chip on">적용 중</span> : ""}</td>
                  <td onClick={(e) => e.stopPropagation()}>
                    {canOperate && !active && m.status === "ready" && (
                      <button type="button" className="small" disabled={busy} onClick={() => void apply(m)}>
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
          canEdit={canOperate}
          isAdmin={isAdmin}
          onClose={() => setDetailId(null)}
          onChanged={onChanged}
        />
      )}
    </section>
  );
}

function ModelDetailModal({
  id,
  canEdit,
  isAdmin,
  onClose,
  onChanged,
}: {
  id: number;
  canEdit: boolean;
  isAdmin: boolean;
  onClose: () => void;
  onChanged: () => void;
}) {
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
    const out = [{ label: "학습 점수", points: pts, color: "#1f77b4" }];
    if (m.threshold) out.push({ label: "임계치", points: [{ x: 1, y: m.threshold }, { x: pts.length, y: m.threshold }], color: "#d62728" });
    return out;
  }, [m]);

  const canThreshold = canEdit && m && (!m.isDefault || isAdmin) && m.status !== "training";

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
                if (!window.confirm(`모델 '${m.name}'을(를) 삭제할까요? 추론 이력은 남고, 이 모델을 쓰던 센서는 기본 모델로 돌아갑니다.`)) return;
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
            <dd>{m.mac === "*" ? "모든 초음파 센서(공용)" : m.mac}</dd>
            <dt>학습</dt>
            <dd>
              {m.packetCount || m.sampleCount}건 · {m.trainSeconds ? `${m.trainSeconds}초` : "-"} · {fmtTime(m.trainedAt)}
            </dd>
            <dt>설정</dt>
            <dd className="mono">{Object.keys(m.params || {}).length ? JSON.stringify(m.params) : "-"}</dd>
            <dt>점수 범위</dt>
            <dd>
              {num(m.scoreMin, 4)} ~ {num(m.scoreMax, 4)} (평균 {num(m.scoreMean, 4)})
            </dd>
            <dt>추론 통계</dt>
            <dd>
              {m.inferStats.total}건 중 이상 {m.inferStats.anomalies}건 · 마지막 {fmtTime(m.inferStats.lastAt)}
            </dd>
            <dt>적용 센서</dt>
            <dd>{m.appliedDevices.length ? m.appliedDevices.map((d) => d.displayName || d.mac).join(", ") : "없음"}</dd>
          </dl>
          {scores.length > 0 && <GraphCard title="학습 데이터 점수" series={scores} xLabel="샘플" yLabel="이상 점수" height={220} />}
          {canEdit && (
            <div className="row">
              {!m.isDefault && (
                <>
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
                </>
              )}
              {canThreshold && (
                <>
                  <label className="field">
                    <span>임계치 (&gt; 0)</span>
                    <input value={threshold} onChange={(e) => setThreshold(e.target.value)} />
                  </label>
                  <button
                    type="button"
                    className="ghost"
                    disabled={busy || !threshold}
                    onClick={() =>
                      void run(() => api.patch(`/api/models/${m.id}/threshold`, { threshold: Number(threshold) }), "임계치를 저장했습니다.").then(() => (detail.reload(), onChanged()))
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
