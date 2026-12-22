/**
 * 통합 설정 페이지 (`/settings`). 여기서 저장하는 값은 모든 센서에 쓰는 공식 기준이다(데이터 분석 서랍은 화면에만 임시 적용).
 * - 담당 기능: 동적 역할 권한(`settings.*`)에 따른 6개 설정 탭 필터링 및 URL 쿼리(`?tab=`) 동기화.
 *   1) 장치 관리(`DevicesPage`), 2) 평면도 배치(`PlanEditor`, ADMIN), 3) 진동 통계 기준(`StatProfileTab`),
 *   4) 초음파 dB 보정(`UltraDbEditor`), 5) MEMS 보정(`MemsTab`), 6) 내 계정(`AccountTab`).
 * - 옮겨 간 탭: 진단모델 → 진단모델 › 모델 관리, 수집·보관과 CSV 가져오기 → 관리자 › 데이터 관리(예전 주소는 자동 이동).
 * - 주요 연동 API: `/api/auth/password`, `/api/analysis/mems-correction`, `/api/stats/vibration/profiles`, `/api/stats/status`.
 */
import { useEffect, useRef, useState } from "react";
import { Link, Navigate, useSearchParams } from "react-router-dom";
import { api } from "../api/client";
import type { StatProfile, StatsStatus } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import PlanEditor from "../components/PlanEditor";
import UltraDbEditor from "../components/UltraDbEditor";
import { Empty, ErrorBox, useAction, useLoad, usePolling, useToast } from "../components/ui";
import { fmtTime } from "../lib/format";
import DevicesPage from "./DevicesPage";

type Tab = "devices" | "plan" | "stat" | "ultradb" | "mems" | "account";

/** 다른 메뉴로 옮긴 탭의 예전 주소(`/settings?tab=…`) → 새 위치. */
const MOVED_TABS: Record<string, string> = { models: "/models?tab=models", system: "/admin?tab=data", csv: "/admin?tab=data" };

/**
 * 접근 허용된 설정 탭만 필터링해 상단 밑줄 탭 바와 해당 탭 콘텐츠를 렌더링하는 최상위 설정 페이지 컴포넌트.
 */
export default function SettingsPage() {
  const { isAdmin, hasPage } = useAuth();
  const [params, setParams] = useSearchParams();
  // 각 설정 탭의 권한 키(`perm`) 및 ADMIN 전용 여부 정의
  const tabs: { id: Tab; label: string; perm: string; adminOnly?: boolean }[] = [
    { id: "devices", label: "장치 관리", perm: "settings.devices" },
    { id: "plan", label: "평면도 배치", perm: "settings.plan", adminOnly: true },
    { id: "stat", label: "진동 통계 기준", perm: "settings.stat" },
    { id: "ultradb", label: "초음파 dB 보정", perm: "settings.ultradb" },
    { id: "mems", label: "MEMS 보정", perm: "settings.mems" },
    { id: "account", label: "내 계정", perm: "settings.account" },
  ];
  const visibleTabs = tabs.filter((t) => (!t.adminOnly || isAdmin) && hasPage(t.perm));
  const reqTab = params.get("tab") as Tab | null;
  const activeTab: Tab | null =
    visibleTabs.find((t) => t.id === reqTab)?.id ?? (visibleTabs.length ? visibleTabs[0].id : null);

  const moved = MOVED_TABS[params.get("tab") || ""];
  if (moved) return <Navigate to={moved} replace />;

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
      {activeTab === "stat" && <StatProfileTab />}
      {activeTab === "ultradb" && <UltraDbTab />}
      {activeTab === "mems" && <MemsTab />}
      {activeTab === "account" && <AccountTab />}
    </div>
  );
}

/** 통계 재집계 상태. 재집계 중에는 4초마다 다시 읽는다(저장 버튼 잠금용). */
function useStatsStatus() {
  const status = useLoad((signal) => api.get<StatsStatus>("/api/stats/status", { signal }), []);
  usePolling(async () => status.setData(await api.get<StatsStatus>("/api/stats/status")), 4000, !!status.data?.rebuilding);
  return status;
}

// ---------------------------------------------------------------- 내 계정
/** 로그인한 사용자의 계정 정보 조회 및 본인 비밀번호 변경 탭(`POST /api/auth/password`, 타 세션 즉시 만료). */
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

// ---------------------------------------------------------------- 초음파 dB
/** 공용 `UltraDbEditor`를 카드 형태로 감싸 렌더링하는 초음파 dB 환산 보정 설정 탭. */
function UltraDbTab() {
  return (
    <section className="card" style={{ maxWidth: 720 }}>
      <header className="card-head">
        <h2>초음파 추정 dB SPL 환산</h2>
      </header>
      <UltraDbEditor />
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

/**
 * MEMS(ADXL) 1 LSB당 g 스케일 및 3구간 주파수·감도 보정의 공식 값을 조회·저장하는 탭(ADMIN 수정 가능).
 * 저장하면 진동 통계 기준의 새 버전이 만들어지고 진동 통계를 다시 집계한다.
 */
function MemsTab() {
  const { isAdmin } = useAuth();
  const data = useLoad((signal) => api.get<Mems>("/api/analysis/mems-correction", { signal }), []);
  const [corr, setCorr] = useState<Record<string, string | boolean>>({});
  const [g, setG] = useState("");
  const toast = useToast();
  const { busy, run } = useAction();

  const load = (c: Record<string, number | boolean>, gpl: number) => {
    setCorr(Object.fromEntries(Object.entries(c).map(([k, v]) => [k, typeof v === "boolean" ? v : String(v)])));
    setG(String(gpl));
  };
  useEffect(() => {
    if (data.data) load(data.data.correction, data.data.g_per_lsb);
  }, [data.data]);

  const status = useStatsStatus();
  const rebuilding = !!status.data?.rebuilding;

  const save = () => {
    const blank = [["g / LSB", g] as const, ...MEMS_FIELDS.map(([k, label]) => [label, corr[k]] as const)].filter(
      ([, v]) => String(v ?? "").trim() === "" || !Number.isFinite(Number(v)),
    );
    if (blank.length) {
      toast.error(new Error(`숫자를 입력하세요: ${blank.map(([label]) => label).join(", ")}`));
      return;
    }
    if (!window.confirm("모든 MEMS 센서에 적용되고 진동 통계를 다시 계산합니다. 저장할까요?")) return;
    void run(async () => {
      const correction = Object.fromEntries(Object.entries(corr).map(([k, v]) => [k, typeof v === "boolean" ? v : Number(v)]));
      await api.put("/api/analysis/mems-correction", { correction, gPerLsb: Number(g) });
      data.reload();
      status.reload();
    }, "MEMS 보정을 저장했습니다. 진동 통계를 다시 계산합니다.");
  };

  return (
    <section className="card" style={{ maxWidth: 820 }}>
      <header className="card-head">
        <h2>MEMS(ADXL) 보정 · 스케일</h2>
        {rebuilding && <span className="chip">재집계 중</span>}
      </header>
      <ErrorBox error={data.error} onRetry={data.reload} />
      {data.data && (
        <>
          <p className="hint">데이터 분석, 수신 모니터, 진동 통계, 새로 만드는 진동 AI 모델에 함께 쓰는 공식 값입니다. 저장하면 진동 통계 기준의 새 버전이 만들어지고 통계를 다시 계산합니다.</p>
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
              <button type="button" disabled={busy || rebuilding} title={rebuilding ? "통계를 다시 계산하는 중입니다. 끝난 뒤 저장하세요." : ""} onClick={save}>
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
/** 통계 기준 설정 항목(경로 · 이름 · 종류). 레거시 stat-profile 화면의 전 항목. */
type ProfField = { path: string; label: string; kind: "bool" | "num" | "window" | "segment"; group: string };
const PROFILE_FIELDS: ProfField[] = [
  { group: "필터", path: "filters.hpf.on", label: "HPF", kind: "bool" },
  { group: "필터", path: "filters.hpf.hz", label: "HPF (Hz)", kind: "num" },
  { group: "필터", path: "filters.hpf.order", label: "HPF 차수", kind: "num" },
  { group: "필터", path: "filters.lpf.on", label: "LPF", kind: "bool" },
  { group: "필터", path: "filters.lpf.hz", label: "LPF (Hz)", kind: "num" },
  { group: "필터", path: "filters.lpf.order", label: "LPF 차수", kind: "num" },
  { group: "필터", path: "filters.notch.on", label: "Notch", kind: "bool" },
  { group: "필터", path: "filters.notch.hz", label: "Notch 중심 (Hz)", kind: "num" },
  { group: "필터", path: "filters.notch.width", label: "Notch 폭 (Hz)", kind: "num" },
  { group: "창 · PSD", path: "window.name", label: "Window", kind: "window" },
  { group: "창 · PSD", path: "window.beta", label: "Kaiser β", kind: "num" },
  { group: "창 · PSD", path: "psd.segment", label: "PSD 세그먼트", kind: "segment" },
  { group: "창 · PSD", path: "psd.overlap", label: "겹침 (%)", kind: "num" },
  { group: "창 · PSD", path: "psd.target", label: "PSD 목표 구간 수", kind: "num" },
  { group: "MEMS(ADXL)", path: "g_per_lsb", label: "g / LSB", kind: "num" },
  { group: "MEMS(ADXL)", path: "correction.frequency_enabled", label: "주파수 보정", kind: "bool" },
  { group: "MEMS(ADXL)", path: "correction.sensitivity_enabled", label: "감도 보정", kind: "bool" },
  ...MEMS_FIELDS.map(([k, label]): ProfField => ({ group: "MEMS(ADXL)", path: `correction.${k}`, label, kind: "num" })),
  { group: "PIEZO", path: "piezo.vmax", label: "Vmax (V)", kind: "num" },
  { group: "PIEZO", path: "piezo.amax", label: "Amax (count)", kind: "num" },
  { group: "PIEZO", path: "piezo.sensitivity", label: "감도 (mV/g)", kind: "num" },
];
const MEMS_GROUP = "MEMS(ADXL)";
const PROFILE_GROUPS = [...new Set(PROFILE_FIELDS.map((f) => f.group))];

type Flat = Record<string, string | boolean>;

/** 중첩 객체에서 점(`.`) 구분 경로의 값을 안전하게 읽는다. */
function getPath(obj: unknown, path: string): unknown {
  return path.split(".").reduce<unknown>((o, k) => (o && typeof o === "object" ? (o as Record<string, unknown>)[k] : undefined), obj);
}

/** 중첩 객체의 점(`.`) 구분 경로에 값을 기록한다(중간 객체가 없으면 자동 생성). */
function setPath(obj: Record<string, unknown>, path: string, value: unknown) {
  const keys = path.split(".");
  let cur = obj;
  for (const k of keys.slice(0, -1)) {
    if (!cur[k] || typeof cur[k] !== "object") cur[k] = {};
    cur = cur[k] as Record<string, unknown>;
  }
  cur[keys[keys.length - 1]] = value;
}

/** 서버의 중첩 진동 통계 프로파일 JSON을 폼 바인딩용 평면 키-값 맵(`Flat`)으로 변환한다. */
function toFlat(s: Record<string, unknown>): Flat {
  const out: Flat = {};
  for (const f of PROFILE_FIELDS) {
    const v = getPath(s, f.path);
    out[f.path] = f.kind === "bool" ? !!v : v === undefined || v === null ? "" : String(v);
  }
  return out;
}

/** 원래 설정 위에 폼 값을 덮는다(폼에 없는 키는 그대로 유지). 숫자 칸이 비었거나 숫자가 아니면 오류 목록에. */
function fromFlat(base: Record<string, unknown>, flat: Flat): { settings: Record<string, unknown>; bad: string[] } {
  const settings = JSON.parse(JSON.stringify(base || {})) as Record<string, unknown>;
  const bad: string[] = [];
  for (const f of PROFILE_FIELDS) {
    const v = flat[f.path];
    if (f.kind === "bool") setPath(settings, f.path, !!v);
    else if (f.kind === "num") {
      const s = String(v ?? "").trim();
      if (s === "") continue;
      const n = Number(s);
      if (!Number.isFinite(n)) bad.push(f.label);
      else setPath(settings, f.path, n);
    } else if (String(v ?? "") !== "") setPath(settings, f.path, String(v));
  }
  return { settings, bad };
}

/** 임의의 JSON 객체를 지정 파일명으로 브라우저 다운로드시킨다(통계 기준 내보내기용). */
function downloadJson(name: string, value: unknown) {
  const blob = new Blob([JSON.stringify(value, null, 2)], { type: "application/json" });
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

/**
 * 매시간 진동 통계 계산 기준 프로파일 편집·버전 이력·JSON 가져오기/내보내기·과거 버전 재활성화 탭.
 * 새 버전 저장 또는 재활성화 시 전체 진동 통계가 백그라운드 재집계되며, 재집계 중에는 4초 간격으로 상태를 폴링한다.
 */
function StatProfileTab() {
  const { isAdmin } = useAuth();
  const toast = useToast();
  const profiles = useLoad((signal) => api.get<{ active: number; latest: number; items: StatProfile[] }>("/api/stats/vibration/profiles", { signal }), []);
  const defaults = useLoad((signal) => api.get<{ options: { windows: string[]; psdSegments: string[] } }>("/api/analysis/defaults", { signal }), []);
  const status = useStatsStatus();
  const active = profiles.data?.items.find((p) => p.active) || null;
  const [flat, setFlat] = useState<Flat | null>(null);
  const [base, setBase] = useState<Record<string, unknown> | null>(null);
  const [note, setNote] = useState("");
  const [source, setSource] = useState("");
  const fileRef = useRef<HTMLInputElement>(null);
  const { busy, run } = useAction();

  /** 폼에 설정을 채운다. MEMS 값은 여기서 바꾸지 않으므로 항상 지금 공식 값을 유지한다(버전 전체를 되돌리려면 재활성화). */
  const loadFrom = (raw: Record<string, unknown>, from: string) => {
    const s = { ...raw };
    for (const k of ["g_per_lsb", "correction"]) if (active && active.settings[k] !== undefined) s[k] = active.settings[k];
    setBase(s);
    setFlat(toFlat(s));
    setSource(from);
  };
  // 활성 버전이 바뀌면(저장·재활성화) 폼도 그 버전으로 다시 채운다.
  useEffect(() => {
    if (active) loadFrom(active.settings, "");
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [active?.id]);

  const post = (settings: Record<string, unknown>, memo: string, msg: string) =>
    run(async () => {
      await api.post("/api/stats/vibration/profiles", { settings, note: memo.trim() });
      setNote("");
      profiles.reload();
      status.reload();
    }, msg);

  const save = () => {
    if (!flat || !base) return;
    const { settings, bad } = fromFlat(base, flat);
    if (bad.length) {
      toast.error(new Error(`숫자가 아닌 칸이 있습니다: ${bad.join(", ")}`));
      return;
    }
    void post(settings, note || source, "새 통계 기준을 저장하고 활성화했습니다. 진동 통계를 다시 집계합니다.");
  };

  const reactivate = (p: StatProfile) => {
    if (!window.confirm(`버전 #${p.id}의 설정을 새 버전으로 복사해 활성화하고 진동 통계를 다시 집계할까요?`)) return;
    void post(p.settings, `#${p.id} 재활성화${p.note ? ` (${p.note})` : ""}`.slice(0, 200), `버전 #${p.id} 기준으로 되돌렸습니다. 진동 통계를 다시 집계합니다.`);
  };

  const importJson = async (file: File) => {
    try {
      const parsed = JSON.parse(await file.text()) as Record<string, unknown>;
      // 내보낸 파일({settings,...}) 또는 설정 자체 모두 받는다
      const s = (parsed && typeof parsed.settings === "object" ? parsed.settings : parsed) as Record<string, unknown>;
      if (!s || typeof s !== "object" || Array.isArray(s)) throw new Error("설정 객체가 아닙니다.");
      loadFrom({ ...(active?.settings || {}), ...s }, `JSON 가져오기: ${file.name}`.slice(0, 200));
      toast.info("JSON을 폼에 불러왔습니다(MEMS 값은 지금 공식 값 유지). 확인 후 '새 버전으로 저장'을 누르세요(서버가 값을 검증합니다).");
    } catch (err) {
      toast.error(new Error(`JSON을 읽지 못했습니다: ${err instanceof Error ? err.message : String(err)}`));
    }
  };

  const windows = defaults.data?.options.windows || ["Blackman", "Hann", "Hamming", "Rectangular", "Kaiser"];
  const segments = defaults.data?.options.psdSegments || ["전체"];
  const disabledOf = (f: ProfField): boolean => {
    if (!isAdmin || !flat || f.group === MEMS_GROUP) return true;
    const [head, key] = f.path.split(".");
    if (head === "filters" && !f.path.endsWith(".on")) return !flat[`filters.${key}.on`];
    if (f.path === "window.beta") return String(flat["window.name"]) !== "Kaiser";
    return false;
  };
  const field = (f: ProfField) => {
    if (!flat) return null;
    const v = flat[f.path];
    if (f.kind === "bool") {
      return (
        <label key={f.path} className="check">
          <input type="checkbox" checked={!!v} disabled={disabledOf(f)} onChange={(e) => setFlat({ ...flat, [f.path]: e.target.checked })} /> {f.label}
        </label>
      );
    }
    const opts = f.kind === "window" ? windows : f.kind === "segment" ? segments : null;
    return (
      <label key={f.path} className="field">
        <span>{f.label}</span>
        {opts ? (
          <select value={String(v)} disabled={disabledOf(f)} onChange={(e) => setFlat({ ...flat, [f.path]: e.target.value })}>
            {!opts.includes(String(v)) && String(v) !== "" && <option>{String(v)}</option>}
            {opts.map((o) => (
              <option key={o}>{o}</option>
            ))}
          </select>
        ) : (
          <input value={String(v)} inputMode="decimal" disabled={disabledOf(f)} onChange={(e) => setFlat({ ...flat, [f.path]: e.target.value })} />
        )}
      </label>
    );
  };

  return (
    <div className="split" style={{ gridTemplateColumns: "minmax(0, 1fr) 420px" }}>
      <section className="card">
        <header className="card-head">
          <h2>매시간 진동 통계 계산 기준</h2>
          {status.data?.rebuilding && <span className="chip">재집계 중</span>}
          <span className="grow" />
          {active && (
            <button type="button" className="ghost small" onClick={() => downloadJson(`stat_profile_${active.id}.json`, { id: active.id, note: active.note, settings: active.settings })}>
              JSON 내보내기
            </button>
          )}
          {isAdmin && (
            <>
              <button type="button" className="ghost small" onClick={() => fileRef.current?.click()}>
                JSON 가져오기
              </button>
              <input
                ref={fileRef}
                type="file"
                accept="application/json,.json"
                hidden
                onChange={(e) => {
                  const f = e.target.files?.[0];
                  e.target.value = "";
                  if (f) void importJson(f);
                }}
              />
            </>
          )}
        </header>
        <ErrorBox error={profiles.error} onRetry={profiles.reload} />
        {active && <div className="note">현재 버전 #{active.id}: {active.summary}</div>}
        {source && <div className="note warn">{source} — 아직 저장되지 않았습니다.</div>}
        {flat && (
          <>
            {PROFILE_GROUPS.map((g) => (
              <fieldset key={g} className="profile-group">
                <legend>{g}</legend>
                {g === MEMS_GROUP && (
                  <p className="hint">
                    MEMS 값은 <Link to="/settings?tab=mems">MEMS 보정 탭</Link>에서 바꿉니다. 여기서는 지금 공식 값을 보여 줍니다.
                  </p>
                )}
                <div className="form-grid">{PROFILE_FIELDS.filter((f) => f.group === g).map(field)}</div>
              </fieldset>
            ))}
            {isAdmin && (
              <div className="row" style={{ marginTop: 8 }}>
                <input className="grow" maxLength={200} placeholder="변경 메모(선택)" value={note} onChange={(e) => setNote(e.target.value)} />
                <button type="button" className="ghost" onClick={() => active && loadFrom(active.settings, "")}>
                  되돌리기
                </button>
                <button type="button" disabled={busy || !!status.data?.rebuilding} onClick={save}>
                  새 버전으로 저장
                </button>
              </div>
            )}
            <p className="hint">
              저장하면 새 버전을 만들고 바로 활성화한 뒤 전체 진동 통계를 다시 집계합니다. 재집계가 끝날 때까지 대시보드에 빈 구간이 보일 수 있습니다. Kaiser β는 Window가 Kaiser일 때만, 필터 값은 그 필터를 켰을 때만 쓰입니다.
            </p>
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
                <span className="grow" />
                <button type="button" className="ghost small" onClick={() => downloadJson(`stat_profile_${p.id}.json`, { id: p.id, note: p.note, settings: p.settings })}>
                  JSON
                </button>
                {isAdmin && !p.active && (
                  <>
                    <button type="button" className="ghost small" onClick={() => loadFrom(p.settings, `버전 #${p.id} 불러옴`)}>
                      폼에 불러오기
                    </button>
                    <button type="button" className="small" disabled={busy || !!status.data?.rebuilding} onClick={() => reactivate(p)}>
                      재활성화
                    </button>
                  </>
                )}
              </div>
              <span className="small">{p.summary}</span>
              {p.note && <span className="muted small">메모: {p.note}</span>}
              <details className="fold">
                <summary>설정 JSON</summary>
                <pre>{JSON.stringify(p.settings, null, 2)}</pre>
              </details>
            </div>
          ))}
          {!profiles.data?.items.length && <Empty>이력이 없습니다.</Empty>}
        </div>
      </section>
    </div>
  );
}
