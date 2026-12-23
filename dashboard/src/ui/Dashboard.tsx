import { useState, useSyncExternalStore } from 'react'
import type { DashboardController } from '../core/controller'
import type { RfEvent } from '../core/types'
import { MockSource } from '../sources/mock'
import type { SourceKind } from './App'
import { EventCard } from './EventCard'
import { Sensors } from './Sensors'
import { StateBadge } from './StateBadge'
import { connectionLabel, modeLabel, modelLabel, rfLabel, sessionLabel, systemLabel, time } from './format'
import { useAlerts } from './useAlerts'

const severity = { ALERT: 0, WATCH: 1, OBSERVE: 2 }
const noEvents: RfEvent[] = []

interface Props {
  controller: DashboardController
  onSourceChange(kind: SourceKind): void
  onRestart(): void
}

export function Dashboard({ controller, onSourceChange, onRestart }: Props) {
  const view = useSyncExternalStore(controller.subscribe, controller.getState)
  const { connection, lastReceivedAt } = view
  const data = view.dash.data
  const { alerts, dismiss, sound, toggleSound } = useAlerts(data?.active_events ?? noEvents)
  // 주기 조회는 최신 값을 받고 있으므로 오래된 데이터로 취급하지 않는다.
  const outdated = data !== null && connection !== 'LIVE' && connection !== 'POLLING'

  const card = (e: RfEvent) => (
    <EventCard key={e.event_id} event={e} sensors={data!.sensors} review={view.reviews[e.event_id]}
      onReview={(action, note) => controller.review(e.event_id, action, note)} />
  )

  return (
    <div className="app">
      <header className="top">
        <div>
          <h1>RF 이상징후 대시보드</h1>
          <p className="muted">
            {data?.session
              ? `${data.session.display_name} · ${modeLabel[data.session.mode]} · ${sessionLabel[data.session.status]} · 시작 ${time(data.session.started_at)}`
              : '진행 중인 세션이 없습니다.'}
          </p>
        </div>
        <div className="controls">
          <span className="connection" data-connection={connection} role="status">{connectionLabel[connection]}</span>
          <span className="muted">마지막 정상 수신 {time(lastReceivedAt)}</span>
          <button className="quiet" aria-pressed={sound} onClick={toggleSound}>알림음 {sound ? '켜짐' : '꺼짐'}</button>
          <label className="source">데이터{' '}
            <select value={controller.source.kind} onChange={(e) => onSourceChange(e.target.value as SourceKind)}>
              <option value="mock">예시(mock)</option>
              <option value="api">실제 API</option>
            </select>
          </label>
        </div>
      </header>

      {controller.source instanceof MockSource && <DemoBar source={controller.source} onRestart={onRestart} />}

      {connection !== 'LIVE' && connection !== 'CONNECTING' && (
        <div className="banner" data-kind={connection === 'POLLING' ? 'info' : 'error'} role="alert">
          <div>
            <strong>{connectionLabel[connection]}</strong>
            <p>
              {connection === 'POLLING' && '실시간 연결을 사용할 수 없어 전체 상태를 주기적으로 조회하고 있습니다. '}
              {outdated && `아래 내용은 최신 상태가 아니며 ${time(lastReceivedAt)}에 마지막으로 받은 값입니다. `}
              {view.error}
            </p>
          </div>
          <button onClick={() => controller.retry()}>다시 연결</button>
        </div>
      )}
      {view.serverNotice && <div className="banner" data-kind="info" role="status"><p>서버 알림: {view.serverNotice}</p></div>}

      <div aria-live="assertive">
        {alerts.map((e) => (
          <div key={e.event_id} className="banner" data-kind="alert">
            <div>
              <strong>◆ 이상징후 확인 필요: {e.location_hint ?? e.band_name}</strong>
              <p>{e.explanation}</p>
              <p className="muted">부정행위로 확정된 것은 아니므로 현장을 확인해 주세요.</p>
            </div>
            <button onClick={() => dismiss(e.event_id)}>알림 닫기</button>
          </div>
        ))}
      </div>

      {!data ? (
        <p className="empty loading">{connection === 'CONNECTING' ? '전체 상태를 불러오고 있습니다.' : '표시할 수 있는 데이터가 없습니다.'}</p>
      ) : (
        <main data-outdated={outdated}>
          <section className="tiles" aria-label="시스템 요약">
            <div className="tile card" data-state={data.system.overall_state}>
              <h2>{outdated ? '마지막 확인 상태' : '전체 상태'}</h2>
              <StateBadge state={data.system.overall_state} />
              <p className="muted">{rfLabel[data.system.overall_state].hint}</p>
            </div>
            <div className="tile card">
              <h2>시스템</h2>
              <strong>{systemLabel[data.system.status]}</strong>
              <p className="muted">갱신 {time(data.system.last_update_at)}</p>
            </div>
            <div className="tile card">
              <h2>모델</h2>
              <strong>{modelLabel[data.model.status]}</strong>
              <p className="muted">{data.model.version ?? '버전 정보 없음'} · 추론 {time(data.model.last_inference_at)}</p>
            </div>
            <div className="tile card">
              <h2>온라인 센서</h2>
              <strong>{data.summary.online_sensor_count} / {data.summary.total_sensor_count}</strong>
              <p className="muted">활성 이벤트 {data.summary.active_event_count}건</p>
            </div>
          </section>

          <div className="columns">
            <section aria-labelledby="active-title">
              <h2 id="active-title">활성 이벤트 ({data.active_events.length})</h2>
              {data.active_events.length === 0 && <p className="empty">추적 중인 이벤트가 없습니다.</p>}
              {[...data.active_events]
                .sort((a, b) => severity[a.state] - severity[b.state] || Date.parse(b.started_at) - Date.parse(a.started_at))
                .map(card)}
              <h2 id="recent-title">종료된 이벤트 ({data.recent_events.length})</h2>
              <div role="region" aria-labelledby="recent-title">
                {data.recent_events.length === 0 && <p className="empty">종료된 이벤트가 없습니다.</p>}
                {data.recent_events.map(card)}
              </div>
            </section>
            <section aria-labelledby="sensor-title">
              <h2 id="sensor-title">센서와 대역별 점수</h2>
              <Sensors sensors={data.sensors} history={data.score_history} errors={view.dash.sensorErrors} />
            </section>
          </div>
        </main>
      )}

      {view.contractErrors.length > 0 && (
        <details className="card">
          <summary>데이터 계약 오류 {view.contractErrors.length}건</summary>
          <ul>{view.contractErrors.map((e, i) => <li key={i}>{time(e.at)} · {e.message}</li>)}</ul>
        </details>
      )}
    </div>
  )
}

function DemoBar({ source, onRestart }: { source: MockSource; onRestart(): void }) {
  const [online, setOnline] = useState(true)
  const [stale, setStale] = useState(false)
  return (
    <div className="demo">
      <span><strong>예시 데이터</strong> 실제 측정값이 아닙니다. 계약 예시와 시연용 보조 값을 재생합니다.</span>
      <div className="tags">
        <button className="quiet" onClick={onRestart}>처음부터 재생</button>
        <button className="quiet" onClick={() => { source.setOnline(!online); setOnline(!online) }}>{online ? '연결 끊기' : '연결 복구'}</button>
        <button className="quiet" onClick={() => { source.setSensorStale(!stale); setStale(!stale) }}>{stale ? '센서 복구' : '센서 지연'}</button>
      </div>
    </div>
  )
}
