import type { ScorePoint, Sensor } from '../core/types'
import { StateBadge } from './StateBadge'
import { ScoreChart } from './ScoreChart'
import { rfLabel, score, sensorLabel, time } from './format'

interface Props {
  sensors: Sensor[]
  history: ScorePoint[]
  errors: Record<string, string>
}

export function Sensors({ sensors, history, errors }: Props) {
  if (sensors.length === 0) return <p className="empty">등록된 센서가 없습니다.</p>
  return (
    <div className="sensor-grid">
      {sensors.map((s) => (
        <article key={s.sensor_id} className="card" aria-label={s.display_name} data-status={s.status}>
          <header className="row">
            <div>
              <h3>{s.display_name}</h3>
              <p className="muted">{s.location ?? '위치 정보 없음'} · {s.sensor_id}</p>
            </div>
            <span className="sensor-status" data-status={s.status}>{sensorLabel[s.status]}</span>
          </header>
          <p className="muted">마지막 수신 {time(s.last_seen_at)}</p>
          {errors[s.sensor_id] && <p className="problem">{errors[s.sensor_id]}</p>}
          {s.bands.length === 0 && <p className="empty">수신한 대역 정보가 없습니다.</p>}
          {s.bands.map((b) => {
            const points = history.filter((p) => p.sensor_id === s.sensor_id && p.band_name === b.band_name)
            return (
              <section key={b.band_name} className="band" aria-label={`${s.display_name} ${b.band_name}`}>
                <div className="row">
                  <h4>{b.band_name}</h4>
                  <StateBadge state={b.state} />
                </div>
                <p className="band-score">
                  <strong>{score(b.anomaly_score)}</strong>
                  <span className="muted"> 이상 점수 · {time(b.updated_at)}{s.status !== 'ONLINE' && ' 기준의 이전 값'}</span>
                </p>
                <ScoreChart points={points} label={`${s.display_name} ${b.band_name}`} />
                {points.length > 0 && (
                  <details>
                    <summary>점수 이력을 표로 보기</summary>
                    <div className="table-scroll">
                      <table>
                        <thead><tr><th>시각</th><th>이상 점수</th><th>상태</th></tr></thead>
                        <tbody>
                          {points.slice(-60).reverse().map((p) => (
                            <tr key={p.timestamp}><td>{time(p.timestamp)}</td><td>{score(p.anomaly_score)}</td><td>{rfLabel[p.state].text}</td></tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  </details>
                )}
              </section>
            )
          })}
        </article>
      ))}
    </div>
  )
}
