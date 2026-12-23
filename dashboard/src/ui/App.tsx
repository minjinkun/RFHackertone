import { useEffect, useState } from 'react'
import { DashboardController } from '../core/controller'
import { ApiSource } from '../sources/api'
import { MockSource } from '../sources/mock'
import type { DataSource } from '../sources/source'
import { Dashboard } from './Dashboard'

export type SourceKind = DataSource['kind']

function initialKind(): SourceKind {
  const requested = new URLSearchParams(location.search).get('source') ?? import.meta.env.VITE_DATA_SOURCE
  return requested === 'api' ? 'api' : 'mock'
}

export function App() {
  const [kind, setKind] = useState(initialKind)
  const [run, setRun] = useState(0)
  const [controller, setController] = useState<DashboardController | null>(null)

  useEffect(() => {
    const source: DataSource = kind === 'api' ? new ApiSource(import.meta.env.VITE_API_BASE_URL ?? '') : new MockSource()
    const next = new DashboardController(source)
    next.start()
    setController(next)
    return () => {
      next.stop()
      source.dispose?.()
    }
  }, [kind, run])

  const change = (next: SourceKind) => {
    const url = new URL(location.href)
    url.searchParams.set('source', next)
    history.replaceState(null, '', url)
    setKind(next)
  }

  // 전환 직후 이전 데이터 소스의 값이 새 소스의 값처럼 보이지 않게 한다.
  if (!controller || controller.source.kind !== kind) return null
  return <Dashboard key={`${kind}-${run}`} controller={controller} onSourceChange={change} onRestart={() => setRun((n) => n + 1)} />
}
