import { vi } from 'vitest'
import closed from '../../contracts/examples/stream.event-closed.json'
import upsert from '../../contracts/examples/stream.event-upsert.json'
import score from '../../contracts/examples/stream.score-update.json'
import snapshot from '../../contracts/examples/snapshot.live.json'
import reviewResponse from '../../contracts/examples/review.response.json'
import reviewRequest from '../../contracts/examples/review.request.json'
import { parseMessage, parseReviewResponse, parseSnapshot } from '../src/core/contract'
import type { DataSource, StreamHandlers } from '../src/sources/source'

export const raw = { snapshot, score, upsert, closed, reviewResponse, reviewRequest }
export const EVENT_ID = upsert.payload.event_id
export const snap = (patch: object = {}) => parseSnapshot({ ...structuredClone(snapshot), ...patch })
export const review = (patch: object = {}) => parseReviewResponse({ ...reviewResponse, ...patch })
export const at = (second: number) => new Date(Date.UTC(2026, 11, 23, 13, 20, second)).toISOString()

let seq = 0
/** 예시 메시지의 봉투와 payload 일부를 바꾸고 새 message_id를 붙인다. */
export const msg = (base: object, emitted_at: string, payload: object = {}) =>
  parseMessage({ ...base, message_id: `t-${++seq}`, emitted_at, payload: { ...(base as typeof score).payload, ...payload } })
export const make = (type: string, emitted_at: string, payload: object) =>
  parseMessage({ schema_version: '1.0', message_id: `t-${++seq}`, type, emitted_at, payload })

export class FakeSource implements DataSource {
  readonly kind = 'api'
  streams: { handlers: StreamHandlers; closed: boolean }[] = []
  fetchSnapshot = vi.fn(async (): Promise<unknown> => structuredClone(snapshot))
  submitReview = vi.fn(async (..._args: unknown[]): Promise<unknown> => reviewResponse)
  openStream(handlers: StreamHandlers) {
    const stream = { handlers, closed: false }
    this.streams.push(stream)
    return () => void (stream.closed = true)
  }
  get stream() {
    return this.streams[this.streams.length - 1]
  }
}
