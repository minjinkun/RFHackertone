package com.nyangi.proctor.scan

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private const val BEEP_MS = 180
private const val BEEP_EVERY_MS = 400L

/** 보드의 경보가 켜지고 꺼질 때만 알려준다. 끊기거나 찾는 중이면 꺼진 것이다. */
fun HotspotBoard.alarms(): Flow<Boolean> = state.map { it is BoardState.Hearing && it.alarm }.distinctUntilChanged()

/** 보드가 경보를 낼 때마다 폰을 한 번 진동시킨다. 취소할 때까지 끝나지 않는다. */
suspend fun HotspotBoard.vibrateOnAlarm(context: Context) = withContext(Dispatchers.Default) { alarms().collect { if (it) vibrate(context) } }

/** 경보가 이어지는 동안 경보음을 낸다. 폰의 알람 음량을 따른다. 취소할 때까지 끝나지 않는다. */
suspend fun HotspotBoard.beepOnAlarm() = withContext(Dispatchers.Default) {
    // 소리 장치를 여는 데 시간이 걸리므로 미리 열어 둔다. 화면을 그리느라 바빠도 늦지 않게 화면 스레드를 쓰지 않는다.
    // 장치를 못 얻으면 안드로이드가 RuntimeException을 던진다. 화면과 진동 경보는 계속돼야 한다.
    val tone = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME) }.getOrNull() ?: return@withContext
    try {
        alarms().collectLatest { on ->
            while (on) {
                tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, BEEP_MS)
                delay(BEEP_EVERY_MS)
            }
        }
    } finally {
        tone.release()
    }
}
