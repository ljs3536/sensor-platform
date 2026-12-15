/**
 * 화면 테마(White / Gray / Dark). 기존 theme.js와 같은 localStorage 키 'sensor-theme'.
 * 바꿀 때 새로 고치지 않는다: html[data-theme]만 바꾸고 열린 차트 색을 다시 칠한 뒤 'sensor-theme' 이벤트를 낸다.
 */
import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from "react";
import { repaintCharts } from "./graph";

export type ThemeName = "white" | "gray" | "dark";

export const THEMES: { id: ThemeName; label: string }[] = [
  { id: "white", label: "White" },
  { id: "gray", label: "Gray" },
  { id: "dark", label: "Dark" },
];

const KEY = "sensor-theme";

function initial(): ThemeName {
  const attr = document.documentElement.getAttribute("data-theme");
  return attr === "gray" || attr === "dark" ? attr : "white";
}

const ThemeContext = createContext<{ theme: ThemeName; setTheme: (t: ThemeName) => void }>({
  theme: "white",
  setTheme: () => undefined,
});

export function ThemeProvider({ children }: { children: ReactNode }) {
  const [theme, setThemeState] = useState<ThemeName>(initial);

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

  // 다른 탭에서 바꾼 테마도 따른다.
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

export function useTheme() {
  return useContext(ThemeContext);
}
