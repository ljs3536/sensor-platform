/**
 * 통합 통계 대시보드 페이지 (`/stats`, 기존 web_db `dashboard2.html` + web_ultrasonic `dashboard.html` 이식).
 * - 담당 기능:
 *   1) 권한 기반 탭(`stats.vibration`, `stats.ultrasonic`) 전환, 조회 기간(`24h`/`7d`/`30d`/`all`) 선택, 관리자 전체 재집계 트리거 및 폴링
 *   2) 진동 SRSS 탭(`VibrationStats`): ISO 20816-3 구간 KPI, MEMS/PIEZO 세로 막대 순위(`RankPanel`),
 *      센서별 스파크라인 카드(`VibCard`), 센서 상세 추이·표 모달(`VibDetail`, `SitePage` 빠른 통계에서도 재사용)
 *   3) 초음파 dB·ΔdB 탭(`UltrasonicStats`): 5개 KPI, 지표별 비교 막대(`UltraBars`),
 *      센서별 피크/바닥·ΔdB 미니 차트 카드(`UltraCard`), 상세 4뷰 모달(`UltraDetail`), 기준 기간 관리 모달(`BaselineModal`)
 * - 주요 연동 API: `GET /api/stats/status`, `POST /api/stats/rebuild`, `GET /api/stats/vibration`,
 *   `GET /api/stats/ultrasonic`, `GET/PUT /api/stats/ultrasonic/baseline`.
 * - 주요 하위 컴포넌트: `VibrationStats`, `RankPanel`, `VibCard`, `VibDetail`, `UltrasonicStats`,
 *   `UltraBars`, `UltraCard`, `UltraDetail`, `BaselineModal`, `GraphCard`, `MiniChart`.
 */
import { useEffect, useMemo, useRef, useState } from "react";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import { api, qs } from "../api/client";
import type {
  StatsStatus,
  UltraSensorStats,
  UltraStats,
  VibStats,
  VibStatsItem,
  VibZones,
} from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { ExclusionManageModal } from "../components/StatExclusion";
import { GraphCard } from "../components/Graph";
import { MiniChart, type MiniSeries } from "../components/MiniChart";
import {
  Empty,
  ErrorBox,
  Modal,
  useAction,
  useLoad,
  usePolling,
} from "../components/ui";
import { fmtTime, num, signed } from "../lib/format";
import { parseLocal, type SeriesSpec } from "../lib/graph";

type Tab = "vibration" | "ultrasonic";
type Period = "24h" | "7d" | "30d" | "all";
type Bucket = "hour" | "day";
type UltraBarMetric = "delta_peak_db" | "peak_db" | "floor_db" | "band_mid_db";

const PERIODS: { id: Period; label: string }[] = [
  { id: "24h", label: "24시간" },
  { id: "7d", label: "7일" },
  { id: "30d", label: "30일" },
  { id: "all", label: "전체" },
];
const PERIOD_TEXT: Record<Period, string> = {
  "24h": "24시간",
  "7d": "7일",
  "30d": "30일",
  all: "전체",
};

/**
 * 진동·초음파 통합 통계 최상위 페이지 컴포넌트.
 * URL 쿼리(`?tab=&period=&mac=`)로 탭·기간·상세 모달 대상을 동기화하며, 재집계 진행 중에는 3초 간격으로 상태를 폴링한다.
 */
export default function StatsPage() {
  const [params, setParams] = useSearchParams();
  const { isAdmin, hasPage } = useAuth();
  const canVib = hasPage("stats.vibration");
  const canUltra = hasPage("stats.ultrasonic");
  const reqTab = params.get("tab");
  const tab: Tab =
    reqTab === "ultrasonic" && canUltra
      ? "ultrasonic"
      : reqTab === "vibration" && canVib
        ? "vibration"
        : canVib
          ? "vibration"
          : "ultrasonic";
  const period = (PERIODS.find((p) => p.id === params.get("period"))?.id ||
    "7d") as Period;
  const focus = params.get("mac") || "";
  const status = useLoad(
    (signal) => api.get<StatsStatus>("/api/stats/status", { signal }),
    [],
  );
  const { busy, run } = useAction();
  const [exclOpen, setExclOpen] = useState(false);

  usePolling(
    async () => status.setData(await api.get<StatsStatus>("/api/stats/status")),
    status.data?.rebuilding || status.data?.recomputePending ? 3000 : 30000,
  );

  const set = (next: Record<string, string>) => {
    const p = new URLSearchParams(params);
    Object.entries(next).forEach(([k, v]) => (v ? p.set(k, v) : p.delete(k)));
    setParams(p);
  };

  const st = status.data;
  return (
    <div className="d2-wrap">
      <div className="underline-tabbar">
        <div className="underline-tabs">
          {canVib && (
            <button
              type="button"
              className={tab === "vibration" ? "active" : ""}
              onClick={() => set({ tab: "vibration", mac: "" })}
            >
              진동 SRSS
            </button>
          )}
          {canUltra && (
            <button
              type="button"
              className={tab === "ultrasonic" ? "active" : ""}
              onClick={() => set({ tab: "ultrasonic", mac: "" })}
            >
              초음파 dB · ΔdB
            </button>
          )}
        </div>
        <span className="grow" />
        <div className="segmented" style={{ marginBottom: 6 }}>
          {PERIODS.map((p) => (
            <button
              key={p.id}
              type="button"
              className={period === p.id ? "active" : ""}
              onClick={() => set({ period: p.id })}
            >
              {p.label}
            </button>
          ))}
        </div>
        {st && (
          <span className="muted small" style={{ marginBottom: 10 }}>
            마지막 계산{" "}
            {fmtTime(
              tab === "vibration"
                ? st.vibrationUpdatedAt
                : st.ultrasonicUpdatedAt,
            )}
            {st.rebuilding && <b> · 재집계 중({st.rebuildTarget})</b>}
            {!!st.recomputePending && (
              <b> · 제외 반영 중({st.recomputePending}개 시간)</b>
            )}
            {!st.computeAvailable && " · 통계 집계 불가"}
          </span>
        )}
        <button
          type="button"
          className="ghost small"
          style={{ marginBottom: 6 }}
          onClick={() => setExclOpen(true)}
          title="원본은 두고 통계 계산에서만 빼는 규칙"
        >
          통계 제외 관리
        </button>
        {isAdmin && (
          <button
            type="button"
            className="ghost small"
            style={{ marginBottom: 6 }}
            disabled={busy || !!st?.rebuilding || !st?.computeAvailable}
            onClick={() => {
              if (
                !window.confirm(
                  `${tab === "vibration" ? "진동" : "초음파"} 통계를 처음부터 다시 집계할까요?`,
                )
              )
                return;
              void run(
                () => api.post("/api/stats/rebuild", { target: tab }),
                "재집계를 시작했습니다.",
              ).then(status.reload);
            }}
          >
            다시 집계
          </button>
        )}
      </div>

      {tab === "vibration" ? (
        <VibrationStats
          period={period}
          focus={focus}
          onFocus={(mac) => set({ mac })}
        />
      ) : (
        <UltrasonicStats
          period={period}
          focus={focus}
          onFocus={(mac) => set({ mac })}
        />
      )}
      {exclOpen && (
        <ExclusionManageModal
          defaultMac={focus}
          onClose={() => {
            setExclOpen(false);
            status.reload();
          }}
        />
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 공통 도우미
/** 시간 줄 '2026-11-23T14:00:00' → '11-23 14시', 하루 '2026-11-23' → '11-23'. */
function pointLabel(t: string | null | undefined) {
  const text = String(t || "");
  if (text.length === 10) return text.slice(5);
  return /T\d{2}:00:00/.test(text)
    ? `${text.slice(5, 10)} ${text.slice(11, 13)}시`
    : text.slice(5, 16).replace("T", " ");
}

/** 기준선(구간 경계·기준 dB): 데이터 X 범위 전체, 점이 하나면 앞뒤 한 칸(그래프 축 여백과 같게). */
function spanLine(xs: number[], y: number, bucket: Bucket) {
  if (!xs.length) return [];
  const min = Math.min(...xs);
  const max = Math.max(...xs);
  const pad = min === max ? (bucket === "hour" ? 3600_000 : 86_400_000) : 0;
  return [
    { x: min - pad, y },
    { x: max + pad, y },
  ];
}

/** 세그먼트 버튼 그룹 공용 UI 조각(기간 · 버킷 · 지표 전환용). */
function Seg<T extends string>({
  value,
  options,
  onChange,
}: {
  value: T;
  options: [T, string][];
  onChange: (v: T) => void;
}) {
  return (
    <div className="segmented">
      {options.map(([id, label]) => (
        <button
          key={id}
          type="button"
          className={value === id ? "active" : ""}
          onClick={() => onChange(id)}
        >
          {label}
        </button>
      ))}
    </div>
  );
}

/** 카드로 부드럽게 옮겨 잠시 강조한다(기존 focusCard). */
function useCardFocus() {
  const [flash, setFlash] = useState("");
  const timer = useRef<number>();
  const go = (key: string) => {
    const el = document.querySelector(`[data-card="${CSS.escape(key)}"]`);
    if (!el) return;
    el.scrollIntoView({ block: "center", behavior: "smooth" });
    setFlash(key);
    window.clearTimeout(timer.current);
    timer.current = window.setTimeout(() => setFlash(""), 2200);
  };
  useEffect(() => () => window.clearTimeout(timer.current), []);
  return { flash, go };
}

// ---------------------------------------------------------------- 진동 (dashboard2.html)
type ZoneKey = "good" | "caution" | "warn" | "alarm" | "none";
type VibMetric = "vel" | "rms" | "peak";

/** 진동 속도 RMS(`v`)를 센서의 ISO 평가 구간(`good`, `caution`, `limit`)과 비교해 등급 키와 한글 라벨을 반환한다. */
function zoneOf(
  v: number | null | undefined,
  z: VibZones,
): { key: ZoneKey; label: string } {
  if (v === null || v === undefined || !Number.isFinite(v))
    return { key: "none", label: "통계 없음" };
  if (v < z.good) return { key: "good", label: "양호" };
  if (v < z.caution) return { key: "caution", label: "주의" };
  if (v < z.limit) return { key: "warn", label: "경고" };
  return { key: "alarm", label: "위험" };
}

const ZONE_COLOR: Record<ZoneKey, string> = {
  good: "#16a34a",
  caution: "#a3a01c",
  warn: "#f97316",
  alarm: "#dc2626",
  none: "#94a3b8",
};

const VIB_METRIC: Record<
  VibMetric,
  {
    name: string;
    unit: string;
    key: "srss_mms" | "rms" | "peak";
    color: string;
    digits: number;
  }
> = {
  vel: {
    name: "속도 RMS",
    unit: "mm/s",
    key: "srss_mms",
    color: "#7c3aed",
    digits: 3,
  },
  rms: { name: "RMS", unit: "g", key: "rms", color: "#2563eb", digits: 4 },
  peak: { name: "PEAK", unit: "g", key: "peak", color: "#e11d48", digits: 4 },
};

/** 기간 평균 속도(세트가 있을 때만). 막대 높이·색, 카드 구간 판정에 쓴다. */
function vibValue(i: VibStatsItem): number | null {
  return (i.set_count ?? 0) > 0 &&
    i.srss_mms != null &&
    Number.isFinite(i.srss_mms)
    ? i.srss_mms
    : null;
}

/** 시계열 버킷별 세트 수(`set_count`)를 가중치로 적용해 기간 전체 가중 평균을 계산한다. */
function weightedMean(
  series: VibStatsItem["series"],
  key: "x_mms" | "y_mms" | "z_mms" | "rms" | "srss_mms",
) {
  let sum = 0;
  let weight = 0;
  for (const p of series) {
    const v = Number(p[key]);
    const sets = Number(p.set_count) || 0;
    if (p[key] != null && Number.isFinite(v) && sets > 0) {
      sum += v * sets;
      weight += sets;
    }
  }
  return weight ? sum / weight : null;
}

const vibKey = (i: VibStatsItem) => `${i.mac}-${i.sensor_type}`;

/** 진동 SRSS 통계 탭 메인 컴포넌트(구간 KPI · MEMS/PIEZO 순위 막대 · 센서별 카드 그리드 · 상세 모달). */
function VibrationStats({
  period,
  focus,
  onFocus,
}: {
  period: Period;
  focus: string;
  onFocus: (mac: string) => void;
}) {
  const data = useLoad(
    (signal) =>
      api.get<VibStats>(`/api/stats/vibration${qs({ period })}`, { signal }),
    [period],
  );
  const items = useMemo(() => data.data?.items || [], [data.data]);
  const sel = items.find((i) => i.mac === focus) || null;
  const { flash, go } = useCardFocus();

  const zoneCounts = useMemo(() => {
    const c: Record<ZoneKey | "total", number> = {
      total: items.length,
      alarm: 0,
      warn: 0,
      caution: 0,
      good: 0,
      none: 0,
    };
    for (const i of items) c[zoneOf(vibValue(i), i.zones).key]++;
    return c;
  }, [items]);

  const shown = items.filter((i) => i.has_stats);
  const mems = shown.filter((i) => i.sensor_type !== "PIEZO");
  const piezo = shown.filter((i) => i.sensor_type === "PIEZO");
  const bucket = (data.data?.bucket || "day") as Bucket;

  const kpi = (
    key: ZoneKey | "total",
    label: string,
    sub: React.ReactNode,
    color?: string,
  ) => (
    <div
      className="d2-kpi"
      style={{ "--c": color || "var(--d2-accent)" } as React.CSSProperties}
    >
      <div className="k-label">{label}</div>
      <div className="k-val" style={color ? { color } : undefined}>
        {zoneCounts[key]}
      </div>
      <div className="k-sub">{sub}</div>
    </div>
  );

  return (
    <>
      <ErrorBox error={data.error} onRetry={data.reload} />
      <div className="muted small">
        {data.data?.updated_at
          ? `마지막 계산 ${fmtTime(data.data.updated_at)} · 매시 정각 뒤 자동 계산`
          : "아직 계산된 통계가 없습니다."}
        {data.data?.profile?.id
          ? ` · 계산 기준 v${data.data.profile.id}${data.data.profile.summary ? ` (${data.data.profile.summary})` : ""}`
          : ""}
        {" · "}구간은 {PERIOD_TEXT[period]} 평균 속도 기준(센서 현황 경보는 최근
        한 시간 값이라 다를 수 있음)
      </div>

      <div className="d2-kpis">
        {kpi("total", "전체 진동 센서", `${PERIOD_TEXT[period]} 평균 기준`)}
        {kpi("good", "양호", "양호 상한 미만", ZONE_COLOR.good)}
        {kpi("caution", "주의", "양호 상한 이상", ZONE_COLOR.caution)}
        {kpi("warn", "경고", "주의 상한 이상", ZONE_COLOR.warn)}
        {kpi("alarm", "위험", "위험 기준 이상 · 즉시 점검", ZONE_COLOR.alarm)}
        {kpi(
          "none",
          "통계 없음",
          <Link to="/settings?tab=stat">통계 기준 설정 →</Link>,
          ZONE_COLOR.none,
        )}
      </div>

      {shown.length > 0 ? (
        <div
          className={`rank-grid${mems.length && piezo.length ? "" : " single"}`}
        >
          {mems.length > 0 && (
            <RankPanel
              title={`MEMS 속도 RMS · ${PERIOD_TEXT[period]} 평균`}
              note="세 축 SRSS · 높은 순 · 누르면 그 센서 카드로"
              items={mems}
              onPick={(i) => go(vibKey(i))}
            />
          )}
          {piezo.length > 0 && (
            <RankPanel
              title={`PIEZO 속도 RMS · ${PERIOD_TEXT[period]} 평균`}
              note="한 축 Vrms · 환산 확인 전 값"
              items={piezo}
              onPick={(i) => go(vibKey(i))}
            />
          )}
        </div>
      ) : (
        <section className="d2-panel">
          <Empty>
            {data.loading
              ? "불러오는 중…"
              : "기간 안에 진동 통계가 없습니다. 장치에서 이름을 붙이고 표시를 켜면 여기에 나옵니다."}
          </Empty>
        </section>
      )}

      {items.length > 0 && (
        <>
          <div className="section-title">
            <h2>센서별 변화</h2>
            <small>
              숫자는 {PERIOD_TEXT[period]} 평균(PEAK는 최대) · 그래프는{" "}
              {bucket === "day" ? "하루" : "한 시간"}에 한 점 · 이름이나
              '자세히'를 누르면 크게 봅니다
            </small>
          </div>
          <div className="dash-sensor-grid">
            {items.map((i) => (
              <VibCard
                key={vibKey(i)}
                item={i}
                period={period}
                bucket={bucket}
                flash={flash === vibKey(i)}
                onOpen={() => onFocus(i.mac)}
              />
            ))}
          </div>
        </>
      )}

      {sel && (
        <VibDetail
          item={sel}
          initialPeriod={period}
          onClose={() => onFocus("")}
        />
      )}
    </>
  );
}

/** MEMS 또는 PIEZO 센서들의 기간 평균 속도 RMS를 높은 순 세로 막대와 평가 구간 기준선으로 비교하는 패널. */
function RankPanel({
  title,
  note,
  items,
  onPick,
}: {
  title: string;
  note: string;
  items: VibStatsItem[];
  onPick: (i: VibStatsItem) => void;
}) {
  const sorted = [...items].sort(
    (a, b) => (vibValue(b) ?? -1) - (vibValue(a) ?? -1),
  );
  // 눈금 끝: 이 묶음의 값·위험 기준 중 가장 큰 값의 1.1배(묶음 안에서 같은 눈금).
  const top =
    Math.max(
      0.001,
      ...sorted.map((i) => vibValue(i) || 0),
      ...sorted.map((i) => i.zones.limit),
    ) * 1.1;
  const pct = (v: number) => `${Math.min(100, Math.max(0, (v / top) * 100))}%`;
  return (
    <section className="d2-panel rank">
      <div className="rank-head">
        <h2>{title}</h2>
        <small>{note}</small>
      </div>
      <div className="rank-cols">
        {sorted.map((i) => {
          const v = vibValue(i);
          const z = zoneOf(v, i.zones);
          return (
            <div
              key={vibKey(i)}
              className="rank-col"
              onClick={() => onPick(i)}
              title={`${i.display_name || i.mac}\n${i.mac}${i.location ? ` · ${i.location}` : ""}\n양호 < ${num(i.zones.good, 2)} ≤ 주의 < ${num(i.zones.caution, 2)} ≤ 경고 < ${num(i.zones.limit, 2)} ≤ 위험 (mm/s)`}
            >
              <div className="col-val">
                {v == null ? (
                  <small>값 없음</small>
                ) : (
                  <>
                    <b style={{ color: ZONE_COLOR[z.key] }}>{num(v, 2)}</b>
                    <small>mm/s</small>
                  </>
                )}
              </div>
              <div className="vbar">
                <i
                  style={{
                    height: v == null ? 0 : pct(v),
                    background: ZONE_COLOR[z.key],
                  }}
                />
                <span className="mark" style={{ bottom: pct(i.zones.good) }} />
                <span
                  className="mark"
                  style={{ bottom: pct(i.zones.caution) }}
                />
                <span
                  className="limit"
                  style={{ bottom: pct(i.zones.limit) }}
                />
              </div>
              <div className="col-name">
                <b>{i.display_name || i.mac}</b>
                <small>{i.display_name ? i.mac : " "}</small>
                {i.location && <small>{i.location}</small>}
              </div>
            </div>
          );
        })}
      </div>
      <div className="rank-legend">
        <span>
          <i style={{ background: ZONE_COLOR.good }} />
          양호
        </span>
        <span>
          <i style={{ background: ZONE_COLOR.caution }} />
          주의
        </span>
        <span>
          <i style={{ background: ZONE_COLOR.warn }} />
          경고
        </span>
        <span>
          <i style={{ background: ZONE_COLOR.alarm }} />
          위험
        </span>
        <span>
          <i className="dash" />
          양호·주의 상한
        </span>
        <span>
          <i className="lim" />
          위험 기준
        </span>
      </div>
    </section>
  );
}

/** 단일 진동 센서의 구간 배지·요약 메타와 3종 스파크라인(속도 RMS·RMS·PEAK)을 렌더링하는 카드. */
function VibCard({
  item,
  period,
  bucket,
  flash,
  onOpen,
}: {
  item: VibStatsItem;
  period: Period;
  bucket: Bucket;
  flash: boolean;
  onOpen: () => void;
}) {
  const piezo = item.sensor_type === "PIEZO";
  const v = vibValue(item);
  const z = zoneOf(v, item.zones);
  const series = item.series || [];
  const sets = Number(item.set_count) || 0;
  const latest = item.latest_srss_mms;
  const latestZ = zoneOf(latest, item.zones);
  const labels = useMemo(() => series.map((p) => pointLabel(p.t)), [series]);
  const spark = useMemo(() => {
    const out: Record<VibMetric, MiniSeries[]> = { vel: [], rms: [], peak: [] };
    (Object.keys(VIB_METRIC) as VibMetric[]).forEach((m) => {
      const meta = VIB_METRIC[m];
      const values = series.map((p) =>
        p[meta.key] == null ? null : Number(p[meta.key]),
      );
      out[m] = [
        { label: meta.name, data: values, color: meta.color, fill: true },
      ];
      // 속도: 값이 위험 기준의 60% 이상까지 오면 위험 기준 점선도(낮은 센서는 곡선이 납작해지지 않게 생략).
      if (m === "vel") {
        const finite = values.filter(
          (x): x is number => x != null && Number.isFinite(x),
        );
        if (finite.length && Math.max(...finite) >= item.zones.limit * 0.6) {
          out[m].push({
            label: "위험 기준",
            data: values.map(() => item.zones.limit),
            color: ZONE_COLOR.alarm,
            dashed: true,
            width: 1,
            point: 0,
            quiet: true,
          });
        }
      }
    });
    return out;
  }, [series, item.zones.limit]);

  const metric = (m: VibMetric, title: string, value: string) => (
    <div className="metric">
      <span>{title}</span>
      <div className="val">
        <b>{value}</b>
        <small>{VIB_METRIC[m].unit}</small>
      </div>
      {series.length ? (
        <MiniChart
          labels={labels}
          series={spark[m]}
          unit={VIB_METRIC[m].unit}
          digits={VIB_METRIC[m].digits}
          height={78}
        />
      ) : (
        <div className="mini-empty">{PERIOD_TEXT[period]} 동안 값 없음</div>
      )}
    </div>
  );

  return (
    <article
      data-card={vibKey(item)}
      className={`dash-sc${flash ? " focus" : ""}${item.has_stats ? "" : " dim"}`}
    >
      <div className="s-head">
        <h3 onClick={onOpen} title="이 센서 통계 크게 보기">
          {item.display_name || item.mac}
        </h3>
        <span className="chip">{piezo ? "PIEZO" : "MEMS"}</span>
        <span className="list-state" style={{ background: ZONE_COLOR[z.key] }}>
          {z.label}
        </span>
        <span className="grow" />
        <button type="button" className="ghost small" onClick={onOpen}>
          + 자세히
        </button>
      </div>
      <div className="s-meta">
        <span className="mono">{item.mac}</span>
        {item.location && <span>{item.location}</span>}
        <span>
          {sets
            ? `${PERIOD_TEXT[period]} ${sets}세트 · ${series.length}${bucket === "day" ? "일" : "시간"}`
            : item.has_stats
              ? "이 기간 통계 없음"
              : "통계 전"}
        </span>
        {latest != null && item.has_stats && (
          <span>
            최근 한 시간 {pointLabel(item.latest_at)}{" "}
            <b style={{ color: ZONE_COLOR[latestZ.key] }}>{num(latest, 3)}</b>{" "}
            mm/s
          </span>
        )}
        <span>
          위험 기준 {num(item.zones.limit, 2)} mm/s
          {item.zones.custom ? " (센서별)" : ""}
        </span>
      </div>
      <div className="s-body">
        {metric(
          "vel",
          `속도 RMS ${piezo ? "(Vrms)" : "(SRSS)"} · ${PERIOD_TEXT[period]} 평균`,
          num(v, 3),
        )}
        {metric("rms", `RMS · ${PERIOD_TEXT[period]} 평균`, num(item.rms, 4))}
        {metric(
          "peak",
          `PEAK · ${PERIOD_TEXT[period]} 최대`,
          num(item.peak, 4),
        )}
      </div>
    </article>
  );
}

/** 센서 통계 창: 그 센서만 다시 읽는다(?mac=&bucket=). 지표·기간·묶음은 이 창에만 적용.
 *  센서 현황의 빠른 진동 통계 팝업(레거시 site-stat.js)도 이 창을 쓴다. */
export function VibDetail({
  item: base,
  initialPeriod,
  onClose,
}: {
  item: VibStatsItem;
  initialPeriod: Period;
  onClose: () => void;
}) {
  const [metric, setMetric] = useState<VibMetric>("vel");
  const [period, setPeriod] = useState<Period>(initialPeriod);
  const [bucket, setBucket] = useState<Bucket>(
    initialPeriod === "24h" ? "hour" : "day",
  );
  const data = useLoad(
    (signal) =>
      api.get<VibStats>(
        `/api/stats/vibration${qs({ period, mac: base.mac, bucket })}`,
        { signal },
      ),
    [base.mac, period, bucket],
  );
  const item =
    data.data?.items.find((i) => i.sensor_type === base.sensor_type) ||
    data.data?.items[0] ||
    null;
  const piezo = (item?.sensor_type || base.sensor_type) === "PIEZO";
  const series = useMemo(() => item?.series || [], [item]);
  const zones = item?.zones || base.zones;
  const meta = VIB_METRIC[metric];

  const chartSeries = useMemo<SeriesSpec[]>(() => {
    const pts = (key: keyof VibStatsItem["series"][number]) =>
      series
        .map((s) => ({ x: parseLocal(s.t), y: Number(s[key] ?? NaN) }))
        .filter((p) => Number.isFinite(p.x));
    const xs = series.map((s) => parseLocal(s.t)).filter(Number.isFinite);
    const line = (y: number) => spanLine(xs, y, bucket);
    if (metric === "vel") {
      const out: SeriesSpec[] = [
        {
          label: piezo ? "Vrms 평균" : "SRSS 평균",
          points: pts("srss_mms"),
          color: meta.color,
          width: 2,
          point: 3,
        },
        {
          label: "최대",
          points: pts("srss_mms_max"),
          color: "#9467bd",
          dashed: true,
          point: 2,
        },
      ];
      if (!piezo) {
        out.push(
          { label: "X", points: pts("x_mms"), color: "#17becf", hidden: true },
          { label: "Y", points: pts("y_mms"), color: "#ff7f0e", hidden: true },
          { label: "Z", points: pts("z_mms"), color: "#2ca02c", hidden: true },
        );
      }
      out.push(
        {
          label: "양호 상한",
          points: line(zones.good),
          color: ZONE_COLOR.caution,
          dashed: true,
          width: 1,
        },
        {
          label: "주의 상한",
          points: line(zones.caution),
          color: ZONE_COLOR.warn,
          dashed: true,
          width: 1,
        },
        {
          label: "위험 기준",
          points: line(zones.limit),
          color: ZONE_COLOR.alarm,
          dashed: true,
          width: 1.4,
        },
      );
      return out;
    }
    return [
      {
        label: `${meta.name} (${meta.unit})`,
        points: pts(meta.key),
        color: meta.color,
        width: 2,
        point: 3,
      },
    ];
  }, [series, metric, zones, piezo, meta, bucket]);

  const v = item ? vibValue(item) : null;
  const z = zoneOf(v, zones);
  const latestZ = zoneOf(item?.latest_srss_mms, zones);
  const card = (
    title: string,
    main: React.ReactNode,
    sub?: React.ReactNode,
  ) => (
    <div className="sum-box">
      <span>{title}</span>
      <b>{main}</b>
      {sub && <small>{sub}</small>}
    </div>
  );

  return (
    <Modal
      title={`${base.display_name || base.mac} · ${piezo ? "PIEZO" : "MEMS"} 진동 통계`}
      onClose={onClose}
      wide
    >
      <div className="muted small">
        {[base.mac, base.location].filter(Boolean).join(" · ")}
      </div>
      <ErrorBox error={data.error} onRetry={data.reload} />
      {item && (
        <div className="sum-grid">
          {card(
            `속도 ${piezo ? "Vrms" : "SRSS"} · ${PERIOD_TEXT[period]} 평균`,
            <span style={{ color: ZONE_COLOR[z.key] }}>{num(v, 3)} mm/s</span>,
            z.label,
          )}
          {!piezo &&
            card(
              "축별 속도 평균 (mm/s)",
              ["x_mms", "y_mms", "z_mms"]
                .map(
                  (k, idx) =>
                    `${"XYZ"[idx]} ${num(weightedMean(series, k as "x_mms"), 2)}`,
                )
                .join(" · "),
            )}
          {card("RMS 평균", `${num(item.rms, 4)} g`)}
          {card("PEAK 최대", `${num(item.peak, 4)} g`)}
          {card(
            "세트 수",
            `${(item.set_count ?? 0).toLocaleString()}세트`,
            `${series.length}${bucket === "day" ? "일" : "시간"}`,
          )}
          {card(
            "최근 한 시간",
            <span style={{ color: ZONE_COLOR[latestZ.key] }}>
              {num(item.latest_srss_mms, 3)} mm/s
            </span>,
            pointLabel(item.latest_at),
          )}
        </div>
      )}
      <div className="row center" style={{ justifyContent: "space-between" }}>
        <Seg<VibMetric>
          value={metric}
          onChange={setMetric}
          options={[
            ["vel", "속도 RMS"],
            ["rms", "RMS (g)"],
            ["peak", "PEAK (g)"],
          ]}
        />
        <div className="row center">
          <Seg<Period>
            value={period}
            onChange={setPeriod}
            options={PERIODS.map((p) => [p.id, p.label])}
          />
          <Seg<Bucket>
            value={bucket}
            onChange={setBucket}
            options={[
              ["hour", "시간별"],
              ["day", "일별"],
            ]}
          />
        </div>
      </div>
      <GraphCard
        title={`${meta.name} 추이`}
        series={chartSeries}
        xLabel={bucket === "hour" ? "시각" : "날짜"}
        yLabel={meta.unit}
        timeAxis={bucket}
        height={330}
        empty={data.loading ? "불러오는 중…" : "이 기간 값이 없습니다."}
        footer={
          metric === "vel"
            ? `구간: 양호 < ${num(zones.good, 2)} ≤ 주의 < ${num(zones.caution, 2)} ≤ 경고 < ${num(zones.limit, 2)} ≤ 위험 (mm/s)${zones.custom ? " · 센서별 설정" : " · ISO 기본"} · 범례를 누르면 X/Y/Z 축도 볼 수 있습니다`
            : "휠로 확대, 끌어서 이동, 점을 누르면 값이 고정됩니다"
        }
      />
      <div className="table-wrap" style={{ maxHeight: 260 }}>
        <table className="data">
          <thead>
            <tr>
              <th>{bucket === "hour" ? "시각" : "날짜"}</th>
              <th className="num">세트</th>
              <th className="num">속도 평균</th>
              <th className="num">속도 최대</th>
              {!piezo && (
                <>
                  <th className="num">X</th>
                  <th className="num">Y</th>
                  <th className="num">Z</th>
                </>
              )}
              <th className="num">RMS (g)</th>
              <th className="num">PEAK (g)</th>
              <th>구간</th>
            </tr>
          </thead>
          <tbody>
            {[...series].reverse().map((p) => {
              const pz = zoneOf(p.srss_mms, zones);
              return (
                <tr key={p.t}>
                  <td>{pointLabel(p.t)}</td>
                  <td className="num">{p.set_count}</td>
                  <td className="num">
                    <b style={{ color: ZONE_COLOR[pz.key] }}>
                      {num(p.srss_mms, 3)}
                    </b>
                  </td>
                  <td className="num">{num(p.srss_mms_max, 3)}</td>
                  {!piezo && (
                    <>
                      <td className="num">{num(p.x_mms, 2)}</td>
                      <td className="num">{num(p.y_mms, 2)}</td>
                      <td className="num">{num(p.z_mms, 2)}</td>
                    </>
                  )}
                  <td className="num">{num(p.rms, 4)}</td>
                  <td className="num">{num(p.peak, 4)}</td>
                  <td>{pz.label}</td>
                </tr>
              );
            })}
            {!series.length && (
              <tr>
                <td
                  colSpan={10}
                  className="muted"
                  style={{ textAlign: "center", padding: 14 }}
                >
                  {data.loading
                    ? "불러오는 중…"
                    : "선택한 기간에 통계가 없습니다."}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
    </Modal>
  );
}

// ---------------------------------------------------------------- 초음파 (dashboard.html)
const ULTRA_BAR: Record<
  UltraBarMetric,
  { label: string; delta: boolean; fill: string }
> = {
  delta_peak_db: { label: "기준 대비 Δ피크", delta: true, fill: "delta" },
  peak_db: { label: "피크 dB (Leq)", delta: false, fill: "peak" },
  floor_db: { label: "바닥 잡음", delta: false, fill: "floor" },
  band_mid_db: { label: "35~50 kHz (참고)", delta: false, fill: "mid" },
};

type UltraPoint = UltraSensorStats["series"][number];
const uNum = (
  p: Record<string, unknown> | null | undefined,
  key: string,
): number | null => {
  const v = p ? p[key] : null;
  return typeof v === "number" && Number.isFinite(v) ? v : null;
};

/** ΔdB 변화량 크기(+6 이상 위험 강조, +3 이상 주의, -3 이하 감소)에 따른 CSS 강조 클래스를 반환한다. */
function deltaClass(v: number | null | undefined) {
  if (v === null || v === undefined) return "";
  if (v >= 6) return "delta-hi";
  if (v >= 3) return "delta-mid";
  if (v <= -3) return "delta-low";
  return "";
}

/** 초음파 센서의 기준 기간(baseline) 수집 상태와 기준 피크·바닥 dB 안내 한 줄 문자열을 생성한다. */
function baselineText(s: UltraSensorStats): string {
  const b = s.baseline;
  if (!b || !b.start) return "기준: 아직 집계 없음";
  const range = `${pointLabel(b.start)}부터 ${b.days}일${b.manual ? " (직접 지정)" : ""}`;
  if (!b.hour_count) return `기준: ${range} · 아직 모인 데이터 없음`;
  const tail = b.collecting
    ? ` · 수집 중 ${b.hour_count}시간 (임시 기준)`
    : ` · ${b.hour_count}시간`;
  return `기준: ${range}${tail} · 피크 ${num(b.peak_db, 1)} dB · 바닥 ${num(b.floor_db, 1)} dB`;
}

/** 초음파 카드의 '피크(Leq/L10/L90) · 바닥 잡음' 미니 차트 시리즈 배열을 생성한다. */
function levelSeries(series: UltraPoint[], big = false): MiniSeries[] {
  const r = big ? 3 : 1.5;
  return [
    {
      label: "피크 Leq",
      data: series.map((p) => p.peak_db),
      color: "#d97706",
      width: 2,
      point: r,
    },
    {
      label: "피크 L10",
      data: series.map((p) => p.peak_l10),
      color: "#dc2626",
      dashed: true,
      width: 1.3,
      point: 0,
    },
    {
      label: "피크 L90",
      data: series.map((p) => p.peak_l90),
      color: "#f59e0b",
      dashed: true,
      width: 1.3,
      point: 0,
    },
    {
      label: "바닥 잡음",
      data: series.map((p) => p.floor_db),
      color: "#64748b",
      width: 1.8,
      point: r,
    },
  ];
}

/** 초음파 카드의 '기준 대비 Δ피크 · Δ바닥' 미니 차트 시리즈 배열을 생성한다. */
function deltaSeries(series: UltraPoint[], big = false): MiniSeries[] {
  const r = big ? 3 : 1.5;
  return [
    {
      label: "Δ피크",
      data: series.map((p) => p.delta_peak_db),
      color: "#d97706",
      width: 2,
      point: r,
    },
    {
      label: "Δ바닥",
      data: series.map((p) => p.delta_floor_db),
      color: "#64748b",
      width: 1.7,
      point: r,
    },
  ];
}

/** 초음파 dB·ΔdB 통계 탭 메인 컴포넌트(KPI · 지표별 막대 비교 · 센서 카드 목록 · 상세/기준 기간 모달). */
function UltrasonicStats({
  period,
  focus,
  onFocus,
}: {
  period: Period;
  focus: string;
  onFocus: (mac: string) => void;
}) {
  const data = useLoad(
    (signal) =>
      api.get<UltraStats>(`/api/stats/ultrasonic${qs({ period })}`, { signal }),
    [period],
  );
  const [barMetric, setBarMetric] = useState<UltraBarMetric>("delta_peak_db");
  const [baselineOpen, setBaselineOpen] = useState(false);
  const { flash, go } = useCardFocus();
  const d = data.data;
  const sensors = useMemo(() => d?.sensors || [], [d]);
  const sel = sensors.find((s) => s.mac === focus) || null;

  const pick = (key: string) => {
    let best: UltraSensorStats | null = null;
    for (const s of sensors) {
      const v = uNum(s.summary, key);
      if (v != null && (!best || v > (uNum(best.summary, key) ?? -9999)))
        best = s;
    }
    return best;
  };
  const topDelta = pick("delta_peak_db");
  const topPeak = pick("peak_db_max");
  const topFloor = pick("floor_db");

  return (
    <>
      <ErrorBox error={data.error} onRetry={data.reload} />
      <div className="muted small">
        {d?.updated_at
          ? `마지막 집계 ${fmtTime(d.updated_at)}`
          : "아직 집계된 통계가 없습니다."}{" "}
        · 피크 dB는 패킷마다 가장 큰 bin의 추정 dB SPL(교정 전), 시간 묶음은
        Leq·L10·L90 · ΔdB는 센서마다 기준 기간 대비 변화(센서끼리 비교 가능한
        값)
      </div>

      <div className="d2-kpis">
        <div className="d2-kpi">
          <div className="k-label">등록 초음파 센서</div>
          <div className="k-val">{d?.totals.sensors ?? 0}대</div>
          <div className="k-sub">
            기간 집계 있음 {d?.totals.with_data ?? 0}대 ·{" "}
            {(d?.totals.packets ?? 0).toLocaleString()}패킷
          </div>
        </div>
        <div
          className="d2-kpi"
          style={{ "--c": "#ea580c" } as React.CSSProperties}
        >
          <div className="k-label">기준 대비 피크 변화 최대 (ΔdB)</div>
          <div
            className={`k-val ${deltaClass(uNum(topDelta?.summary, "delta_peak_db"))}`}
          >
            {topDelta
              ? `${signed(uNum(topDelta.summary, "delta_peak_db"))} dB`
              : "-"}
          </div>
          <div className="k-sub">
            {topDelta
              ? `${topDelta.name || topDelta.mac}${topDelta.baseline?.collecting ? " · 기준 수집 중" : ""}`
              : "집계된 데이터 없음"}
          </div>
        </div>
        <div
          className="d2-kpi"
          style={{ "--c": "#d97706" } as React.CSSProperties}
        >
          <div className="k-label">최고 피크 dB SPL (기간 최대)</div>
          <div className="k-val">
            {topPeak
              ? `${num(uNum(topPeak.summary, "peak_db_max"), 1)} dB`
              : "-"}
          </div>
          <div className="k-sub">
            {topPeak
              ? `${topPeak.name || topPeak.mac} · @ ${num(uNum(topPeak.summary, "peak_khz"), 1)} kHz`
              : "집계된 데이터 없음"}
          </div>
        </div>
        <div
          className="d2-kpi"
          style={{ "--c": "#64748b" } as React.CSSProperties}
        >
          <div className="k-label">바닥 잡음 최고 (기간 Leq)</div>
          <div className="k-val">
            {topFloor
              ? `${num(uNum(topFloor.summary, "floor_db"), 1)} dB`
              : "-"}
          </div>
          <div className="k-sub">
            {topFloor
              ? `${topFloor.name || topFloor.mac} (${topFloor.location || topFloor.mac})`
              : "집계된 데이터 없음"}
          </div>
        </div>
        <div
          className="d2-kpi"
          style={{ "--c": "#0d9488" } as React.CSSProperties}
        >
          <div className="k-label">ΔdB 기준 기간</div>
          <div className="k-val">{d?.baseline_days ?? 7}일</div>
          <div className="k-sub">
            <button
              type="button"
              className="link"
              onClick={() => setBaselineOpen(true)}
            >
              기준 기간 설정 / 센서별 초기화 →
            </button>
          </div>
        </div>
      </div>

      <section className="d2-panel">
        <div
          className="row center"
          style={{ justifyContent: "space-between", marginBottom: 6 }}
        >
          <h2 style={{ fontSize: 15 }}>
            센서별 비교 (높은 순 · 누르면 그 센서 카드로)
          </h2>
          <Seg<UltraBarMetric>
            value={barMetric}
            onChange={setBarMetric}
            options={[
              ["delta_peak_db", "기준 대비 Δ피크"],
              ["peak_db", "피크 dB"],
              ["floor_db", "바닥 잡음"],
              ["band_mid_db", "35~50 kHz (참고)"],
            ]}
          />
        </div>
        <UltraBars
          sensors={sensors}
          metric={barMetric}
          loading={data.loading}
          onPick={(s) => go(s.mac)}
        />
      </section>

      {sensors.length > 0 ? (
        <div className="dash-sensor-grid">
          {sensors.map((s) => (
            <UltraCard
              key={s.mac}
              sensor={s}
              flash={flash === s.mac}
              onOpen={() => onFocus(s.mac)}
            />
          ))}
        </div>
      ) : (
        !data.loading && (
          <section className="d2-panel">
            <Empty>
              이름이 등록된 초음파 센서가 없습니다. 장치 화면에서 센서 이름을
              등록하세요.
            </Empty>
          </section>
        )
      )}

      {sel && (
        <UltraDetail
          base={sel}
          initialPeriod={period}
          onClose={() => onFocus("")}
          onChanged={data.reload}
        />
      )}
      {baselineOpen && (
        <BaselineModal
          sensors={sensors}
          onClose={() => setBaselineOpen(false)}
          onSaved={data.reload}
        />
      )}
    </>
  );
}

/** 선택한 지표(`delta_peak_db`/`peak_db`/`floor_db`/`band_mid_db`) 기준으로 초음파 센서들을 내림차순 막대 그래프로 비교한다. */
function UltraBars({
  sensors,
  metric,
  loading,
  onPick,
}: {
  sensors: UltraSensorStats[];
  metric: UltraBarMetric;
  loading: boolean;
  onPick: (s: UltraSensorStats) => void;
}) {
  const meta = ULTRA_BAR[metric];
  const rows = sensors
    .map((s) => ({ s, v: uNum(s.summary, metric) }))
    .filter((r): r is { s: UltraSensorStats; v: number } => r.v != null)
    .sort((a, b) => b.v - a.v);
  if (!rows.length)
    return (
      <Empty>
        {loading
          ? "불러오는 중…"
          : "선택한 기간에 집계된 초음파 통계가 없습니다."}
      </Empty>
    );
  const vals = rows.map((r) => r.v);
  const minVal = Math.min(...vals);
  const maxVal = Math.max(...vals);
  // ΔdB는 0을 기준으로 -3~+3 dB 이상을 보이고, dB 값은 최솟값 아래 5 dB부터 막대를 그린다(기존과 같음).
  const floor = meta.delta
    ? Math.min(-3, Math.floor(minVal - 1))
    : Math.min(0, Math.floor(minVal - 5));
  const ceil = meta.delta
    ? Math.max(3, Math.ceil(maxVal + 1))
    : Math.max(floor + 10, Math.ceil(maxVal + 5));
  return (
    <div className="bar-chart">
      {rows.map(({ s, v }) => {
        const pct = Math.max(
          6,
          Math.min(100, ((v - floor) / (ceil - floor)) * 100),
        );
        const text = meta.delta ? `${signed(v)} dB` : `${num(v, 1)} dB`;
        const extra =
          metric === "peak_db"
            ? ` @ ${num(uNum(s.summary, "peak_khz"), 1)}k`
            : "";
        return (
          <div
            key={s.mac}
            className="bar-col"
            onClick={() => onPick(s)}
            title={`${s.name || s.mac} (${s.mac}) · ${meta.label} ${text}${extra}${meta.delta && s.baseline?.collecting ? " · 기준 수집 중" : ""}`}
          >
            <span className={`bar-val ${meta.delta ? deltaClass(v) : ""}`}>
              {text}
            </span>
            <div className="bar-track">
              <div
                className={`bar-fill ${meta.fill}`}
                style={{ height: `${pct}%` }}
              />
            </div>
            <span className="bar-name">{s.name || s.mac}</span>
            <span className="bar-mac">{s.location || s.mac}</span>
          </div>
        );
      })}
    </div>
  );
}

/** 단일 초음파 센서의 최근 1시간·기간 요약 칩, 대역 참고 상자, 피크/바닥 및 ΔdB 미니 차트를 표시하는 카드. */
function UltraCard({
  sensor: s,
  flash,
  onOpen,
}: {
  sensor: UltraSensorStats;
  flash: boolean;
  onOpen: () => void;
}) {
  const navigate = useNavigate();
  const sum = s.summary;
  const lat = s.latest;
  const labels = useMemo(
    () => s.series.map((p) => p.label || pointLabel(p.bucket)),
    [s.series],
  );
  const level = useMemo(() => levelSeries(s.series), [s.series]);
  const delta = useMemo(() => deltaSeries(s.series), [s.series]);
  return (
    <article data-card={s.mac} className={`dash-sc${flash ? " focus" : ""}`}>
      <div className="s-head">
        <h3 onClick={onOpen} title="이 센서 통계 크게 보기">
          {s.name || s.mac}
        </h3>
        <small className="muted mono">
          {s.mac}
          {s.location ? ` · ${s.location}` : ""}
        </small>
        <span className="grow" />
        <button type="button" className="ghost small" onClick={onOpen}>
          + 자세히
        </button>
        <button
          type="button"
          className="ghost small"
          onClick={() => navigate(`/models?mac=${encodeURIComponent(s.mac)}`)}
        >
          진단모델 →
        </button>
      </div>
      {!sum ? (
        <div className="mini-empty">
          이 기간에 집계된 통계가 없습니다.
          {lat
            ? ` (최근 집계: ${pointLabel(lat.hour)} · 피크 ${num(lat.peak_db, 1)} dB)`
            : ""}
        </div>
      ) : (
        <>
          <div className="sc-stats">
            <div className="sc-pill">
              <span>최근 1시간 피크 (Leq)</span>
              <b>
                {lat ? `${num(lat.peak_db, 1)} dB` : "-"}{" "}
                {lat && (
                  <em className={deltaClass(lat.delta_peak_db)}>
                    {signed(lat.delta_peak_db)}
                  </em>
                )}
              </b>
              <small>
                {lat
                  ? `${pointLabel(lat.hour)} (${lat.packet_count}건) · @ ${num(lat.peak_khz, 1)} kHz`
                  : "-"}
              </small>
            </div>
            <div className="sc-pill">
              <span>기간 피크 Leq · 기준 대비</span>
              <b>
                {num(sum.peak_db, 1)} dB{" "}
                <em className={deltaClass(sum.delta_peak_db)}>
                  {signed(sum.delta_peak_db)}
                </em>
              </b>
              <small>
                L10 {num(sum.peak_l10, 1)} · L90 {num(sum.peak_l90, 1)} · 최대{" "}
                {num(sum.peak_db_max, 1)} dB @ {num(sum.peak_khz, 1)} kHz
              </small>
            </div>
            <div className="sc-pill">
              <span>바닥 잡음 · 피크 돌출</span>
              <b>
                {num(sum.floor_db, 1)} dB{" "}
                <em className={deltaClass(sum.delta_floor_db)}>
                  {signed(sum.delta_floor_db)}
                </em>
              </b>
              <small>
                피크가 바닥보다 {num(sum.prominence_db, 1)} dB 높음 · 패킷{" "}
                {sum.packet_count.toLocaleString()}건
              </small>
            </div>
          </div>
          <div className="base-line">{baselineText(s)}</div>
          <div
            className="band-row"
            title="합산 값은 바닥 잡음이 대부분이라 참고로만 봅니다"
          >
            <div className="band-box ref">
              <span>전체 합산 (참고)</span>
              <b>{num(sum.overall_db, 1)} dB</b>
            </div>
            <div className="band-box">
              <span>25~35 kHz (참고)</span>
              <b>{num(uNum(sum, "band_low_db"), 1)} dB</b>
            </div>
            <div className="band-box mid">
              <span>35~50 kHz (참고)</span>
              <b>{num(uNum(sum, "band_mid_db"), 1)} dB</b>
            </div>
            <div className="band-box high">
              <span>50~88.8 kHz (참고)</span>
              <b>{num(uNum(sum, "band_high_db"), 1)} dB</b>
            </div>
          </div>
          {s.series.length > 0 && (
            <div className="mini-charts">
              <div className="mini-box">
                <h4>피크 dB (Leq · L10 · L90) · 바닥 잡음</h4>
                <MiniChart
                  labels={labels}
                  series={level}
                  legend
                  unit="dB"
                  height={150}
                />
              </div>
              <div className="mini-box">
                <h4>기준 대비 변화 ΔdB</h4>
                <MiniChart
                  labels={labels}
                  series={delta}
                  legend
                  unit="dB"
                  delta
                  signed
                  height={150}
                />
              </div>
            </div>
          )}
        </>
      )}
    </article>
  );
}

type UltraView = "level" | "delta" | "freq" | "bands";

/**
 * 단일 초음파 센서의 4종 뷰(피크·바닥 dB / 기준 대비 ΔdB / 피크 주파수 / 합산·대역) 인터랙티브 차트,
 * 기준 기간 재설정(reset/auto), 시간·일별 상세 통계 표를 제공하는 모달.
 */
function UltraDetail({
  base,
  initialPeriod,
  onClose,
  onChanged,
}: {
  base: UltraSensorStats;
  initialPeriod: Period;
  onClose: () => void;
  onChanged: () => void;
}) {
  const { canOperate } = useAuth();
  const [view, setView] = useState<UltraView>("level");
  const [period, setPeriod] = useState<Period>(initialPeriod);
  const [bucket, setBucket] = useState<Bucket>(
    initialPeriod === "24h" ? "hour" : "day",
  );
  const data = useLoad(
    (signal) =>
      api.get<UltraStats>(
        `/api/stats/ultrasonic${qs({ period, mac: base.mac, bucket })}`,
        { signal },
      ),
    [base.mac, period, bucket],
  );
  const { busy, run } = useAction();
  const sensor = data.data?.sensors[0] || null;
  const series = useMemo(() => sensor?.series || [], [sensor]);
  const sum = sensor?.summary;

  const chartSeries = useMemo<SeriesSpec[]>(() => {
    const pts = (key: string) =>
      series
        .map((p) => ({ x: parseLocal(p.bucket), y: uNum(p, key) ?? NaN }))
        .filter((p) => Number.isFinite(p.x));
    const xs = series.map((p) => parseLocal(p.bucket)).filter(Number.isFinite);
    const line = (y: number | null | undefined) =>
      y == null ? [] : spanLine(xs, y, bucket);
    if (view === "level") {
      const out: SeriesSpec[] = [
        {
          label: "피크 Leq",
          points: pts("peak_db"),
          color: "#d97706",
          width: 2,
          point: 3,
        },
        {
          label: "피크 최대",
          points: pts("peak_db_max"),
          color: "#7f1d1d",
          dashed: true,
          width: 1.2,
          point: 2,
        },
        {
          label: "피크 L10",
          points: pts("peak_l10"),
          color: "#dc2626",
          dashed: true,
          width: 1.3,
        },
        {
          label: "피크 L90",
          points: pts("peak_l90"),
          color: "#f59e0b",
          dashed: true,
          width: 1.3,
        },
        {
          label: "바닥 잡음",
          points: pts("floor_db"),
          color: "#64748b",
          width: 1.8,
          point: 3,
        },
      ];
      if (sensor?.baseline?.peak_db != null)
        out.push({
          label: "기준 피크",
          points: line(sensor.baseline.peak_db),
          color: "#d97706",
          dashed: true,
          width: 1,
        });
      if (sensor?.baseline?.floor_db != null)
        out.push({
          label: "기준 바닥",
          points: line(sensor.baseline.floor_db),
          color: "#64748b",
          dashed: true,
          width: 1,
        });
      return out;
    }
    if (view === "delta") {
      return [
        {
          label: "Δ피크",
          points: pts("delta_peak_db"),
          color: "#d97706",
          width: 2,
          point: 3,
        },
        {
          label: "Δ바닥",
          points: pts("delta_floor_db"),
          color: "#64748b",
          width: 1.7,
          point: 3,
        },
        {
          label: "0 dB",
          points: line(0),
          color: "#dc2626",
          dashed: true,
          width: 1,
        },
        {
          label: "+3 dB",
          points: line(3),
          color: "#c2410c",
          dashed: true,
          width: 1,
          hidden: true,
        },
        {
          label: "+6 dB",
          points: line(6),
          color: "#dc2626",
          dashed: true,
          width: 1,
          hidden: true,
        },
      ];
    }
    if (view === "bands") {
      return [
        {
          label: "전체 합산",
          points: pts("overall_db"),
          color: "#1f77b4",
          width: 2,
          point: 3,
        },
        {
          label: "25~35 kHz",
          points: pts("band_low_db"),
          color: "#2563eb",
          dashed: true,
          width: 1.6,
        },
        {
          label: "35~50 kHz",
          points: pts("band_mid_db"),
          color: "#0d9488",
          width: 2,
          point: 2,
        },
        {
          label: "50~88.8 kHz",
          points: pts("band_high_db"),
          color: "#7c3aed",
          dashed: true,
          width: 1.6,
        },
      ];
    }
    return [
      {
        label: "최대 피크 주파수",
        points: pts("peak_khz"),
        color: "#ea580c",
        width: 2,
        point: 3.5,
      },
    ];
  }, [series, view, sensor, bucket]);

  const saveBase = (action: "reset" | "auto") =>
    run(
      () =>
        api.put("/api/stats/ultrasonic/baseline", { mac: base.mac, action }),
      action === "reset"
        ? "지금부터 기준을 다시 잡습니다."
        : "자동 기준(첫 집계 시각부터)으로 되돌렸습니다.",
    ).then((r) => {
      if (r !== undefined) {
        data.reload();
        onChanged();
      }
    });

  return (
    <Modal
      title={`${base.name || base.mac} (${base.mac}) · 초음파 상세 통계`}
      onClose={onClose}
      wide
    >
      <div className="muted small">
        {sum
          ? `${base.location ? `${base.location} · ` : ""}패킷 ${sum.packet_count.toLocaleString()}건 · 피크 Leq ${num(sum.peak_db, 1)} dB (Δ ${signed(sum.delta_peak_db)}) · 바닥 ${num(sum.floor_db, 1)} dB · 최대 피크 ${num(sum.peak_db_max, 1)} dB @ ${num(sum.peak_khz, 1)} kHz`
          : data.loading
            ? "불러오는 중…"
            : "선택한 기간에 집계된 데이터가 없습니다."}
      </div>
      <ErrorBox error={data.error} onRetry={data.reload} />
      <div className="row center" style={{ justifyContent: "space-between" }}>
        <Seg<UltraView>
          value={view}
          onChange={setView}
          options={[
            ["level", "피크 · 바닥 dB"],
            ["delta", "기준 대비 ΔdB"],
            ["freq", "피크 주파수 (kHz)"],
            ["bands", "합산·대역 (참고)"],
          ]}
        />
        <div className="row center">
          <Seg<Period>
            value={period}
            onChange={setPeriod}
            options={PERIODS.map((p) => [p.id, p.label])}
          />
          <Seg<Bucket>
            value={bucket}
            onChange={setBucket}
            options={[
              ["hour", "시간별"],
              ["day", "일별"],
            ]}
          />
        </div>
      </div>
      {sensor && (
        <div
          className="base-line row center"
          style={{ justifyContent: "space-between" }}
        >
          <span>{baselineText(sensor)}</span>
          {canOperate && (
            <span className="row center">
              <button
                type="button"
                className="ghost small"
                disabled={busy}
                onClick={() => void saveBase("reset")}
                title="설비 수리·센서 이동 뒤처럼 지금 상태를 새 정상으로 볼 때"
              >
                기준 다시 잡기 (지금부터)
              </button>
              <button
                type="button"
                className="ghost small"
                disabled={busy || !sensor.baseline?.manual}
                onClick={() => void saveBase("auto")}
              >
                자동 기준으로
              </button>
            </span>
          )}
        </div>
      )}
      <GraphCard
        title={
          view === "level"
            ? "추정 dB SPL 추이"
            : view === "delta"
              ? "기준 대비 ΔdB"
              : view === "freq"
                ? "최대 피크 주파수"
                : "합산·대역 dB (참고)"
        }
        series={chartSeries}
        xLabel={bucket === "hour" ? "시각" : "날짜"}
        yLabel={view === "delta" ? "ΔdB" : view === "freq" ? "kHz" : "dB SPL"}
        timeAxis={bucket}
        height={330}
        empty={data.loading ? "불러오는 중…" : "이 기간 값이 없습니다."}
      />
      <div className="table-wrap" style={{ maxHeight: 260 }}>
        <table className="data">
          <thead>
            <tr>
              <th>시각</th>
              <th className="num">패킷</th>
              <th className="num" title="에너지 평균">
                피크 Leq
              </th>
              <th className="num" title="상위 10% 값(간헐적으로 큰 소리)">
                L10
              </th>
              <th className="num" title="하위 10% 값(배경)">
                L90
              </th>
              <th className="num">피크 최대</th>
              <th className="num">피크 kHz</th>
              <th className="num" title="보정 전 스펙트럼 중앙값">
                바닥 잡음
              </th>
              <th className="num" title="피크 − 바닥 잡음">
                돌출
              </th>
              <th className="num">Δ피크</th>
              <th className="num">Δ바닥</th>
              <th className="num muted">합산</th>
              <th className="num muted">25~35k</th>
              <th className="num muted">35~50k</th>
              <th className="num muted">50~88.8k</th>
            </tr>
          </thead>
          <tbody>
            {[...series].reverse().map((p) => (
              <tr key={p.bucket}>
                <td>{p.label || pointLabel(p.bucket)}</td>
                <td className="num">{p.packet_count}</td>
                <td className="num">
                  <b>{num(p.peak_db, 2)}</b>
                </td>
                <td className="num">{num(p.peak_l10, 1)}</td>
                <td className="num">{num(p.peak_l90, 1)}</td>
                <td className="num">{num(p.peak_db_max, 2)}</td>
                <td className="num">{num(p.peak_khz, 1)}</td>
                <td className="num">{num(p.floor_db, 2)}</td>
                <td className="num">{num(p.prominence_db, 1)}</td>
                <td className={`num ${deltaClass(p.delta_peak_db)}`}>
                  {signed(p.delta_peak_db)}
                </td>
                <td className={`num ${deltaClass(p.delta_floor_db)}`}>
                  {signed(p.delta_floor_db)}
                </td>
                <td className="num muted">{num(p.overall_db, 2)}</td>
                <td className="num muted">{num(uNum(p, "band_low_db"), 2)}</td>
                <td className="num muted">{num(uNum(p, "band_mid_db"), 2)}</td>
                <td className="num muted">{num(uNum(p, "band_high_db"), 2)}</td>
              </tr>
            ))}
            {!series.length && (
              <tr>
                <td
                  colSpan={15}
                  className="muted"
                  style={{ textAlign: "center", padding: 14 }}
                >
                  {data.loading
                    ? "불러오는 중…"
                    : "선택한 기간에 집계된 통계가 없습니다."}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </div>
    </Modal>
  );
}

/** 전체 초음파 센서의 ΔdB 기준 기간 일수(ADMIN) 및 센서별 기준 시점 재시작·자동 복원(OPERATOR+)을 관리하는 모달. */
function BaselineModal({
  sensors,
  onClose,
  onSaved,
}: {
  sensors: UltraSensorStats[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const { isAdmin, canOperate } = useAuth();
  const setting = useLoad(
    (signal) =>
      api.get<{ days: number; starts: Record<string, string> }>(
        "/api/stats/ultrasonic/baseline",
        { signal },
      ),
    [],
  );
  const [days, setDays] = useState("");
  const { busy, run } = useAction();
  const save = (body: Record<string, unknown>, text: string) =>
    run(() => api.put("/api/stats/ultrasonic/baseline", body), text).then(
      (r) => {
        if (r !== undefined) {
          setting.reload();
          onSaved();
        }
      },
    );
  return (
    <Modal title="ΔdB 기준 기간" onClose={onClose} wide>
      <div className="note">
        ΔdB는 센서마다 정한 기준 기간(첫 수신부터 N일, 또는 수동으로 다시 시작한
        시점부터 N일)의 피크·바닥 dB와 비교한 값입니다. 설비 정비 뒤에는
        '지금부터 다시'로 기준을 새로 잡으세요.
      </div>
      {isAdmin && (
        <div className="row">
          <label className="field">
            <span>기준 기간 일수 (1~90, 전체 센서)</span>
            <input
              type="number"
              min={1}
              max={90}
              placeholder={String(setting.data?.days ?? 7)}
              value={days}
              onChange={(e) => setDays(e.target.value)}
            />
          </label>
          <button
            type="button"
            disabled={busy || !days}
            onClick={() =>
              void save(
                { days: Number(days) },
                "기준 기간 일수를 저장했습니다.",
              )
            }
          >
            저장
          </button>
        </div>
      )}
      <div className="table-wrap" style={{ maxHeight: 420 }}>
        <table className="data">
          <thead>
            <tr>
              <th>센서</th>
              <th>기준 기간</th>
              <th>수동 시작</th>
              {canOperate && <th />}
            </tr>
          </thead>
          <tbody>
            {sensors.map((s) => (
              <tr key={s.mac}>
                <td>{s.name || s.mac}</td>
                <td>{baselineText(s)}</td>
                <td>
                  {setting.data?.starts[s.mac]
                    ? fmtTime(setting.data.starts[s.mac])
                    : "-"}
                </td>
                {canOperate && (
                  <td>
                    <button
                      type="button"
                      className="small"
                      disabled={busy}
                      onClick={() =>
                        void save(
                          { mac: s.mac, action: "reset" },
                          `${s.mac} 기준을 지금부터 다시 잡습니다.`,
                        )
                      }
                    >
                      지금부터 다시
                    </button>{" "}
                    <button
                      type="button"
                      className="small ghost"
                      disabled={busy || !setting.data?.starts[s.mac]}
                      onClick={() =>
                        void save(
                          { mac: s.mac, action: "auto" },
                          `${s.mac} 기준을 자동(첫 수신)으로 되돌렸습니다.`,
                        )
                      }
                    >
                      자동으로
                    </button>
                  </td>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </Modal>
  );
}
