import { NavLink, Outlet, useLocation } from "react-router-dom";
import { useAuth } from "../auth/AuthContext";
import { ROLE_LABEL } from "../lib/format";
import { THEMES, useTheme } from "../lib/theme";

interface NavItem {
  to: string;
  label: string;
  pages?: string[];
  adminOnly?: boolean;
}

export const NAV: NavItem[] = [
  { to: "/site", label: "센서 현황", pages: ["site"] },
  { to: "/monitor", label: "센서 수신 모니터", pages: ["monitor"] },
  { to: "/analysis", label: "데이터 분석", pages: ["analysis"] },
  { to: "/models", label: "진단모델", pages: ["models.data", "models.infer", "models.manage"] },
  { to: "/stats", label: "통계", pages: ["stats.vibration", "stats.ultrasonic"] },
  {
    to: "/settings",
    label: "설정",
    pages: [
      "settings.devices",
      "settings.plan",
      "settings.models",
      "settings.stat",
      "settings.ultradb",
      "settings.mems",
      "settings.system",
      "settings.csv",
      "settings.account",
    ],
  },
  { to: "/admin", label: "사용자·그룹·역할", adminOnly: true },
];

export function ThemeSwitch() {
  const { theme, setTheme } = useTheme();
  return (
    <div className="theme-switch" role="radiogroup" aria-label="화면 스타일">
      {THEMES.map((t) => (
        <button
          key={t.id}
          type="button"
          role="radio"
          aria-checked={theme === t.id}
          className={`theme-opt${theme === t.id ? " active" : ""}`}
          title={`${t.label} 화면`}
          onClick={() => setTheme(t.id)}
        >
          <span className={`theme-swatch swatch-${t.id}`} />
          <span>{t.label}</span>
        </button>
      ))}
    </div>
  );
}

export default function Layout() {
  const { me, isAdmin, hasPage, logout } = useAuth();
  const location = useLocation();
  const items = NAV.filter((n) => (n.adminOnly ? isAdmin : !n.pages || hasPage(...n.pages)));
  const current = items.find((n) => location.pathname.startsWith(n.to));

  return (
    <div className="app">
      <header className="topbar">
        <div className="brand">
          <span className="brand-mark" aria-hidden="true" />
          {current ? current.label : "통합 센서 플랫폼"}
        </div>
        <nav className="nav">
          {items.map((n) => (
            <NavLink key={n.to} to={n.to} className={({ isActive }) => (isActive ? "active" : "")}>
              {n.label}
            </NavLink>
          ))}
        </nav>
        <div className="topbar-side">
          <ThemeSwitch />
          {me && (
            <div className="user-chip" title={me.groups.map((g) => g.name).join(", ") || "소속 그룹 없음"}>
              <span className={`role role-${me.role}`}>{me.roleName || ROLE_LABEL[me.role] || me.role}</span>
              <span>{me.displayName || me.username}</span>
              <button type="button" className="ghost small" onClick={() => void logout()}>
                로그아웃
              </button>
            </div>
          )}
        </div>
      </header>
      <main className="main">
        <Outlet />
      </main>
    </div>
  );
}
