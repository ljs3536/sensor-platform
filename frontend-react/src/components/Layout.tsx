/**
 * 인증 후 공통 상단 내비게이션 레이아웃 및 테마 스위치 컴포넌트.
 * - 담당 기능: 역할·페이지 권한(`hasPage`/`isAdmin`)에 따른 메뉴 동적 필터링, 현재 페이지 제목 표시,
 *   White/Gray/Dark 테마 전환, 로그인 사용자 정보·로그아웃 버튼 제공.
 * - 주요 연동 모듈: `auth/AuthContext.tsx`(`useAuth`), `lib/theme.tsx`(`useTheme`, `THEMES`).
 */
import { Link, NavLink, Outlet, useLocation } from "react-router-dom";
import { ADMIN_PAGES, useAuth } from "../auth/AuthContext";
import { ROLE_LABEL } from "../lib/format";
import { THEMES, useTheme } from "../lib/theme";

/** 상단 내비게이션 메뉴 항목 정의. */
interface NavItem {
  /** 라우트 경로 */
  to: string;
  /** 메뉴 표시 이름 */
  label: string;
  /** 접근에 필요한 페이지/탭 권한 키 목록(하나라도 허용되면 노출) */
  pages?: string[];
  /** 최고 관리자(ADMIN) 전용 여부 */
  adminOnly?: boolean;
}

/** 상단 메뉴 구성 테이블(역할의 `allowedPages` 매트릭스 키와 1:1 매핑). */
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
      "settings.stat",
      "settings.ultradb",
      "settings.mems",
    ],
  },
  { to: "/admin", label: "관리자", pages: ADMIN_PAGES },
];

/**
 * White / Gray / Dark 3종 화면 테마를 전환하는 라디오 버튼 그룹 컴포넌트.
 * 상단 바(`Layout`)와 로그인 화면(`LoginPage`)에서 공용으로 사용한다.
 */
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

/**
 * 인증된 모든 화면을 감싸는 공통 셸 레이아웃 컴포넌트.
 * 권한에 맞는 상단 메뉴와 사용자 칩을 렌더링하고, 하위 라우트를 `<Outlet />`에 출력한다.
 */
export default function Layout() {
  const { me, isAdmin, hasPage, logout } = useAuth();
  const location = useLocation();
  // 현재 사용자 역할에 허용된 메뉴만 필터링한다.
  const items = NAV.filter((n) => (n.adminOnly ? isAdmin : !n.pages || hasPage(...n.pages)));
  const current = items.find((n) => location.pathname.startsWith(n.to));

  return (
    <div className="app">
      {/* 상단 고정 헤더: 현재 화면명 · 권한별 내비게이션 · 테마/사용자 정보 */}
      <header className="topbar">
        <div className="brand">
          <span className="brand-mark" aria-hidden="true" />
          {current ? current.label : location.pathname.startsWith("/account") ? "내 계정" : "통합 센서 플랫폼"}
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
              <Link to="/account" className="user-name" title="내 계정 (비밀번호 변경)">
                {me.displayName || me.username}
              </Link>
              <button type="button" className="ghost small" onClick={() => void logout()}>
                로그아웃
              </button>
            </div>
          )}
        </div>
      </header>
      {/* 하위 페이지 본문 렌더링 영역 */}
      <main className="main">
        <Outlet />
      </main>
    </div>
  );
}
