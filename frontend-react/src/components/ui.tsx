/** 공통 UI 조각: 모달, 알림, 페이지 넘김, 상태 배지, 비동기 훅. */
import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { errorText } from "../api/client";
import { STATE_LABEL } from "../lib/format";

// ---------------------------------------------------------------- 알림(토스트)
type ToastKind = "ok" | "error" | "info";
interface Toast {
  id: number;
  kind: ToastKind;
  text: string;
}

const ToastContext = createContext<(text: string, kind?: ToastKind) => void>(() => undefined);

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

export function useToast() {
  const push = useContext(ToastContext);
  return {
    ok: (text: string) => push(text, "ok"),
    info: (text: string) => push(text, "info"),
    error: (err: unknown) => push(errorText(err), "error"),
  };
}

// ---------------------------------------------------------------- 모달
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
export function StateBadge({ state }: { state: string | null | undefined }) {
  const s = state || "idle";
  return <span className={`state state-${s}`}>{STATE_LABEL[s] || s}</span>;
}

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

export function Empty({ children }: { children: ReactNode }) {
  return <div className="empty">{children}</div>;
}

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
/** 비동기 로드. deps가 바뀌면 다시 부른다. reload()로 수동 새로고침. */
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

/** 화면이 보일 때만 주기적으로 부른다(탭이 숨으면 멈춤). */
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

/** 버튼 실행 중 표시 + 오류 알림. */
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

/** 탭 버튼 줄. */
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
