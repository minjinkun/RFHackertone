import { useEffect, useRef, useState } from 'react'
import type { RfEvent } from '../core/types'

function beep(ctx: AudioContext) {
  const gain = ctx.createGain()
  gain.gain.setValueAtTime(0.15, ctx.currentTime)
  gain.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + 0.5)
  gain.connect(ctx.destination)
  const osc = ctx.createOscillator()
  osc.frequency.value = 880
  osc.connect(gain)
  osc.start()
  osc.stop(ctx.currentTime + 0.5)
}

/** 이벤트가 ALERT로 바뀔 때마다 한 번씩만 알린다. */
export function useAlerts(events: RfEvent[]) {
  const previous = useRef(new Set<string>())
  const audio = useRef<AudioContext | null>(null)
  const [shown, setShown] = useState<string[]>([])
  const [sound, setSound] = useState(false)

  useEffect(() => {
    const alerts = events.filter((e) => e.state === 'ALERT')
    const fresh = alerts.filter((e) => !previous.current.has(e.event_id) && e.review_status === 'UNREVIEWED').map((e) => e.event_id)
    previous.current = new Set(alerts.map((e) => e.event_id))
    if (fresh.length === 0) return
    setShown((ids) => [...new Set([...ids, ...fresh])])
    if (sound && audio.current) beep(audio.current)
  }, [events, sound])

  useEffect(() => () => void audio.current?.close(), [])

  return {
    alerts: events.filter((e) => shown.includes(e.event_id) && e.state === 'ALERT' && e.review_status === 'UNREVIEWED'),
    dismiss: (id: string) => setShown((ids) => ids.filter((x) => x !== id)),
    sound,
    toggleSound: () => {
      // 브라우저는 사용자가 조작한 시점에만 소리 재생을 허용한다.
      if (!sound) {
        audio.current ??= new AudioContext()
        void audio.current.resume()
        beep(audio.current)
      }
      setSound(!sound)
    },
  }
}
