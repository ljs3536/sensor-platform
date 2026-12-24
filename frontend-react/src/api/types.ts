/**
 * spring-api 백엔드 REST 응답·요청 DTO 타입 정의 모음(통합-API-상세명세서 Part 1, 실제 응답 기준).
 * - 담당 영역: 인증·역할·페이지 권한, 센서 현황·평면도·이벤트, 장치·사용자·그룹·감사로그,
 *   초음파 AI 진단모델·추론 이력, 진동·초음파 분석(FFT/PSD/속도 이력/내보내기),
 *   실시간 수신 모니터, 진동·초음파 통계, 통계 기준 프로파일, CSV 가져오기 상태.
 * - 주요 사용처: `api/client.ts`, `auth/AuthContext.tsx`, 모든 페이지 및 데이터 시각화 컴포넌트.
 */

// ---------------------------------------------------------------- 인증 · 역할 · 권한

/** 역할 코드(기본 시스템 역할 ADMIN/OPERATOR/VIEWER 및 사용자 정의 역할 코드). */
export type Role = string;

/** 동적 역할 정의 DTO(`GET /api/admin/roles`). */
export interface RoleDef {
  code: string;
  name: string;
  description: string;
  isSystem: boolean;
  isAdmin: boolean;
  canOperate: boolean;
  allowedPages: string[];
  userCount?: number;
}

/** 역할 권한 매트릭스에 표시되는 메뉴·하위 탭 카탈로그 항목. */
export interface PageCatalogItem {
  key: string;
  group: string;
  groupLabel: string;
  label: string;
  adminOnly: boolean;
}

/** 현재 로그인한 사용자 프로필 및 유효 권한 정보(`GET /api/auth/me`, `POST /api/auth/login`). */
export interface Me {
  id: number;
  username: string;
  displayName: string;
  role: Role;
  roleName?: string;
  isAdmin?: boolean;
  canOperate?: boolean;
  allowedPages?: string[];
  groups: { id: number; name: string }[];
  allMacs: boolean;
}

// ---------------------------------------------------------------- 센서 현황 · 평면도 · 알림 이벤트

/** 센서 현황 판정 상태 코드(심각도 순: alarm > lost > warn > ai_warn > caution > good > ok). */
export type SiteStateName = "alarm" | "lost" | "warn" | "ai_warn" | "caution" | "good" | "ok";

/** 센서 현황 대시보드용 단일 센서 상태 요약 DTO(`GET /api/site/status`). */
export interface SiteSensor {
  mac: string;
  displayName: string;
  location: string;
  visible: boolean;
  kindView: Record<string, boolean> | null;
  autoInferEnabled: boolean;
  activeModelId: number | null;
  photoFile: string;
  meta: Record<string, unknown> | null;
  lastGw: string;
  lastBattery: string;
  lastSensor: string;
  lastRssi: string;
  lastSsid: string;
  /** 최신 패킷의 센서 펌웨어 리비전(Rev) */
  lastRev?: string;
  lastAt: string | null;
  configPayload: Record<string, unknown> | null;
  limitMmS: number | null;
  goodMmS: number | null;
  cautionMmS: number | null;
  state: SiteStateName;
  link: string | null;
  alarm: string | null;
  since: string | null;
  vibeSrssMms: number | null;
  vibeSensorType: string | null;
  vibeHour: string | null;
  aiScore: number | null;
  aiThreshold: number | null;
  aiAnomaly: boolean | null;
  aiAt: string | null;
  aiModelName: string | null;
  /** 진동 AI 판정: na · good · watch(연속 미달) · over(연속 이상 → ai_warn) */
  aiState?: string;
  vibAiScore?: number | null;
  vibAiThreshold?: number | null;
  vibAiAnomaly?: boolean | null;
  vibAiAt?: string | null;
  vibAiDetail?: VibInferDetail | null;
  vibAiModelName?: string | null;
}

/** 센서 현황 전체 응답(센서 목록, 상태별 건수, 실시간 수집기 연결 상태). */
export interface SiteStatus {
  sensors: SiteSensor[];
  counts: { total: number; state?: Record<string, number> };
  receiver: { connected: boolean; active: boolean; dbOk: boolean };
  /** 현장 상태 감시 작업 생존 신호(worker_heartbeat). 없으면 구버전 서버. */
  watcherHealth?: WatcherHealth;
}

export interface WatcherHealth {
  alive: boolean;
  /** ok · starting · receiver_down(수신 끊김으로 점검 보류) · error · unknown(기록 없음) */
  status: string;
  lastCheckedAt: string | null;
  staleSeconds: number | null;
  intervalSeconds: number | null;
  thresholdSeconds: number;
}

/** 평면도 메타 정보(`GET /api/site/plans`). */
export interface FloorPlan {
  id: number;
  name: string;
  file: string;
  width: number;
  height: number;
  sortOrder: number;
  /** 관리 그룹 ID(NULL = 전사 평면도, ADMIN만 편집) */
  groupId?: number | null;
  /** 평면도 배치 화면 목록에서만: 이 사용자가 이름·이미지·삭제·관리 그룹을 바꿀 수 있는지 */
  editable?: boolean;
  createdAt: string;
}

/** 평면도 위 센서 마커 배치 좌표(0~1 정규화 비율 좌표 `x`, `y`). */
export interface Placement {
  mac: string;
  planId: number;
  x: number;
  y: number;
  updatedAt?: string;
}

/** 센서 상태 전이 알림 이벤트 및 확인(ack) 기록(`GET /api/site/events`). */
export interface SiteEvent {
  id: number;
  mac: string;
  displayName: string;
  prevState: SiteStateName;
  state: SiteStateName;
  link: string;
  alarm: string;
  changedAt: string;
  ackedAt: string | null;
  ackedBy: number | null;
  ackNote: string;
}

// ---------------------------------------------------------------- 장치 · 관리자(사용자·그룹·감사로그)

/** 장치 마스터 및 최신 수신 메타·평가 구간·자동 추론 설정 DTO(`GET /api/devices`). */
export interface Device {
  mac: string;
  displayName: string;
  location: string;
  visible: boolean;
  kindView: Record<string, boolean> | null;
  autoInferEnabled: boolean;
  activeModelId: number | null;
  activeModelName: string | null;
  /** 센서 종류별 진동 모델 지정. */
  vibModels?: Partial<Record<"PIEZO" | "ADXL", { modelId: number; autoInferEnabled: boolean; modelName: string }>>;
  photoFile: string;
  meta: Record<string, unknown> | null;
  lastGw: string;
  lastBattery: string;
  lastSensor: string;
  lastRssi: string;
  lastSsid: string;
  lastAt: string | null;
  /** 통계 제외 규칙 수 · 마지막 센서 이동 초기화 시각. */
  exclusionCount?: number;
  relocatedAt?: string | null;
  limitMmS: number | null;
  goodMmS: number | null;
  cautionMmS: number | null;
  packetCount?: number;
  configPayload?: Record<string, unknown> | null;
  configUpdatedAt?: string | null;
}

/** 관리자 화면용 사용자 계정 정보 DTO(`GET /api/admin/users`). */
export interface AdminUser {
  id: number;
  username: string;
  displayName: string;
  role: Role;
  enabled: boolean;
  failedLoginCount: number;
  lockedUntil: string | null;
  lastLoginAt: string | null;
  createdAt: string;
  groups: { id: number; name: string }[];
  locked: boolean;
}

/** 계층형 센서 접근 권한 그룹 DTO(`GET /api/admin/groups`). */
export interface Group {
  id: number;
  parentId: number | null;
  name: string;
  description: string;
  createdAt: string;
  deviceCount: number;
  userCount: number;
}

/** 시스템 보안·설정 변경 감사 로그 한 건 DTO(`GET /api/admin/audit-logs`). */
export interface AuditLog {
  id: number;
  userId: number | null;
  username: string | null;
  action: string;
  targetMac: string;
  detail: Record<string, unknown> | null;
  ipAddr: string;
  createdAt: string;
}

/** Spring 스타일 0-기반 페이지네이션 응답 래퍼(`items` 기반). */
export interface Page<T> {
  items: T[];
  total: number;
  page: number;
  size: number;
}

// ---------------------------------------------------------------- 초음파 AI 진단모델 · 추론 이력

/** 초음파 이상 탐지 AI 모델 목록 항목 DTO(`GET /api/models`). */
export interface AiModel {
  id: number;
  name: string;
  mac: string;
  sensorType: string;
  modelType: string;
  fileKey: string;
  params: Record<string, unknown>;
  sampleCount: number;
  scoreMin: number | null;
  scoreMax: number | null;
  scoreMean: number | null;
  threshold: number | null;
  trainEstimate: number | null;
  trainSeconds: number | null;
  status: "training" | "ready" | "failed" | "canceled";
  error: string;
  createdBy: number | null;
  createdAt: string;
  trainedAt: string | null;
  isDefault: boolean;
  appliedCount?: number;
  isActive?: boolean;
  /** ultrasonic | vibration */
  sensorDomain?: "ultrasonic" | "vibration";
  modelArch?: string;
  /** 진동 모델 전처리 스냅샷 요약 */
  preprocess?: VibPreprocess | null;
  featureMeta?: { channels?: string[]; channelThresholds?: Record<string, number>; trainCount?: number; valCount?: number } | null;
}

export interface VibPreprocess {
  sensorType: string;
  channels: string[];
  arch?: string;
  /** ProtoNet(PSD) 전용 */
  bins?: number;
  fMaxHz?: number;
  /** HOKO(g 파형) 전용 */
  fsHz?: number;
  samples?: number;
  gPerCount?: number;
  psd?: Record<string, unknown>;
  statProfileId?: number | null;
  filters?: Record<string, unknown>;
  window?: Record<string, unknown>;
  gPerLsb?: number;
  summary: string;
}

/** 진동 추론 채널별 설명: score(거리) / threshold(채널 임계치) = ratio(배율). */
export interface VibInferDetail {
  channels: Record<string, { score: number; threshold: number; ratio: number }>;
}

/** 진동 표본(PIEZO 패킷 / ADXL 세트) 행(`GET /api/models/vib-samples`). */
export interface VibSampleRow {
  sampleKey: string;
  /** 통계 제외 규칙에 걸린 표본(세트는 한 축이라도)이면 1. */
  excluded?: number;
  setKey: string | null;
  receivedAt: string;
  packetId: number;
  xId: number | null;
  yId: number | null;
  zId: number | null;
  sampleRate: number | null;
  sampleCount: number | null;
  score: number | null;
  threshold: number | null;
  anomaly: boolean | null;
  inferAt: string | null;
  detailJson: VibInferDetail | null;
  modelName: string | null;
  /** 추론 테스트 탭: `manualModel`로 지정한 모델의 최신 수동 추론 결과(없으면 null). */
  tScore?: number | null;
  tThreshold?: number | null;
  tAnomaly?: boolean | null;
  tAt?: string | null;
  tDetail?: VibInferDetail | null;
}

export interface VibAutoInferSettings {
  enabled: boolean;
  minSrssMmS: number;
  incompleteGraceS: number;
  alarmStreak: number;
}

/** AI 모델 상세 정보(학습 점수 배열, 적용 장치 목록, 누적 추론 통계 포함, `GET /api/models/{id}`). */
export interface AiModelDetail extends AiModel {
  trainScores: number[];
  packetCount: number;
  appliedDevices: { mac: string; displayName: string; autoInferEnabled: boolean }[];
  inferStats: {
    total: number;
    anomalies: number;
    scoreMin: number | null;
    scoreMax: number | null;
    scoreMean: number | null;
    lastAt: string | null;
  };
}

/** AI 서버 헬스, 전역 자동 추론 스위치, 진행 중 학습 작업, 학습 건수 제한 정보(`GET /api/models/status`). */
export interface ModelStatus {
  aiServer: {
    ok: boolean;
    reachable: boolean;
    role?: string;
    inferWorkers?: { alive: number; total: number };
    trainWorkers?: { alive: number; total: number };
  };
  autoInferEnabled: boolean;
  vibAutoInfer?: VibAutoInferSettings;
  defaultModel: AiModel | null;
  job: AiModel | null;
  limits: { minTrainPackets: number; maxTrainPackets: number };
}

/** 진단모델 데이터 확인/추론 테스트 탭의 초음파 패킷 행 DTO(자동 추론 결과 및 수동 테스트 점수 포함). */
export interface PacketRow {
  id: number;
  receivedAt: string;
  score: number | null;
  threshold: number | null;
  anomaly: boolean | null;
  inferAt: string | null;
  modelName: string | null;
  tScore: number | null;
  tThreshold: number | null;
  tAnomaly: boolean | null;
  tAt: string | null;
  /** 통계 제외 규칙에 걸린 패킷이면 1. */
  excluded?: number;
}

/** 1-기반 페이지네이션 응답 래퍼(`rows` 기반, 모델 패킷/이력 조회용). */
export interface Paged<T> {
  total: number;
  page: number;
  pages: number;
  size: number;
  rows: T[];
}

/** AI 추론 실행 이력 한 건 DTO(자동/수동 추론 공통, `GET /api/models/history`). */
export interface InferHistoryRow {
  id: number;
  packetId: number | null;
  modelId: number | null;
  modelName: string;
  modelDeleted: number | boolean;
  mac: string;
  displayName: string | null;
  source: "auto" | "manual";
  score: number;
  threshold: number;
  anomaly: boolean;
  createdBy: number | null;
  createdByName: string | null;
  createdAt: string;
  packetReceivedAt: string | null;
  sensorDomain?: "ultrasonic" | "vibration";
  setKey?: string | null;
  detailJson?: VibInferDetail | null;
}

// ---------------------------------------------------------------- 데이터 분석(초음파 · 진동 FFT/PSD · 속도 이력)

/** 초음파 단일 패킷 스펙트럼 계산 결과(주파수 kHz, FFT 크기 M, 추정 dB SPL). */
export interface UltrasonicItem {
  packetId: number;
  mac: string;
  receivedAt: string;
  freqKhz: number[];
  magnitude: number[];
  dbSpl: (number | null)[];
  dbLabel: string;
  dbFormula: string;
  info: string;
}

/** 초음파 패킷 상세 스펙트럼 + 해당 패킷의 자동/수동 추론 이력(`GET /api/models/packets/{id}`). */
export interface UltrasonicPacketDetail extends UltrasonicItem {
  id: number;
  history: {
    id: number;
    source: string;
    score: number;
    threshold: number;
    anomaly: boolean;
    createdAt: string;
    modelId: number | null;
    modelName: string;
  }[];
}

/** 진동 Welch PSD 연산 요약 및 장치 SRSS 한계값 판정 결과. */
export interface PsdSummary {
  on: boolean;
  unit: string;
  level?: number | null;
  limit_value?: number | null;
  axis_rms?: Record<string, number>;
  srss?: string;
  limit?: string;
  judgement?: string;
  state?: "none" | "ok" | "over";
  steps?: string;
  title?: string;
  warnings?: string[];
  segments?: Record<string, number>;
  target?: number;
  error?: string;
}

/** FFT/PSD 차트에 덧붙이는 합성 곡선(gN) 또는 가로 기준선(SRSS, 한계값) 트레이스. */
export interface Trace {
  ok: boolean;
  f: number[];
  y: number[];
  text?: string;
  unit?: string;
  level?: number | null;
  value?: number | null;
  device?: string;
}

/** 진동(PIEZO/ADXL) RAW·FFT/PSD 계산 응답 DTO(`POST /api/analysis/vibration`). */
export interface VibrationResult {
  kind: string;
  sensorType: string;
  x_label: string;
  y_label: string;
  fft_x_label: string;
  fft_label: string;
  series: Record<string, { t: number[]; y: number[] }>;
  fft: Record<string, { f: number[]; y: number[] }>;
  psd?: PsdSummary;
  gn?: Trace;
  window_correction?: string;
  window_factor?: string;
  srss?: Trace;
  srss_limit?: Trace;
  info: string;
  formula?: string;
  avg_status?: string;
  fft_avg?: { on: boolean; count: string };
  fft_log_x?: boolean;
  fft_log_y?: boolean;
  packetIds?: number[];
  mac?: string;
}

/** 속도 RMS 시간 이력의 세트/패킷 1건 계산 결과 행. */
export interface VelocityRow {
  set: number;
  packet_no: string;
  received_at: string;
  t: number;
  x?: number;
  y?: number;
  z?: number;
  srss?: number;
  vrms?: number;
  over: boolean;
  segments: Record<string, number>;
  packetIds: number[];
}

/** 다중 세트/패킷의 속도 RMS 시간 이력 응답 DTO(`POST /api/analysis/vibration/history`). */
export interface VelocityHistory {
  sensor: "ADXL" | "PIEZO";
  rows: VelocityRow[];
  skipped: string[];
  limit: number | null;
  device: string;
  mac: string;
  count: number;
  settings: { segment: string; overlap: number; target: number };
}

/** 진동 분석 데이터 CSV·JSON ZIP 내보내기 응답 DTO(`POST /api/analysis/vibration/export`). */
export interface ExportResult {
  good: number;
  requested: number;
  skipped: string[];
  files: string[];
  filename: string;
  contentBase64: string;
  size: number;
}

/** MEMS(ADXL) 3축(X/Y/Z) 패킷 묶음 세트 요약 항목. */
export interface AdxlSet {
  setKey: string;
  setNo: number;
  firstAt: string;
  receivedAt: string;
  packetCount: number;
  source: string;
  sampleRate: number | null;
  sampleCount: number | null;
  xId: number | null;
  yId: number | null;
  zId: number | null;
  packetIds: number[];
  complete: boolean;
}

/** PIEZO 또는 초음파 단일 패킷 요약 항목. */
export interface PacketBrief {
  id: number;
  receivedAt: string;
  axis: string;
  seq: string;
  tick: string;
  sampleRate: number | null;
  sampleCount: number | null;
  payloadBytes: number;
  source: string;
  minKhz?: number;
  intervalHz?: number;
}

/** 분석 대상 패킷/세트 목록 조회 응답 DTO(`GET /api/analysis/sets`). */
export interface SetsResponse {
  mac: string;
  sensorType: string;
  sets?: AdxlSet[];
  packets?: PacketBrief[];
}

// ---------------------------------------------------------------- 실시간 센서 수신 모니터

/** 실시간 수집기 구조화 로그 한 줄. */
export interface MonitorLog {
  at: string;
  mac: string;
  level: string;
  text: string;
}

/** 모니터 화면용 최신 초음파 스펙트럼 스냅샷. */
export interface UltraView {
  kind: "ultrasonic";
  x: number[];
  y: number[];
  db_y: (number | null)[];
  x_label: string;
  y_label: string;
  db_label: string;
  db_formula: string;
  received_at: string;
}

/** 모니터 화면용 최신 진동 원시 프레임 스냅샷. */
export interface VibeFrameView {
  kind: "vibration";
  sensorType: string;
  received_at: string;
  frames: {
    sensorType: string;
    axis: string;
    sampleRateCode: string;
    fs: number;
    sampleCount: number;
    sensorDataHex: string;
    acqStatus?: string;
    received_at: string;
  }[];
}

/** 실시간 수신 모니터 전체 스냅샷 DTO(`GET /api/monitor/state`). */
export interface MonitorState {
  connected: boolean;
  active: boolean;
  mode: string;
  origin: string;
  host: string;
  port: number;
  topic: string;
  qos: number;
  connected_at: string;
  messages: number;
  devices: string[];
  arrivals: Record<string, { count: number; last: string }>;
  graph_devices: string[];
  latest_device: string;
  target: string;
  configs: Record<string, Record<string, unknown>>;
  config_times: Record<string, string>;
  retain_state: Record<string, { state: string; at: string; how: string }>;
  csv_enabled: boolean;
  csv_saved: number;
  csv_errors: number;
  profiles: Record<string, string[]>;
  logs: MonitorLog[];
  collect_pending: Record<string, { since: string; packets: number; need: number; source: string }>;
  names: Record<string, string>;
  db_ok: boolean;
  spool_pending_files: number;
  latest: UltraView | VibeFrameView | null;
  latest_ultrasonic: UltraView | null;
  latest_frame: VibeFrameView | null;
  latest_vibration_computed?: VibrationResult;
}

/** MQTT retain 센서 명령 전송 결과 DTO(`POST /api/monitor/command`). */
export interface CommandResult {
  ok: boolean;
  payload: string;
  results: { mac: string; ok: boolean; error: string }[];
}

// ---------------------------------------------------------------- 통합 통계(진동 SRSS · 초음파 dB/ΔdB · 기준 프로파일 · CSV)

/** 진동 ISO 20816-3 평가 구간 경계(양호 상한, 주의 상한, 위험 기준, 센서별 커스텀 여부). */
export interface VibZones {
  good: number;
  caution: number;
  limit: number;
  custom: boolean;
}

/** 진동 통계 센서별 요약 및 시계열 버킷 항목. */
export interface VibStatsItem {
  mac: string;
  display_name: string;
  location: string;
  sensor_type: string;
  limit: number;
  zones: VibZones;
  has_stats: boolean;
  set_count?: number;
  rms?: number;
  peak?: number;
  srss?: number;
  srss_mms?: number;
  first_at?: string;
  last_at?: string;
  latest_srss_mms: number | null;
  latest_at: string | null;
  series: {
    t: string;
    srss_mms: number;
    srss_mms_max: number;
    x_mms?: number;
    y_mms?: number;
    z_mms?: number;
    rms?: number;
    peak?: number;
    set_count: number;
  }[];
}

/** 진동 통계 대시보드 응답 DTO(`GET /api/stats/vibration`). */
export interface VibStats {
  updated_at: string | null;
  period: string;
  since: string;
  bucket: string;
  items: VibStatsItem[];
  profile?: { id: number; summary?: string; note?: string };
}

/** 초음파 주파수 대역 메타 정의. */
export interface UltraBand {
  key: string;
  label: string;
  short: string;
  min_khz: number;
  max_khz: number;
}

/** 초음파 기간/버킷 단위 통계 요약(피크 Leq·L10·L90, 바닥 잡음, 돌출도, 기준 대비 ΔdB, 대역별 값). */
export interface UltraSummary {
  packet_count: number;
  peak_db: number | null;
  peak_db_max: number | null;
  peak_khz: number | null;
  peak_l10: number | null;
  peak_l90: number | null;
  floor_db: number | null;
  prominence_db: number | null;
  overall_db: number | null;
  overall_db_max: number | null;
  delta_peak_db: number | null;
  delta_floor_db: number | null;
  hour_count?: number;
  peak_hour?: string;
  [band: string]: unknown;
}

/** 초음파 센서별 기준 기간(baseline), 최근 1시간 요약, 기간 요약 및 시계열 항목. */
export interface UltraSensorStats {
  mac: string;
  name: string;
  location: string;
  last_at: string | null;
  baseline: {
    start: string | null;
    end: string | null;
    days: number;
    manual: boolean;
    collecting: boolean;
    hour_count: number;
    packet_count: number;
    peak_db: number | null;
    floor_db: number | null;
  } | null;
  latest: (UltraSummary & { hour: string }) | null;
  summary: UltraSummary | null;
  series: (UltraSummary & { bucket: string; label: string })[];
}

/** 초음파 통계 대시보드 응답 DTO(`GET /api/stats/ultrasonic`). */
export interface UltraStats {
  period: string;
  bucket: string;
  start: string;
  updated_at: string | null;
  baseline_days: number;
  bands: UltraBand[];
  totals: { sensors: number; with_data: number; packets: number };
  sensors: UltraSensorStats[];
}

/** 매시간 진동 통계 계산 기준 프로파일 버전 DTO(`GET /api/stats/vibration/profiles`). */
export interface StatProfile {
  id: number;
  settings: Record<string, unknown>;
  note: string;
  createdAt: string;
  summary: string;
  active: boolean;
}

/** 진동·초음파 통계 마지막 집계 시각 및 백그라운드 재집계 진행 상태(`GET /api/stats/status`). */
export interface StatsStatus {
  vibrationUpdatedAt: string | null;
  ultrasonicUpdatedAt: string | null;
  activeProfileId: number;
  rebuilding: boolean;
  rebuildTarget: string;
  computeAvailable: boolean;
  /** 통계 제외 규칙 변경으로 다시 계산할 시간 버킷 수. */
  recomputePending?: number;
}

/** 통계 제외 규칙(`/api/stats/exclusions`). 원본 패킷은 그대로 두고 통계 계산에서만 뺀다. */
export type ExclusionScope = "range" | "packet" | "set";
export type ExclusionReason = "anomaly" | "maintenance" | "relocated" | "other";
export interface StatExclusion {
  id: number;
  mac: string;
  displayName: string | null;
  scope: ExclusionScope;
  startAt: string | null;
  endAt: string | null;
  packetId: number | null;
  setKey: string | null;
  reason: ExclusionReason;
  memo: string;
  createdByName: string | null;
  createdAt: string;
}
export interface StatExclusionList {
  items: StatExclusion[];
  pendingBuckets: number;
}

/** 누적 CSV 폴더 일괄 가져오기 진행 상태 DTO(`GET /api/import/csv/status`). */
/** ingestor 격리(quarantine) 파일 현황(`GET /api/admin/quarantine`). */
export interface QuarantineSummary {
  dir: string;
  total: number;
  bytes: number;
  byOp: Record<string, number>;
  files: { name: string; records: number; bytes: number; modifiedAt: string }[];
  recent: {
    file: string;
    op: string;
    quarantinedAt: string;
    mac: string;
    error: string;
    preview: Record<string, unknown>;
  }[];
  sinceStart: number;
  /** 격리 파일 자동 삭제 일수(0 = 보관). 예전 ingestor는 보내지 않는다. */
  retentionDays?: number;
}

export interface CsvStatus {
  running: boolean;
  phase: string;
  done: number;
  total: number;
  result: Record<string, unknown> | null;
  error: string;
  started_at: string;
  finished_at: string;
  scan?: { files: number; folders: number; mb: number };
}
