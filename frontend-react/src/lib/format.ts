/**
 * 화면 표기용 날짜·숫자·라벨 포매팅 공통 유틸리티.
 * - 담당 기능: 서버 KST 시각 문자열 축약, 상대 경과 시간(`ago`), 숫자·부호 포맷, 장치 표시명 조합, 상태·역할·센서 한글 매핑 테이블.
 * - 주요 사용처: 모든 페이지 및 UI 배지 컴포넌트.
 */

/**
 * ISO/공백 구분 시각 문자열을 화면 표시용으로 정리한다.
 * 예: `"2026-12-15T13:12:55.623+09:00"` · `"2026-12-15 13:12:55.623"` → `"2026-12-15 13:12:55"` (`withSeconds=false`면 분까지만).
 */
export function fmtTime(value: string | null | undefined, withSeconds = true): string {
  if (!value) return "-";
  const text = String(value).replace("T", " ");
  const main = text.slice(0, withSeconds ? 19 : 16);
  return main || "-";
}

/** 시각 문자열에서 월-일 시:분만 잘라 짧은 형식으로 반환한다(예: `"12-15 13:12"`). */
export function fmtShort(value: string | null | undefined): string {
  if (!value) return "-";
  const text = String(value).replace("T", " ");
  return text.length >= 16 ? text.slice(5, 16) : text;
}

/** 주어진 시각이 현재로부터 얼마나 지났는지 한국어 상대 표현(`N초 전` · `N분 전` · `N시간 전` · `N일 전`)으로 반환한다. */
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

/** 숫자를 천 단위 콤마와 고정 소수 자릿수(`digits`)로 포맷한다. 값이 없거나 유한하지 않으면 `"-"`. */
export function num(value: number | null | undefined, digits = 2): string {
  if (value === null || value === undefined || !Number.isFinite(Number(value))) return "-";
  return Number(value).toLocaleString("en-US", { minimumFractionDigits: digits, maximumFractionDigits: digits });
}

/** 변화량(ΔdB 등)을 양수 앞 `+` 부호를 포함해 소수 자릿수(`digits`)로 포맷한다. */
export function signed(value: number | null | undefined, digits = 1): string {
  if (value === null || value === undefined || !Number.isFinite(Number(value))) return "-";
  const v = Number(value);
  return `${v > 0 ? "+" : ""}${v.toFixed(digits)}`;
}

/** 장치 표시 이름과 MAC을 조합한다. 표시 이름이 비어 있으면 MAC만 반환한다. */
export function deviceLabel(name: string | null | undefined, mac: string): string {
  const text = (name || "").trim();
  return text ? `${text} (${mac})` : mac;
}

/** 센서 현황 상태 코드(`SiteStateName`) → 한글 표시 라벨 매핑. */
export const STATE_LABEL: Record<string, string> = {
  alarm: "위험",
  lost: "미수신",
  warn: "경고",
  ai_warn: "AI 이상",
  caution: "주의",
  good: "양호",
  ok: "정상",
  // 지금은 쓰지 않는 상태. 예전 알림 이력을 표시할 때만 필요하다.
  late: "지연",
  idle: "확인 불가",
};

/** 미수신인 이유(`link`) 표시. 실제 수신 끊김(`lost`)은 상태 이름으로 충분해 넣지 않는다. */
export const LINK_NOTE: Record<string, string> = {
  stopped: "정지됨",
  none: "수신 이력 없음",
  pending: "판정 전",
};

/** 센서 상태의 심각도 우선순위 순서(DDL 2장 4번 기준). */
export const STATE_ORDER = ["alarm", "lost", "warn", "ai_warn", "caution", "good", "ok"];

/** 기본 시스템 역할 코드 → 한글 표시명 폴백 매핑(동적 역할명이 없을 때 사용). */
export const ROLE_LABEL: Record<string, string> = {
  ADMIN: "관리자",
  OPERATOR: "운영자",
  VIEWER: "조회자",
};

/** 센서 종류 코드 → 화면 표시용 한글 라벨 매핑. */
export const SENSOR_LABEL: Record<string, string> = {
  ADXL: "MEMS(ADXL)",
  PIEZO: "PIEZO",
  ULTRASONIC: "초음파",
};

/** 브라우저 로컬 날짜 기준 오늘(또는 `offsetDays`일 전/후)을 `YYYY-MM-DD` 형식으로 반환한다. */
export function today(offsetDays = 0): string {
  const d = new Date(Date.now() + offsetDays * 86400000);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}
