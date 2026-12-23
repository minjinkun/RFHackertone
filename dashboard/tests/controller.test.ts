import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { DashboardController, timing } from '../src/core/controller'
import { ApiError } from '../src/sources/source'
import { at, EVENT_ID, FakeSource, raw } from './helpers'

let source: FakeSource
let ctl: DashboardController
const flush = () => vi.advanceTimersByTimeAsync(0)
const state = () => ctl.getState()
const heartbeat = (id: string) => ({ schema_version: '1.0', message_id: id, type: 'heartbeat', emitted_at: at(30), payload: { server_time: at(30) } })

beforeEach(() => {
  vi.useFakeTimers()
  source = new FakeSource()
  ctl = new DashboardController(source)
})
afterEach(() => {
  ctl.stop()
  vi.useRealTimers()
})
async function live() {
  ctl.start()
  source.stream.handlers.onOpen()
  await flush()
  expect(state().connection).toBe('LIVE')
}

describe('연결', () => {
  it('snapshot을 기다리는 동안 도착한 메시지를 보관했다가 반영한다', async () => {
    ctl.start()
    source.stream.handlers.onOpen()
    source.stream.handlers.onMessage(raw.upsert)
    await flush()
    expect(state().dash.data!.active_events[0].state).toBe('ALERT')
  })
  it('연결이 끊기면 마지막 수신 시각을 유지하고, 복구되면 snapshot을 다시 받는다', async () => {
    await live()
    const received = state().lastReceivedAt
    source.fetchSnapshot.mockRejectedValue(new Error('down'))
    await vi.advanceTimersByTimeAsync(500)
    source.stream.handlers.onError(new Error('끊김'))
    await flush()
    expect(state()).toMatchObject({ connection: 'DISCONNECTED', lastReceivedAt: received })
    expect(state().dash.data).not.toBeNull()

    source.fetchSnapshot.mockImplementation(async () => ({ ...raw.snapshot, generated_at: at(50), active_events: [] }))
    await vi.advanceTimersByTimeAsync(1000)
    expect(source.streams).toHaveLength(2)
    source.stream.handlers.onOpen()
    await flush()
    expect(state().connection).toBe('LIVE')
    expect(state().dash.data!.active_events).toHaveLength(0)
  })
  it('스트림만 실패하면 주기 조회로 전환하고, 스트림이 복구되면 조회를 멈춘다', async () => {
    await live()
    source.stream.handlers.onError(new Error('404'))
    await flush()
    expect(state().connection).toBe('POLLING')
    const calls = source.fetchSnapshot.mock.calls.length
    await vi.advanceTimersByTimeAsync(timing.pollMs)
    expect(source.fetchSnapshot.mock.calls.length).toBe(calls + 1)
    source.stream.handlers.onOpen()
    await flush()
    expect(state().connection).toBe('LIVE')
    const after = source.fetchSnapshot.mock.calls.length
    await vi.advanceTimersByTimeAsync(timing.pollMs * 2)
    expect(source.fetchSnapshot.mock.calls.length).toBe(after)
  })
  it('수신이 멈추면 지연을 표시하고, 계속 멈추면 다시 연결한다', async () => {
    await live()
    await vi.advanceTimersByTimeAsync(timing.delayedMs + 1000)
    expect(state().connection).toBe('DELAYED')
    source.stream.handlers.onMessage(heartbeat('h1'))
    expect(state().connection).toBe('LIVE')
    await vi.advanceTimersByTimeAsync(timing.deadMs + 1000)
    expect(source.streams[0].closed).toBe(true)
    expect(state().connection).not.toBe('LIVE')
  })
  it('중단한 뒤에는 요청하지 않는다', async () => {
    await live()
    source.stream.handlers.onError(new Error('x'))
    ctl.stop()
    const calls = source.fetchSnapshot.mock.calls.length
    await vi.advanceTimersByTimeAsync(60_000)
    expect(source.fetchSnapshot.mock.calls.length).toBe(calls)
    expect(source.streams).toHaveLength(1)
  })
})

describe('계약 오류', () => {
  it('snapshot 버전을 모르면 데이터를 반영하지 않고 자동 재시도도 멈춘다', async () => {
    source.fetchSnapshot.mockResolvedValue({ ...raw.snapshot, schema_version: '9.0' })
    ctl.start()
    await flush()
    expect(state().connection).toBe('CONTRACT_ERROR')
    expect(state().dash.data).toBeNull()
    await vi.advanceTimersByTimeAsync(60_000)
    expect(source.fetchSnapshot).toHaveBeenCalledTimes(1)
  })
  it('스트림 버전을 모르면 스트림을 닫는다', async () => {
    await live()
    source.stream.handlers.onMessage({ ...raw.score, schema_version: '2.0' })
    expect(state().connection).toBe('CONTRACT_ERROR')
    expect(source.stream.closed).toBe(true)
  })
  it('잘못된 메시지 하나는 기록하고 버린 뒤 재동기화한다', async () => {
    await live()
    const calls = source.fetchSnapshot.mock.calls.length
    source.stream.handlers.onMessage({ ...raw.score, extra: true })
    expect(state().contractErrors).toHaveLength(1)
    expect(state().dash.data!.score_history).toHaveLength(3)
    await vi.advanceTimersByTimeAsync(timing.resyncGapMs)
    expect(source.fetchSnapshot.mock.calls.length).toBe(calls + 1)
    expect(state().connection).toBe('LIVE')
  })
})

describe('리뷰', () => {
  it('계약 형식으로 요청하고 응답을 받은 뒤 반영한다', async () => {
    await live()
    const done = ctl.review(EVENT_ID, 'ACKNOWLEDGE', raw.reviewRequest.note)
    expect(state().dash.data!.active_events[0].review_status).toBe('UNREVIEWED')
    expect(await done).toBe(true)
    expect(source.submitReview.mock.calls[0].slice(0, 2)).toEqual([EVENT_ID, raw.reviewRequest])
    expect(state().dash.data!.active_events[0]).toMatchObject({ review_status: 'ACKNOWLEDGED', state: 'WATCH', status: 'ACTIVE' })
  })
  it('일시 오류는 같은 Idempotency-Key로 재시도한다', async () => {
    await live()
    source.submitReview.mockRejectedValueOnce(new ApiError(503, 'SERVICE_UNAVAILABLE', 'x'))
    source.submitReview.mockRejectedValueOnce(new ApiError(429, 'RATE_LIMITED', 'x', 2000))
    const done = ctl.review(EVENT_ID, 'DISMISS', null)
    await vi.advanceTimersByTimeAsync(2600)
    expect(await done).toBe(true)
    expect(new Set(source.submitReview.mock.calls.map((c) => c[2])).size).toBe(1)
    expect(source.submitReview).toHaveBeenCalledTimes(3)
  })
  it('400은 재시도하지 않고, 409는 재동기화한다', async () => {
    await live()
    source.submitReview.mockRejectedValueOnce(new ApiError(400, 'INVALID_REQUEST', 'x'))
    expect(await ctl.review(EVENT_ID, 'DISMISS', null)).toBe(false)
    expect(source.submitReview).toHaveBeenCalledTimes(1)
    const calls = source.fetchSnapshot.mock.calls.length
    source.submitReview.mockRejectedValueOnce(new ApiError(409, 'REVIEW_CONFLICT', 'x'))
    expect(await ctl.review(EVENT_ID, 'DISMISS', null)).toBe(false)
    await vi.advanceTimersByTimeAsync(timing.resyncGapMs)
    expect(source.fetchSnapshot.mock.calls.length).toBe(calls + 1)
    expect(state().reviews[EVENT_ID].error).toContain('충돌')
  })
})
