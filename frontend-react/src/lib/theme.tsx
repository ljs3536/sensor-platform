/**
 * 화면 테마(White / Gray / Dark) 상태 관리 컨텍스트.
 * - 담당 기능: `html[data-theme]` 속성 동기화, `localStorage('sensor-theme')` 영속화, 다중 탭 간 테마 동기화,
 *   테마 전환 시 열린 Chart.js 그래프 색상 재도색(`repaintCharts`) 및 `sensor-theme` 커스텀 이벤트 전파.
 * - 주요 연동 모듈: `lib/graph.ts`(`repaintCharts`), `components/Layout.tsx`(`ThemeSwitch`), `components/MiniChart.tsx`.
 */
import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from "react";
import { repaintCharts } from "./graph";

/** 지원하는 UI 테마 식별자. */
export type ThemeName = "white" | "gray" | "dark";

/** 테마 전환 UI(`ThemeSwitch`)에 렌더링되는 테마 목록. */
export const THEMES: { id: ThemeName; label: string }[] = [
  { id: "white", label: "White" },
  { id: "gray", label: "Gray" },
  { id: "dark", label: "Dark" },
];

/** 기존 레거시 theme.js와 호환되는 localStorage 저장 키. */
const KEY = "sensor-theme";

/** index.html 초기 스크립트가 설정한 `html[data-theme]` 속성에서 초기 테마를 읽어 온다. */
function initial(): ThemeName {
  const attr = document.documentElement.getAttribute("data-theme");
  return attr === "gray" || attr === "dark" ? attr : "white";
}

const ThemeContext = createContext<{ theme: ThemeName; setTheme: (t: ThemeName) => void }>({
  theme: "white",
  setTheme: () => undefined,
});

/**
 * 전역 테마 상태를 제공하고 전환 시 CSS 변수 반영 이후 차트를 다시 그리는 Provider 컴포넌트.
 */
export function ThemeProvider({ children }: { children: ReactNode }) {
  const [theme, setThemeState] = useState<ThemeName>(initial);

  // 테마 변경 시 DOM 속성과 localStorage를 갱신하고, 다음 프레임에 CSS 변수를 다시 읽어 차트를 재도색한다.
  const setTheme = useCallback((next: ThemeName) => {
    setThemeState(next);
    document.documentElement.setAttribute("data-theme", next);
    try {
      localStorage.setItem(KEY, next);
    } catch {
      /* 저장 불가(사생활 모드)면 이번 화면에만 적용 */
    }
    requestAnimationFrame(() => {
      repaintCharts();
      window.dispatchEvent(new CustomEvent("sensor-theme", { detail: next }));
    });
  }, []);

  // 다른 브라우저 탭에서 테마를 변경한 경우 storage 이벤트를 수신해 현재 탭도 즉시 동기화한다.
  useEffect(() => {
    const onStorage = (event: StorageEvent) => {
      if (event.key === KEY && (event.newValue === "white" || event.newValue === "gray" || event.newValue === "dark")) {
        setTheme(event.newValue);
      }
    };
    window.addEventListener("storage", onStorage);
    return () => window.removeEventListener("storage", onStorage);
  }, [setTheme]);

  return <ThemeContext.Provider value={{ theme, setTheme }}>{children}</ThemeContext.Provider>;
}

/** 현재 테마(`theme`)와 변경 함수(`setTheme`)를 반환하는 훅. */
export function useTheme() {
  return useContext(ThemeContext);
}
