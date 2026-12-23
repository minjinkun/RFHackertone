import { ApiError, type DataSource } from '../sources/source'
import { ContractError, parseMessage, parseReviewRequest, parseReviewResponse, parseSnapshot } from './contract'
import { applyMessage, applyReview, applySnapshot, emptyState, type DashState } from './state'
import type { ReviewAction, StreamMessage } from './types'

export type Connection = 'CONNECTING' | 'LIVE' | 'DELAYED' | 'POLLING' | 'DISCONNECTED' | 'CONTRACT_ERROR'

export interface ViewState {
  dash: DashState
  connection: Connection
  /** 계약 검증을 통과한 데이터를 마지막으로 받은 브라우저 시각(ms) */
  lastReceivedAt: number | null
  error: string | null
  /** 서버가 stream error로 알린 복구 가능한 문제 */
  serverNotice: string | null
  contractErrors: { at: number; message: string }[]
  reviews: Record<string, { pending: boolean; error: string | null }>
}

export const timing = {
  pollMs: 5000,
  /** 계약에 heartbeat 주기가 없으므로 B가 정한 값이다. */
  delayedMs: 15_000,
  deadMs: 30_000,
  openTimeoutMs: 10_000,
  resyncGapMs: 3000,
  maxBackoffMs: 30_000,
  maxReviewWaitMs: 30_000,
}

type Timer = ReturnType<typeof setTimeout>
const text = (e: unknown) => (e instanceof Error ? e.message : String(e))
const sleep = (msec: number) => new Promise((resolve) => setTimeout(resolve, msec))

// crypto.randomUUID는 HTTPS와 localhost에서만 제공되므로 사용하지 않는다.
const randomId = () => Array.from(crypto.getRandomValues(new Uint8Array(12)), (b) => b.toString(16).padStart(2, '0')).join('')

export class DashboardController {
  private view: ViewState = {
    dash: emptyState, connection: 'CONNECTING', lastReceivedAt: null, error: null,
    serverNotice: null, contractErrors: [], reviews: {},
  }
  private readonly listeners = new Set<() => void>()
  private closeStream: (() => void) | null = null
  /** null이면 메시지를 즉시 반영하고, 배열이면 snapshot이 도착할 때까지 보관한다. */
  private buffer: StreamMessage[] | null = []
  /** 연결을 새로 만들 때마다 증가한다. 이전 연결의 비동기 결과를 버리는 데 사용한다. */
  private epoch = 0
  private attempt = 0
  private lastSyncAt = 0
  private reconnectTimer?: Timer
  private openTimer?: Timer
  private pollTimer?: Timer
  private resyncTimer?: Timer
  private watchdog?: ReturnType<typeof setInterval>
  private running = false

  constructor(readonly source: DataSource) {}

  getState = () => this.view
  subscribe = (listener: () => void) => {
    this.listeners.add(listener)
    return () => void this.listeners.delete(listener)
  }
  private set(patch: Partial<ViewState>) {
    this.view = { ...this.view, ...patch }
    this.listeners.forEach((l) => l())
  }

  start() {
    this.running = true
    this.watchdog = setInterval(() => this.checkLiveness(), 1000)
    void this.loadFirst()
    this.connect()
  }

  stop() {
    this.running = false
    this.epoch++
    clearInterval(this.watchdog)
    this.clearTimers()
    this.closeStream?.()
    this.closeStream = null
  }

  /** 자동 재시도를 기다리지 않고 바로 다시 연결한다. */
  retry() {
    if (!this.running) return
    this.clearTimers()
    this.attempt = 0
    this.set({ connection: 'CONNECTING', error: null, serverNotice: null })
    void this.loadFirst()
    this.connect()
  }

  private clearTimers() {
    for (const t of [this.reconnectTimer, this.openTimer, this.pollTimer, this.resyncTimer]) clearTimeout(t)
    this.pollTimer = this.resyncTimer = undefined
  }

  /** 스트림이 열리기 전에도 화면을 채운다. 실패 처리는 스트림 경로가 맡는다. */
  private async loadFirst() {
    try {
      const snap = parseSnapshot(await this.source.fetchSnapshot())
      if (this.running && this.view.connection !== 'CONTRACT_ERROR') this.accept(applySnapshot(this.view.dash, snap))
    } catch (e) {
      if (this.running && e instanceof ContractError) this.contractFailure(e)
    }
  }

  private accept(dash: DashState, patch: Partial<ViewState> = {}) {
    this.set({ dash, lastReceivedAt: Date.now(), ...patch })
  }

  private connect() {
    this.closeStream?.()
    const epoch = ++this.epoch
    const current = () => this.running && epoch === this.epoch
    this.buffer = []
    clearTimeout(this.openTimer)
    this.openTimer = setTimeout(() => current() && this.fail(new Error('실시간 연결이 제한 시간 안에 열리지 않았습니다.')), timing.openTimeoutMs)
    this.closeStream = this.source.openStream({
      onOpen: () => {
        if (!current()) return
        clearTimeout(this.openTimer)
        void this.sync()
      },
      onMessage: (raw) => current() && this.receive(raw),
      onError: (e) => current() && this.fail(e),
    })
  }

  /** snapshot을 받은 뒤, 기다리는 동안 도착한 메시지를 이어서 반영한다. */
  private async sync() {
    const epoch = this.epoch
    this.buffer ??= []
    this.lastSyncAt = Date.now()
    try {
      const snap = parseSnapshot(await this.source.fetchSnapshot())
      if (epoch !== this.epoch || !this.running) return
      const pending = this.buffer ?? []
      this.buffer = null
      clearTimeout(this.pollTimer)
      this.pollTimer = undefined
      const dash = pending.reduce(applyMessage, applySnapshot(this.view.dash, snap))
      this.accept(dash, { connection: 'LIVE', error: null })
      if (dash.needsResync) this.requestResync()
    } catch (e) {
      if (epoch === this.epoch && this.running) this.fail(e)
    }
  }

  private requestResync() {
    if (this.resyncTimer || !this.running) return
    const wait = Math.max(0, this.lastSyncAt + timing.resyncGapMs - Date.now())
    this.resyncTimer = setTimeout(() => {
      this.resyncTimer = undefined
      // buffer가 있으면 동기화가 이미 진행 중이고, 스트림이 없으면 주기 조회가 대신한다.
      if (this.buffer === null && this.closeStream) void this.sync()
    }, wait)
  }

  private receive(raw: unknown) {
    let msg: StreamMessage
    try {
      msg = parseMessage(raw)
    } catch (e) {
      if (!(e instanceof ContractError)) throw e
      this.contractFailure(e)
      if (e.kind === 'schema') this.requestResync()
      return
    }
    if (msg.type !== 'error') this.attempt = 0
    else {
      const notice = `${msg.payload.message} (${msg.payload.code})`
      if (!msg.payload.recoverable) return this.fail(new Error(notice))
      this.set({ serverNotice: notice })
    }
    if (this.buffer) {
      this.buffer.push(msg)
      return
    }
    const dash = applyMessage(this.view.dash, msg)
    this.accept(dash, {
      connection: 'LIVE',
      ...(msg.type === 'system_status' && msg.payload.status === 'RUNNING' ? { serverNotice: null } : {}),
    })
    if (dash.needsResync) this.requestResync()
  }

  private contractFailure(e: ContractError) {
    this.set({ contractErrors: [{ at: Date.now(), message: e.message }, ...this.view.contractErrors].slice(0, 20) })
    if (e.kind !== 'version') return
    // 지원하지 않는 버전은 재시도로 해결되지 않으므로 사용자가 다시 연결할 때까지 멈춘다.
    this.epoch++
    this.clearTimers()
    this.closeStream?.()
    this.closeStream = null
    this.set({ connection: 'CONTRACT_ERROR', error: e.message })
  }

  /** 스트림을 닫고 주기 조회로 전환하며, 간격을 늘려 가면서 스트림을 다시 연다. */
  private fail(e: unknown) {
    this.epoch++
    clearTimeout(this.openTimer)
    clearTimeout(this.reconnectTimer)
    this.closeStream?.()
    this.closeStream = null
    if (e instanceof ContractError) {
      this.contractFailure(e)
      if (e.kind === 'version') return
    }
    // 이미 주기 조회가 동작 중이면 스트림 재시도 실패가 화면 상태를 흔들지 않게 한다.
    if (this.view.connection !== 'POLLING') {
      this.set({ connection: e instanceof ContractError ? 'CONTRACT_ERROR' : 'DISCONNECTED', error: text(e) })
    }
    const delay = Math.min(1000 * 2 ** this.attempt++, timing.maxBackoffMs)
    this.reconnectTimer = setTimeout(() => this.connect(), delay)
    this.pollTimer ??= setTimeout(() => void this.poll(), 0)
  }

  private async poll() {
    const timer = this.pollTimer
    // 응답을 기다리는 동안 스트림이 복구되거나 연결이 중단되면 결과를 버린다.
    const current = () => this.running && this.pollTimer === timer
    try {
      const snap = parseSnapshot(await this.source.fetchSnapshot())
      if (!current()) return
      this.accept(applySnapshot(this.view.dash, snap), { connection: 'POLLING', error: null })
    } catch (e) {
      if (!current()) return
      if (e instanceof ContractError) {
        this.contractFailure(e)
        if (e.kind === 'version') return
      }
      this.set({ connection: e instanceof ContractError ? 'CONTRACT_ERROR' : 'DISCONNECTED', error: text(e) })
    }
    this.pollTimer = setTimeout(() => void this.poll(), timing.pollMs)
  }

  private checkLiveness() {
    const { connection, lastReceivedAt } = this.view
    if ((connection !== 'LIVE' && connection !== 'DELAYED') || lastReceivedAt === null) return
    const silent = Date.now() - lastReceivedAt
    if (silent >= timing.deadMs) this.fail(new Error('서버에서 데이터가 오지 않아 다시 연결합니다.'))
    else if (silent >= timing.delayedMs && connection === 'LIVE') this.set({ connection: 'DELAYED' })
  }

  private setReview(eventId: string, pending: boolean, error: string | null) {
    this.set({ reviews: { ...this.view.reviews, [eventId]: { pending, error } } })
  }

  /** 서버가 확인한 뒤에만 화면의 리뷰 상태를 바꾼다. 성공 여부를 반환한다. */
  async review(eventId: string, action: ReviewAction, note: string | null): Promise<boolean> {
    if (this.view.reviews[eventId]?.pending) return false
    this.setReview(eventId, true, null)
    const key = `review-${eventId}-${randomId()}`
    try {
      const body = parseReviewRequest({ schema_version: '1.0', action, note })
      const res = parseReviewResponse(await this.sendReview(eventId, body, key))
      if (res.event_id !== eventId) throw new ContractError('schema', `review response: 요청한 이벤트와 다른 event_id ${res.event_id}`)
      this.set({ dash: applyReview(this.view.dash, res) })
      this.setReview(eventId, false, null)
      return true
    } catch (e) {
      let message = `리뷰를 저장하지 못했습니다. ${text(e)}`
      if (e instanceof ContractError) this.contractFailure(e)
      if (e instanceof ApiError && e.status === 404) message = '서버에 없는 이벤트입니다. 최신 상태를 다시 불러옵니다.'
      if (e instanceof ApiError && e.status === 409) message = '다른 변경과 충돌했습니다. 최신 상태를 확인한 뒤 다시 시도해 주세요.'
      if (e instanceof ContractError || (e instanceof ApiError && (e.status === 404 || e.status === 409))) this.requestResync()
      this.setReview(eventId, false, message)
      return false
    }
  }

  private async sendReview(eventId: string, body: Parameters<DataSource['submitReview']>[1], key: string) {
    for (let tries = 1; ; tries++) {
      try {
        return await this.source.submitReview(eventId, body, key)
      } catch (e) {
        const retryable = !(e instanceof ContractError) && (!(e instanceof ApiError) || e.status === 429 || e.status >= 500)
        const wait = (e instanceof ApiError ? e.retryAfterMs : null) ?? 500 * 2 ** (tries - 1)
        if (!retryable || tries >= 3 || wait > timing.maxReviewWaitMs || !this.running) throw e
        await sleep(wait)
      }
    }
  }
}
