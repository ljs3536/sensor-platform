import { StrictMode, lazy, Suspense, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import { BrowserRouter, Navigate, Route, Routes, useLocation } from "react-router-dom";
import { AuthProvider, useAuth } from "./auth/AuthContext";
import Layout from "./components/Layout";
import { ToastProvider } from "./components/ui";
import { ThemeProvider } from "./lib/theme";
import LoginPage from "./pages/LoginPage";
import "./styles/app.css";
import "./styles/legacy.css";

const SitePage = lazy(() => import("./pages/SitePage"));
const MonitorPage = lazy(() => import("./pages/MonitorPage"));
const AnalysisPage = lazy(() => import("./pages/AnalysisPage"));
const ModelsPage = lazy(() => import("./pages/ModelsPage"));
const StatsPage = lazy(() => import("./pages/StatsPage"));
const AdminPage = lazy(() => import("./pages/AdminPage"));
const SettingsPage = lazy(() => import("./pages/SettingsPage"));

function RequireAuth({ children, pages, adminOnly }: { children: ReactNode; pages?: string[]; adminOnly?: boolean }) {
  const { me, loading, isAdmin, hasPage } = useAuth();
  const location = useLocation();
  if (loading) return <div className="page-loading">불러오는 중…</div>;
  if (!me) return <Navigate to={`/login?next=${encodeURIComponent(location.pathname + location.search)}`} replace />;
  if (adminOnly && !isAdmin) {
    return (
      <div className="page">
        <div className="error-box">관리자(ADMIN)만 접근할 수 있는 화면입니다.</div>
      </div>
    );
  }
  if (pages && !hasPage(...pages)) {
    return (
      <div className="page">
        <div className="error-box">현재 역할({me.roleName || me.role})에는 이 화면의 접근 권한이 없습니다.</div>
      </div>
    );
  }
  return <>{children}</>;
}

function HomeRedirect() {
  const { firstAllowedPath } = useAuth();
  return <Navigate to={firstAllowedPath()} replace />;
}

function App() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route
        element={
          <RequireAuth>
            <Layout />
          </RequireAuth>
        }
      >
        <Route index element={<HomeRedirect />} />
        <Route path="/site" element={<RequireAuth pages={["site"]}><SitePage /></RequireAuth>} />
        <Route path="/monitor" element={<RequireAuth pages={["monitor"]}><MonitorPage /></RequireAuth>} />
        <Route path="/analysis" element={<RequireAuth pages={["analysis"]}><AnalysisPage /></RequireAuth>} />
        <Route
          path="/models"
          element={
            <RequireAuth pages={["models.data", "models.infer", "models.manage"]}>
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
        <Route path="/devices" element={<Navigate to="/settings?tab=devices" replace />} />
        <Route path="/admin" element={<RequireAuth adminOnly><AdminPage /></RequireAuth>} />
        <Route path="/settings" element={<SettingsPage />} />
        <Route path="*" element={<HomeRedirect />} />
      </Route>
    </Routes>
  );
}

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <ThemeProvider>
      <BrowserRouter>
        <ToastProvider>
          <AuthProvider>
            <Suspense fallback={<div className="page-loading">불러오는 중…</div>}>
              <App />
            </Suspense>
          </AuthProvider>
        </ToastProvider>
      </BrowserRouter>
    </ThemeProvider>
  </StrictMode>,
);
