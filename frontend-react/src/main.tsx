/**
 * 애플리케이션 진입점 및 최상위 라우팅 설정.
 * - 담당 기능: React 루트 마운트, 전역 Provider(Theme·Router·Toast·Auth) 결합, 지연 로딩(lazy) 라우트 및 권한 가드 구성.
 * - 주요 연동 컴포넌트: `ThemeProvider`, `ToastProvider`, `AuthProvider`, `Layout`, `LoginPage`, 7개 지연 로드 페이지.
 */
import { StrictMode, lazy, Suspense, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import {
  BrowserRouter,
  Navigate,
  Route,
  Routes,
  useLocation,
} from "react-router-dom";
import { ADMIN_PAGES, AuthProvider, useAuth } from "./auth/AuthContext";
import Layout from "./components/Layout";
import { ToastProvider } from "./components/ui";
import { ThemeProvider } from "./lib/theme";
import LoginPage from "./pages/LoginPage";
import "./styles/app.css";
import "./styles/legacy.css";

// 초기 번들 크기를 줄이기 위해 인증 후 진입하는 주요 페이지는 React.lazy로 지연 로드한다.
const SitePage = lazy(() => import("./pages/SitePage"));
const MonitorPage = lazy(() => import("./pages/MonitorPage"));
const AnalysisPage = lazy(() => import("./pages/AnalysisPage"));
const ModelsPage = lazy(() => import("./pages/ModelsPage"));
const StatsPage = lazy(() => import("./pages/StatsPage"));
const AdminPage = lazy(() => import("./pages/AdminPage"));
const SettingsPage = lazy(() => import("./pages/SettingsPage"));
const AccountPage = lazy(() => import("./pages/AccountPage"));

/**
 * 인증 및 페이지·역할 권한을 검사하는 라우트 가드 컴포넌트.
 * - 로그인 상태 로딩 중에는 대기 문구를 표시하고, 미로그인 시 원래 경로(`next`)를 쿼리에 담아 `/login`으로 이동시킨다.
 * - `adminOnly` 또는 `pages`(허용 페이지 키 목록) 조건을 만족하지 못하면 접근 거부 메시지를 렌더링한다.
 */
function RequireAuth({
  children,
  pages,
  adminOnly,
}: {
  children: ReactNode;
  pages?: string[];
  adminOnly?: boolean;
}) {
  const { me, loading, isAdmin, hasPage } = useAuth();
  const location = useLocation();
  // 세션 확인(/api/auth/me)이 끝나기 전에는 리다이렉트를 보류한다.
  if (loading) return <div className="page-loading">불러오는 중…</div>;
  // 미인증 사용자는 로그인 완료 후 복귀할 경로를 보존해 로그인 화면으로 보낸다.
  if (!me)
    return (
      <Navigate
        to={`/login?next=${encodeURIComponent(location.pathname + location.search)}`}
        replace
      />
    );
  // 최고 관리자 전용 화면 가드
  if (adminOnly && !isAdmin) {
    return (
      <div className="page">
        <div className="error-box">
          관리자(ADMIN)만 접근할 수 있는 화면입니다.
        </div>
      </div>
    );
  }
  // 동적 역할의 allowedPages 기반 화면 접근 권한 가드
  if (pages && !hasPage(...pages)) {
    return (
      <div className="page">
        <div className="error-box">
          현재 역할({me.roleName || me.role})에는 이 화면의 접근 권한이
          없습니다.
        </div>
      </div>
    );
  }
  return <>{children}</>;
}

/**
 * 루트(`/`) 및 정의되지 않은 경로(`*`) 진입 시 현재 사용자가 접근 가능한 첫 번째 메뉴 경로로 자동 이동한다.
 */
function HomeRedirect() {
  const { firstAllowedPath } = useAuth();
  return <Navigate to={firstAllowedPath()} replace />;
}

/**
 * 최상위 라우트 테이블.
 * - `/login`을 제외한 모든 경로는 `RequireAuth`와 공통 상단 내비게이션(`Layout`) 아래 중첩된다.
 * - 각 라우트는 역할의 페이지 권한 키(`pages`) 또는 `adminOnly`로 보호된다.
 */
function App() {
  return (
    <Routes>
      {/* 비인증 공개 경로: 로그인 화면 */}
      <Route path="/login" element={<LoginPage />} />
      {/* 인증 필수 영역: 공통 레이아웃 및 권한별 하위 라우트 */}
      <Route
        element={
          <RequireAuth>
            <Layout />
          </RequireAuth>
        }
      >
        <Route index element={<HomeRedirect />} />
        <Route
          path="/site"
          element={
            <RequireAuth pages={["site"]}>
              <SitePage />
            </RequireAuth>
          }
        />
        <Route
          path="/monitor"
          element={
            <RequireAuth pages={["monitor"]}>
              <MonitorPage />
            </RequireAuth>
          }
        />
        <Route
          path="/analysis"
          element={
            <RequireAuth pages={["analysis"]}>
              <AnalysisPage />
            </RequireAuth>
          }
        />
        <Route
          path="/models"
          element={
            <RequireAuth
              pages={["models.data", "models.infer", "models.manage"]}
            >
              <ModelsPage />
            </RequireAuth>
          }
        />
        <Route
          path="/stats"
          element={
            <RequireAuth pages={["stats.vibration", "stats.ultrasonic"]}>
              <StatsPage />
            </RequireAuth>
          }
        />
        {/* 기존 /devices 경로는 설정 > 장치 관리 탭으로 호환 리다이렉트 */}
        <Route
          path="/devices"
          element={<Navigate to="/settings?tab=devices" replace />}
        />
        <Route
          path="/admin"
          element={
            <RequireAuth pages={ADMIN_PAGES}>
              <AdminPage />
            </RequireAuth>
          }
        />
        <Route path="/settings" element={<SettingsPage />} />
        {/* 내 계정: 로그인한 사용자 누구나(별도 권한 키 없음) */}
        <Route path="/account" element={<AccountPage />} />
        <Route path="*" element={<HomeRedirect />} />
      </Route>
    </Routes>
  );
}

// React 루트 마운트: 테마 → 라우터 → 토스트 → 인증 컨텍스트 → 지연 로드 Suspense 순으로 감싼다.
createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <ThemeProvider>
      <BrowserRouter>
        <ToastProvider>
          <AuthProvider>
            <Suspense
              fallback={<div className="page-loading">불러오는 중…</div>}
            >
              <App />
            </Suspense>
          </AuthProvider>
        </ToastProvider>
      </BrowserRouter>
    </ThemeProvider>
  </StrictMode>,
);
