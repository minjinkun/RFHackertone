// contracts/*.schema.json 1.0과 일대일로 대응하는 타입. 필드를 임의로 추가하지 않는다.
export type RfState = 'NORMAL' | 'OBSERVE' | 'WATCH' | 'ALERT'
export type SystemStatus = 'RUNNING' | 'DEGRADED' | 'OFFLINE'
export type ModelStatus = 'READY' | 'WARMING' | 'ERROR' | 'OFFLINE'
export type SensorStatus = 'ONLINE' | 'STALE' | 'OFFLINE' | 'ERROR'
export type ReviewStatus = 'UNREVIEWED' | 'ACKNOWLEDGED' | 'DISMISSED'
export type ReviewAction = 'ACKNOWLEDGE' | 'DISMISS' | 'RESET'

export interface BandStatus {
  band_name: string
  anomaly_score: number | null
  state: RfState
  updated_at: string | null
}
export interface Sensor {
  sensor_id: string
  display_name: string
  location: string | null
  status: SensorStatus
  last_seen_at: string | null
  bands: BandStatus[]
}
export interface ScorePoint {
  sensor_id: string
  band_name: string
  timestamp: string
  anomaly_score: number | null
  state: RfState
}
export interface EvidenceItem {
  label: string
  current: number | string | boolean | null
  baseline: number | string | boolean | null
  unit: string | null
}
export interface RfEvent {
  event_id: string
  status: 'ACTIVE' | 'RESOLVED'
  state: 'OBSERVE' | 'WATCH' | 'ALERT'
  review_status: ReviewStatus
  started_at: string
  updated_at: string
  ended_at: string | null
  duration_seconds: number
  anomaly_score: number
  band_name: string
  sensor_ids: string[]
  location_hint: string | null
  reason_codes: string[]
  explanation: string
  evidence: EvidenceItem[]
}
export interface Snapshot {
  schema_version: '1.0'
  generated_at: string
  system: { status: SystemStatus; overall_state: RfState; last_update_at: string }
  session: {
    session_id: string
    display_name: string
    mode: 'BASELINE' | 'LIVE' | 'REPLAY'
    status: 'PREPARING' | 'RUNNING' | 'FINISHED'
    started_at: string | null
  } | null
  model: { status: ModelStatus; version: string | null; last_inference_at: string | null }
  summary: { online_sensor_count: number; total_sensor_count: number; active_event_count: number }
  sensors: Sensor[]
  score_history: ScorePoint[]
  active_events: RfEvent[]
  recent_events: RfEvent[]
}

interface Message<T extends string, P> {
  schema_version: '1.0'
  message_id: string
  type: T
  emitted_at: string
  payload: P
}
export type StreamMessage =
  | Message<'system_status', { status: SystemStatus; overall_state: RfState; model_status: ModelStatus; last_update_at: string }>
  | Message<'sensor_status', { sensor_id: string; status: SensorStatus; last_seen_at: string | null; error_message: string | null }>
  | Message<'score_update', ScorePoint>
  | Message<'event_upsert', RfEvent>
  | Message<'event_closed', RfEvent>
  | Message<'heartbeat', { server_time: string }>
  | Message<'error', { code: string; message: string; recoverable: boolean }>

export interface ReviewRequest {
  schema_version: '1.0'
  action: ReviewAction
  note: string | null
}
export interface ReviewResponse {
  schema_version: '1.0'
  event_id: string
  review_status: ReviewStatus
  reviewed_at: string | null
  reviewed_by: string | null
  note: string | null
}
