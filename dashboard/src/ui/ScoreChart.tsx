import { useEffect, useRef, useState } from 'react'
import type { ScorePoint } from '../core/types'
import { rfLabel, score, time } from './format'

const H = 132
const PAD = { top: 10, right: 14, bottom: 22, left: 30 }

interface Props {
  points: ScorePoint[]
  label: string
}

/** 센서·대역 하나의 점수 추이. 서버가 주지 않은 임계선은 그리지 않는다. */
export function ScoreChart(props: Props) {
  // 이력이 있을 때만 Plot을 마운트해야 너비 관찰이 항상 실제 요소에 연결된다.
  return props.points.length === 0
    ? <p className="empty">아직 수신한 점수 이력이 없습니다.</p>
    : <Plot {...props} />
}

function Plot({ points, label }: Props) {
  const box = useRef<HTMLDivElement>(null)
  const [width, setWidth] = useState(420)
  const [active, setActive] = useState<number | null>(null)

  useEffect(() => {
    if (!box.current || typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(([entry]) => setWidth(Math.max(200, entry.contentRect.width)))
    observer.observe(box.current)
    return () => observer.disconnect()
  }, [])

  const times = points.map((p) => Date.parse(p.timestamp))
  const first = times[0]
  const last = times[times.length - 1]
  const x = (t: number) => PAD.left + (last === first ? 1 : (t - first) / (last - first)) * (width - PAD.left - PAD.right)
  const y = (v: number) => PAD.top + (1 - v) * (H - PAD.top - PAD.bottom)

  // null 구간은 0으로 잇지 않고 선을 끊는다.
  let pen = 'M'
  const path = points.map((p, i) => {
    if (p.anomaly_score === null) {
      pen = 'M'
      return ''
    }
    const segment = `${pen}${x(times[i]).toFixed(1)},${y(p.anomaly_score).toFixed(1)}`
    pen = 'L'
    return segment
  }).join('')
  const isolated = points.map((_, i) => i).filter((i) =>
    points[i].anomaly_score !== null && (points[i - 1]?.anomaly_score ?? null) === null && (points[i + 1]?.anomaly_score ?? null) === null)
  const end = points.length - 1
  const shown = active === null ? null : Math.min(active, end)
  const picked = shown === null ? null : points[shown]
  const dots = [...new Set([...isolated, end, ...(shown === null ? [] : [shown])])].filter((i) => points[i].anomaly_score !== null)

  const pick = (clientX: number, rect: DOMRect) => {
    const px = clientX - rect.left
    setActive(times.reduce((best, t, i) => (Math.abs(x(t) - px) < Math.abs(x(times[best]) - px) ? i : best), 0))
  }

  return (
    <div className="chart" ref={box}>
      <svg
        width="100%" height={H} viewBox={`0 0 ${width} ${H}`} role="img" tabIndex={0}
        aria-label={`${label} 이상 점수 추이, 최근 값 ${score(points[end].anomaly_score)}`}
        onPointerMove={(e) => pick(e.clientX, e.currentTarget.getBoundingClientRect())}
        onPointerLeave={() => setActive(null)}
        onFocus={() => setActive(end)}
        onBlur={() => setActive(null)}
        onKeyDown={(e) => {
          const step = e.key === 'ArrowLeft' ? -1 : e.key === 'ArrowRight' ? 1 : 0
          if (!step) return
          e.preventDefault()
          setActive(Math.min(end, Math.max(0, (shown ?? end) + step)))
        }}
      >
        {[0, 0.5, 1].map((v) => (
          <g key={v}>
            <line className="grid" x1={PAD.left} x2={width - PAD.right} y1={y(v)} y2={y(v)} />
            <text className="tick" x={PAD.left - 6} y={y(v) + 4} textAnchor="end">{v.toFixed(1)}</text>
          </g>
        ))}
        {last !== first && <text className="tick" x={PAD.left} y={H - 4}>{time(first)}</text>}
        <text className="tick" x={width - PAD.right} y={H - 4} textAnchor="end">{time(last)}</text>
        {shown !== null && <line className="crosshair" x1={x(times[shown])} x2={x(times[shown])} y1={PAD.top} y2={H - PAD.bottom} />}
        <path className="line" d={path} />
        {dots.map((i) => <circle key={i} className="dot" r={4} cx={x(times[i])} cy={y(points[i].anomaly_score!)} />)}
      </svg>
      {picked && shown !== null && (
        <div className="tooltip" style={{ top: (picked.anomaly_score ?? 0) > 0.5 ? 58 : 4, left: Math.min(Math.max(x(times[shown]), 70), width - 70) }}>
          <strong>{score(picked.anomaly_score)}</strong>
          <span>{rfLabel[picked.state].text} · {time(picked.timestamp)}</span>
        </div>
      )}
    </div>
  )
}
