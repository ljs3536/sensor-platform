/**
 * 센서 데이터 분석 스튜디오 페이지 (`/analysis`, 기존 web_db `studio.html` + `partials/drawer.html` 이식).
 * - 담당 기능: PIEZO · MEMS(ADXL) · 초음파 과거 저장 패킷/세트 조회(최근 N개 또는 기간),
 *   좌측 접이식/고정/오버레이 설정 서랍(`VibSettingsFields`) 및 패킷 목록(`ListPane`),
 *   RAW·FFT/PSD 및 초음파 M·추정 dB SPL(최대 20개 겹쳐 그리기) 인터랙티브 차트,
 *   속도 RMS 시간 이력 및 CSV·ZIP 내보내기 모달(`HistoryModal`), 설정 서랍은 공식 기준에서 시작하고 바꾼 값은 저장하지 않는다.
 * - 주요 연동 API: `GET /api/analysis/defaults`, `GET /api/analysis/sets`, `POST /api/analysis/vibration`,
 *   `POST /api/analysis/ultrasonic`, `POST /api/analysis/vibration/history`, `POST /api/analysis/vibration/export`.
 * - 주요 하위 컴포넌트: `GraphCard`, `AxisBar`, `VibSettingsFields`, `VibResultInfo`, `SettingsPane`, `ListPane`, `HistoryModal`.
 */
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { Link, useSearchParams } from "react-router-dom";
import { api, qs } from "../api/client";
import type {
  AdxlSet,
  ExportResult,
  PacketBrief,
  SetsResponse,
  UltrasonicItem,
  VelocityHistory,
  VibrationResult,
} from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { AxisBar, GraphCard } from "../components/Graph";
import { PacketExclusionToggle } from "../components/StatExclusion";
import {
  Empty,
  ErrorBox,
  Help,
  Modal,
  useAction,
  useLoad,
  useToast,
} from "../components/ui";
import {
  BASE_OPTS,
  buildOptions,
  calibrationChanged,
  corrFrom,
  optsFromDefaults,
  resetCalibration,
  VibResultInfo,
  VibSettingsFields,
  vibFftSeries,
  vibRawSeries,
  type AnalysisDefaults,
  type VibOpts,
} from "../components/VibOptions";
import { UltraDbFields, ultraDbConfig } from "../components/UltraDbEditor";
import { deviceLabel, fmtTime, today } from "../lib/format";
import { isUltra, sensorKind, useDevices } from "../lib/devices";
import {
  SERIES_COLORS,
  toPoints,
  xText,
  yText,
  type GraphChart,
  type SeriesSpec,
} from "../lib/graph";

type Kind = "PIEZO" | "ADXL" | "ULTRASONIC";
type DrawerTab = "settings" | "list";
type Defaults = AnalysisDefaults;
/** 초음파 임시 dB 보정 입력값(문자열 폼). */
type DbForm = { offset: string; rows: [string, string][] };
const dbFormOf = (d: Defaults | null): DbForm => ({
  offset: String(d?.ultrasonicDb?.config.offset_db ?? ""),
  rows: (d?.ultrasonicDb?.config.corrections || []).map(
    ([k, v]): [string, string] => [String(k), String(v)],
  ),
});

const MAX_OVERLAY = 20;
const MAX_GROUPS = 500;
const DRAWER_KEY = "analysis-drawer";
const KIND_LABEL: Record<Kind, string> = {
  PIEZO: "PIEZO",
  ADXL: "MEMS",
  ULTRASONIC: "초음파",
};

/** FFT 평균 · PSD 누적 범위(레거시 avg_window): 지금 패킷부터 목록 아래쪽으로, 끝이면 위쪽으로 채운다. */
function avgSlice<T>(
  items: T[],
  index: number,
  o: VibOpts,
): { groups: T[]; at: number } {
  if (!o.avg || !items.length)
    return { groups: items.slice(index, index + 1), at: 0 };
  const amount = Math.min(
    MAX_GROUPS,
    o.avgCount === "전체"
      ? items.length
      : Math.max(1, Number(o.avgCount) || 16),
  );
  const forward = Math.min(amount, items.length - index);
  const start = Math.max(0, index - (amount - forward));
  return { groups: items.slice(start, index + forward), at: index - start };
}

/** Base64로 인코딩된 바이너리 응답(예: 분석 ZIP 파일)을 브라우저 파일 다운로드로 트리거한다. */
function downloadBase64(name: string, b64: string, type = "application/zip") {
  const bin = atob(b64);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i += 1) bytes[i] = bin.charCodeAt(i);
  const url = URL.createObjectURL(new Blob([bytes], { type }));
  const a = document.createElement("a");
  a.href = url;
  a.download = name;
  document.body.appendChild(a);
  a.click();
  a.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 2000);
}

// ---------------------------------------------------------------- 서랍 상태(고정·접기·메뉴)
/** 좌측 설정 서랍의 표시 모드(고정/오버레이 메뉴), 접힘 및 열림 상태. */
interface DrawerState {
  mode: "pin" | "menu";
  collapsed: boolean;
  open: boolean;
}

/** `localStorage('analysis-drawer')`에서 마지막 서랍 배치 모드를 복원한다. */
function loadDrawer(): DrawerState {
  try {
    const raw = JSON.parse(
      localStorage.getItem(DRAWER_KEY) || "null",
    ) as Partial<DrawerState> | null;
    if (raw && (raw.mode === "pin" || raw.mode === "menu"))
      return {
        mode: raw.mode,
        collapsed: !!raw.collapsed,
        open: raw.mode === "pin",
      };
  } catch {
    /* 저장소를 못 쓰면 기본 */
  }
  return { mode: "pin", collapsed: false, open: true };
}

/** 좌측 설정 서랍의 고정/메뉴 전환·접기/펴기 상태와 localStorage 영속화를 관리하는 훅. */
function useDrawer() {
  const [st, setSt] = useState<DrawerState>(loadDrawer);
  useEffect(() => {
    try {
      localStorage.setItem(
        DRAWER_KEY,
        JSON.stringify({ mode: st.mode, collapsed: st.collapsed }),
      );
    } catch {
      /* 기억만 못 할 뿐 */
    }
  }, [st.mode, st.collapsed]);
  return {
    ...st,
    /** 위 ☰ 버튼: 고정이면 접기/펴기, 메뉴면 열기/닫기. */
    toggle: () =>
      setSt((s) =>
        s.mode === "pin"
          ? { ...s, collapsed: !s.collapsed }
          : { ...s, open: !s.open },
      ),
    pin: () => setSt({ mode: "pin", collapsed: false, open: true }),
    menu: () => setSt({ mode: "menu", collapsed: false, open: true }),
    close: () =>
      setSt((s) =>
        s.mode === "pin" ? { ...s, collapsed: true } : { ...s, open: false },
      ),
    expand: () => setSt((s) => ({ ...s, collapsed: false, open: true })),
  };
}

const Icon = {
  menu: <path d="M4 7h16M4 12h16M4 17h16" />,
  pin: (
    <>
      <circle cx="12" cy="7" r="3" />
      <path d="M12 10v11" />
    </>
  ),
  close: <path d="M6 6l12 12M18 6L6 18" />,
  drawer: <path d="M4 6h16M4 12h10M4 18h16" />,
  expand: <path d="M9 6l6 6-6 6" />,
};

function IconBtn({
  icon,
  title,
  active,
  onClick,
}: {
  icon: ReactNode;
  title: string;
  active?: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      className={`icon-btn${active ? " active" : ""}`}
      title={title}
      aria-label={title}
      aria-pressed={active}
      onClick={onClick}
    >
      <svg
        viewBox="0 0 24 24"
        aria-hidden="true"
        fill="none"
        stroke="currentColor"
        strokeWidth={2}
        strokeLinecap="round"
      >
        {icon}
      </svg>
    </button>
  );
}

/** 그래프 두 개가 화면 높이에 맞게(기존 layout-pin: 화면을 채움). */
function useChartHeight() {
  const calc = () => Math.max(240, Math.floor((window.innerHeight - 360) / 2));
  const [h, setH] = useState(calc);
  useEffect(() => {
    const on = () => setH(calc());
    window.addEventListener("resize", on);
    return () => window.removeEventListener("resize", on);
  }, []);
  return h;
}

// ---------------------------------------------------------------- 페이지
interface Query {
  mac: string;
  mode: "recent" | "range";
  limit: string;
  start: string;
  end: string;
}
/** 한 번에 여는 최대 개수(서버 상한과 같음). 기간 조회는 개수를 묻지 않고 이 값까지 연다. */
const MAX_OPEN = 500;

type Item = {
  key: string;
  ids: number[];
  at: string;
  text: string;
  sub: string;
  partial?: boolean;
  setKey?: string;
};

/**
 * 데이터 분석 스튜디오 메인 페이지 컴포넌트.
 * URL 쿼리(`?mac=&kind=`) 진입을 지원하며, 서랍 설정 변경 시 0.35초 디바운스로 현재 패킷을 자동 재계산한다.
 */
export default function AnalysisPage() {
  const [params, setParams] = useSearchParams();
  const { devices } = useDevices();
  const drawer = useDrawer();
  const chartH = useChartHeight();
  const defaults = useLoad(
    (signal) => api.get<Defaults>("/api/analysis/defaults", { signal }),
    [],
  );

  const urlMac = params.get("mac") || "";
  const urlKind = (params.get("kind") || "").toUpperCase();
  const [kind, setKind] = useState<Kind>(
    urlKind === "ULTRASONIC" || params.get("tab") === "ultrasonic"
      ? "ULTRASONIC"
      : urlKind === "ADXL"
        ? "ADXL"
        : "PIEZO",
  );
  const [query, setQuery] = useState<Query>({
    mac: "",
    mode: "recent",
    limit: "50",
    start: `${today(-7)}T00:00`,
    end: `${today()}T23:59`,
  });
  const [tick, setTick] = useState(0);
  const [drawerTab, setDrawerTab] = useState<DrawerTab>("settings");
  const [index, setIndex] = useState(0);
  const [goText, setGoText] = useState("1");
  const [opts, setOpts] = useState<VibOpts>(BASE_OPTS);
  const [result, setResult] = useState<VibrationResult | null>(null);
  const [ultra, setUltra] = useState<UltrasonicItem[]>([]);
  const [checked, setChecked] = useState<Set<number>>(new Set());
  const [charts, setCharts] = useState<Record<string, GraphChart | null>>({});
  const [history, setHistory] = useState(false);
  const { busy, run } = useAction();
  const { isAdmin } = useAuth();

  const kindOf = useCallback(
    (d: {
      lastSensor?: string | null;
      kindView?: Record<string, boolean> | null;
    }): Kind | "" => {
      const k = sensorKind(d);
      if (isUltra(k)) return "ULTRASONIC";
      if (k.startsWith("PIEZO")) return "PIEZO";
      if (k.startsWith("ADXL") || k.startsWith("MEMS")) return "ADXL";
      return "";
    },
    [],
  );
  const macs = useMemo(
    () => devices.filter((d) => kindOf(d) === kind),
    [devices, kind, kindOf],
  );

  // 주소의 mac으로 들어오면 그 센서 종류로 맞춘다(센서 현황·장치 화면의 '분석' 링크).
  useEffect(() => {
    if (!urlMac) return;
    const d = devices.find((x) => x.mac === urlMac);
    const k = d ? kindOf(d) : "";
    if (k) {
      setKind(k);
      setQuery((q) => ({ ...q, mac: urlMac }));
      setTick((t) => t + 1);
    }
  }, [urlMac, devices, kindOf]);

  // 종류를 바꾸면 선택을 비운다. 센서가 1대뿐이어도 자동 조회하지 않고 사용자가 고를 때 조회한다
  // (주소의 mac으로 들어온 경우는 위에서 이미 그 센서를 골라 둔다).
  useEffect(() => {
    setQuery((q) =>
      macs.some((d) => d.mac === q.mac) ? q : { ...q, mac: "" },
    );
  }, [macs]);

  // 서버 기본값으로 서랍 값 채우기(종류가 바뀔 때마다)
  useEffect(() => {
    setOpts(
      optsFromDefaults(defaults.data, kind === "PIEZO" ? "PIEZO" : "ADXL"),
    );
  }, [defaults.data, kind]);

  // 초음파 dB 임시 보정: 공식 기준에서 시작하고, 다를 때만 계산 요청에 실어 보낸다(저장 안 함).
  const [db, setDb] = useState<DbForm>({ offset: "", rows: [] });
  useEffect(() => setDb(dbFormOf(defaults.data)), [defaults.data]);
  const dbConfig = ultraDbConfig(db.offset, db.rows);
  const official = defaults.data?.ultrasonicDb?.config;
  const dbKey = dbConfig ? JSON.stringify(dbConfig) : "";
  const dbChanged =
    !!official &&
    !!dbKey &&
    dbKey !==
      JSON.stringify({
        offset_db: official.offset_db,
        corrections: official.corrections,
      });
  const tempDb = useRef<typeof dbConfig>(null);
  tempDb.current = dbChanged ? dbConfig : null;
  /** 지금 화면에 그린 초음파 패킷(겹쳐 그리기 포함). */
  const shownIds = useRef<number[]>([]);

  const sets = useLoad(
    (signal) =>
      query.mac
        ? api
            .get<SetsResponse>(
              `/api/analysis/sets${qs({
                mac: query.mac,
                sensorType: kind,
                start: query.mode === "range" ? query.start : undefined,
                end: query.mode === "range" ? query.end : undefined,
                limit:
                  query.mode === "range"
                    ? MAX_OPEN
                    : Math.max(
                        1,
                        Math.min(MAX_OPEN, Number(query.limit) || 50),
                      ),
              })}`,
              { signal },
            )
            // 조회 칸을 바꿔도 상태 문구는 지금 열려 있는 목록의 조건을 보여 준다.
            // kind는 이 목록을 어느 센서 종류로 열었는지 표시한다(종류를 바꾼 직후 이전 목록을 쓰지 않게).
            .then((res) => ({ ...res, asked: query, kind }))
        : Promise.resolve(null),
    [query.mac, kind, tick],
  );

  const items: Item[] = useMemo(() => {
    const d = sets.data;
    // 새 목록이 오기 전까지 남아 있는 이전 종류·센서의 목록은 쓰지 않는다.
    if (!d || d.kind !== kind || d.asked.mac !== query.mac) return [];
    if (d.sets)
      return d.sets.map((s: AdxlSet) => ({
        key: s.setKey + s.receivedAt,
        ids: s.packetIds,
        at: s.receivedAt,
        text: s.complete ? "XYZ" : `${s.packetCount}축`,
        sub: s.sampleCount ? `N=${s.sampleCount}` : "",
        partial: !s.complete,
        setKey: s.setKey,
      }));
    return (d.packets || []).map((p: PacketBrief) => ({
      key: String(p.id),
      ids: [p.id],
      at: p.receivedAt,
      text: kind === "ULTRASONIC" ? `tick ${p.tick || "-"}` : p.axis || "-",
      sub:
        kind === "ULTRASONIC"
          ? `#${p.id}`
          : p.sampleCount
            ? `N=${p.sampleCount}`
            : "",
    }));
  }, [sets.data, kind, query.mac]);

  /** 계산 요청 순번. 종류·목록이 바뀌면 올려서 늦게 도착한 이전 계산 결과를 버린다. */
  const computeSeq = useRef(0);

  // 새로 조회하면 첫 패킷(최신)부터
  useEffect(() => {
    computeSeq.current++;
    setIndex(0);
    setGoText("1");
    setResult(null);
    setUltra([]);
    setChecked(new Set());
  }, [sets.data]);

  const current = items[index] || null;
  const optsRef = useRef(opts);
  optsRef.current = opts;
  const posRef = useRef({ items, index });
  posRef.current = { items, index };
  const vibKind = kind === "PIEZO" ? "PIEZO" : "ADXL";

  // 선택된 패킷/세트 ID 목록을 센서 종류에 맞는 백엔드 계산 API로 전송해 차트 데이터를 갱신한다.
  const compute = useCallback(
    (ids: number[]) =>
      run(async () => {
        const seq = ++computeSeq.current;
        if (kind === "ULTRASONIC") {
          if (ids.length > MAX_OVERLAY)
            throw new Error(`겹쳐 그리기는 최대 ${MAX_OVERLAY}개입니다.`);
          const temp = tempDb.current;
          const res = await api.post<{ items: UltrasonicItem[] }>(
            "/api/analysis/ultrasonic",
            { packetIds: ids, ...(temp ? { config: temp } : {}) },
          );
          if (seq !== computeSeq.current) return;
          shownIds.current = ids;
          setUltra(res.items);
        } else {
          const o = optsRef.current;
          const options = buildOptions(defaults.data, vibKind, o);
          // FFT 평균 · PSD 누적: 평균 범위의 세트 묶음과 그 안의 지금 위치를 같이 보낸다.
          const { items: all, index: at } = posRef.current;
          const slice = all.length
            ? avgSlice(all, at, o)
            : { groups: [{ ids }], at: 0 };
          const res = await api.post<VibrationResult>(
            "/api/analysis/vibration",
            {
              packetIds: ids,
              groups: slice.groups.map((g) => g.ids),
              index: slice.at,
              options,
            },
          );
          if (seq !== computeSeq.current) return;
          setResult(res);
        }
      }),
    [run, kind, vibKind, defaults.data],
  );
  const computeRef = useRef(compute);
  computeRef.current = compute;

  // 패킷을 옮기면 바로 계산
  useEffect(() => {
    if (current) void compute(current.ids);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [current?.key]);

  // 서랍 설정을 바꾸면 0.35초 뒤 지금 패킷을 다시 계산(기존: 바꾸는 즉시 다시 그림)
  const firstOpts = useRef(true);
  useEffect(() => {
    if (firstOpts.current) {
      firstOpts.current = false;
      return;
    }
    if (!current || kind === "ULTRASONIC") return;
    // 0.35초 뒤의 최신 목록·종류로 계산한다(그 사이 종류를 바꿨으면 이전 패킷을 그리지 않는다).
    const t = window.setTimeout(() => {
      const { items: all, index: at } = posRef.current;
      const cur = all[at];
      if (cur) void computeRef.current(cur.ids);
    }, 350);
    return () => window.clearTimeout(t);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [opts]);

  // 초음파 dB 임시 보정을 바꾸면 지금 그린 패킷(겹쳐 그린 것 포함)을 다시 계산한다.
  useEffect(() => {
    if (kind !== "ULTRASONIC" || !dbKey || !ultra.length) return;
    const t = window.setTimeout(() => void compute(shownIds.current), 350);
    return () => window.clearTimeout(t);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [dbKey]);

  const changed =
    kind === "ULTRASONIC"
      ? dbChanged
      : calibrationChanged(opts, defaults.data, vibKind);
  const resetCal = () =>
    kind === "ULTRASONIC"
      ? setDb(dbFormOf(defaults.data))
      : setOpts(resetCalibration(opts, defaults.data, vibKind));

  // 패킷 목록 인덱스를 범위 내로 이동하고 번호 이동 입력 칸을 동기화한다.
  const move = useCallback(
    (to: number) => {
      if (!items.length) return;
      const next = Math.max(0, Math.min(items.length - 1, to));
      setIndex(next);
      setGoText(String(next + 1));
    },
    [items.length],
  );

  // PageUp/PageDown: 이전·다음 패킷(방향키는 그래프 고정 커서 이동이 쓴다)
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === "INPUT" || tag === "SELECT" || tag === "TEXTAREA") return;
      if (e.key === "PageUp") {
        e.preventDefault();
        move(index - 1);
      } else if (e.key === "PageDown") {
        e.preventDefault();
        move(index + 1);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [index, move]);

  const pickKind = (k: Kind) => {
    computeSeq.current++;
    setKind(k);
    setResult(null);
    setUltra([]);
    const p = new URLSearchParams(params);
    p.delete("mac");
    p.delete("tab");
    p.set("kind", k);
    setParams(p, { replace: true });
  };

  const register = (name: string) => (c: GraphChart | null) =>
    setCharts((cur) => (cur[name] === c ? cur : { ...cur, [name]: c }));

  // ---- 그래프 시리즈
  const rawSeries: SeriesSpec[] = useMemo(() => vibRawSeries(result), [result]);
  const fftSeries: SeriesSpec[] = useMemo(() => vibFftSeries(result), [result]);
  const ultraLabel = (it: UltrasonicItem) =>
    fmtTime(it.receivedAt).slice(5) +
    (ultra.length > 1 ? ` #${it.packetId}` : "");
  const magSeries: SeriesSpec[] = ultra.map((it, i) => ({
    label: ultraLabel(it),
    points: toPoints(it.freqKhz, it.magnitude),
    color: SERIES_COLORS[i % SERIES_COLORS.length],
  }));
  const dbSeries: SeriesSpec[] = ultra.map((it, i) => ({
    label: ultraLabel(it),
    points: toPoints(it.freqKhz, it.dbSpl),
    color: SERIES_COLORS[i % SERIES_COLORS.length],
  }));

  const unit = kind === "ADXL" ? "세트" : "개";
  const rangeText = (q: Query) =>
    `${q.start.replace("T", " ")} ~ ${q.end.replace("T", " ")}`;
  const asked = sets.data?.asked;
  // 기간 조회는 시작·끝이 모두 있고 순서가 맞아야 한다.
  const rangeError =
    query.mode !== "range"
      ? ""
      : !query.start || !query.end
        ? "기간의 시작과 끝을 입력하세요."
        : query.start > query.end
          ? "시작이 끝보다 늦습니다."
          : "";
  const statusText = !query.mac
    ? "MAC을 고르고 조회하세요."
    : rangeError
      ? rangeError
      : sets.loading
        ? "불러오는 중…"
        : asked
          ? `${items.length}${unit} 열림 · ${asked.mode === "recent" ? `최근 ${asked.limit}${unit}까지` : rangeText(asked)}${
              asked.mode === "range" && items.length >= MAX_OPEN
                ? ` (최신 ${MAX_OPEN}${unit}까지만 열립니다. 기간을 좁혀 주세요)`
                : ""
            } · 1번이 최신`
          : "";

  const stageClass =
    drawer.mode === "pin"
      ? `studio pinned${drawer.collapsed ? " collapsed" : ""}`
      : "studio";

  return (
    <div className={stageClass}>
      {/* ---------------- 설정 서랍 ---------------- */}
      <aside
        className={`studio-settings${drawer.open ? "" : " hidden-drawer"}`}
      >
        <div className="drawer-tools">
          {drawer.collapsed ? (
            <IconBtn
              icon={Icon.expand}
              title="서랍 펴기"
              onClick={drawer.expand}
            />
          ) : (
            <>
              <IconBtn
                icon={Icon.menu}
                title="메뉴로 두기(그래프 위에 띄움)"
                active={drawer.mode === "menu"}
                onClick={drawer.menu}
              />
              <IconBtn
                icon={Icon.pin}
                title="왼쪽에 고정"
                active={drawer.mode === "pin"}
                onClick={drawer.pin}
              />
              <span className="grow" />
              <IconBtn
                icon={Icon.close}
                title={drawer.mode === "pin" ? "접기" : "닫기"}
                onClick={drawer.close}
              />
            </>
          )}
        </div>
        {!drawer.collapsed && (
          <>
            <div className="drawer-tabs">
              <button
                type="button"
                className={drawerTab === "settings" ? "active" : ""}
                onClick={() => setDrawerTab("settings")}
              >
                설정
              </button>
              <button
                type="button"
                className={drawerTab === "list" ? "active" : ""}
                onClick={() => setDrawerTab("list")}
              >
                목록 {items.length ? `(${items.length})` : ""}
              </button>
            </div>
            {drawerTab === "settings" ? (
              <SettingsPane
                kind={kind}
                opts={opts}
                setOpts={setOpts}
                defaults={defaults.data}
                onReset={() =>
                  setOpts(optsFromDefaults(defaults.data, vibKind))
                }
                windowFactor={result?.window_factor}
                busy={busy}
                canHistory={!!items.length}
                onHistory={() => setHistory(true)}
                isAdmin={isAdmin}
                changed={changed}
                onResetCalibration={resetCal}
                db={db}
                setDb={setDb}
                onFactory={() =>
                  setOpts({
                    ...opts,
                    corr: corrFrom(defaults.data?.mems?.factoryCorrection),
                    gPerLsb: String(
                      defaults.data?.mems?.factoryGPerLsb ?? opts.gPerLsb,
                    ),
                  })
                }
              />
            ) : (
              <ListPane
                kind={kind}
                items={items}
                index={index}
                onPick={move}
                checked={checked}
                setChecked={setChecked}
                busy={busy}
                onOverlay={() => void compute([...checked])}
              />
            )}
          </>
        )}
      </aside>

      {history && kind !== "ULTRASONIC" && (
        <HistoryModal
          kind={vibKind}
          items={items}
          index={index}
          options={buildOptions(defaults.data, vibKind, opts)}
          onClose={() => setHistory(false)}
          onGo={(i) => move(i)}
        />
      )}

      {/* ---------------- 그래프 무대 ---------------- */}
      <section className="studio-stage">
        <div className="stage-bar">
          <IconBtn
            icon={Icon.drawer}
            title={
              drawer.mode === "pin"
                ? drawer.collapsed
                  ? "설정 서랍 펴기"
                  : "설정 서랍 접기"
                : drawer.open
                  ? "설정 서랍 닫기"
                  : "설정 서랍 열기"
            }
            active={drawer.mode === "pin" ? !drawer.collapsed : drawer.open}
            onClick={drawer.toggle}
          />
          <div className="segmented">
            {(["PIEZO", "ADXL", "ULTRASONIC"] as Kind[]).map((k) => (
              <button
                key={k}
                type="button"
                className={kind === k ? "active" : ""}
                onClick={() => pickKind(k)}
              >
                {KIND_LABEL[k]}
              </button>
            ))}
          </div>
          <label className="field">
            <span>MAC</span>
            <select
              value={query.mac}
              onChange={(e) => setQuery({ ...query, mac: e.target.value })}
            >
              <option value="">
                {macs.length
                  ? "센서를 고르세요"
                  : `${KIND_LABEL[kind]} 센서 없음`}
              </option>
              {macs.map((d) => (
                <option key={d.mac} value={d.mac}>
                  {deviceLabel(d.displayName, d.mac)}
                </option>
              ))}
            </select>
          </label>
          <label className="field">
            <span>조회</span>
            <select
              value={query.mode}
              onChange={(e) =>
                setQuery({ ...query, mode: e.target.value as Query["mode"] })
              }
            >
              <option value="recent">최근</option>
              <option value="range">기간</option>
            </select>
          </label>
          {query.mode === "recent" ? (
            <label className="field">
              <span>개수</span>
              <input
                className="w-num"
                value={query.limit}
                inputMode="numeric"
                onChange={(e) => setQuery({ ...query, limit: e.target.value })}
              />
            </label>
          ) : (
            <>
              <label className="field">
                <span>시작</span>
                <input
                  type="datetime-local"
                  value={query.start}
                  onChange={(e) =>
                    setQuery({ ...query, start: e.target.value })
                  }
                />
              </label>
              <label className="field">
                <span>끝</span>
                <input
                  type="datetime-local"
                  value={query.end}
                  onChange={(e) => setQuery({ ...query, end: e.target.value })}
                />
              </label>
            </>
          )}
          <button
            type="button"
            disabled={!query.mac || !!rangeError}
            onClick={() => setTick((t) => t + 1)}
          >
            조회
          </button>
          <span className="muted small">{statusText}</span>
          {changed && (
            <span
              className="chip off"
              title="서랍에서 바꾼 보정값은 저장되지 않습니다."
            >
              임시 보정값으로 보는 중
              <button type="button" className="ghost small" onClick={resetCal}>
                기준값으로 되돌리기
              </button>
            </span>
          )}
        </div>

        <div className="nav-row">
          <div className="packet-bar">
            <button
              type="button"
              className="ghost"
              disabled={!items.length || index <= 0 || busy}
              onClick={() => move(index - 1)}
              title="PageUp"
            >
              ◀ 이전 패킷
            </button>
            <strong className="packet-label">
              {items.length ? index + 1 : "-"} / {items.length || "-"}
            </strong>
            <button
              type="button"
              className="ghost"
              disabled={!items.length || index >= items.length - 1 || busy}
              onClick={() => move(index + 1)}
              title="PageDown"
            >
              다음 패킷 ▶
            </button>
            <label className="inline">
              번호
              <input
                className="w-num"
                value={goText}
                inputMode="numeric"
                onChange={(e) => setGoText(e.target.value)}
                onKeyDown={(e) => e.key === "Enter" && move(Number(goText) - 1)}
              />
            </label>
            <button
              type="button"
              className="ghost"
              disabled={!items.length}
              onClick={() => move(Number(goText) - 1)}
            >
              번호 이동
            </button>
            {current && (
              <span className="muted small">
                {fmtTime(current.at)} · {current.text}
                {current.sub ? ` · ${current.sub}` : ""}
                {current.partial ? " · 일부 축만 수신" : ""}
                {busy ? " · 계산 중…" : ""}
              </span>
            )}
            {current && query.mac && current.ids.length > 0 && (
              <PacketExclusionToggle
                key={current.key}
                packetId={current.ids[0]}
                mac={query.mac}
                setKey={current.setKey || null}
              />
            )}
          </div>
        </div>
        <AxisBar charts={charts} />

        <ErrorBox
          error={sets.error || defaults.error}
          onRetry={sets.error ? sets.reload : defaults.reload}
        />

        {kind !== "ULTRASONIC" ? (
          result ? (
            <>
              <VibResultInfo result={result} />
              <div className="studio-charts">
                <GraphCard
                  title="RAW"
                  series={rawSeries}
                  xLabel={xText(result.x_label)}
                  yLabel={yText(result.y_label)}
                  height={chartH}
                  onChart={register("RAW")}
                />
                <GraphCard
                  title={result.psd?.on ? "PSD (Welch)" : "FFT"}
                  series={fftSeries}
                  xLabel={xText(result.fft_x_label)}
                  yLabel={yText(result.fft_label)}
                  logX={opts.logX}
                  logY={opts.logY}
                  height={chartH}
                  onChart={register(result.psd?.on ? "PSD" : "FFT")}
                />
              </div>
            </>
          ) : (
            <div className="stage-empty">
              <Empty>
                {busy
                  ? "계산 중…"
                  : query.mac
                    ? "조회하면 가장 최근 패킷부터 RAW·FFT를 그립니다."
                    : "위에서 MAC을 고르고 조회하세요."}
              </Empty>
            </div>
          )
        ) : ultra.length ? (
          <>
            <div className="packet-info">
              {ultra.length === 1 ? (
                <span className="info-line">{ultra[0].info}</span>
              ) : (
                <span className="info-chip">{ultra.length}개 겹쳐 그림</span>
              )}
            </div>
            <div className="studio-charts">
              <GraphCard
                title="FFT 크기 M (센서 원본)"
                series={magSeries}
                xLabel="주파수 (kHz)"
                yLabel="M"
                height={chartH}
                onChart={register("M")}
              />
              <GraphCard
                title="추정 dB SPL"
                series={dbSeries}
                xLabel="주파수 (kHz)"
                yLabel={ultra[0].dbLabel}
                height={chartH}
                onChart={register("dB")}
                footer={ultra[0].dbFormula}
              />
            </div>
          </>
        ) : (
          <div className="stage-empty">
            <Empty>
              {busy
                ? "계산 중…"
                : query.mac
                  ? "조회하면 가장 최근 패킷부터 그립니다. 여러 개를 겹쳐 보려면 서랍 '목록'에서 체크하세요."
                  : "위에서 MAC을 고르고 조회하세요."}
            </Empty>
          </div>
        )}
      </section>
    </div>
  );
}

// ---------------------------------------------------------------- 서랍: 설정
/** 서랍 '설정' 탭 본문: 초음파는 안내 문구만, 진동(PIEZO/MEMS)은 `VibSettingsFields`와 이력/한계 도구를 렌더링한다. */
function SettingsPane({
  kind,
  opts,
  setOpts,
  defaults,
  onReset,
  windowFactor,
  busy,
  canHistory,
  onHistory,
  isAdmin,
  changed,
  onResetCalibration,
  db,
  setDb,
  onFactory,
}: {
  kind: Kind;
  opts: VibOpts;
  setOpts: (o: VibOpts) => void;
  defaults: Defaults | null;
  onReset: () => void;
  windowFactor?: string;
  busy: boolean;
  canHistory: boolean;
  onHistory: () => void;
  isAdmin: boolean;
  /** 보정값이 공식 기준과 다름(임시 값으로 보는 중) */
  changed: boolean;
  onResetCalibration: () => void;
  /** 초음파 임시 dB 보정 입력값 */
  db: DbForm;
  setDb: (v: DbForm) => void;
  onFactory: () => void;
}) {
  // 서랍 값은 저장하지 않는다. 공식 기준은 설정에서만 바꾼다.
  const calibrationNote = (
    <>
      {changed && (
        <div
          className="note warn row center"
          style={{ justifyContent: "space-between" }}
        >
          <b>임시 보정값으로 보는 중</b>
          <button
            type="button"
            className="ghost small"
            onClick={onResetCalibration}
          >
            기준값으로 되돌리기
          </button>
        </div>
      )}
      {isAdmin && (
        <div className="link-row">
          <span className="hint">공식 기준 바꾸기</span>
          {kind === "ULTRASONIC" ? (
            <Link className="nav-btn" to="/settings?tab=ultradb">
              초음파 dB 보정
            </Link>
          ) : (
            <>
              <Link
                className="nav-btn"
                to={
                  kind === "PIEZO" ? "/settings?tab=stat" : "/settings?tab=mems"
                }
              >
                {kind === "PIEZO" ? "진동 통계 기준" : "MEMS 보정"}
              </Link>
              <Link className="nav-btn" to="/settings?tab=devices">
                SRSS 한계 (장치 관리)
              </Link>
            </>
          )}
        </div>
      )}
    </>
  );
  if (kind === "ULTRASONIC") {
    return (
      <div className="drawer-page">
        <h3>
          초음파 설정
          <Help>
            <p>변경 값은 화면에 반영되고 저장하지 않습니다.</p>
          </Help>
        </h3>
        {calibrationNote}
        <fieldset>
          <legend>추정 dB 보정</legend>
          <UltraDbFields
            offset={db.offset}
            rows={db.rows}
            onChange={(offset, rows) => setDb({ offset, rows })}
          />
          <div className="row" style={{ marginTop: 8 }}>
            <button
              type="button"
              className="ghost small"
              onClick={() => setDb({ ...db, rows: [...db.rows, ["", "0"]] })}
            >
              점 추가
            </button>
          </div>
          <p className="field-note">
            주파수 사이 보정값은 직선 보간합니다.
            {ultraDbConfig(db.offset, db.rows)
              ? ""
              : " 숫자가 아닌 칸이 있어 그래프에 적용하지 않았습니다."}
          </p>
        </fieldset>
      </div>
    );
  }
  const piezo = kind === "PIEZO";
  return (
    <div className="drawer-page">
      <div className="row center" style={{ justifyContent: "space-between" }}>
        <h3>
          {piezo ? "PIEZO 설정" : "MEMS 설정"}
          <Help>
            <p>변경 값은 화면에 반영되고 저장하지 않습니다.</p>
          </Help>
        </h3>

        <button
          type="button"
          className="ghost small"
          onClick={onReset}
          title="단위·필터 등 모든 칸을 처음 값으로"
        >
          모두 초기화
        </button>
      </div>
      {calibrationNote}
      <VibSettingsFields
        kind={piezo ? "PIEZO" : "ADXL"}
        opts={opts}
        setOpts={setOpts}
        defaults={defaults}
        windowFactor={windowFactor}
        showAvg
        busy={busy}
        psdExtra={
          <button
            type="button"
            className="ghost small"
            disabled={!canHistory || busy}
            onClick={onHistory}
          >
            {piezo ? "PIEZO 속도 RMS 시간 이력" : "X/Y/Z 속도 RMS 시간 이력"}
          </button>
        }
        onFactoryCorrection={onFactory}
      />
    </div>
  );
}

// ---------------------------------------------------------------- 서랍: 목록
/** 서랍 '목록' 탭 본문: 조회된 세트/패킷 목록을 표시하고, 초음파인 경우 다중 체크박스 기반 겹쳐 그리기를 지원한다. */
function ListPane({
  kind,
  items,
  index,
  onPick,
  checked,
  setChecked,
  busy,
  onOverlay,
}: {
  kind: Kind;
  items: Item[];
  index: number;
  onPick: (i: number) => void;
  checked: Set<number>;
  setChecked: (s: Set<number>) => void;
  busy: boolean;
  onOverlay: () => void;
}) {
  const ultra = kind === "ULTRASONIC";
  if (!items.length)
    return <Empty>조회하면 여기에 패킷 목록이 나옵니다.</Empty>;
  return (
    <div className="drawer-page list">
      {ultra && (
        <div className="row center" style={{ justifyContent: "space-between" }}>
          <span className="muted small">
            {checked.size}개 체크 (최대 {MAX_OVERLAY})
          </span>
          <span className="row center" style={{ gap: 4 }}>
            <button
              type="button"
              className="ghost small"
              disabled={!checked.size}
              onClick={() => setChecked(new Set())}
            >
              해제
            </button>
            <button
              type="button"
              className="small"
              disabled={busy || !checked.size || checked.size > MAX_OVERLAY}
              onClick={onOverlay}
            >
              겹쳐 그리기
            </button>
          </span>
        </div>
      )}
      <div className="table-wrap">
        <table className="data">
          <thead>
            <tr>
              {ultra && <th />}
              <th className="num">#</th>
              <th>수신 시각</th>
              <th>{kind === "ADXL" ? "축" : ultra ? "tick" : "축"}</th>
            </tr>
          </thead>
          <tbody>
            {items.map((it, i) => (
              <tr
                key={it.key}
                className={`click${i === index ? " sel" : ""}`}
                onClick={() => onPick(i)}
                title={it.partial ? "X/Y/Z 중 일부만 수신된 세트" : ""}
              >
                {ultra && (
                  <td onClick={(e) => e.stopPropagation()}>
                    <input
                      type="checkbox"
                      checked={checked.has(it.ids[0])}
                      onChange={(e) => {
                        const next = new Set(checked);
                        if (e.target.checked) next.add(it.ids[0]);
                        else next.delete(it.ids[0]);
                        setChecked(next);
                      }}
                    />
                  </td>
                )}
                <td className="num">{i + 1}</td>
                <td>{fmtTime(it.at).slice(5)}</td>
                <td>{it.text}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- 속도 RMS 시간 이력 (partials/psd-history.html · velocity-history.js)
const AXIS_LIMIT_KEY = "velocity-axis-limits";
const HISTORY_COLORS = {
  X: "#1f77b4",
  Y: "#2ca02c",
  Z: "#d62728",
  SRSS: "#9467bd",
  limit: "#b45309",
  PIEZO: "#1f77b4",
};
const AXIS_LIMIT_COLORS: Record<string, string> = {
  X: "#5a98c4",
  Y: "#5eb56a",
  Z: "#e77a7a",
};
type AxisLimits = Record<"X" | "Y" | "Z", { value: string; show: boolean }>;

function loadAxisLimits(): AxisLimits {
  const base: AxisLimits = {
    X: { value: "", show: false },
    Y: { value: "", show: false },
    Z: { value: "", show: false },
  };
  try {
    const saved = JSON.parse(
      localStorage.getItem(AXIS_LIMIT_KEY) || "{}",
    ) as Partial<AxisLimits>;
    (["X", "Y", "Z"] as const).forEach((a) => {
      if (saved[a])
        base[a] = {
          value: String(saved[a]?.value ?? ""),
          show: !!saved[a]?.show,
        };
    });
  } catch {
    /* 기억 못 하면 기본 */
  }
  return base;
}

/**
 * 다중 세트/패킷의 속도 RMS(mm/s) 시간 이력을 계산·시각화하고 CSV·JSON ZIP으로 내보내는 모달.
 * 행 클릭 시 메인 분석 화면을 해당 패킷/세트로 즉시 이동시킨다.
 */
function HistoryModal({
  kind,
  items,
  index,
  options,
  onClose,
  onGo,
}: {
  kind: "PIEZO" | "ADXL";
  items: Item[];
  index: number;
  options: Record<string, unknown>;
  onClose: () => void;
  onGo: (i: number) => void;
}) {
  const piezo = kind === "PIEZO";
  const unit = piezo ? "패킷" : "세트";
  const [start, setStart] = useState(String(index + 1));
  const [count, setCount] = useState("");
  const [data, setData] = useState<{
    res: VelocityHistory;
    from: number;
  } | null>(null);
  const [limits, setLimits] = useState<AxisLimits>(loadAxisLimits);
  const { busy, run } = useAction();
  const toast = useToast();

  useEffect(() => {
    try {
      localStorage.setItem(AXIS_LIMIT_KEY, JSON.stringify(limits));
    } catch {
      /* 화면 전용 */
    }
  }, [limits]);

  const range = () => {
    const from = Math.max(
      1,
      Math.min(items.length, Math.floor(Number(start) || 1)),
    );
    const want = count.trim()
      ? Math.max(1, Math.floor(Number(count) || 1))
      : items.length - from + 1;
    const n = Math.min(want, MAX_GROUPS, items.length - from + 1);
    return {
      from,
      groups: items.slice(from - 1, from - 1 + n).map((it) => it.ids),
    };
  };

  const calc = () =>
    run(async () => {
      const { from, groups } = range();
      const res = await api.post<VelocityHistory>(
        "/api/analysis/vibration/history",
        { groups, options },
      );
      setData({ res, from });
    });

  const exportZip = () =>
    run(async () => {
      const { groups } = range();
      const res = await api.post<ExportResult>(
        "/api/analysis/vibration/export",
        { groups, options },
      );
      downloadBase64(res.filename, res.contentBase64);
      toast.ok(
        `${res.good}/${res.requested}${unit} 분석 데이터를 저장했습니다(${(res.size / 1024).toFixed(0)} KB).`,
      );
    });

  useEffect(() => {
    void calc();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const rows = data?.res.rows || [];
  const series: SeriesSpec[] = [];
  if (rows.length) {
    const pts = (key: "x" | "y" | "z" | "srss" | "vrms") =>
      rows.map((r) => ({ x: r.t, y: Number(r[key] ?? NaN) }));
    if (piezo)
      series.push({
        label: "PIEZO vRMS",
        points: pts("vrms"),
        color: HISTORY_COLORS.PIEZO,
        point: 2,
      });
    else {
      series.push({
        label: "X",
        points: pts("x"),
        color: HISTORY_COLORS.X,
        point: 2,
      });
      series.push({
        label: "Y",
        points: pts("y"),
        color: HISTORY_COLORS.Y,
        point: 2,
      });
      series.push({
        label: "Z",
        points: pts("z"),
        color: HISTORY_COLORS.Z,
        point: 2,
      });
      series.push({
        label: "SRSS",
        points: pts("srss"),
        color: HISTORY_COLORS.SRSS,
        point: 2,
        width: 2,
      });
      const first = rows[0].t;
      const last = rows[rows.length - 1].t;
      if (data?.res.limit != null) {
        series.push({
          label: `SRSS 한계 ${data.res.limit}`,
          points: [
            { x: first, y: data.res.limit },
            { x: last, y: data.res.limit },
          ],
          color: HISTORY_COLORS.limit,
          dashed: true,
          width: 2,
        });
      }
      (["X", "Y", "Z"] as const).forEach((a) => {
        const v = Number(limits[a].value);
        if (limits[a].show && v > 0)
          series.push({
            label: `${a} 허용치 ${v}`,
            points: [
              { x: first, y: v },
              { x: last, y: v },
            ],
            color: AXIS_LIMIT_COLORS[a],
            dashed: true,
          });
      });
    }
  }
  const fmt = (v?: number) =>
    v == null || !Number.isFinite(v) ? "-" : v.toFixed(4);

  return (
    <Modal
      title={
        piezo
          ? "PIEZO 속도 RMS 시간 이력 (수신 시각)"
          : "ADXL X/Y/Z 속도 RMS 시간 이력 (수신 시각)"
      }
      onClose={onClose}
      wide
    >
      <div className="history-bar">
        <label className="inline">
          시작 {unit}
          <input
            className="w-num"
            value={start}
            inputMode="numeric"
            onChange={(e) => setStart(e.target.value)}
          />
        </label>
        <label className="inline">
          {unit} 수
          <input
            className="w-num"
            value={count}
            placeholder="끝까지"
            inputMode="numeric"
            onChange={(e) => setCount(e.target.value)}
          />
        </label>
        <button type="button" disabled={busy} onClick={() => void calc()}>
          다시 계산
        </button>
        <button
          type="button"
          className="ghost"
          disabled={busy}
          onClick={() => void exportZip()}
          title="같은 범위·설정으로 계산해 CSV 4개 + 설정 JSON을 ZIP으로 저장"
        >
          분석 데이터 저장 (CSV·ZIP)
        </button>
        <span className="muted small">
          목록 1번이 최신 · 최대 {MAX_GROUPS}
          {unit}
          {data
            ? ` · ${rows.length}/${data.res.count}${unit} 계산 · 구간 N=${data.res.settings.segment}, Overlap ${data.res.settings.overlap}%, 목표 ${data.res.settings.target}구간`
            : ""}
        </span>
      </div>
      {!piezo && (
        <fieldset className="history-axis-limits">
          <legend>
            축별 허용치 (mm/s RMS) · 체크한 것만 그래프에 표시 · 장치 SRSS
            한계와 별개(화면 전용)
          </legend>
          {(["X", "Y", "Z"] as const).map((a) => (
            <span key={a} className="row center" style={{ gap: 4 }}>
              <label className="inline">
                {a}
                <input
                  className="w-num"
                  value={limits[a].value}
                  inputMode="decimal"
                  onChange={(e) =>
                    setLimits({
                      ...limits,
                      [a]: { ...limits[a], value: e.target.value },
                    })
                  }
                />
              </label>
              <label className="check">
                <input
                  type="checkbox"
                  checked={limits[a].show}
                  onChange={(e) =>
                    setLimits({
                      ...limits,
                      [a]: { ...limits[a], show: e.target.checked },
                    })
                  }
                />
                <span>표시</span>
              </label>
            </span>
          ))}
        </fieldset>
      )}
      <p className="field-note">
        {unit}마다 PSD를 따로 구해({unit}끼리 평균하지 않음) vRMS = √(Σ Pv×Δf)
        {piezo ? "" : ", SRSS = √(X²+Y²+Z²)"}. PSD 구간 N·Overlap·목표 구간과
        창·필터·보정은 서랍 값을 씁니다. 표의 줄을 누르면 그 {unit}로
        이동합니다.
      </p>
      <GraphCard
        title="속도 RMS (mm/s)"
        series={series}
        xLabel="수신 시각"
        yLabel="mm/s RMS"
        height={300}
        timeAxis="hour"
        empty={busy ? "계산 중…" : "계산 결과가 없습니다."}
      />
      <div className="table-wrap" style={{ maxHeight: 260 }}>
        <table className="data">
          <thead>
            <tr>
              <th className="num">{unit}</th>
              <th>수신 시각</th>
              {piezo ? (
                <th className="num">vRMS (mm/s)</th>
              ) : (
                <>
                  <th className="num">X</th>
                  <th className="num">Y</th>
                  <th className="num">Z</th>
                  <th className="num">SRSS</th>
                  <th>판정</th>
                </>
              )}
              <th>구간</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => {
              const at = (data?.from || 1) - 1 + r.set - 1;
              return (
                <tr
                  key={r.set}
                  className={`click${at === index ? " sel" : ""}`}
                  onClick={() => onGo(at)}
                >
                  <td className="num">{at + 1}</td>
                  <td>{fmtTime(r.received_at)}</td>
                  {piezo ? (
                    <td className="num">{fmt(r.vrms)}</td>
                  ) : (
                    <>
                      <td className="num">{fmt(r.x)}</td>
                      <td className="num">{fmt(r.y)}</td>
                      <td className="num">{fmt(r.z)}</td>
                      <td className="num">
                        <b>{fmt(r.srss)}</b>
                      </td>
                      <td className={r.over ? "error-text" : "ok-text"}>
                        {r.over ? "초과" : "정상"}
                      </td>
                    </>
                  )}
                  <td className="muted small">
                    {Object.entries(r.segments)
                      .map(([a, k]) => `${a} ${k}`)
                      .join(" · ")}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      {!!data?.res.skipped.length && (
        <details className="fold">
          <summary>
            제외 {unit} {data.res.skipped.length}건
          </summary>
          <pre>{data.res.skipped.join("\n")}</pre>
        </details>
      )}
    </Modal>
  );
}
