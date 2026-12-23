import type { Connection } from '../core/controller'
import type { EvidenceItem, ModelStatus, ReviewStatus, RfState, SensorStatus, SystemStatus } from '../core/types'

/** 상태는 색상에만 의존하지 않도록 항상 기호와 문구를 함께 표시한다. */
export const rfLabel: Record<RfState, { icon: string; text: string; hint: string }> = {
  NORMAL: { icon: '●', text: '정상', hint: '유의한 이상징후가 없습니다.' },
  OBSERVE: { icon: '◐', text: '관찰', hint: '짧거나 약한 변화를 관찰하고 있습니다.' },
  WATCH: { icon: '▲', text: '주의', hint: '이상징후가 지속되어 확인을 권장합니다.' },
  ALERT: { icon: '◆', text: '경고', hint: '강하거나 복수 센서에서 확인된 이상징후가 있어 현장 확인이 필요합니다.' },
}
export const systemLabel: Record<SystemStatus, string> = { RUNNING: '정상 동작', DEGRADED: '일부 기능 저하', OFFLINE: '중단됨' }
export const modelLabel: Record<ModelStatus, string> = { READY: '준비됨', WARMING: '준비 중', ERROR: '오류', OFFLINE: '중단됨' }
export const sensorLabel: Record<SensorStatus, string> = { ONLINE: '온라인', STALE: '데이터 지연', OFFLINE: '연결 안 됨', ERROR: '오류' }
export const reviewLabel: Record<ReviewStatus, string> = { UNREVIEWED: '미확인', ACKNOWLEDGED: '확인함', DISMISSED: '조치 불필요' }
export const connectionLabel: Record<Connection, string> = {
  CONNECTING: '연결 중', LIVE: '실시간 연결됨', DELAYED: '수신 지연', POLLING: '주기 조회 중',
  DISCONNECTED: '연결 끊김', CONTRACT_ERROR: '연결 오류: 데이터 형식 불일치',
}
export const modeLabel = { BASELINE: '기준 수집', LIVE: '실시간', REPLAY: '재생' }
export const sessionLabel = { PREPARING: '준비 중', RUNNING: '진행 중', FINISHED: '종료됨' }

const reasons: Record<string, string> = {
  OCCUPANCY_INCREASE: '점유율 증가',
  PERSISTENT_SIGNAL: '지속 신호',
  MULTI_SENSOR_CORROBORATION: '복수 센서 감지',
}
export const reasonLabel = (code: string) => reasons[code] ?? code

export function time(value: string | number | null): string {
  if (value === null) return '기록 없음'
  return new Date(value).toLocaleTimeString('ko-KR', { hour12: false, hour: '2-digit', minute: '2-digit', second: '2-digit' })
}

export const score = (value: number | null) => (value === null ? '측정값 없음' : value.toFixed(3))

export function duration(seconds: number): string {
  const total = Math.round(seconds)
  const [h, m, s] = [Math.floor(total / 3600), Math.floor(total / 60) % 60, total % 60]
  return [h && `${h}시간`, m && `${m}분`, (s || total === 0) && `${s}초`].filter(Boolean).join(' ')
}

export function evidence(value: EvidenceItem['current'], unit: string | null): string {
  if (value === null) return '측정값 없음'
  if (typeof value === 'boolean') return value ? '예' : '아니요'
  if (typeof value === 'number' && unit === 'ratio') return `${Number((value * 100).toFixed(2))}%`
  if (unit === 'count' || unit === null) return String(value)
  return `${value} ${unit}`
}
