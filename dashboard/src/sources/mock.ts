import snapshotExample from '../../../contracts/examples/snapshot.live.json'
import closedExample from '../../../contracts/examples/stream.event-closed.json'
import upsertExample from '../../../contracts/examples/stream.event-upsert.json'
import scoreExample from '../../../contracts/examples/stream.score-update.json'
import { parseMessage, parseReviewRequest, parseSnapshot } from '../core/contract'
import { applyMessage, applyReview, applySnapshot, emptyState } from '../core/state'
import type { ReviewRequest, ReviewResponse, ReviewStatus, RfState, StreamMessage } from '../core/types'
import { ApiError, type DataSource, type StreamHandlers } from './source'

const HEARTBEAT_MS = 5000
const REVIEW_STATUS = { ACKNOWLEDGE: 'ACKNOWLEDGED', DISMISS: 'DISMISSED', RESET: 'UNREVIEWED' } as const

const at = (second: number, millis = 0) => new Date(Date.UTC(2026, 11, 23, 13, 20, second, millis)).toISOString()

/** 예시 사이의 빈 시간을 채우는 시연용 값. [초, 센서 01 점수, 상태, 센서 02 점수, 상태] */
const demoScores: [number, number, RfState, number, RfState][] = [
  [17, 0.991, 'WATCH', 0.784, 'OBSERVE'], [18, 0.995, 'WATCH', 0.862, 'WATCH'],
  [19, 0.996, 'WATCH', 0.927, 'WATCH'], [20, 0.998, 'ALERT', 0.961, 'ALERT'],
  [22, 0.997, 'ALERT', 0.972, 'ALERT'], [24, 0.992, 'ALERT', 0.955, 'ALERT'],
  [26, 0.973, 'ALERT', 0.918, 'WATCH'], [28, 0.914, 'WATCH', 0.803, 'WATCH'],
  [30, 0.782, 'WATCH', 0.655, 'OBSERVE'], [32, 0.604, 'OBSERVE', 0.471, 'OBSERVE'],
  [35, 0.412, 'OBSERVE', 0.302, 'NORMAL'], [37, 0.236, 'NORMAL', 0.214, 'NORMAL'],
  [40, 0.182, 'NORMAL', 0.171, 'NORMAL'],
]
const systemStatus = (id: string, second: number, overall_state: RfState) => ({
  schema_version: '1.0', message_id: id, type: 'system_status', emitted_at: at(second, 60),
  payload: { status: 'RUNNING', overall_state, model_status: 'READY', last_update_at: at(second) },
})

export const mockTimeline: StreamMessage[] = [
  scoreExample, upsertExample, closedExample,
  systemStatus('demo-system-1', 20, 'ALERT'), systemStatus('demo-system-2', 37, 'NORMAL'),
  ...demoScores.flatMap(([second, s1, st1, s2, st2]) => [['sensor-01', s1, st1], ['sensor-02', s2, st2]].map(([sensor_id, anomaly_score, state]) => ({
    schema_version: '1.0', message_id: `demo-${sensor_id}-${second}`, type: 'score_update', emitted_at: at(second, 40),
    payload: { sensor_id, band_name: 'wifi-2g', timestamp: at(second), anomaly_score, state },
  }))),
].map(parseMessage).sort((a, b) => Date.parse(a.emitted_at) - Date.parse(b.emitted_at))

/** 계약 예시를 emitted_at 간격 그대로 재생하는 가상 서버. 연결이 끊겨도 서버 시간은 계속 흐른다. */
export class MockSource implements DataSource {
  readonly kind = 'mock'
  private server = applySnapshot(emptyState, parseSnapshot(snapshotExample))
  private readonly base = Date.parse(snapshotExample.generated_at)
  private readonly startedAt = Date.now()
  private readonly reviewed = new Map<string, ReviewStatus>()
  private readonly timers: ReturnType<typeof setTimeout>[]
  private readonly heartbeat: ReturnType<typeof setInterval>
  private stream: StreamHandlers | null = null
  private online = true
  private seq = 0

  constructor() {
    this.timers = mockTimeline.map((m) => setTimeout(() => this.publish(m), Date.parse(m.emitted_at) - this.base))
    this.heartbeat = setInterval(() => this.emit('heartbeat', { server_time: this.now() }), HEARTBEAT_MS)
  }

  private now() {
    return new Date(this.base + Date.now() - this.startedAt).toISOString()
  }

  private emit(type: StreamMessage['type'], payload: unknown) {
    this.publish(parseMessage({ schema_version: '1.0', message_id: `mock-${++this.seq}`, type, emitted_at: this.now(), payload }))
  }

  private publish(message: StreamMessage) {
    let msg = message
    if (msg.type === 'event_upsert' || msg.type === 'event_closed') {
      const review_status = this.reviewed.get(msg.payload.event_id)
      if (review_status) msg = { ...msg, payload: { ...msg.payload, review_status } }
    }
    this.server = applyMessage(this.server, msg)
    if (this.online) this.stream?.onMessage(structuredClone(msg))
  }

  async fetchSnapshot(): Promise<unknown> {
    if (!this.online) throw new Error('예시 서버와의 연결이 끊어진 상태입니다.')
    return structuredClone({ ...this.server.data!, generated_at: this.now() })
  }

  openStream(handlers: StreamHandlers) {
    this.stream = handlers
    queueMicrotask(() => {
      if (this.stream !== handlers) return
      if (this.online) handlers.onOpen()
      else handlers.onError(new Error('예시 서버와의 연결이 끊어진 상태입니다.'))
    })
    return () => {
      if (this.stream === handlers) this.stream = null
    }
  }

  async submitReview(eventId: string, body: ReviewRequest): Promise<ReviewResponse> {
    const request = parseReviewRequest(body)
    await new Promise((resolve) => setTimeout(resolve, 200))
    if (!this.online) throw new Error('예시 서버와의 연결이 끊어진 상태입니다.')
    const { active_events, recent_events } = this.server.data!
    if (![...active_events, ...recent_events].some((e) => e.event_id === eventId)) {
      throw new ApiError(404, 'EVENT_NOT_FOUND', 'Requested event does not exist')
    }
    const review_status = REVIEW_STATUS[request.action]
    this.reviewed.set(eventId, review_status)
    const response: ReviewResponse = {
      schema_version: '1.0', event_id: eventId, review_status,
      reviewed_at: this.now(), reviewed_by: 'supervisor-01', note: request.note,
    }
    this.server = applyReview(this.server, response)
    return response
  }

  /** 시연용: 네트워크 단절과 복구 */
  setOnline(online: boolean) {
    this.online = online
    if (!online) this.stream?.onError(new Error('예시 서버와의 연결이 끊어졌습니다.'))
  }

  /** 시연용: 뒤쪽 센서의 데이터 지연과 복구 */
  setSensorStale(stale: boolean) {
    const { system, model } = this.server.data!
    this.emit('sensor_status', {
      sensor_id: 'sensor-02', status: stale ? 'STALE' : 'ONLINE',
      last_seen_at: stale ? this.server.data!.sensors[1].last_seen_at : this.now(),
      error_message: stale ? '데이터 수신이 허용 지연 시간을 넘었습니다.' : null,
    })
    this.emit('system_status', {
      status: stale ? 'DEGRADED' : 'RUNNING', overall_state: system.overall_state,
      model_status: model.status, last_update_at: this.now(),
    })
  }

  dispose() {
    this.timers.forEach(clearTimeout)
    clearInterval(this.heartbeat)
    this.stream = null
  }
}
