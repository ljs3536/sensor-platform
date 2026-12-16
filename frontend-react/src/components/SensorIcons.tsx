/**
 * 센서 종류별 SVG 아이콘 및 배터리 잔량 시각화 컴포넌트 모음(기존 site.js 이식).
 * - 담당 기능: 초음파/PIEZO/MEMS(ADXL) SVG 아이콘 렌더링, 배터리 문자열 수치 파싱, 저전력 판별 및 게이지 배지 표시.
 * - 주요 사용처: `pages/SitePage.tsx`, `components/PlanEditor.tsx`.
 */

/**
 * 센서 종류(`ULTRASONIC` / `PIEZO` / 기본 `ADXL`·MEMS)에 맞는 인라인 SVG 아이콘을 렌더링한다.
 */
export function SensorKindSvg({ kind }: { kind: string }) {
  const k = (kind || "").toUpperCase();
  if (k.startsWith("ULTRA")) {
    // 초음파: 수직 스펙트럼 막대 파형 아이콘
    return (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <path d="M5 9v6" />
        <path d="M9 6v12" />
        <path d="M13 4v16" />
        <path d="M17 7v10" />
        <path d="M21 10v4" />
      </svg>
    );
  }
  if (k.startsWith("PIEZO")) {
    // PIEZO: 진동 펄스 파형 아이콘
    return (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <polyline points="2 12 6 12 9 4 13 20 16 10 18 12 22 12" />
      </svg>
    );
  }
  // MEMS(ADXL) 기본: 3축 조준 십자 아이콘
  return (
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <circle cx="12" cy="12" r="2.5" fill="currentColor" />
      <path d="M12 3v4M12 17v4M3 12h4M17 12h4" />
    </svg>
  );
}

/** 배터리 원시 문자열(예: `"8"`, `"80%"`, `"3.6V"`)에서 숫자 값만 추출한다. */
export function parseBatteryLevel(raw?: string | null): number | null {
  if (!raw) return null;
  const n = Number(String(raw).replace(/[^0-9.+-]/g, ""));
  return Number.isFinite(n) ? n : null;
}

/** 배터리 잔량 수치가 저전력 임계치(3 이하)인지 판별한다. */
export function isLowBattery(raw?: string | null): boolean {
  const n = parseBatteryLevel(raw);
  return n !== null && n <= 3;
}

/**
 * 배터리 게이지 바 및 수치를 표시하는 배지 컴포넌트.
 * 0~10 스케일 값은 10배해 백분율로 환산하고, 3 이하이면 저전력 강조 스타일(`low`)을 적용한다.
 */
export function BatteryBadge({ value }: { value?: string | null }) {
  const n = parseBatteryLevel(value);
  if (n === null) return null;
  const pct = n <= 10 ? Math.max(0, Math.min(100, n * 10)) : Math.max(0, Math.min(100, n));
  const low = n <= 3;
  return (
    <span className="list-battery" title={`배터리 ${value}`}>
      <span className={`battery${low ? " low" : ""}`}>
        <i style={{ width: `${pct}%` }} />
      </span>
      <span className={`battery-num${low ? " low" : ""}`}>{value}</span>
    </span>
  );
}
