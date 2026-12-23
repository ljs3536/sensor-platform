/**
 * 전역 공통 UI 컴포넌트 및 비동기 데이터·폴링·액션 커스텀 훅 모음.
 * - 담당 기능: 토스트 알림(`ToastProvider`, `useToast`), 모달(`Modal`), 상태 배지(`StateBadge`),
 *   페이지네이션(`Pager`), 빈 상태(`Empty`), 오류 박스(`ErrorBox`), 탭(`Tabs`),
 *   설명 툴팁(`Help`), 비동기 로더(`useLoad`), 가시성 기반 폴링(`usePolling`), 실행 상태·에러 알림 래퍼(`useAction`).
 * - 주요 사용처: 애플리케이션 전체 페이지 및 편집 컴포넌트.
 */
import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { createPortal } from "react-dom";
import { errorText } from "../api/client";
import { STATE_LABEL } from "../lib/format";

// ---------------------------------------------------------------- 설명 툴팁
/**
 * 자세한 설명을 "?" 아이콘 뒤에 숨기는 툴팁. 마우스를 올리거나 키보드로 포커스하면 보인다.
 * 카드·표의 overflow에 잘리지 않도록 body에 고정 위치로 띄우고, 화면 가장자리를 넘지 않게 맞춘다.
 */
export function Help({ children, label = "설명 보기" }: { children: ReactNode; label?: string }) {
  const ref = useRef<HTMLSpanElement>(null);
  const [pos, setPos] = useState<{ left: number; top: number; up: boolean } | null>(null);
  const show = () => {
    const r = ref.current?.getBoundingClientRect();
    if (!r) return;
    const width = Math.min(340, window.innerWidth - 16);
    const left = Math.max(8, Math.min(r.left + r.width / 2 - width / 2, window.innerWidth - width - 8));
    const up = r.bottom + 160 > window.innerHeight && r.top > 160;
    setPos({ left, top: up ? r.top - 6 : r.bottom + 6, up });
  };
  const hide = () => setPos(null);
  return (
    <span
      ref={ref}
      className="help-tip"
      tabIndex={0}
      role="button"
      aria-label={label}
      onMouseEnter={show}
      onMouseLeave={hide}
      onFocus={show}
      onBlur={hide}
      onKeyDown={(e) => e.key === "Escape" && hide()}
      onClick={(e) => e.preventDefault()}
    >
      ?
      {pos &&
        createPortal(
          <div
            role="tooltip"
            className="help-pop"
            style={{ left: pos.left, top: pos.top, transform: pos.up ? "translateY(-100%)" : undefined }}
          >
            {children}
          </div>,
          document.body,
        )}
    </span>
  );
}

// ---------------------------------------------------------------- 알림(토스트)
type ToastKind = "ok" | "error" | "info";
interface Toast {
  id: number;
  kind: ToastKind;
  text: string;
}

const ToastContext = createContext<(text: string, kind?: ToastKind) => void>(() => undefined);

/**
 * 전역 토스트 알림 큐를 관리하고 화면 모서리에 알림 목록을 렌더링하는 Provider.
 * 최대 최근 5건을 유지하며 일반 알림은 3.5초, 오류 알림은 7초 후 자동 소멸한다.
 */
export function ToastProvider({ children }: { children: ReactNode }) {
  const [toasts, setToasts] = useState<Toast[]>([]);
  const seq = useRef(0);
  const push = useCallback((text: string, kind: ToastKind = "ok") => {
    seq.current += 1;
    const id = seq.current;
    setToasts((list) => [...list.slice(-4), { id, kind, text }]);
    window.setTimeout(() => setToasts((list) => list.filter((t) => t.id !== id)), kind === "error" ? 7000 : 3500);
  }, []);
  return (
    <ToastContext.Provider value={push}>
      {children}
      {/* 토스트 알림 출력 영역(클릭 시 즉시 닫힘) */}
      <div className="toasts" role="status" aria-live="polite">
        {toasts.map((t) => (
          <div key={t.id} className={`toast toast-${t.kind}`} onClick={() => setToasts((l) => l.filter((x) => x.id !== t.id))}>
            {t.text}
          </div>
        ))}
      </div>
    </ToastContext.Provider>
  );
}

/** 성공(`ok`) · 안내(`info`) · 오류(`error`) 토스트를 띄우는 커스텀 훅. */
export function useToast() {
  const push = useContext(ToastContext);
  return {
    ok: (text: string) => push(text, "ok"),
    info: (text: string) => push(text, "info"),
    error: (err: unknown) => push(errorText(err), "error"),
  };
}

// ---------------------------------------------------------------- 모달
/**
 * 백드롭 클릭 및 `Escape` 키로 닫을 수 있는 공용 모달 다이얼로그 컴포넌트.
 * - `wide`: 상세 통계·장치 프로필 등 넓은 본문이 필요할 때 확장 폭 적용.
 */
export function Modal({
  title,
  onClose,
  children,
  footer,
  wide,
}: {
  title: ReactNode;
  onClose: () => void;
  children: ReactNode;
  footer?: ReactNode;
  wide?: boolean;
}) {
  // Escape 키 입력 시 모달을 닫는다.
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onClose]);
  return (
    <div className="modal-back" onMouseDown={(e) => e.target === e.currentTarget && onClose()}>
      <div className={`modal${wide ? " wide" : ""}`} role="dialog" aria-modal="true">
        <header className="modal-head">
          <h3>{title}</h3>
          <button type="button" className="icon" onClick={onClose} aria-label="닫기">
            ×
          </button>
        </header>
        <div className="modal-body">{children}</div>
        {footer && <footer className="modal-foot">{footer}</footer>}
      </div>
    </div>
  );
}

// ---------------------------------------------------------------- 상태 배지
/** 센서 상태 코드(`alarm`/`lost`/`warn` 등)를 한글 라벨과 상태 색상 클래스로 표시하는 배지. */
export function StateBadge({ state }: { state: string | null | undefined }) {
  const s = state || "idle";
  return <span className={`state state-${s}`}>{STATE_LABEL[s] || s}</span>;
}

/** 처음(«) · 이전(‹) · 현재/전체 · 다음(›) · 끝(») 페이지 이동 컴포넌트. 총 1쪽 이하면 렌더링하지 않는다. */
export function Pager({
  page,
  pages,
  onPage,
}: {
  page: number;
  pages: number;
  onPage: (p: number) => void;
}) {
  if (pages <= 1) return null;
  return (
    <div className="pager">
      <button type="button" className="ghost" disabled={page <= 1} onClick={() => onPage(1)}>
        «
      </button>
      <button type="button" className="ghost" disabled={page <= 1} onClick={() => onPage(page - 1)}>
        ‹
      </button>
      <span>
        {page} / {pages}
      </span>
      <button type="button" className="ghost" disabled={page >= pages} onClick={() => onPage(page + 1)}>
        ›
      </button>
      <button type="button" className="ghost" disabled={page >= pages} onClick={() => onPage(pages)}>
        »
      </button>
    </div>
  );
}

/** 목록·차트 데이터가 없을 때 안내 문구를 감싸는 빈 상태 박스. */
export function Empty({ children }: { children: ReactNode }) {
  return <div className="empty">{children}</div>;
}

/** API 오류 메시지를 표시하고 선택적으로 `다시 시도` 버튼을 제공하는 오류 배너. */
export function ErrorBox({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  if (!error) return null;
  return (
    <div className="error-box">
      <span>{errorText(error)}</span>
      {onRetry && (
        <button type="button" className="ghost" onClick={onRetry}>
          다시 시도
        </button>
      )}
    </div>
  );
}

// ---------------------------------------------------------------- 훅
/**
 * 의존성(`deps`) 변경 또는 수동 `reload()` 호출 시 비동기 로더를 실행하는 훅.
 * `AbortController`를 사용해 재요청·언마운트 시 이전 요청을 취소하고 경쟁 조건을 방지한다.
 */
export function useLoad<T>(loader: (signal: AbortSignal) => Promise<T>, deps: unknown[]) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [loading, setLoading] = useState(true);
  const [tick, setTick] = useState(0);
  const loaderRef = useRef(loader);
  loaderRef.current = loader;

  useEffect(() => {
    const ctl = new AbortController();
    setLoading(true);
    loaderRef
      .current(ctl.signal)
      .then((value) => {
        if (!ctl.signal.aborted) {
          setData(value);
          setError(null);
        }
      })
      .catch((err) => {
        if (!ctl.signal.aborted && (err as Error).name !== "AbortError") setError(err);
      })
      .finally(() => {
        if (!ctl.signal.aborted) setLoading(false);
      });
    return () => ctl.abort();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, tick]);

  const reload = useCallback(() => setTick((t) => t + 1), []);
  return { data, error, loading, reload, setData };
}

/**
 * 브라우저 탭이 보이는 상태(`!document.hidden`)일 때만 `intervalMs` 간격으로 콜백을 순차 재예약하는 폴링 훅.
 * 이전 호출이 끝난 뒤에 다음 타이머를 거므로 응답 지연 시 요청이 중첩되지 않는다.
 */
export function usePolling(fn: () => void | Promise<void>, intervalMs: number, enabled = true) {
  const fnRef = useRef(fn);
  fnRef.current = fn;
  useEffect(() => {
    if (!enabled) return undefined;
    let timer = 0;
    let stopped = false;
    const run = async () => {
      if (stopped) return;
      if (!document.hidden) {
        try {
          await fnRef.current();
        } catch {
          /* 화면별로 오류를 보인다 */
        }
      }
      if (!stopped) timer = window.setTimeout(run, intervalMs);
    };
    timer = window.setTimeout(run, intervalMs);
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [intervalMs, enabled]);
}

/**
 * 저장·삭제·명령 전송 등 사용자 액션의 중복 실행 방지(`busy`)와 성공/실패 토스트 알림을 자동 처리하는 훅.
 */
export function useAction() {
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const run = useCallback(
    async <T,>(fn: () => Promise<T>, okText?: string): Promise<T | undefined> => {
      setBusy(true);
      try {
        const value = await fn();
        if (okText) toast.ok(okText);
        return value;
      } catch (err) {
        toast.error(err);
        return undefined;
      } finally {
        setBusy(false);
      }
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [],
  );
  return { busy, run };
}

/** 공용 탭 버튼 스트립 컴포넌트(`hidden: true`인 항목은 렌더링에서 제외). */
export function Tabs<T extends string>({
  tabs,
  value,
  onChange,
}: {
  tabs: { id: T; label: ReactNode; hidden?: boolean }[];
  value: T;
  onChange: (id: T) => void;
}) {
  return (
    <div className="tabs" role="tablist">
      {tabs
        .filter((t) => !t.hidden)
        .map((t) => (
          <button
            key={t.id}
            type="button"
            role="tab"
            aria-selected={value === t.id}
            className={value === t.id ? "active" : ""}
            onClick={() => onChange(t.id)}
          >
            {t.label}
          </button>
        ))}
    </div>
  );
}
