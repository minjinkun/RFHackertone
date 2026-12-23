import { ContractError, MESSAGE_TYPES } from '../core/contract'
import type { ReviewRequest } from '../core/types'
import { ApiError, type DataSource, type StreamHandlers } from './source'

const PREFIX = '/api/v1'
const TIMEOUT_MS = 10_000

function retryAfter(value: string | null): number | null {
  if (!value) return null
  const wait = /^\d+$/.test(value) ? Number(value) * 1000 : Date.parse(value) - Date.now()
  return Number.isFinite(wait) ? Math.max(0, wait) : null
}

export class ApiSource implements DataSource {
  readonly kind = 'api'
  constructor(private readonly baseUrl = '') {}

  private async request(path: string, init: RequestInit = {}): Promise<unknown> {
    const res = await fetch(`${this.baseUrl}${PREFIX}${path}`, {
      cache: 'no-store', ...init, signal: AbortSignal.timeout(TIMEOUT_MS),
    })
    if (!res.ok) {
      const body = await res.json().catch(() => null)
      const error = body?.error
      throw new ApiError(res.status, String(error?.code ?? `HTTP_${res.status}`),
        String(error?.message ?? `서버가 HTTP ${res.status} 오류를 반환했습니다.`), retryAfter(res.headers.get('Retry-After')))
    }
    const text = await res.text()
    try {
      return JSON.parse(text)
    } catch {
      throw new ContractError('schema', `${path}: 응답이 JSON 형식이 아닙니다.`)
    }
  }

  fetchSnapshot() {
    return this.request('/dashboard/snapshot', { headers: { Accept: 'application/json' } })
  }

  openStream(handlers: StreamHandlers) {
    const es = new EventSource(`${this.baseUrl}${PREFIX}/dashboard/stream`)
    es.onopen = () => handlers.onOpen()
    const receive = (e: MessageEvent) => {
      let data: unknown
      try {
        data = JSON.parse(e.data)
      } catch {
        data = undefined // 컨트롤러에서 계약 오류로 기록된다.
      }
      handlers.onMessage(data)
    }
    // 이름이 있는 SSE 이벤트는 onmessage로 전달되지 않으므로 종류마다 등록한다.
    es.onmessage = receive
    for (const type of MESSAGE_TYPES) if (type !== 'error') es.addEventListener(type, receive)
    // 계약의 error 메시지와 브라우저의 연결 오류는 이벤트 이름이 같다. data 유무로 구분한다.
    es.addEventListener('error', (e) => {
      if (e instanceof MessageEvent) receive(e)
      else {
        es.close() // 재연결 간격과 재동기화는 컨트롤러가 관리한다.
        handlers.onError(new Error('실시간 연결이 끊어졌습니다.'))
      }
    })
    return () => es.close()
  }

  submitReview(eventId: string, body: ReviewRequest, idempotencyKey: string) {
    return this.request(`/events/${encodeURIComponent(eventId)}/review`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': idempotencyKey },
      body: JSON.stringify(body),
    })
  }
}
