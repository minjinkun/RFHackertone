import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { App } from '../src/ui/App'
import { EVENT_ID } from './helpers'

const tick = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms))
const cards = () => screen.queryAllByRole('article', { name: `이벤트 ${EVENT_ID}` })
const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }))

beforeEach(async () => {
  vi.useFakeTimers()
  history.replaceState(null, '', '/')
  render(<App />)
  await tick(0)
})
afterEach(() => {
  cleanup()
  vi.useRealTimers()
})

it('snapshot의 필수 정보를 표시한다', () => {
  expect(screen.getByText('실시간 연결됨')).toBeTruthy()
  expect(screen.getByText('2 / 2')).toBeTruthy()
  expect(screen.getByText(/rf-iforest-0\.1\.0/)).toBeTruthy()
  expect(cards()).toHaveLength(1)
  expect(within(cards()[0]).getByText('18%')).toBeTruthy()
})

it('예시 메시지를 재생하며 갱신, 경고, 리뷰, 종료를 처리한다', async () => {
  await tick(1000)
  expect(within(screen.getByRole('region', { name: '앞쪽 센서 wifi-2g' })).getByText('0.994', { selector: 'strong' })).toBeTruthy()
  await tick(4000)
  expect(cards()).toHaveLength(1)
  expect(within(cards()[0]).getByText('ALERT')).toBeTruthy()
  expect(screen.getByText(/이상징후 확인 필요/)).toBeTruthy()

  fireEvent.click(within(cards()[0]).getByRole('button', { name: '조치 불필요' }))
  await tick(300)
  expect(within(cards()[0]).getByText('감독관 리뷰: 조치 불필요')).toBeTruthy()
  expect(within(cards()[0]).getByText('ALERT')).toBeTruthy()
  expect(within(cards()[0]).getByText('추적 중')).toBeTruthy()

  await tick(15_000)
  expect(cards()).toHaveLength(1)
  const recent = screen.getByRole('region', { name: '종료된 이벤트 (1)' })
  expect(within(recent).getByText('종료됨')).toBeTruthy()
  expect(within(recent).getByText('감독관 리뷰: 조치 불필요')).toBeTruthy()
})

it('끊긴 동안 과거 데이터임을 알리고, 복구되면 놓친 변경을 동기화한다', async () => {
  click('연결 끊기')
  await tick(6000)
  expect(screen.getAllByText('연결 끊김').length).toBeGreaterThan(0)
  expect(screen.getByText(/최신 상태가 아니며/)).toBeTruthy()
  expect(within(cards()[0]).queryByText('ALERT')).toBeNull()
  click('연결 복구')
  await tick(31_000)
  expect(screen.getByText('실시간 연결됨')).toBeTruthy()
  expect(screen.getByRole('region', { name: '종료된 이벤트 (1)' })).toBeTruthy()
})

it('센서 지연을 표시한다', async () => {
  click('센서 지연')
  await tick(0)
  expect(screen.getByText('데이터 지연')).toBeTruthy()
  expect(screen.getByText('1 / 2')).toBeTruthy()
})

it('API로 전환하면 예시 데이터를 지우고, 서버가 없으면 끊김을 표시한다', async () => {
  vi.stubGlobal('fetch', vi.fn(async () => { throw new TypeError('Failed to fetch') }))
  vi.stubGlobal('EventSource', class extends EventTarget { onopen = null; onmessage = null; close() {} constructor() { super(); setTimeout(() => this.dispatchEvent(new Event('error')), 1) } })
  fireEvent.change(screen.getByRole('combobox'), { target: { value: 'api' } })
  await tick(100)
  expect(screen.getAllByText('연결 끊김').length).toBeGreaterThan(0)
  expect(cards()).toHaveLength(0)
  expect(location.search).toBe('?source=api')
  vi.unstubAllGlobals()
})
