import { useId, useState } from 'react'
import type { ReviewAction, RfEvent, Sensor } from '../core/types'
import { StateBadge } from './StateBadge'
import { duration, evidence, reasonLabel, reviewLabel, score, time } from './format'

interface Props {
  event: RfEvent
  sensors: Sensor[]
  review?: { pending: boolean; error: string | null }
  onReview(action: ReviewAction, note: string | null): Promise<boolean>
}

export function EventCard({ event: e, sensors, review, onReview }: Props) {
  const [note, setNote] = useState('')
  const noteId = useId()
  const pending = review?.pending ?? false
  const name = (id: string) => sensors.find((s) => s.sensor_id === id)?.display_name ?? id
  const send = async (action: ReviewAction) => {
    if (await onReview(action, note.trim() || null)) setNote('')
  }

  return (
    <article className="card event" data-state={e.state} data-event-id={e.event_id} aria-label={`이벤트 ${e.event_id}`}>
      <header className="row">
        <div className="tags">
          <StateBadge state={e.state} />
          <span className="tag">{e.status === 'ACTIVE' ? '추적 중' : '종료됨'}</span>
        </div>
        <span className="tag" data-review={e.review_status}>감독관 리뷰: {reviewLabel[e.review_status]}</span>
      </header>
      <h3>{e.location_hint ?? '위치 추정 정보 없음'}</h3>
      <p>{e.explanation}</p>
      <dl className="facts">
        <div><dt>시작</dt><dd>{time(e.started_at)}</dd></div>
        {e.ended_at && <div><dt>종료</dt><dd>{time(e.ended_at)}</dd></div>}
        <div><dt>지속 시간</dt><dd>{duration(e.duration_seconds)}</dd></div>
        <div><dt>대역</dt><dd>{e.band_name}</dd></div>
        <div><dt>센서</dt><dd>{e.sensor_ids.map(name).join(', ')}</dd></div>
        <div><dt>이상 점수</dt><dd>{score(e.anomaly_score)}</dd></div>
      </dl>
      <details open={e.status === 'ACTIVE'}>
        <summary>탐지 근거</summary>
        <ul className="tags">{e.reason_codes.map((c) => <li key={c} className="tag" title={c}>{reasonLabel(c)}</li>)}</ul>
        {e.evidence.length > 0 ? (
          <table>
            <thead><tr><th>항목</th><th>현재</th><th>평소 기준</th></tr></thead>
            <tbody>
              {e.evidence.map((v, i) => (
                <tr key={i}><td>{v.label}</td><td>{evidence(v.current, v.unit)}</td><td>{evidence(v.baseline, v.unit)}</td></tr>
              ))}
            </tbody>
          </table>
        ) : <p className="empty">제공된 비교값이 없습니다.</p>}
        <p className="muted">{e.event_id} · 갱신 {time(e.updated_at)}</p>
      </details>
      <div className="review">
        <label htmlFor={noteId}>리뷰 메모 (선택)</label>
        <input id={noteId} value={note} maxLength={500} disabled={pending} onChange={(ev) => setNote(ev.target.value)} />
        <div className="tags">
          <button disabled={pending || e.review_status === 'ACKNOWLEDGED'} onClick={() => send('ACKNOWLEDGE')}>확인함</button>
          <button disabled={pending || e.review_status === 'DISMISSED'} onClick={() => send('DISMISS')}>조치 불필요</button>
          {e.review_status !== 'UNREVIEWED' && <button className="quiet" disabled={pending} onClick={() => send('RESET')}>리뷰 되돌리기</button>}
          {pending && <span className="muted" role="status">저장 중입니다.</span>}
        </div>
        {review?.error && <p className="problem" role="alert">{review.error}</p>}
      </div>
    </article>
  )
}
