/** 화면 표기 공통(시각은 서버 KST 문자열을 그대로 줄여 보인다). */

/** "2026-12-15T13:12:55.623+09:00" · "2026-12-15 13:12:55.623" → "2026-12-15 13:12:55" */
export function fmtTime(value: string | null | undefined, withSeconds = true): string {
  if (!value) return "-";
  const text = String(value).replace("T", " ");
  const main = text.slice(0, withSeconds ? 19 : 16);
  return main || "-";
}

/** 짧은 시각: "12-15 13:12" */
export function fmtShort(value: string | null | undefined): string {
  if (!value) return "-";
  const text = String(value).replace("T", " ");
  return text.length >= 16 ? text.slice(5, 16) : text;
}

/** 지금부터 몇 분 전인지. */
export function ago(value: string | null | undefined): string {
  if (!value) return "-";
  const t = Date.parse(String(value).replace(" ", "T"));
  if (!Number.isFinite(t)) return "-";
  const sec = Math.max(0, Math.round((Date.now() - t) / 1000));
  if (sec < 60) return `${sec}초 전`;
  if (sec < 3600) return `${Math.floor(sec / 60)}분 전`;
  if (sec < 86400) return `${Math.floor(sec / 3600)}시간 전`;
  return `${Math.floor(sec / 86400)}일 전`;
}

export function num(value: number | null | undefined, digits = 2): string {
  if (value === null || value === undefined || !Number.isFinite(Number(value))) return "-";
  return Number(value).toLocaleString("en-US", { minimumFractionDigits: digits, maximumFractionDigits: digits });
}

export function signed(value: number | null | undefined, digits = 1): string {
  if (value === null || value === undefined || !Number.isFinite(Number(value))) return "-";
  const v = Number(value);
  return `${v > 0 ? "+" : ""}${v.toFixed(digits)}`;
}

/** 표시 이름이 없으면 MAC. */
export function deviceLabel(name: string | null | undefined, mac: string): string {
  const text = (name || "").trim();
  return text ? `${text} (${mac})` : mac;
}

export const STATE_LABEL: Record<string, string> = {
  alarm: "위험",
  lost: "미수신",
  warn: "경고",
  late: "지연",
  caution: "주의",
  good: "양호",
  ok: "정상",
  idle: "확인 불가",
};

/** 심각도 순서(DDL 2장 4번). */
export const STATE_ORDER = ["alarm", "lost", "warn", "late", "caution", "good", "ok", "idle"];

export const ROLE_LABEL: Record<string, string> = {
  ADMIN: "관리자",
  OPERATOR: "운영자",
  VIEWER: "조회자",
};

export const SENSOR_LABEL: Record<string, string> = {
  ADXL: "MEMS(ADXL)",
  PIEZO: "PIEZO",
  ULTRASONIC: "초음파",
};

/** 오늘 날짜 YYYY-MM-DD(KST 브라우저 기준). */
export function today(offsetDays = 0): string {
  const d = new Date(Date.now() + offsetDays * 86400000);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}
