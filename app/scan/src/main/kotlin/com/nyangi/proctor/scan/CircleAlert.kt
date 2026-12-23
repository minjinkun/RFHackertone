package com.nyangi.proctor.scan

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

/** 가장자리 세기보다 이만큼 더 세야 들어온 것으로 본다(dB). 신호가 흔들려 밖에서 울리는 것을 줄인다. */
private const val ENTER_MARGIN_DB = 4.0

/**
 * [SignalScanner.live]를 받아 이 폰이 [circle] 안에 들어왔는지 신호 세기로 판단한다. 바뀔 때만 알려준다.
 *
 * 폰의 위치를 아는 것이 아니다. 원 밖에서도 신호가 세면 들어온 것으로 볼 수 있다.
 * 가장자리보다 [ENTER_MARGIN_DB] 이상 세지면 들어온 것으로, 가장자리보다 약해지거나 들리지 않으면 나간 것으로 본다.
 */
fun Flow<List<LiveReading>>.insideCircle(deviceKey: String, circle: CircleM): Flow<Boolean> = flow {
    var inside = false
    collect { readings ->
        val rssi = readings.find { it.device.deviceKey == deviceKey }?.rssiDbm
        inside = rssi != null && rssi >= circle.edgeRssiDbm + if (inside) 0.0 else ENTER_MARGIN_DB
        emit(inside)
    }
}.distinctUntilChanged()

/** [insideCircle]이 true가 될 때마다 폰을 진동시킨다. 취소할 때까지 끝나지 않는다. */
suspend fun SignalScanner.vibrateInside(context: Context, deviceKey: String, circle: CircleM) =
    live().insideCircle(deviceKey, circle).collect { if (it) vibrate(context) }

private fun vibrate(context: Context) {
    val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(VibratorManager::class.java).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Vibrator::class.java)
    }
    vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 120, 250), -1))
}
