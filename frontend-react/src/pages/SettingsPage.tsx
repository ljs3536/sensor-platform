/**
 * 설정. 계산 설정 값의 검증은 compute-ai 한 곳에서 한다(Spring이 /internal/compute/validate로 넘김).
 * - 내 계정(비밀번호 변경: 다른 세션 즉시 종료)
 * - 수집·보관(ADMIN): 원본 패킷 보관 기간, 실시간 자동 추론 전체 켜기/끄기
 * - 초음파 dB 보정(ADMIN 저장 → ingestor 리로드 + 초음파 통계 재집계)
 * - MEMS 보정(ADMIN)
 * - 진동 통계 기준(ADMIN: 새 버전 저장·즉시 활성화 → 재집계)
 * - CSV 가져오기(ADMIN)
 */
import { useEffect, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { api } from "../api/client";
import type { AiModel, CsvStatus, ModelStatus, StatProfile, StatsStatus } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import PlanEditor from "../components/PlanEditor";
import { Empty, ErrorBox, useAction, useLoad, usePolling } from "../components/ui";
import { isUltra, sensorKind, useDevices } from "../lib/devices";
import { deviceLabel, fmtTime } from "../lib/format";
import DevicesPage from "./DevicesPage";
import { ModelsTab } from "./ModelsPage";

type Tab = "devices" | "plan" | "models" | "stat" | "ultradb" | "mems" | "system" | "csv" | "account";

export default function SettingsPage() {
  const { isAdmin, hasPage } = useAuth();
  const [params, setParams] = useSearchParams();
  const tabs: { id: Tab; label: string; perm: string; adminOnly?: boolean }[] = [
    { id: "devices", label: "장치 관리", perm: "settings.devices" },
    { id: "plan", label: "평면도 배치", perm: "settings.plan", adminOnly: true },
    { id: "models", label: "진단모델", perm: "settings.models" },
    { id: "stat", label: "진동 통계 기준", perm: "settings.stat" },
    { id: "ultradb", label: "초음파 dB 보정", perm: "settings.ultradb" },
    { id: "mems", label: "MEMS 보정", perm: "settings.mems" },
    { id: "system", label: "수집·보관", perm: "settings.system", adminOnly: true },
    { id: "csv", label: "CSV 가져오기", perm: "settings.csv", adminOnly: true },
    { id: "account", label: "내 계정", perm: "settings.account" },
  ];
  const visibleTabs = tabs.filter((t) => (!t.adminOnly || isAdmin) && hasPage(t.perm));
  const reqTab = params.get("tab") as Tab | null;
  const activeTab: Tab | null =
    visibleTabs.find((t) => t.id === reqTab)?.id ?? (visibleTabs.length ? visibleTabs[0].id : null);

  if (!activeTab) {
    return (
      <div className="page">
        <div className="error-box">접근할 수 있는 설정 탭이 없습니다. 관리자에게 역할 권한을 요청하세요.</div>
      </div>
    );
  }

  return (
    <div className="page">
      <div className="underline-tabbar">
        <div className="underline-tabs">
          {visibleTabs.map((t) => (
            <button key={t.id} type="button" className={activeTab === t.id ? "active" : ""} onClick={() => setParams({ tab: t.id })}>
              {t.label}
            </button>
          ))}
        </div>
      </div>
      {activeTab === "devices" && <DevicesPage />}
      {activeTab === "plan" && isAdmin && <PlanEditor />}
      {activeTab === "models" && <SettingsModelsTab />}
      {activeTab === "stat" && <StatProfileTab />}
      {activeTab === "ultradb" && <UltraDbTab />}
      {activeTab === "mems" && <MemsTab />}
      {activeTab === "system" && isAdmin && <SystemTab />}
      {activeTab === "csv" && isAdmin && <CsvTab />}
      {activeTab === "account" && <AccountTab />}
    </div>
  );
}

function SettingsModelsTab() {
  const { devices } = useDevices();
  const ultra = devices.filter((d) => isUltra(sensorKind(d)));
  const [mac, setMac] = useState("");
  useEffect(() => {
    if (!mac && ultra.length) setMac(ultra[0].mac);
  }, [ultra, mac]);
  const models = useLoad(
    (signal) =>
      mac
        ? api.get<{ items: AiModel[]; activeModelId: number | null }>(`/api/models?mac=${encodeURIComponent(mac)}`, { signal })
        : Promise.resolve(null),
    [mac],
  );
  return (
    <div className="page">
      <section className="card">
        <div className="row center">
          <label className="field">
            <span>초음파 센서 선택</span>
            <select value={mac} onChange={(e) => setMac(e.target.value)} style={{ minWidth: 240 }}>
              {!ultra.length && <option value="">초음파 센서가 없습니다</option>}
              {ultra.map((d) => (
                <option key={d.mac} value={d.mac}>
                  {deviceLabel(d.displayName, d.mac)}
                </option>
              ))}
            </select>
          </label>
        </div>
      </section>
      {mac ? (
        <ModelsTab
          mac={mac}
          models={models.data?.items || []}
          activeModelId={models.data?.activeModelId ?? null}
          onChanged={() => models.reload()}
        />
      ) : (
        <section className="card">
          <Empty>표시할 초음파 센서가 없습니다.</Empty>
        </section>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 내 계정
function AccountTab() {
  const { me } = useAuth();
  const [form, setForm] = useState({ currentPassword: "", newPassword: "", confirm: "" });
  const { busy, run } = useAction();
  const mismatch = !!form.confirm && form.confirm !== form.newPassword;
  return (
    <section className="card" style={{ maxWidth: 520 }}>
      <header className="card-head">
        <h2>비밀번호 변경</h2>
      </header>
      <dl className="kv" style={{ marginBottom: 10 }}>
        <dt>아이디</dt>
        <dd>{me?.username}</dd>
        <dt>소속 그룹</dt>
        <dd>{me?.role === "ADMIN" ? "전체(관리자)" : me?.groups.map((g) => g.name).join(", ") || "없음"}</dd>
      </dl>
      <div className="page">
        <label className="field">
          <span>현재 비밀번호</span>
          <input type="password" autoComplete="current-password" value={form.currentPassword} onChange={(e) => setForm({ ...form, currentPassword: e.target.value })} />
        </label>
        <label className="field">
          <span>새 비밀번호 (8자 이상)</span>
          <input type="password" autoComplete="new-password" value={form.newPassword} onChange={(e) => setForm({ ...form, newPassword: e.target.value })} />
        </label>
        <label className="field">
          <span>새 비밀번호 확인</span>
          <input type="password" autoComplete="new-password" value={form.confirm} onChange={(e) => setForm({ ...form, confirm: e.target.value })} />
        </label>
        {mismatch && <span className="error-text">새 비밀번호가 서로 다릅니다.</span>}
        <div className="row">
          <button
            type="button"
            disabled={busy || !form.currentPassword || form.newPassword.length < 8 || form.newPassword !== form.confirm}
            onClick={() =>
              void run(
                () => api.post("/api/auth/password", { currentPassword: form.currentPassword, newPassword: form.newPassword }),
                "비밀번호를 바꿨습니다. 다른 곳의 로그인은 종료됩니다.",
              ).then((r) => r !== undefined && setForm({ currentPassword: "", newPassword: "", confirm: "" }))
            }
          >
            변경
          </button>
        </div>
      </div>
    </section>
  );
}

// ---------------------------------------------------------------- 수집·보관
function SystemTab() {
  const retention = useLoad((signal) => api.get<{ days: number }>("/api/settings/retention", { signal }), []);
  const status = useLoad((signal) => api.get<ModelStatus>("/api/models/status", { signal }), []);
  const [days, setDays] = useState("");
  const { busy, run } = useAction();
  useEffect(() => {
    if (retention.data) setDays(String(retention.data.days));
  }, [retention.data]);
  return (
    <div className="grid two">
      <section className="card">
        <header className="card-head">
          <h2>원본 패킷 보관 기간</h2>
        </header>
        <ErrorBox error={retention.error} onRetry={retention.reload} />
        <p className="hint">기간이 지난 원본 packet은 매일 새벽 배치로 지웁니다. 통계·추론 이력은 남습니다. 0이면 지우지 않습니다.</p>
        <div className="row">
          <label className="field">
            <span>일수 (0 = 영구)</span>
            <input type="number" min={0} value={days} onChange={(e) => setDays(e.target.value)} />
          </label>
          <button
            type="button"
            disabled={busy || days === "" || Number(days) < 0}
            onClick={() => void run(() => api.put("/api/settings/retention", { days: Number(days) }), "보관 기간을 저장했습니다.").then(retention.reload)}
          >
            저장
          </button>
        </div>
      </section>
      <section className="card">
        <header className="card-head">
          <h2>실시간 자동 추론 (전체)</h2>
        </header>
        <p className="hint">끄면 모든 초음파 센서의 자동 추론을 멈춥니다. 센서별 설정은 장치 화면에서 바꿉니다.</p>
        {status.data && (
          <label className="check">
            <input
              type="checkbox"
              checked={status.data.autoInferEnabled}
              disabled={busy}
              onChange={(e) =>
                void run(() => api.put("/api/models/auto-infer", { enabled: e.target.checked }), e.target.checked ? "자동 추론을 켰습니다." : "자동 추론을 껐습니다.").then(status.reload)
              }
            />
            자동 추론 사용
          </label>
        )}
      </section>
    </div>
  );
}

// ---------------------------------------------------------------- 초음파 dB
interface UltraDb {
  config: { offset_db: number; corrections: [number, number][] };
  factory: { offset_db: number; corrections: [number, number][] };
  formula: string;
  unit: string;
  computeAvailable?: boolean;
}

function UltraDbTab() {
  const { isAdmin } = useAuth();
  const data = useLoad((signal) => api.get<UltraDb>("/api/analysis/ultrasonic-db", { signal }), []);
  const [offset, setOffset] = useState("");
  const [rows, setRows] = useState<[string, string][]>([]);
  const { busy, run } = useAction();

  const load = (cfg: UltraDb["config"]) => {
    setOffset(String(cfg.offset_db));
    setRows(cfg.corrections.map(([k, d]) => [String(k), String(d)]));
  };
  useEffect(() => {
    if (data.data) load(data.data.config);
  }, [data.data]);

  const save = () =>
    run(async () => {
      const body = { offset_db: Number(offset), corrections: rows.filter(([k]) => k.trim()).map(([k, d]) => [Number(k), Number(d || 0)]) };
      await api.put("/api/analysis/ultrasonic-db", body);
      data.reload();
    }, "dB 보정을 저장했습니다. 수신 화면과 초음파 통계에 반영합니다(재집계).");

  return (
    <section className="card" style={{ maxWidth: 720 }}>
      <header className="card-head">
        <h2>초음파 추정 dB SPL 환산</h2>
      </header>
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
          <div className="table-wrap" style={{ marginTop: 8, maxWidth: 420 }}>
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
          {isAdmin && (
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
          )}
          <p className="hint">주파수 사이 보정값은 직선 보간합니다. 저장하면 ingestor가 바로 다시 읽고, 초음파 통계를 다시 집계합니다.</p>
        </>
      )}
    </section>
  );
}

// ---------------------------------------------------------------- MEMS
interface Mems {
  correction: Record<string, number | boolean>;
  g_per_lsb: number;
  factoryCorrection: Record<string, number | boolean>;
  factoryGPerLsb: number;
  computeAvailable?: boolean;
}

const MEMS_FIELDS: [string, string][] = [
  ["frequency_divisor", "주파수 나눗수"],
  ["low_hz", "저역 경계 (Hz)"],
  ["high_hz", "고역 경계 (Hz)"],
  ["low_sensitivity", "저역 감도"],
  ["mid_intercept", "중역 절편"],
  ["mid_slope", "중역 기울기"],
  ["high_sensitivity", "고역 감도"],
];

function MemsTab() {
  const { isAdmin } = useAuth();
  const data = useLoad((signal) => api.get<Mems>("/api/analysis/mems-correction", { signal }), []);
  const [corr, setCorr] = useState<Record<string, string | boolean>>({});
  const [g, setG] = useState("");
  const { busy, run } = useAction();

  const load = (c: Record<string, number | boolean>, gpl: number) => {
    setCorr(Object.fromEntries(Object.entries(c).map(([k, v]) => [k, typeof v === "boolean" ? v : String(v)])));
    setG(String(gpl));
  };
  useEffect(() => {
    if (data.data) load(data.data.correction, data.data.g_per_lsb);
  }, [data.data]);

  const save = () =>
    run(async () => {
      const correction = Object.fromEntries(Object.entries(corr).map(([k, v]) => [k, typeof v === "boolean" ? v : Number(v)]));
      await api.put("/api/analysis/mems-correction", { correction, gPerLsb: Number(g) });
      data.reload();
    }, "MEMS 보정을 저장했습니다.");

  return (
    <section className="card" style={{ maxWidth: 820 }}>
      <header className="card-head">
        <h2>MEMS(ADXL) 보정 · 스케일</h2>
      </header>
      <ErrorBox error={data.error} onRetry={data.reload} />
      {data.data && (
        <>
          <p className="hint">분석 화면의 기본값입니다. 진동 통계는 통계 기준 버전에 저장된 값을 씁니다.</p>
          <div className="row">
            <label className="check">
              <input type="checkbox" checked={!!corr.frequency_enabled} disabled={!isAdmin} onChange={(e) => setCorr({ ...corr, frequency_enabled: e.target.checked })} />
              주파수 보정
            </label>
            <label className="check">
              <input type="checkbox" checked={!!corr.sensitivity_enabled} disabled={!isAdmin} onChange={(e) => setCorr({ ...corr, sensitivity_enabled: e.target.checked })} />
              감도 보정
            </label>
          </div>
          <div className="form-grid" style={{ marginTop: 8 }}>
            <label className="field">
              <span>g / LSB (0 초과 10 이하)</span>
              <input value={g} disabled={!isAdmin} onChange={(e) => setG(e.target.value)} />
            </label>
            {MEMS_FIELDS.map(([k, label]) => (
              <label key={k} className="field">
                <span>{label}</span>
                <input value={String(corr[k] ?? "")} disabled={!isAdmin} onChange={(e) => setCorr({ ...corr, [k]: e.target.value })} />
              </label>
            ))}
          </div>
          {isAdmin && (
            <div className="row" style={{ marginTop: 8 }}>
              <button type="button" className="ghost" onClick={() => load(data.data!.factoryCorrection, data.data!.factoryGPerLsb)}>
                공장 기본값 불러오기
              </button>
              <span className="spacer grow" />
              <button type="button" disabled={busy} onClick={() => void save()}>
                저장
              </button>
            </div>
          )}
        </>
      )}
    </section>
  );
}

// ---------------------------------------------------------------- 진동 통계 기준
interface ProfileForm {
  hpfOn: boolean;
  hpfHz: string;
  lpfOn: boolean;
  lpfHz: string;
  notchOn: boolean;
  notchHz: string;
  notchWidth: string;
  window: string;
  segment: string;
  overlap: string;
  gPerLsb: string;
  note: string;
}

function toForm(s: Record<string, unknown>): ProfileForm {
  const f = (s.filters || {}) as Record<string, Record<string, unknown>>;
  const w = (s.window || {}) as Record<string, unknown>;
  const p = (s.psd || {}) as Record<string, unknown>;
  return {
    hpfOn: !!f.hpf?.on,
    hpfHz: String(f.hpf?.hz ?? 10),
    lpfOn: !!f.lpf?.on,
    lpfHz: String(f.lpf?.hz ?? 1000),
    notchOn: !!f.notch?.on,
    notchHz: String(f.notch?.hz ?? 975),
    notchWidth: String(f.notch?.width ?? 20),
    window: String(w.name ?? "Blackman"),
    segment: String(p.segment ?? "전체"),
    overlap: String(p.overlap ?? 50),
    gPerLsb: String(s.g_per_lsb ?? 0.00390625),
    note: "",
  };
}

function StatProfileTab() {
  const { isAdmin } = useAuth();
  const profiles = useLoad((signal) => api.get<{ active: number; latest: number; items: StatProfile[] }>("/api/stats/vibration/profiles", { signal }), []);
  const defaults = useLoad((signal) => api.get<{ options: { windows: string[]; psdSegments: string[] } }>("/api/analysis/defaults", { signal }), []);
  const status = useLoad((signal) => api.get<StatsStatus>("/api/stats/status", { signal }), []);
  const active = profiles.data?.items.find((p) => p.active) || null;
  const [form, setForm] = useState<ProfileForm | null>(null);
  const { busy, run } = useAction();

  useEffect(() => {
    if (active && !form) setForm(toForm(active.settings));
  }, [active, form]);
  usePolling(async () => status.setData(await api.get<StatsStatus>("/api/stats/status")), 4000, !!status.data?.rebuilding);

  const save = () =>
    run(async () => {
      if (!form || !active) return;
      const base = JSON.parse(JSON.stringify(active.settings)) as Record<string, unknown>;
      base.filters = {
        hpf: { ...((base.filters as Record<string, object>)?.hpf || {}), on: form.hpfOn, hz: Number(form.hpfHz) },
        lpf: { ...((base.filters as Record<string, object>)?.lpf || {}), on: form.lpfOn, hz: Number(form.lpfHz) },
        notch: { ...((base.filters as Record<string, object>)?.notch || {}), on: form.notchOn, hz: Number(form.notchHz), width: Number(form.notchWidth) },
      };
      base.window = { ...((base.window as object) || {}), name: form.window };
      base.psd = { ...((base.psd as object) || {}), segment: form.segment, overlap: Number(form.overlap) };
      base.g_per_lsb = Number(form.gPerLsb);
      await api.post("/api/stats/vibration/profiles", { settings: base, note: form.note.trim() });
      setForm(null);
      profiles.reload();
      status.reload();
    }, "새 통계 기준을 저장하고 활성화했습니다. 진동 통계를 다시 집계합니다.");

  const windows = defaults.data?.options.windows || ["Blackman", "Hann", "Hamming", "Rectangular"];
  const segments = defaults.data?.options.psdSegments || ["전체"];
  const set = (k: keyof ProfileForm) => (e: { target: { value: string } }) => form && setForm({ ...form, [k]: e.target.value });

  return (
    <div className="split" style={{ gridTemplateColumns: "minmax(0, 1fr) 420px" }}>
      <section className="card">
        <header className="card-head">
          <h2>매시간 진동 통계 계산 기준</h2>
          {status.data?.rebuilding && <span className="chip">재집계 중</span>}
        </header>
        <ErrorBox error={profiles.error} onRetry={profiles.reload} />
        {active && <div className="note">현재 버전 #{active.id}: {active.summary}</div>}
        {form && (
          <>
            <div className="form-grid" style={{ marginTop: 8 }}>
              <label className="check">
                <input type="checkbox" checked={form.hpfOn} disabled={!isAdmin} onChange={(e) => setForm({ ...form, hpfOn: e.target.checked })} /> HPF
              </label>
              <label className="field">
                <span>HPF (Hz)</span>
                <input value={form.hpfHz} disabled={!isAdmin || !form.hpfOn} onChange={set("hpfHz")} />
              </label>
              <label className="check">
                <input type="checkbox" checked={form.lpfOn} disabled={!isAdmin} onChange={(e) => setForm({ ...form, lpfOn: e.target.checked })} /> LPF
              </label>
              <label className="field">
                <span>LPF (Hz)</span>
                <input value={form.lpfHz} disabled={!isAdmin || !form.lpfOn} onChange={set("lpfHz")} />
              </label>
              <label className="check">
                <input type="checkbox" checked={form.notchOn} disabled={!isAdmin} onChange={(e) => setForm({ ...form, notchOn: e.target.checked })} /> Notch
              </label>
              <label className="field">
                <span>Notch 중심 (Hz)</span>
                <input value={form.notchHz} disabled={!isAdmin || !form.notchOn} onChange={set("notchHz")} />
              </label>
              <label className="field">
                <span>Notch 폭 (Hz)</span>
                <input value={form.notchWidth} disabled={!isAdmin || !form.notchOn} onChange={set("notchWidth")} />
              </label>
              <label className="field">
                <span>Window</span>
                <select value={form.window} disabled={!isAdmin} onChange={set("window")}>
                  {windows.map((w) => (
                    <option key={w}>{w}</option>
                  ))}
                </select>
              </label>
              <label className="field">
                <span>PSD 세그먼트</span>
                <select value={form.segment} disabled={!isAdmin} onChange={set("segment")}>
                  {segments.map((s) => (
                    <option key={s}>{s}</option>
                  ))}
                </select>
              </label>
              <label className="field">
                <span>겹침 (%)</span>
                <input value={form.overlap} disabled={!isAdmin} onChange={set("overlap")} />
              </label>
              <label className="field">
                <span>g / LSB</span>
                <input value={form.gPerLsb} disabled={!isAdmin} onChange={set("gPerLsb")} />
              </label>
            </div>
            {isAdmin && (
              <div className="row" style={{ marginTop: 8 }}>
                <input className="grow" maxLength={200} placeholder="변경 메모(선택)" value={form.note} onChange={set("note")} />
                <button type="button" className="ghost" onClick={() => active && setForm(toForm(active.settings))}>
                  되돌리기
                </button>
                <button type="button" disabled={busy || !!status.data?.rebuilding} onClick={() => void save()}>
                  새 버전으로 저장
                </button>
              </div>
            )}
            <p className="hint">저장하면 새 버전을 만들고 바로 활성화한 뒤 전체 진동 통계를 다시 집계합니다. 재집계가 끝날 때까지 대시보드에 빈 구간이 보일 수 있습니다.</p>
          </>
        )}
      </section>
      <section className="card">
        <header className="card-head">
          <h2>버전 이력</h2>
        </header>
        <div className="page">
          {(profiles.data?.items || []).map((p) => (
            <div key={p.id} className={`profile-item${p.active ? " active" : ""}`}>
              <div className="row center">
                <b>#{p.id}</b>
                {p.active && <span className="chip on">활성</span>}
                <span className="muted small">{fmtTime(p.createdAt)}</span>
              </div>
              <span className="small">{p.summary}</span>
              {p.note && <span className="muted small">메모: {p.note}</span>}
            </div>
          ))}
          {!profiles.data?.items.length && <Empty>이력이 없습니다.</Empty>}
        </div>
      </section>
    </div>
  );
}

// ---------------------------------------------------------------- CSV
function CsvTab() {
  const status = useLoad((signal) => api.get<CsvStatus>("/api/import/csv/status", { signal }), []);
  const { busy, run } = useAction();
  usePolling(async () => status.setData(await api.get<CsvStatus>("/api/import/csv/status")), 2000, !!status.data?.running);
  const s = status.data;
  return (
    <section className="card" style={{ maxWidth: 720 }}>
      <header className="card-head">
        <h2>누적 CSV 가져오기</h2>
      </header>
      <ErrorBox error={status.error} onRetry={status.reload} />
      <p className="hint">ingestor의 CSV 폴더에 쌓인 수신 기록을 DB로 가져옵니다(source=csv). 이미 있는 패킷은 중복으로 건너뜁니다.</p>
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
