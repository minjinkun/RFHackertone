package com.nyangi.proctor.scan

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow

/** 세기를 모를 때 안드로이드가 넣는 127을 걸러낸다. */
private val VALID_RSSI = -126..20

internal class BleSource(private val context: Context) : SignalSource {
    override val kind = SignalKind.BLE

    @SuppressLint("MissingPermission") // 권한이 없으면 SecurityException을 SignalScanner가 받는다.
    override fun events(): Flow<ScanEvent> = callbackFlow {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: throw ScanException("블루투스가 꺼져 있음")

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                result.toSighting()?.let { trySend(ScanEvent.Seen(it)) }
            }

            override fun onScanFailed(errorCode: Int) {
                close(ScanException("블루투스 스캔 실패 ($errorCode)"))
            }
        }
        // 스캔 중에 블루투스를 끄면 콜백 없이 조용해지므로 따로 알아챈다.
        val switchedOff = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON)
                if (state != BluetoothAdapter.STATE_ON) close(ScanException("블루투스가 꺼짐"))
            }
        }
        scanner.startScan(null, settings(), callback)
        ContextCompat.registerReceiver(
            context, switchedOff, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        trySend(ScanEvent.Started)

        awaitClose {
            context.unregisterReceiver(switchedOff)
            // 블루투스가 꺼졌거나 권한이 사라진 뒤에는 멈출 스캔도 없다.
            runCatching { scanner.stopScan(callback) }
        }
    }.buffer(2048)

    private fun settings() = ScanSettings.Builder()
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        // 기본값은 옛 방식 광고만 듣는다. 새 방식(확장 광고)도 듣는다.
        .setLegacy(false)
        .setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        .build()
}

internal fun ScanResult.toSighting(): Sighting? {
    if (rssi !in VALID_RSSI) return null
    val makers = scanRecord?.manufacturerSpecificData
    return Sighting(
        kind = SignalKind.BLE,
        address = device.address,
        name = scanRecord?.deviceName?.ifBlank { null },
        rssiDbm = rssi,
        at = timestampNanos / 1_000_000,
        manufacturerIds = makers?.let { m -> (0 until m.size()).map(m::keyAt).toSet() }.orEmpty(),
    )
}
