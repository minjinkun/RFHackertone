import type { ReviewRequest } from '../core/types'

export interface StreamHandlers {
  onOpen(): void
  /** JSON.parse만 끝낸 값. 계약 검증은 컨트롤러가 수행한다. */
  onMessage(data: unknown): void
  onError(error: Error): void
}

/** API와 mock이 함께 구현하는 경계. 반환값은 모두 검증되지 않은 데이터다. */
export interface DataSource {
  readonly kind: 'mock' | 'api'
  fetchSnapshot(): Promise<unknown>
  /** 반환된 함수를 호출하면 스트림이 닫힌다. */
  openStream(handlers: StreamHandlers): () => void
  submitReview(eventId: string, body: ReviewRequest, idempotencyKey: string): Promise<unknown>
  dispose?(): void
}

export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string, message: string, readonly retryAfterMs: number | null = null) {
    super(message)
    this.name = 'ApiError'
  }
}
