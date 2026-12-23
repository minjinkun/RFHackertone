package com.nyangi.proctor.scan

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

/** 대상의 신호가 이 세기 이상이면 울린다(dBm). */
const val ALERT_DBM = -10.0

/** 한 번 울린 뒤에는 기준보다 이만큼 약해져야 다시 울린다(dB). 기준 근처에서 신호가 흔들려 계속 울리는 것을 막는다. */
private const val REARM_DB = 4.0

/** [SignalScanner.live]를 받아 대상의 신호가 [thresholdDbm] 이상인지 알려준다. 바뀔 때만 알려주며, 들리지 않으면 false다. */
fun Flow<List<LiveReading>>.strongerThan(deviceKey: String, thresholdDbm: Double = ALERT_DBM): Flow<Boolean> = flow {
    var strong = false
    collect { readings ->
        val rssi = readings.find { it.device.deviceKey == deviceKey }?.rssiDbm
        strong = rssi != null && rssi >= thresholdDbm - if (strong) REARM_DB else 0.0
        emit(strong)
    }
}.distinctUntilChanged()

/** 대상의 신호가 [thresholdDbm]을 넘을 때마다 폰을 진동시킨다. 취소할 때까지 끝나지 않는다. */
suspend fun SignalScanner.vibrateWhenStrong(context: Context, deviceKey: String, thresholdDbm: Double = ALERT_DBM) =
    live().strongerThan(deviceKey, thresholdDbm).collect { if (it) vibrate(context) }

internal fun vibrate(context: Context) {
    val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(VibratorManager::class.java).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Vibrator::class.java)
    }
    vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 120, 250), -1))
}
