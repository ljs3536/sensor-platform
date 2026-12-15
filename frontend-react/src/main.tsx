import { StrictMode, lazy, Suspense, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import { BrowserRouter, Navigate, Route, Routes, useLocation } from "react-router-dom";
import { AuthProvider, useAuth } from "./auth/AuthContext";
import Layout from "./components/Layout";
import { ToastProvider } from "./components/ui";
import { ThemeProvider } from "./lib/theme";
import LoginPage from "./pages/LoginPage";
import "./styles/app.css";

const SitePage = lazy(() => import("./pages/SitePage"));
const MonitorPage = lazy(() => import("./pages/MonitorPage"));
const AnalysisPage = lazy(() => import("./pages/AnalysisPage"));
const ModelsPage = lazy(() => import("./pages/ModelsPage"));
const StatsPage = lazy(() => import("./pages/StatsPage"));
const DevicesPage = lazy(() => import("./pages/DevicesPage"));
const AdminPage = lazy(() => import("./pages/AdminPage"));
const SettingsPage = lazy(() => import("./pages/SettingsPage"));

function RequireAuth({ children, roles }: { children: ReactNode; roles?: ("ADMIN" | "OPERATOR" | "VIEWER")[] }) {
  const { me, loading } = useAuth();
  const location = useLocation();
  if (loading) return <div className="page-loading">불러오는 중…</div>;
  if (!me) return <Navigate to={`/login?next=${encodeURIComponent(location.pathname + location.search)}`} replace />;
  if (roles && !roles.includes(me.role)) {
    return (
      <div className="page">
        <div className="error-box">이 화면을 볼 권한이 없습니다.</div>
      </div>
    );
  }
  return <>{children}</>;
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
        <Route index element={<Navigate to="/site" replace />} />
        <Route path="/site" element={<SitePage />} />
        <Route
          path="/monitor"
          element={
            <RequireAuth roles={["ADMIN", "OPERATOR"]}>
              <MonitorPage />
            </RequireAuth>
          }
        />
        <Route path="/analysis" element={<AnalysisPage />} />
        <Route path="/models" element={<ModelsPage />} />
        <Route path="/stats" element={<StatsPage />} />
        <Route path="/devices" element={<DevicesPage />} />
        <Route
          path="/admin"
          element={
            <RequireAuth roles={["ADMIN"]}>
              <AdminPage />
            </RequireAuth>
          }
        />
        <Route path="/settings" element={<SettingsPage />} />
        <Route path="*" element={<Navigate to="/site" replace />} />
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
