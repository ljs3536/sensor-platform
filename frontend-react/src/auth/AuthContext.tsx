/** 로그인 상태 및 동적 역할·페이지/탭 권한 컨텍스트. 401을 받으면 로그인 화면으로 보낸다(API 0.1). */
import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { api, onUnauthorized } from "../api/client";
import type { Me, Role } from "../api/types";

interface AuthValue {
  me: Me | null;
  loading: boolean;
  login: (username: string, password: string) => Promise<Me>;
  logout: () => Promise<void>;
  refresh: () => Promise<void>;
  isAdmin: boolean;
  canOperate: boolean;
  hasRole: (...roles: Role[]) => boolean;
  hasPage: (...anyKeys: string[]) => boolean;
  firstAllowedPath: () => string;
}

const AuthContext = createContext<AuthValue | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [me, setMe] = useState<Me | null>(null);
  const [loading, setLoading] = useState(true);
  const navigate = useNavigate();
  const location = useLocation();

  const refresh = useCallback(async () => {
    try {
      setMe(await api.get<Me>("/api/auth/me", { quiet401: true }));
    } catch {
      setMe(null);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  useEffect(() => {
    onUnauthorized(() => {
      setMe(null);
      if (!location.pathname.startsWith("/login")) {
        navigate(`/login?next=${encodeURIComponent(location.pathname + location.search)}`, { replace: true });
      }
    });
    return () => onUnauthorized(null);
  }, [navigate, location.pathname, location.search]);

  const login = useCallback(async (username: string, password: string) => {
    await api.get("/api/auth/csrf", { quiet401: true });
    const user = await api.post<Me>("/api/auth/login", { username, password }, { quiet401: true });
    await api.get("/api/auth/csrf", { quiet401: true });
    setMe(user);
    return user;
  }, []);

  const logout = useCallback(async () => {
    try {
      await api.post("/api/auth/logout", {}, { quiet401: true });
    } finally {
      setMe(null);
      navigate("/login", { replace: true });
    }
  }, [navigate]);

  const value = useMemo<AuthValue>(() => {
    const role = me?.role;
    const isAdmin = me?.isAdmin ?? role === "ADMIN";
    const canOperate = isAdmin || (me?.canOperate ?? role === "OPERATOR");
    const pageSet = new Set<string>(me?.allowedPages || []);
    const hasPage = (...anyKeys: string[]) => {
      if (!me) return false;
      if (isAdmin) return true;
      if (!me.allowedPages) return true;
      return anyKeys.some((k) => pageSet.has(k));
    };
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

export function useAuth(): AuthValue {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error("AuthProvider 밖에서 useAuth를 쓸 수 없습니다");
  return ctx;
}
