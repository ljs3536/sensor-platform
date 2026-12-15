/** 기존 site.js의 센서 종류별 SVG 아이콘(초음파/MEMS/PIEZO)과 배터리 표시 컴포넌트. */

export function SensorKindSvg({ kind }: { kind: string }) {
  const k = (kind || "").toUpperCase();
  if (k.startsWith("ULTRA")) {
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
    return (
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <polyline points="2 12 6 12 9 4 13 20 16 10 18 12 22 12" />
      </svg>
    );
  }
  return (
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <circle cx="12" cy="12" r="2.5" fill="currentColor" />
      <path d="M12 3v4M12 17v4M3 12h4M17 12h4" />
    </svg>
  );
}

export function parseBatteryLevel(raw?: string | null): number | null {
  if (!raw) return null;
  const n = Number(String(raw).replace(/[^0-9.+-]/g, ""));
  return Number.isFinite(n) ? n : null;
}

export function isLowBattery(raw?: string | null): boolean {
  const n = parseBatteryLevel(raw);
  return n !== null && n <= 3;
}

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
