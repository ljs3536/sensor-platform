/**
 * 로그인 상태 및 동적 역할·페이지/탭 권한 컨텍스트.
 * - 담당 기능: 현재 로그인 사용자(`me`) 조회·로그인·로그아웃, 401 세션 만료 시 로그인 화면 이동,
 *   역할 기반 권한 판별(`isAdmin`, `canOperate`, `hasRole`, `hasPage`, `firstAllowedPath`).
 * - 주요 연동 API: `GET /api/auth/me`, `GET /api/auth/csrf`, `POST /api/auth/login`, `POST /api/auth/logout`.
 */
import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { api, onUnauthorized } from "../api/client";
import type { Me, Role } from "../api/types";

/** `AuthContext`가 하위 컴포넌트에 제공하는 인증 상태 및 권한 검사 인터페이스. */
interface AuthValue {
  /** 현재 로그인한 사용자 정보(미로그인 시 null) */
  me: Me | null;
  /** 초기 `/api/auth/me` 확인 완료 전까지 true */
  loading: boolean;
  /** CSRF 토큰 확보 후 로그인 요청을 수행하고 사용자 상태를 갱신 */
  login: (username: string, password: string) => Promise<Me>;
  /** 서버 세션 종료 후 로그인 화면으로 이동 */
  logout: () => Promise<void>;
  /** 현재 로그인 사용자 정보를 서버에서 다시 조회 */
  refresh: () => Promise<void>;
  /** 최고 관리자(ADMIN) 여부 */
  isAdmin: boolean;
  /** 제어·조작 권한(명령 전송, 학습/추론, 알림 확인 등) 보유 여부 */
  canOperate: boolean;
  /** 전달된 역할 코드 중 하나와 일치하는지 확인 */
  hasRole: (...roles: Role[]) => boolean;
  /** 전달된 페이지/탭 키 중 하나라도 접근 허용되어 있는지 확인 */
  hasPage: (...anyKeys: string[]) => boolean;
  /** 현재 사용자가 접근 가능한 첫 번째 기본 화면 경로를 반환 */
  firstAllowedPath: () => string;
}

const AuthContext = createContext<AuthValue | null>(null);

/**
 * 전역 인증 상태를 관리하고 하위 트리에 `AuthContext`를 공급하는 Provider 컴포넌트.
 */
export function AuthProvider({ children }: { children: ReactNode }) {
  const [me, setMe] = useState<Me | null>(null);
  const [loading, setLoading] = useState(true);
  const navigate = useNavigate();
  const location = useLocation();

  // 세션 확인 요청: 미로그인(401)이 정상 시나리오이므로 quiet401로 리다이렉트를 막고 me=null 처리한다.
  const refresh = useCallback(async () => {
    try {
      setMe(await api.get<Me>("/api/auth/me", { quiet401: true }));
    } catch {
      setMe(null);
    } finally {
      setLoading(false);
    }
  }, []);

  // 앱 최초 마운트 시 현재 세션 유효성을 확인한다.
  useEffect(() => {
    void refresh();
  }, [refresh]);

  // API 호출 중 401 응답이 발생하면 즉시 상태를 비우고 현재 경로를 next 파라미터로 넘겨 로그인 화면으로 보낸다.
  useEffect(() => {
    onUnauthorized(() => {
      setMe(null);
      if (!location.pathname.startsWith("/login")) {
        navigate(`/login?next=${encodeURIComponent(location.pathname + location.search)}`, { replace: true });
      }
    });
    return () => onUnauthorized(null);
  }, [navigate, location.pathname, location.search]);

  // 로그인 전 CSRF 토큰을 확보하고, 로그인 성공 후 세션 교체에 맞춰 새 CSRF 토큰을 다시 받아 둔다.
  const login = useCallback(async (username: string, password: string) => {
    await api.get("/api/auth/csrf", { quiet401: true });
    const user = await api.post<Me>("/api/auth/login", { username, password }, { quiet401: true });
    await api.get("/api/auth/csrf", { quiet401: true });
    setMe(user);
    return user;
  }, []);

  // 서버 로그아웃 실패 여부와 관계없이 클라이언트 상태를 초기화하고 로그인 화면으로 이동한다.
  const logout = useCallback(async () => {
    try {
      await api.post("/api/auth/logout", {}, { quiet401: true });
    } finally {
      setMe(null);
      navigate("/login", { replace: true });
    }
  }, [navigate]);

  // 사용자 역할과 동적 allowedPages를 기반으로 권한 판별 헬퍼를 메모이제이션한다.
  const value = useMemo<AuthValue>(() => {
    const role = me?.role;
    const isAdmin = me?.isAdmin ?? role === "ADMIN";
    const canOperate = isAdmin || (me?.canOperate ?? role === "OPERATOR");
    const pageSet = new Set<string>(me?.allowedPages || []);
    const hasPage = (...anyKeys: string[]) => {
      if (!me) return false;
      if (isAdmin) return true;
      // 구버전 응답 호환: allowedPages 필드가 내려오지 않은 경우 전체 허용으로 간주
      if (!me.allowedPages) return true;
      return anyKeys.some((k) => pageSet.has(k));
    };
    // 로그인 직후·루트 진입 시 메뉴 우선순위에 따라 첫 허용 화면을 선택한다.
    const firstAllowedPath = () => {
      if (hasPage("site")) return "/site";
      if (hasPage("monitor")) return "/monitor";
      if (hasPage("analysis")) return "/analysis";
      if (hasPage("models.data", "models.infer", "models.manage")) return "/models";
      if (hasPage("stats.vibration", "stats.ultrasonic")) return "/stats";
      return "/settings";
    };
    return {
      me,
      loading,
      login,
      logout,
      refresh,
      isAdmin,
      canOperate,
      hasRole: (...roles: Role[]) => !!role && roles.includes(role),
      hasPage,
      firstAllowedPath,
    };
  }, [me, loading, login, logout, refresh]);

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

/**
 * `AuthContext`에 접근하는 커스텀 훅. `AuthProvider` 내부에서만 호출할 수 있다.
 */
export function useAuth(): AuthValue {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error("AuthProvider 밖에서 useAuth를 쓸 수 없습니다");
  return ctx;
}
