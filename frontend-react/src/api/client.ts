/**
 * spring-api HTTP 호출 공통 클라이언트.
 * - 담당 기능: 동일 오리진 세션 쿠키 전송, CSRF 토큰 자동 발급·첨부, RFC 7807 ProblemDetail 오류 변환, 401 전역 핸들링.
 * - 주요 연동 API: `/api/auth/csrf` 및 전체 `/api/*` 백엔드 엔드포인트.
 * - 세션: JSESSIONID(HttpOnly) 쿠키. 같은 오리진이라 credentials: "same-origin"으로 충분하다.
 * - CSRF: 서버가 내려준 XSRF-TOKEN 쿠키 값을 변경 요청마다 X-XSRF-TOKEN 헤더로 보낸다.
 * - 오류: RFC 7807 ProblemDetail({title, status, detail, code})을 ApiError로 바꾼다.
 * - 401: 등록된 onUnauthorized(로그인 화면 이동)를 부른다. 로그인·me 확인 요청은 예외.
 */

/**
 * 백엔드 API 오류를 표현하는 커스텀 예외 클래스.
 * HTTP 상태 코드(`status`)와 백엔드 에러 코드(`code`)를 함께 보존한다.
 */
export class ApiError extends Error {
  /** HTTP 응답 상태 코드(네트워크 단절 시 0) */
  status: number;
  /** 백엔드 ProblemDetail의 커스텀 오류 코드 또는 `HTTP_<status>` / `NETWORK` */
  code: string;
  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

/** 401 응답 수신 시 실행할 전역 콜백(AuthProvider에서 등록). */
let unauthorizedHandler: (() => void) | null = null;
/** 403 FORBIDDEN_ROLE 응답·WS 4403 수신 시 권한 재조회 콜백(AuthProvider에서 등록). */
let forbiddenRoleHandler: (() => void) | null = null;

/**
 * 401 Unauthorized 응답 발생 시 호출될 전역 핸들러를 등록하거나 해제한다.
 */
export function onUnauthorized(handler: (() => void) | null): void {
  unauthorizedHandler = handler;
}

/**
 * 403 FORBIDDEN_ROLE 또는 WebSocket 4403 감지 시 호출될 전역 핸들러를 등록하거나 해제한다.
 */
export function onForbiddenRole(handler: (() => void) | null): void {
  forbiddenRoleHandler = handler;
}

/** WebSocket 등 HTTP 클라이언트 외부에서 401(세션 만료)을 알릴 때 호출한다. */
export function notifyUnauthorized(): void {
  if (unauthorizedHandler) unauthorizedHandler();
}

/** WebSocket 4403 등 HTTP 클라이언트 외부에서 역할 권한 변경을 알릴 때 호출한다. */
export function notifyForbiddenRole(): void {
  if (forbiddenRoleHandler) forbiddenRoleHandler();
}

/** 브라우저 쿠키 문자열(`document.cookie`)에서 지정한 이름의 쿠키 값을 디코딩해 읽는다. */
function readCookie(name: string): string {
  const prefix = `${name}=`;
  for (const part of document.cookie.split(";")) {
    const item = part.trim();
    if (item.startsWith(prefix)) return decodeURIComponent(item.slice(prefix.length));
  }
  return "";
}

/**
 * 상태 변경 요청(POST/PUT/PATCH/DELETE) 전에 `XSRF-TOKEN` 쿠키가 존재하도록 보장한다.
 * 쿠키가 없으면 `/api/auth/csrf`를 호출해 새 CSRF 토큰을 발급받는다.
 */
async function ensureCsrf(): Promise<string> {
  let token = readCookie("XSRF-TOKEN");
  if (!token) {
    await fetch("/api/auth/csrf", { credentials: "same-origin" });
    token = readCookie("XSRF-TOKEN");
  }
  return token;
}

/** API 요청별 부가 옵션. */
export interface RequestOptions {
  /** true면 401이어도 로그인 화면으로 보내지 않는다(로그인 상태 확인용). */
  quiet401?: boolean;
  /** 요청 취소를 위한 AbortSignal(주로 `useLoad` 언마운트/재요청 시 전달). */
  signal?: AbortSignal;
}

/**
 * 실패한 HTTP `Response`를 `ApiError`로 변환한다.
 * JSON 본문이 RFC 7807 ProblemDetail 형식이면 `code`·`detail`·`title`을 추출하고,
 * 게이트웨이 오류(502/503/504) 등 JSON 파싱 불가 시 안내 메시지를 제공한다.
 */
async function toError(res: Response): Promise<ApiError> {
  let code = `HTTP_${res.status}`;
  let message = res.statusText || "요청을 처리하지 못했습니다.";
  try {
    const body = await res.json();
    if (body && typeof body === "object") {
      if (body.code) code = String(body.code);
      if (body.detail) message = String(body.detail);
      else if (body.title) message = String(body.title);
    }
  } catch {
    // 프록시/업스트림 장애로 HTML 또는 빈 본문이 내려온 경우 사용자 친화적 메시지 반환
    if (res.status === 502 || res.status === 503 || res.status === 504) {
      message = "서버(계산·수집 서비스)에 연결할 수 없습니다. 잠시 후 다시 시도하세요.";
    }
  }
  return new ApiError(res.status, code, message);
}

/**
 * 공통 `fetch` 실행 함수.
 * - `FormData`는 브라우저가 boundary를 자동 설정하도록 `Content-Type`을 비워 두고, 일반 객체는 JSON 직렬화한다.
 * - 읽기 전용(GET/HEAD)이 아닌 요청에는 CSRF 토큰 헤더(`X-XSRF-TOKEN`)를 첨부한다.
 * - `AbortError`는 그대로 전파하고, 그 외 네트워크 오류는 `ApiError(0, "NETWORK", ...)`로 감싼다.
 */
async function send<T>(method: string, path: string, body?: unknown, opts: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = { Accept: "application/json" };
  let payload: BodyInit | undefined;
  if (body instanceof FormData) {
    payload = body;
  } else if (body !== undefined) {
    headers["Content-Type"] = "application/json";
    payload = JSON.stringify(body);
  }
  // 상태 변경 메서드는 Spring Security CSRF 검증 통과를 위해 X-XSRF-TOKEN 헤더를 포함한다.
  if (method !== "GET" && method !== "HEAD") {
    const token = await ensureCsrf();
    if (token) headers["X-XSRF-TOKEN"] = token;
  }
  let res: Response;
  try {
    res = await fetch(path, { method, headers, body: payload, credentials: "same-origin", signal: opts.signal });
  } catch (err) {
    if ((err as Error).name === "AbortError") throw err;
    throw new ApiError(0, "NETWORK", "서버에 연결할 수 없습니다. 네트워크 또는 서버 상태를 확인하세요.");
  }
  // 세션 만료(401) 감지 시 quiet401이 아니면 전역 로그인 이동 핸들러 실행
  if (res.status === 401 && !opts.quiet401 && unauthorizedHandler) unauthorizedHandler();
  if (!res.ok) {
    const err = await toError(res);
    if (err.status === 403 && err.code === "FORBIDDEN_ROLE" && forbiddenRoleHandler) {
      forbiddenRoleHandler();
    }
    throw err;
  }
  // 204 No Content 또는 빈 본문은 undefined 반환
  if (res.status === 204) return undefined as T;
  const text = await res.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

/** HTTP 메서드별 타입 안전 호출 헬퍼 객체. */
export const api = {
  get: <T>(path: string, opts?: RequestOptions) => send<T>("GET", path, undefined, opts),
  post: <T>(path: string, body?: unknown, opts?: RequestOptions) => send<T>("POST", path, body ?? {}, opts),
  put: <T>(path: string, body?: unknown, opts?: RequestOptions) => send<T>("PUT", path, body ?? {}, opts),
  patch: <T>(path: string, body?: unknown, opts?: RequestOptions) => send<T>("PATCH", path, body ?? {}, opts),
  del: <T>(path: string, opts?: RequestOptions) => send<T>("DELETE", path, undefined, opts),
};

/**
 * 객체를 URL 쿼리 문자열(`?k=v&...`)로 직렬화한다.
 * 값이 `undefined`, `null`, `""`인 항목은 자동으로 제외한다.
 */
export function qs(params: Record<string, unknown>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === "") continue;
    search.set(key, String(value));
  }
  const text = search.toString();
  return text ? `?${text}` : "";
}

/** 알 수 없는 예외 객체에서 사용자 화면에 표시할 오류 문구를 추출한다. */
export function errorText(err: unknown): string {
  if (err instanceof ApiError) return err.message;
  if (err instanceof Error) return err.message;
  return String(err);
}
