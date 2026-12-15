import { NavLink, Outlet } from "react-router-dom";
import { useAuth } from "../auth/AuthContext";
import { ROLE_LABEL } from "../lib/format";
import { THEMES, useTheme } from "../lib/theme";

interface NavItem {
  to: string;
  label: string;
  roles?: ("ADMIN" | "OPERATOR" | "VIEWER")[];
}

export const NAV: NavItem[] = [
  { to: "/site", label: "센서 현황" },
  { to: "/monitor", label: "수신 모니터", roles: ["ADMIN", "OPERATOR"] },
  { to: "/analysis", label: "데이터 분석" },
  { to: "/models", label: "진단모델" },
  { to: "/stats", label: "통계" },
  { to: "/devices", label: "장치" },
  { to: "/admin", label: "사용자·그룹", roles: ["ADMIN"] },
  { to: "/settings", label: "설정" },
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
  const { me, logout } = useAuth();
  const items = NAV.filter((n) => !n.roles || (me && n.roles.includes(me.role)));
  return (
    <div className="app">
      <header className="topbar">
        <div className="brand">
          <span className="brand-mark" aria-hidden="true" />
          통합 센서 플랫폼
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
              <span className={`role role-${me.role}`}>{ROLE_LABEL[me.role]}</span>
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
