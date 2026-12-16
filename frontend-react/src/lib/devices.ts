/**
 * 장치 목록 조회 훅 및 센서 종류 판별 유틸리티.
 * - 담당 기능: 현재 로그인 사용자의 그룹 권한에 맞는 센서 목록 조회, 마지막 수신 정보/kindView 기반 센서 종류 추정.
 * - 주요 연동 API: `GET /api/devices`.
 */
import { useEffect, useState } from "react";
import { api, qs } from "../api/client";
import type { Device } from "../api/types";

/**
 * 장치 메타 정보로부터 센서 종류(대문자)를 추정한다.
 * 마지막 수신 센서(`lastSensor`)를 우선 사용하고, 없으면 `kindView`의 첫 번째 키를 반환한다.
 */
export function sensorKind(d: { lastSensor?: string | null; kindView?: Record<string, boolean> | null }): string {
  const last = (d.lastSensor || "").toUpperCase();
  if (last) return last;
  const keys = Object.keys(d.kindView || {});
  return keys[0] ? keys[0].toUpperCase() : "";
}

/** 센서 종류 문자열이 초음파(`ULTRASONIC` 등 `ULTRA` 접두어)인지 판별한다. */
export function isUltra(kind: string | null | undefined): boolean {
  return String(kind || "").toUpperCase().startsWith("ULTRA");
}

/**
 * 현재 로그인 사용자가 조회 권한을 가진 장치 목록을 불러오는 훅.
 * - `opts.named`: 표시 이름이 등록된 장치만 조회
 * - `opts.sensorType`: 특정 센서 종류로 필터링
 * - 반환값: `{ devices, loading, reload }`
 */
export function useDevices(opts: { named?: boolean; sensorType?: string } = {}) {
  const [devices, setDevices] = useState<Device[]>([]);
  const [loading, setLoading] = useState(true);
  const [tick, setTick] = useState(0);
  useEffect(() => {
    // 언마운트 후 늦게 도착한 응답으로 상태를 갱신하지 않도록 가드 플래그 사용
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
