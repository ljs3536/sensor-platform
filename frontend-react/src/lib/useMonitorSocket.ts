/**
 * 실시간 모니터 WebSocket(`/ws/monitor`) 연결 훅 (Phase C, 통합-설계-보완사항 4.3).
 *
 * - 같은 출처로 연결한다(로그인 세션 쿠키로 인증). 연결되면 보고 있는 MAC을 `subscribe`로 알린다.
 * - 서버 메시지: `state`(전체 스냅샷) · `graph`(그래프 필드만) · `events`(칩·로그) · `unavailable` · `error` · `pong`.
 * - 끊기면 1s → 2s → 5s 간격으로 다시 연결한다. 연결이 안 되는 동안은 화면이 기존 REST 폴링으로 돌아간다(`status !== "open"`).
 * - 30초마다 `ping`. 보기 옵션을 저장하면 `notifyMonitorViewSaved()`로 그래프 재계산을 요청한다.
 */
import { useEffect, useRef, useState } from "react";
import { notifyForbiddenRole, notifyUnauthorized } from "../api/client";

export type MonitorSocketStatus = "connecting" | "open" | "closed";

export interface MonitorSocketMessage {
  type: string;
  data?: Record<string, unknown>;
  chips?: Record<string, unknown>[];
  logs?: Record<string, unknown>[];
  message?: string;
  code?: string;
}

const BACKOFF_MS = [1000, 2000, 5000];
const PING_MS = 30_000;
const VIEW_EVENT = "monitor-view-saved";

/** 모니터 보기 옵션 저장 직후 호출: 열린 소켓이 그래프를 다시 계산해 받는다. */
export function notifyMonitorViewSaved() {
  window.dispatchEvent(new Event(VIEW_EVENT));
}

export function useMonitorSocket(device: string, enabled: boolean, onMessage: (msg: MonitorSocketMessage) => void) {
  const [status, setStatus] = useState<MonitorSocketStatus>("closed");
  const wsRef = useRef<WebSocket | null>(null);
  const deviceRef = useRef(device);
  const handlerRef = useRef(onMessage);
  handlerRef.current = onMessage;
  deviceRef.current = device;

  useEffect(() => {
    if (!enabled || typeof WebSocket === "undefined") {
      setStatus("closed");
      return undefined;
    }
    let stopped = false;
    let attempt = 0;
    let retryTimer = 0;
    let pingTimer = 0;

    const connect = () => {
      if (stopped) return;
      setStatus("connecting");
      const proto = window.location.protocol === "https:" ? "wss" : "ws";
      const ws = new WebSocket(`${proto}://${window.location.host}/ws/monitor`);
      wsRef.current = ws;
      ws.onopen = () => {
        attempt = 0;
        setStatus("open");
        ws.send(JSON.stringify({ type: "subscribe", mac: deviceRef.current }));
        pingTimer = window.setInterval(() => {
          if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ type: "ping" }));
        }, PING_MS);
      };
      ws.onmessage = (ev) => {
        try {
          handlerRef.current(JSON.parse(String(ev.data)) as MonitorSocketMessage);
        } catch {
          /* 잘못된 메시지 무시 */
        }
      };
      ws.onclose = (ev) => {
        window.clearInterval(pingTimer);
        if (wsRef.current === ws) wsRef.current = null;
        if (stopped) return;
        setStatus("closed");
        // 4401(세션 만료)·4403(monitor 권한 회수)은 재연결을 멈추고 인증/권한 상태를 즉시 갱신한다.
        if (ev.code === 4401) {
          stopped = true;
          notifyUnauthorized();
          return;
        }
        if (ev.code === 4403) {
          stopped = true;
          notifyForbiddenRole();
          return;
        }
        const delay = BACKOFF_MS[Math.min(attempt, BACKOFF_MS.length - 1)];
        attempt += 1;
        retryTimer = window.setTimeout(connect, delay);
      };
    };

    const onView = () => {
      const ws = wsRef.current;
      if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ type: "view" }));
    };
    window.addEventListener(VIEW_EVENT, onView);
    connect();
    return () => {
      stopped = true;
      window.removeEventListener(VIEW_EVENT, onView);
      window.clearTimeout(retryTimer);
      window.clearInterval(pingTimer);
      wsRef.current?.close();
      wsRef.current = null;
    };
  }, [enabled]);

  // 그래프 대상 변경 → 다시 구독(서버가 곧바로 전체 스냅샷을 보낸다)
  useEffect(() => {
    const ws = wsRef.current;
    if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ type: "subscribe", mac: device }));
  }, [device]);

  /** 화면 멈춤 해제 등으로 최신 스냅샷이 필요할 때. */
  const resync = () => {
    const ws = wsRef.current;
    if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify({ type: "subscribe", mac: deviceRef.current }));
  };

  return { status, resync };
}
