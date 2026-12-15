/**
 * spring-api 호출 래퍼.
 * - 세션: JSESSIONID(HttpOnly) 쿠키. 같은 오리진이라 credentials: "same-origin"으로 충분하다.
 * - CSRF: 서버가 내려준 XSRF-TOKEN 쿠키 값을 변경 요청마다 X-XSRF-TOKEN 헤더로 보낸다.
 * - 오류: RFC 7807 ProblemDetail({title, status, detail, code})을 ApiError로 바꾼다.
 * - 401: 등록된 onUnauthorized(로그인 화면 이동)를 부른다. 로그인·me 확인 요청은 예외.
 */

export class ApiError extends Error {
  status: number;
  code: string;
  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

let unauthorizedHandler: (() => void) | null = null;

export function onUnauthorized(handler: (() => void) | null): void {
  unauthorizedHandler = handler;
}

function readCookie(name: string): string {
  const prefix = `${name}=`;
  for (const part of document.cookie.split(";")) {
    const item = part.trim();
    if (item.startsWith(prefix)) return decodeURIComponent(item.slice(prefix.length));
  }
  return "";
}

async function ensureCsrf(): Promise<string> {
  let token = readCookie("XSRF-TOKEN");
  if (!token) {
    await fetch("/api/auth/csrf", { credentials: "same-origin" });
    token = readCookie("XSRF-TOKEN");
  }
  return token;
}

export interface RequestOptions {
  /** true면 401이어도 로그인 화면으로 보내지 않는다(로그인 상태 확인용). */
  quiet401?: boolean;
  signal?: AbortSignal;
}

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
    if (res.status === 502 || res.status === 503 || res.status === 504) {
      message = "서버(계산·수집 서비스)에 연결할 수 없습니다. 잠시 후 다시 시도하세요.";
    }
  }
  return new ApiError(res.status, code, message);
}

async function send<T>(method: string, path: string, body?: unknown, opts: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = { Accept: "application/json" };
  let payload: BodyInit | undefined;
  if (body instanceof FormData) {
    payload = body;
  } else if (body !== undefined) {
    headers["Content-Type"] = "application/json";
    payload = JSON.stringify(body);
  }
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
  if (res.status === 401 && !opts.quiet401 && unauthorizedHandler) unauthorizedHandler();
  if (!res.ok) throw await toError(res);
  if (res.status === 204) return undefined as T;
  const text = await res.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

export const api = {
  get: <T>(path: string, opts?: RequestOptions) => send<T>("GET", path, undefined, opts),
  post: <T>(path: string, body?: unknown, opts?: RequestOptions) => send<T>("POST", path, body ?? {}, opts),
  put: <T>(path: string, body?: unknown, opts?: RequestOptions) => send<T>("PUT", path, body ?? {}, opts),
  patch: <T>(path: string, body?: unknown, opts?: RequestOptions) => send<T>("PATCH", path, body ?? {}, opts),
  del: <T>(path: string, opts?: RequestOptions) => send<T>("DELETE", path, undefined, opts),
};

/** 쿼리 문자열. 빈 값(undefined·null·"")은 뺀다. */
export function qs(params: Record<string, unknown>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === "") continue;
    search.set(key, String(value));
  }
  const text = search.toString();
  return text ? `?${text}` : "";
}

/** 오류를 사람이 읽을 문장으로. */
export function errorText(err: unknown): string {
  if (err instanceof ApiError) return err.message;
  if (err instanceof Error) return err.message;
  return String(err);
}
