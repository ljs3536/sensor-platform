/**
 * 화면 위에 떠 있는 작은 창(기존 web_ultrasonic 수신 화면의 '시스템 로그' 창 이식).
 * - 제목 줄을 끌면 이동, 오른쪽 아래 모서리를 끌면 크기 조절, '접기' 또는 제목 줄 두 번 클릭으로 제목 줄만 남긴다.
 * - 위치·크기·접힘은 `localStorage(storageKey)`에 기억한다. 브라우저 창이 작아지면 화면 안쪽으로 당긴다.
 */
import { useEffect, useRef, useState, type PointerEvent as ReactPointerEvent, type ReactNode } from "react";

interface Saved {
  left?: number;
  top?: number;
  width?: number;
  height?: number;
  collapsed?: boolean;
}

/** 접었을 때도 제목 줄은 늘 보이도록 남기는 높이(px). */
const HEAD_H = 40;

export function FloatingWindow({
  storageKey,
  title,
  summary,
  tools,
  expandedTools,
  children,
}: {
  storageKey: string;
  title: ReactNode;
  /** 접었을 때 제목 줄에 보일 한 줄. */
  summary?: string;
  /** 제목 줄 도구(항상 보임). */
  tools?: ReactNode;
  /** 제목 줄 도구(펼쳤을 때만 보임). */
  expandedTools?: ReactNode;
  children: ReactNode;
}) {
  const ref = useRef<HTMLElement>(null);
  const load = (): Saved => {
    try {
      return (JSON.parse(localStorage.getItem(storageKey) || "{}") as Saved) || {};
    } catch {
      return {};
    }
  };
  const save = (patch: Saved) => {
    try {
      localStorage.setItem(storageKey, JSON.stringify({ ...load(), ...patch }));
    } catch {
      /* 기억만 못 할 뿐 동작은 그대로 */
    }
  };
  const [collapsed, setCollapsed] = useState(() => !!load().collapsed);
  const collapsedRef = useRef(collapsed);
  collapsedRef.current = collapsed;

  /** 제목 줄이 늘 화면 안에 있도록 잘라서 옮긴다. */
  const place = (left: number, top: number) => {
    const el = ref.current;
    if (!el) return;
    const maxLeft = Math.max(0, window.innerWidth - el.offsetWidth);
    const maxTop = Math.max(0, window.innerHeight - HEAD_H);
    el.style.left = `${Math.min(Math.max(0, left), maxLeft)}px`;
    el.style.top = `${Math.min(Math.max(0, top), maxTop)}px`;
    el.style.right = "auto";
    el.style.bottom = "auto";
  };

  // 크기·위치는 브라우저의 모서리 끌기(resize)와 섞이므로 React 상태가 아니라 요소에 직접 준다.
  useEffect(() => {
    const el = ref.current;
    if (!el) return undefined;
    const s = load();
    if (s.width) el.style.width = `${s.width}px`;
    if (s.height) el.style.height = `${s.height}px`;
    // 처음에는 CSS의 오른쪽 아래. 그 자리를 left/top으로 바꿔 두어야 모서리를 끌 때 커서를 따라 커진다.
    const rect = el.getBoundingClientRect();
    place(s.left ?? rect.left, s.top ?? rect.top);

    const onWindow = () => {
      if (el.style.left) place(parseFloat(el.style.left), parseFloat(el.style.top));
    };
    window.addEventListener("resize", onWindow);
    // 모서리로 크기를 바꾸면 기억한다(접힌 동안의 높이 변화는 무시).
    let timer = 0;
    const ro = new ResizeObserver(() => {
      window.clearTimeout(timer);
      timer = window.setTimeout(() => {
        // 끌지 않은 상태(기본 크기)는 저장하지 않는다.
        if (!collapsedRef.current && el.style.width) save({ width: el.offsetWidth, height: el.offsetHeight });
      }, 200);
    });
    ro.observe(el);
    return () => {
      window.removeEventListener("resize", onWindow);
      window.clearTimeout(timer);
      ro.disconnect();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const toggle = () => {
    save({ collapsed: !collapsed });
    setCollapsed(!collapsed);
  };

  const isControl = (t: EventTarget) => !!(t as HTMLElement).closest("button, select, input, label");

  const startDrag = (event: ReactPointerEvent<HTMLElement>) => {
    const el = ref.current;
    if (!el || event.button !== 0 || isControl(event.target)) return;
    const rect = el.getBoundingClientRect();
    const dx = event.clientX - rect.left;
    const dy = event.clientY - rect.top;
    const head = event.currentTarget;
    // 창 밖으로 빨리 움직여도 놓치지 않는다.
    head.setPointerCapture(event.pointerId);
    el.classList.add("dragging");
    const move = (e: PointerEvent) => place(e.clientX - dx, e.clientY - dy);
    const end = () => {
      head.removeEventListener("pointermove", move);
      head.removeEventListener("pointerup", end);
      head.removeEventListener("pointercancel", end);
      el.classList.remove("dragging");
      const box = el.getBoundingClientRect();
      if (box.left !== rect.left || box.top !== rect.top) save({ left: Math.round(box.left), top: Math.round(box.top) });
    };
    head.addEventListener("pointermove", move);
    head.addEventListener("pointerup", end);
    head.addEventListener("pointercancel", end);
  };

  return (
    <section ref={ref} className={`card float-win${collapsed ? " collapsed" : ""}`}>
      <div
        className="float-win-head"
        title="끌어서 이동 · 두 번 클릭하면 접기/펴기"
        onPointerDown={startDrag}
        onDoubleClick={(e) => !isControl(e.target) && toggle()}
      >
        <strong>{title}</strong>
        <span className="float-win-last" title={collapsed ? summary : undefined}>
          {collapsed ? summary : ""}
        </span>
        <span className="float-win-tools">
          {!collapsed && expandedTools}
          {tools}
          <button type="button" className="small ghost" aria-expanded={!collapsed} onClick={toggle}>
            {collapsed ? "펴기" : "접기"}
          </button>
        </span>
      </div>
      {!collapsed && children}
    </section>
  );
}
