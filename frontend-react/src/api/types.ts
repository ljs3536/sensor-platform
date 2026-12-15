/** spring-api 응답 타입(통합-API-상세명세서 Part 1, 실제 응답 기준). */

export type Role = string;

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

export interface PageCatalogItem {
  key: string;
  group: string;
  groupLabel: string;
  label: string;
  adminOnly: boolean;
}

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

export type SiteStateName = "alarm" | "lost" | "warn" | "late" | "caution" | "good" | "ok" | "idle";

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
}

export interface SiteStatus {
  sensors: SiteSensor[];
  counts: { total: number; state?: Record<string, number> };
  receiver: { connected: boolean; active: boolean; dbOk: boolean };
}

export interface FloorPlan {
  id: number;
  name: string;
  file: string;
  width: number;
  height: number;
  sortOrder: number;
  createdAt: string;
}

export interface Placement {
  mac: string;
  planId: number;
  x: number;
  y: number;
  updatedAt?: string;
}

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

export interface Device {
  mac: string;
  displayName: string;
  location: string;
  visible: boolean;
  kindView: Record<string, boolean> | null;
  autoInferEnabled: boolean;
  activeModelId: number | null;
  activeModelName: string | null;
  photoFile: string;
  meta: Record<string, unknown> | null;
  lastGw: string;
  lastBattery: string;
  lastSensor: string;
  lastRssi: string;
  lastSsid: string;
  lastAt: string | null;
  limitMmS: number | null;
  goodMmS: number | null;
  cautionMmS: number | null;
  packetCount?: number;
  configPayload?: Record<string, unknown> | null;
  configUpdatedAt?: string | null;
}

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

export interface Group {
  id: number;
  parentId: number | null;
  name: string;
  description: string;
  createdAt: string;
  deviceCount: number;
  userCount: number;
}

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

export interface Page<T> {
  items: T[];
  total: number;
  page: number;
  size: number;
}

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
}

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

export interface ModelStatus {
  aiServer: {
    ok: boolean;
    reachable: boolean;
    role?: string;
    inferWorkers?: { alive: number; total: number };
    trainWorkers?: { alive: number; total: number };
  };
  autoInferEnabled: boolean;
  defaultModel: AiModel | null;
  job: AiModel | null;
  limits: { minTrainPackets: number; maxTrainPackets: number };
}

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
}

export interface Paged<T> {
  total: number;
  page: number;
  pages: number;
  size: number;
  rows: T[];
}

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
}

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

export interface VibrationResult {
  kind: string;
  sensorType: string;
  x_label: string;
  y_label: string;
  fft_x_label: string;
  fft_label: string;
  series: Record<string, { t: number[]; y: number[] }>;
  fft: Record<string, { f: number[]; y: number[] }>;
  psd?: { on: boolean; unit: string; level?: number | null; limit_value?: number | null; axis_rms?: Record<string, number> };
  gn?: { ok: boolean; f: number[]; y: number[]; text?: string };
  window_correction?: string;
  srss?: { ok: boolean; level?: number; unit?: string; text?: string; f?: number[]; y?: number[] };
  srss_limit?: { ok: boolean; value: number; device: string };
  info: string;
  fft_log_x?: boolean;
  fft_log_y?: boolean;
  packetIds?: number[];
  mac?: string;
}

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

export interface SetsResponse {
  mac: string;
  sensorType: string;
  sets?: AdxlSet[];
  packets?: PacketBrief[];
}

export interface MonitorLog {
  at: string;
  mac: string;
  level: string;
  text: string;
}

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
  collect_pending: Record<string, unknown>;
  names: Record<string, string>;
  db_ok: boolean;
  spool_pending_files: number;
  latest: UltraView | VibeFrameView | null;
  latest_ultrasonic: UltraView | null;
  latest_frame: VibeFrameView | null;
  latest_vibration_computed?: VibrationResult;
}

export interface CommandResult {
  ok: boolean;
  payload: string;
  results: { mac: string; ok: boolean; error: string }[];
}

export interface VibZones {
  good: number;
  caution: number;
  limit: number;
  custom: boolean;
}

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

export interface VibStats {
  updated_at: string | null;
  period: string;
  since: string;
  bucket: string;
  items: VibStatsItem[];
  profile?: { id: number; summary?: string; note?: string };
}

export interface UltraBand {
  key: string;
  label: string;
  short: string;
  min_khz: number;
  max_khz: number;
}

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

export interface StatProfile {
  id: number;
  settings: Record<string, unknown>;
  note: string;
  createdAt: string;
  summary: string;
  active: boolean;
}

export interface StatsStatus {
  vibrationUpdatedAt: string | null;
  ultrasonicUpdatedAt: string | null;
  activeProfileId: number;
  rebuilding: boolean;
  rebuildTarget: string;
  computeAvailable: boolean;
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
