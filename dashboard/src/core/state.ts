import type { ReviewResponse, ReviewStatus, RfEvent, ScorePoint, Sensor, Snapshot, StreamMessage } from './types'

/** 센서·대역 하나당 보관하는 최대 시계열 길이 */
const MAX_POINTS = 600
const MAX_SEEN = 2000
const MAX_RECENT = 100

export interface DashState {
  data: Snapshot | null
  seen: ReadonlySet<string>
  /** 항목별로 마지막으로 반영한 메시지의 emitted_at(ms) */
  eventAt: Record<string, number>
  sensorAt: Record<string, number>
  systemAt: number
  /** 서버가 마지막으로 알려 준 시각(ms) */
  serverAt: number
  sensorErrors: Record<string, string>
  /** 리뷰 응답보다 먼저 만들어진 메시지가 리뷰 상태를 되돌리지 못하게 한다. */
  reviews: Record<string, { status: ReviewStatus; at: number }>
  /** 현재 상태만으로 메시지를 해석할 수 없어 snapshot이 다시 필요하다. */
  needsResync: boolean
}

export const emptyState: DashState = {
  data: null, seen: new Set(), eventAt: {}, sensorAt: {}, systemAt: 0, serverAt: 0,
  sensorErrors: {}, reviews: {}, needsResync: false,
}

const ms = (iso: string) => Date.parse(iso)
const seriesKey = (p: { sensor_id: string; band_name: string }) => `${p.sensor_id}\0${p.band_name}`

function withReview(state: DashState, event: RfEvent, at: number): RfEvent {
  const review = state.reviews[event.event_id]
  return review && at <= review.at ? { ...event, review_status: review.status } : event
}

function summarize(data: Snapshot): Snapshot {
  return {
    ...data,
    summary: {
      online_sensor_count: data.sensors.filter((s) => s.status === 'ONLINE').length,
      total_sensor_count: data.sensors.length,
      active_event_count: data.active_events.length,
    },
  }
}

/** 단건 점수 추가 시 다른 시리즈를 다시 파싱·정렬하지 않고 해당 시리즈만 갱신한다. */
function insertScorePoint(history: ScorePoint[], point: ScorePoint): ScorePoint[] {
  const targetMs = ms(point.timestamp)
  const others: ScorePoint[] = []
  const same: ScorePoint[] = []
  for (const item of history) {
    if (item.sensor_id === point.sensor_id && item.band_name === point.band_name) same.push(item)
    else others.push(item)
  }
  const last = same[same.length - 1]
  if (!last || targetMs > ms(last.timestamp)) {
    same.push(point)
  } else {
    let inserted = false
    for (let i = same.length - 1; i >= 0; i--) {
      const curMs = ms(same[i].timestamp)
      if (curMs === targetMs) {
        same[i] = point
        inserted = true
        break
      }
      if (curMs < targetMs) {
        same.splice(i + 1, 0, point)
        inserted = true
        break
      }
    }
    if (!inserted) same.unshift(point)
  }
  const trimmed = same.length > MAX_POINTS ? same.slice(-MAX_POINTS) : same
  return [...others, ...trimmed]
}
/** 뒤에 오는 배열의 값이 같은 시각의 앞선 값을 대체한다. */
function mergeHistory(...lists: ScorePoint[][]): ScorePoint[] {
  const series = new Map<string, Map<number, ScorePoint>>()
  for (const p of lists.flat()) {
    const key = seriesKey(p)
    if (!series.has(key)) series.set(key, new Map())
    series.get(key)!.set(ms(p.timestamp), p)
  }
  return [...series.values()].flatMap((points) =>
    [...points.entries()].sort(([a], [b]) => a - b).slice(-MAX_POINTS).map(([, p]) => p))
}

export function applySnapshot(state: DashState, snap: Snapshot): DashState {
  const at = ms(snap.generated_at)
  const cur = state.data
  if (!cur || cur.session?.session_id !== snap.session?.session_id) {
    return { ...emptyState, data: snap, systemAt: at, serverAt: at }
  }
  if (at < ms(cur.generated_at)) return { ...state, needsResync: false }

  // snapshot이 생성된 뒤에 발생한 변경을 이미 받았다면 그 값을 유지한다.
  const sensors = snap.sensors.map((s): Sensor => {
    const old = cur.sensors.find((o) => o.sensor_id === s.sensor_id)
    if (!old) return s
    const base = (state.sensorAt[s.sensor_id] ?? 0) > at ? { ...s, status: old.status, last_seen_at: old.last_seen_at } : s
    return {
      ...base,
      bands: s.bands.map((b) => {
        const o = old.bands.find((x) => x.band_name === b.band_name)
        return o?.updated_at && b.updated_at && ms(o.updated_at) > ms(b.updated_at) ? o : b
      }),
    }
  })
  const newer = (e: RfEvent) => (state.eventAt[e.event_id] ?? 0) > at
  const keptActive = cur.active_events.filter(newer)
  const keptRecent = cur.recent_events.filter(newer)
  const kept = new Set([...keptActive, ...keptRecent].map((e) => e.event_id))
  const fromSnap = (list: RfEvent[]) => list.filter((e) => !kept.has(e.event_id)).map((e) => withReview(state, e, at))
  const systemNewer = state.systemAt > at

  const data: Snapshot = {
    ...snap,
    system: systemNewer ? cur.system : snap.system,
    model: systemNewer ? { ...snap.model, status: cur.model.status } : snap.model,
    sensors,
    score_history: mergeHistory(cur.score_history, snap.score_history),
    active_events: [...keptActive, ...fromSnap(snap.active_events)],
    recent_events: [...keptRecent, ...fromSnap(snap.recent_events)],
  }
  const preserved = kept.size > 0 || sensors.some((s) => (state.sensorAt[s.sensor_id] ?? 0) > at)
  return {
    ...state,
    data: preserved ? summarize(data) : data,
    systemAt: Math.max(state.systemAt, at),
    serverAt: Math.max(state.serverAt, at),
    sensorErrors: Object.fromEntries(Object.entries(state.sensorErrors).filter(([id]) =>
      sensors.some((s) => s.sensor_id === id && s.status !== 'ONLINE'))),
    needsResync: false,
  }
}

function applyEvent(state: DashState, data: Snapshot, incoming: RfEvent, at: number, closing: boolean): DashState {
  const id = incoming.event_id
  const closed = data.recent_events.find((e) => e.event_id === id)
  const current = closed ?? data.active_events.find((e) => e.event_id === id)
  const resolved = closing || incoming.status === 'RESOLVED'

  // 종료된 이벤트 ID는 다시 활성화되지 않는다.
  if (closed && !resolved) return state
  if (current) {
    const diff = ms(incoming.updated_at) - ms(current.updated_at)
    if (diff < 0 || (diff === 0 && at < (state.eventAt[id] ?? 0))) {
      // 종료 메시지가 현재 값보다 오래됐다면 어느 쪽이 맞는지 서버에 확인한다.
      return resolved && !closed ? { ...state, needsResync: true } : state
    }
  }

  const event = withReview(state, incoming, at)
  const replace = (list: RfEvent[]) => list.map((e) => (e.event_id === id ? event : e))
  const next = resolved
    ? {
        ...data,
        active_events: data.active_events.filter((e) => e.event_id !== id),
        recent_events: closed ? replace(data.recent_events) : [event, ...data.recent_events].slice(0, MAX_RECENT),
      }
    : { ...data, active_events: current ? replace(data.active_events) : [event, ...data.active_events] }
  return { ...state, data: summarize(next), eventAt: { ...state.eventAt, [id]: at } }
}

export function applyMessage(prev: DashState, msg: StreamMessage): DashState {
  if (!prev.data || prev.seen.has(msg.message_id)) return prev
  const seen = new Set(prev.seen).add(msg.message_id)
  if (seen.size > MAX_SEEN) seen.delete(seen.values().next().value!)
  const at = ms(msg.emitted_at)
  if (at < ms(prev.data.generated_at)) return { ...prev, seen }

  const state: DashState = { ...prev, seen, serverAt: Math.max(prev.serverAt, at) }
  const data = prev.data
  switch (msg.type) {
    case 'system_status': {
      const p = msg.payload
      const diff = ms(p.last_update_at) - ms(data.system.last_update_at)
      if (diff < 0 || (diff === 0 && at < state.systemAt)) return state
      return {
        ...state,
        systemAt: at,
        data: {
          ...data,
          system: { status: p.status, overall_state: p.overall_state, last_update_at: p.last_update_at },
          model: { ...data.model, status: p.model_status },
        },
      }
    }
    case 'sensor_status': {
      const p = msg.payload
      if (!data.sensors.some((s) => s.sensor_id === p.sensor_id)) return { ...state, needsResync: true }
      if (at < (state.sensorAt[p.sensor_id] ?? 0)) return state
      const { [p.sensor_id]: _old, ...sensorErrors } = state.sensorErrors
      if (p.error_message) sensorErrors[p.sensor_id] = p.error_message
      return {
        ...state,
        sensorErrors,
        sensorAt: { ...state.sensorAt, [p.sensor_id]: at },
        data: summarize({
          ...data,
          sensors: data.sensors.map((s) =>
            s.sensor_id === p.sensor_id ? { ...s, status: p.status, last_seen_at: p.last_seen_at } : s),
        }),
      }
    }
    case 'score_update': {
      const p = msg.payload
      const sensor = data.sensors.find((s) => s.sensor_id === p.sensor_id)
      if (!sensor) return { ...state, needsResync: true }
      const band = sensor.bands.find((b) => b.band_name === p.band_name)
      const next = { band_name: p.band_name, anomaly_score: p.anomaly_score, state: p.state, updated_at: p.timestamp }
      const stale = band?.updated_at && ms(p.timestamp) < ms(band.updated_at)
      const bands = stale ? sensor.bands
        : band ? sensor.bands.map((b) => (b === band ? next : b))
        : [...sensor.bands, next]
      return {
        ...state,
        data: {
          ...data,
          sensors: data.sensors.map((s) => (s === sensor ? { ...s, bands } : s)),
          // 늦게 도착한 점수도 시계열에서는 원래 시각의 위치에 기록한다.
          score_history: insertScorePoint(data.score_history, p),
        },
      }
    }
    case 'event_upsert':
      return applyEvent(state, data, msg.payload, at, false)
    case 'event_closed':
      return applyEvent(state, data, msg.payload, at, true)
    default:
      return state
  }
}

/** 리뷰 상태만 바꾼다. RF state, status, anomaly_score는 건드리지 않는다. */
export function applyReview(state: DashState, res: ReviewResponse): DashState {
  if (!state.data) return state
  const at = res.reviewed_at ? ms(res.reviewed_at) : state.serverAt
  const known = state.reviews[res.event_id]
  if (known && known.at > at) return state
  const update = (list: RfEvent[]) =>
    list.map((e) => (e.event_id === res.event_id ? { ...e, review_status: res.review_status } : e))
  return {
    ...state,
    reviews: { ...state.reviews, [res.event_id]: { status: res.review_status, at } },
    data: { ...state.data, active_events: update(state.data.active_events), recent_events: update(state.data.recent_events) },
  }
}
