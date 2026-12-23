package com.nyangi.proctor.scan

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val RESULT_TIMEOUT_MS = 10_000L
private const val NEXT_SWEEP_MS = 200L
private const val AFTER_REFUSAL_MS = 2_000L

internal class WifiSource(private val context: Context) : SignalSource {
    override val kind = SignalKind.WIFI_AP

    // startScan은 더 이상 권장되지 않지만 원하는 때에 검색할 다른 방법이 없다.
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission") // 권한이 없으면 SecurityException을 SignalScanner가 받는다.
    override fun events(): Flow<ScanEvent> = callbackFlow {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            ?: throw ScanException("Wi-Fi가 없는 기기")
        if (!wifi.canScan()) throw ScanException("Wi-Fi가 꺼져 있음")

        val finished = Channel<Boolean>(Channel.CONFLATED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                finished.trySend(intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false))
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        trySend(ScanEvent.Started)

        val sweeps = launch {
            // 검색이 거절돼도 옛 결과를 계속 돌려주므로, 들은 시각이 바뀐 것만 새 신호로 센다.
            val lastHeard = HashMap<String, Long>()
            while (isActive) {
                if (!wifi.canScan()) throw ScanException("Wi-Fi가 꺼짐")
                finished.tryReceive()
                val startedAt = SystemClock.elapsedRealtime()
                val accepted = wifi.startScan()
                val updated = withTimeoutOrNull(RESULT_TIMEOUT_MS) { finished.receive() } ?: false
                for (result in wifi.scanResults) {
                    val at = result.timestamp / 1000
                    if (at <= (lastHeard[result.BSSID] ?: -1)) continue
                    lastHeard[result.BSSID] = at
                    send(ScanEvent.Seen(Sighting(kind, result.BSSID, result.SSID?.ifBlank { null }, result.level, at, frequencyMhz = result.frequency)))
                }
                val done = accepted && updated
                val endedAt = SystemClock.elapsedRealtime()
                send(if (done) ScanEvent.SweepDone(startedAt, endedAt) else ScanEvent.SweepFailed(startedAt, endedAt))
                delay(if (done) NEXT_SWEEP_MS else AFTER_REFUSAL_MS)
            }
        }
        awaitClose {
            sweeps.cancel()
            context.unregisterReceiver(receiver)
        }
    }.buffer(1024)
}

/** Wi-Fi를 꺼도 위치용 검색을 허용해 두면 검색할 수 있다. */
@Suppress("DEPRECATION")
internal fun WifiManager.canScan() = isWifiEnabled || isScanAlwaysAvailable
