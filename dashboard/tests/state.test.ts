import { describe, expect, it } from 'vitest'
import { ContractError, parseMessage, parseReviewRequest, parseSnapshot } from '../src/core/contract'
import { applyMessage, applyReview, applySnapshot, emptyState } from '../src/core/state'
import { mockTimeline } from '../src/sources/mock'
import { at, EVENT_ID, make, msg, raw, review, snap } from './helpers'

const initial = () => applySnapshot(emptyState, snap())
const band = (s: ReturnType<typeof initial>, i = 0) => s.data!.sensors[i].bands[0]

describe('계약 검증', () => {
  it('모든 계약 예시와 mock 재생 메시지를 허용한다', () => {
    expect(() => parseSnapshot(raw.snapshot)).not.toThrow()
    for (const m of [raw.score, raw.upsert, raw.closed]) expect(() => parseMessage(m)).not.toThrow()
    expect(() => parseReviewRequest(raw.reviewRequest)).not.toThrow()
    expect(mockTimeline.length).toBeGreaterThan(3)
  })
  it('알 수 없는 버전을 version 오류로 구분한다', () => {
    for (const run of [() => parseSnapshot({ ...raw.snapshot, schema_version: '2.0' }), () => parseMessage({ ...raw.score, schema_version: '1.1' })]) {
      expect(run).toThrow(expect.objectContaining({ kind: 'version' }))
    }
  })
  it('스키마에 없는 필드, 알 수 없는 종류, 잘못된 값을 거부한다', () => {
    const bad = [
      { ...raw.score, extra: 1 },
      { ...raw.score, payload: { ...raw.score.payload, extra: 1 } },
      { ...raw.score, type: 'unknown' }, { ...raw.score, type: 'toString' },
      { ...raw.score, payload: { ...raw.score.payload, anomaly_score: 1.2 } },
      { ...raw.closed, payload: { ...raw.closed.payload, status: 'ACTIVE' } },
      undefined, null, [],
    ]
    for (const m of bad) expect(() => parseMessage(m)).toThrow(ContractError)
  })
})

describe('점수와 센서', () => {
  it('점수를 현재 값과 시계열에 반영한다', () => {
    const s = applyMessage(initial(), parseMessage(raw.score))
    expect(band(s)).toMatchObject({ anomaly_score: 0.994, state: 'WATCH' })
    expect(s.data!.score_history).toHaveLength(4)
  })
  it('같은 message_id는 한 번만 적용한다', () => {
    const once = applyMessage(initial(), parseMessage(raw.score))
    expect(applyMessage(once, parseMessage(raw.score))).toBe(once)
  })
  it('늦게 도착한 점수는 현재 값을 덮어쓰지 않고 시계열의 제 위치에 들어간다', () => {
    let s = applyMessage(initial(), msg(raw.score, at(18), { timestamp: at(18), anomaly_score: 0.5 }))
    s = applyMessage(s, msg(raw.score, at(19), { timestamp: at(17), anomaly_score: 0.1 }))
    expect(band(s).anomaly_score).toBe(0.5)
    expect(s.data!.score_history.slice(-2).map((p) => p.anomaly_score)).toEqual([0.1, 0.5])
  })
  it('snapshot보다 먼저 만들어진 메시지는 버린다', () => {
    const s = applyMessage(initial(), msg(raw.score, at(10), { timestamp: at(30), anomaly_score: 0 }))
    expect(band(s).anomaly_score).toBe(0.987)
  })
  it('점수와 관계없이 서버의 state를 유지하고 null을 보존한다', () => {
    let s = applyMessage(initial(), msg(raw.score, at(17), { timestamp: at(17), anomaly_score: 0.01, state: 'ALERT' }))
    expect(band(s).state).toBe('ALERT')
    s = applyMessage(s, msg(raw.score, at(18), { timestamp: at(18), anomaly_score: null }))
    expect(band(s).anomaly_score).toBeNull()
  })
  it('센서 상태를 갱신하고, 순서가 뒤집힌 상태는 무시한다', () => {
    let s = applyMessage(initial(), make('sensor_status', at(20), { sensor_id: 'sensor-02', status: 'ERROR', last_seen_at: at(14), error_message: '수집 오류' }))
    s = applyMessage(s, make('sensor_status', at(19), { sensor_id: 'sensor-02', status: 'ONLINE', last_seen_at: at(19), error_message: null }))
    expect(s.data!.sensors[1].status).toBe('ERROR')
    expect(s.data!.summary.online_sensor_count).toBe(1)
    expect(s.sensorErrors['sensor-02']).toBe('수집 오류')
  })
  it('모르는 센서의 메시지를 받으면 재동기화를 요청한다', () => {
    expect(applyMessage(initial(), msg(raw.score, at(16), { sensor_id: 'x' })).needsResync).toBe(true)
  })
  it('시스템 상태도 last_update_at 순서를 지킨다', () => {
    const status = (sec: number, overall_state: string) =>
      make('system_status', at(30), { status: 'RUNNING', overall_state, model_status: 'READY', last_update_at: at(sec) })
    const s = applyMessage(applyMessage(initial(), status(20, 'ALERT')), status(18, 'NORMAL'))
    expect(s.data!.system.overall_state).toBe('ALERT')
  })
})

describe('이벤트', () => {
  it('같은 event_id는 기존 이벤트를 갱신한다', () => {
    let s = applyMessage(initial(), parseMessage(raw.upsert))
    s = applyMessage(s, msg(raw.upsert, at(21)))
    expect(s.data!.active_events).toHaveLength(1)
    expect(s.data!.active_events[0].state).toBe('ALERT')
  })
  it('오래된 upsert는 무시한다', () => {
    const s = applyMessage(applyMessage(initial(), parseMessage(raw.upsert)), msg(raw.upsert, at(22), { updated_at: at(18), state: 'WATCH' }))
    expect(s.data!.active_events[0].state).toBe('ALERT')
  })
  it('종료되면 최근 목록으로 옮기고 다시 활성화하지 않는다', () => {
    let s = applyMessage(initial(), parseMessage(raw.closed))
    s = applyMessage(s, msg(raw.upsert, at(40), { updated_at: at(40) }))
    expect(s.data!.active_events).toHaveLength(0)
    expect(s.data!.recent_events.map((e) => e.event_id)).toEqual([EVENT_ID])
    expect(s.data!.summary.active_event_count).toBe(0)
  })
  it('알 수 없는 reason_codes가 있어도 이벤트를 유지한다', () => {
    const s = applyMessage(initial(), msg(raw.upsert, at(21), { event_id: 'e2', reason_codes: ['NEW_CODE'] }))
    expect(s.data!.active_events).toHaveLength(2)
  })
})

describe('리뷰와 재동기화', () => {
  it('리뷰는 review_status만 바꾼다', () => {
    const before = initial()
    const after = applyReview(before, review({ review_status: 'DISMISSED' }))
    expect(after.data!.active_events[0]).toEqual({ ...before.data!.active_events[0], review_status: 'DISMISSED' })
  })
  it('리뷰 이전에 만들어진 메시지는 리뷰를 되돌리지 못하고, 이후 메시지는 반영된다', () => {
    let s = applyReview(initial(), review())
    s = applyMessage(s, parseMessage(raw.upsert))
    expect(s.data!.active_events[0]).toMatchObject({ state: 'ALERT', review_status: 'ACKNOWLEDGED' })
    s = applyMessage(s, msg(raw.upsert, at(25), { updated_at: at(25), review_status: 'DISMISSED' }))
    expect(s.data!.active_events[0].review_status).toBe('DISMISSED')
  })
  it('새 snapshot에 없는 활성 이벤트를 제거하고 점수 이력은 이어 붙인다', () => {
    let s = applyMessage(initial(), parseMessage(raw.score))
    s = applySnapshot(s, snap({ generated_at: at(50), active_events: [], score_history: [] }))
    expect(s.data!.active_events).toHaveLength(0)
    expect(s.data!.score_history).toHaveLength(4)
  })
  it('이미 받은 변경보다 오래된 snapshot이 최신 값을 덮어쓰지 않는다', () => {
    let s = applyMessage(applyMessage(initial(), parseMessage(raw.score)), parseMessage(raw.closed))
    s = applySnapshot(s, snap({ generated_at: at(18) }))
    expect(band(s).anomaly_score).toBe(0.994)
    expect(s.data!.active_events).toHaveLength(0)
    expect(s.data!.recent_events).toHaveLength(1)
  })
  it('세션이 바뀌면 이전 상태를 모두 버린다', () => {
    const s = applySnapshot(applyMessage(initial(), parseMessage(raw.score)),
      snap({ session: { ...raw.snapshot.session, session_id: 'new' }, score_history: [] }))
    expect(s.data!.score_history).toHaveLength(0)
    expect(s.seen.size).toBe(0)
  })
})
