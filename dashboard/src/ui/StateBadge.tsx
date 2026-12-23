import type { RfState } from '../core/types'
import { rfLabel } from './format'

export function StateBadge({ state }: { state: RfState }) {
  const { icon, text, hint } = rfLabel[state]
  return (
    <span className="badge" data-state={state} title={hint}>
      <span className="badge-icon" aria-hidden="true">{icon}</span>{text} <small>{state}</small>
    </span>
  )
}
