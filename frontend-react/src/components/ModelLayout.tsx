/**
 * 진단모델 화면(초음파·진동 공용)의 좌우 배치 설정: 목록 좁게/넓게, 그래프별 표시, 세로 확대.
 * 값은 브라우저(`localStorage`)에 기억하며, 목록 폭과 세로 확대는 초음파·진동이 함께 쓴다.
 */
import { useEffect, useState } from "react";

export interface ModelLayout {
  narrow: boolean;
  tall: boolean;
  /** 초음파 그래프 */
  showM: boolean;
  showDb: boolean;
  /** 진동 그래프 */
  showRaw: boolean;
  showFft: boolean;
}
type ChartKey = "showM" | "showDb" | "showRaw" | "showFft";

const LAYOUT_KEY = "model-layout";
const BASE: ModelLayout = { narrow: false, tall: false, showM: true, showDb: true, showRaw: true, showFft: true };

/** 배치 설정을 `localStorage`에 기억하는 훅. */
export function useModelLayout() {
  const [lay, setLay] = useState<ModelLayout>(() => {
    try {
      return { ...BASE, ...(JSON.parse(localStorage.getItem(LAYOUT_KEY) || "{}") as Partial<ModelLayout>) };
    } catch {
      return BASE;
    }
  });
  useEffect(() => {
    try {
      localStorage.setItem(LAYOUT_KEY, JSON.stringify(lay));
    } catch {
      /* 기억만 못 함 */
    }
  }, [lay]);
  return [lay, setLay] as const;
}

/** 왼쪽 패널 폭 아이콘: 사각형 안 왼쪽 칸 + 화살표(좁히기 ‹, 넓히기 ›). */
function PanelIcon({ narrow }: { narrow: boolean }) {
  return (
    <svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" style={{ display: "block" }}>
      <rect x="1.5" y="2.5" width="13" height="11" rx="1.5" />
      <line x1="6" y1="2.5" x2="6" y2="13.5" />
      <polyline points={narrow ? "9.5,6 11.5,8 9.5,10" : "11.5,6 9.5,8 11.5,10"} />
    </svg>
  );
}

/** 오른쪽 그래프 영역 위의 배치 도구 바. `charts`는 켜고 끌 그래프 목록. */
export function LayoutBar({ lay, setLay, charts }: { lay: ModelLayout; setLay: (l: ModelLayout) => void; charts: readonly { key: ChartKey; label: string }[] }) {
  return (
    <div className="row center layout-bar">
      <button
        type="button"
        className="ghost small"
        onClick={() => setLay({ ...lay, narrow: !lay.narrow })}
        title={lay.narrow ? "목록 넓게" : "목록 좁게"}
        aria-label={lay.narrow ? "목록 넓게" : "목록 좁게"}
      >
        <PanelIcon narrow={lay.narrow} />
      </button>
      {charts.map((c) => (
        <label className="check" key={c.key}>
          <input type="checkbox" checked={lay[c.key]} onChange={(e) => setLay({ ...lay, [c.key]: e.target.checked })} />
          <span>{c.label}</span>
        </label>
      ))}
      <label className="check">
        <input type="checkbox" checked={lay.tall} onChange={(e) => setLay({ ...lay, tall: e.target.checked })} />
        <span>세로 확대</span>
      </label>
    </div>
  );
}
