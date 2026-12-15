import { useEffect, useState } from "react";
import { api, qs } from "../api/client";
import type { Device } from "../api/types";

/** 센서 종류 추정(마지막 수신 종류 → kind_view 첫 키). */
export function sensorKind(d: { lastSensor?: string | null; kindView?: Record<string, boolean> | null }): string {
  const last = (d.lastSensor || "").toUpperCase();
  if (last) return last;
  const keys = Object.keys(d.kindView || {});
  return keys[0] ? keys[0].toUpperCase() : "";
}

export function isUltra(kind: string | null | undefined): boolean {
  return String(kind || "").toUpperCase().startsWith("ULTRA");
}

/** 내가 볼 수 있는 장치 목록(서버가 할당 MAC만 돌려준다). */
export function useDevices(opts: { named?: boolean; sensorType?: string } = {}) {
  const [devices, setDevices] = useState<Device[]>([]);
  const [loading, setLoading] = useState(true);
  const [tick, setTick] = useState(0);
  useEffect(() => {
    let alive = true;
    setLoading(true);
    api
      .get<{ items: Device[] }>(`/api/devices${qs({ named: opts.named ? "true" : undefined, sensorType: opts.sensorType })}`)
      .then((res) => alive && setDevices(res.items))
      .catch(() => alive && setDevices([]))
      .finally(() => alive && setLoading(false));
    return () => {
      alive = false;
    };
  }, [opts.named, opts.sensorType, tick]);
  return { devices, loading, reload: () => setTick((t) => t + 1) };
}
