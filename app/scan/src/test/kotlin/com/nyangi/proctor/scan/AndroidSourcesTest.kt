package com.nyangi.proctor.scan

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Looper
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** 안드로이드 흉내(Robolectric)로 확인한다. 실제 전파는 폰에서 확인해야 한다. */
@RunWith(RobolectricTestRunner::class)
class AndroidSourcesTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val adapter = app.getSystemService(BluetoothManager::class.java).adapter
    private val scope = CoroutineScope(Job() + Dispatchers.Main)
    private val events = ArrayList<ScanEvent>()
    private var failure: Throwable? = null

    @Before fun turnOn() {
        shadowOf(app).grantPermissions(*scanPermissions, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(adapter).setEnabled(true)
        wifi.isWifiEnabled = true
    }

    @After fun stop() = scope.cancel()

    private fun listen(source: SignalSource) {
        scope.launch { runCatching { source.events().collect { events += it } }.onFailure { failure = it } }
        idle()
    }

    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun seen() = events.filterIsInstance<ScanEvent.Seen>().map { it.sighting }

    @Suppress("DEPRECATION")
    private fun ap(level: Int, atMs: Long, ssid: String = "hotspot") = android.net.wifi.ScanResult().apply {
        BSSID = "02:00:00:00:00:01"
        SSID = ssid
        this.level = level
        timestamp = atMs * 1000
        frequency = 5180
    }

    private fun wifiResults(updated: Boolean, vararg results: android.net.wifi.ScanResult) {
        shadowOf(wifi).setScanResults(results.toList())
        app.sendBroadcast(Intent(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION).putExtra(WifiManager.EXTRA_RESULTS_UPDATED, updated))
        idle()
        // 결과를 남겨 두면 Robolectric이 다음 검색 때 갱신 여부가 빠진 알림을 스스로 보낸다.
        shadowOf(wifi).setScanResults(emptyList())
    }

    @Test fun wifiDoesNotCountOldResultsTwice() {
        listen(WifiSource(app))
        wifiResults(true, ap(-50, 100))
        idle(300)
        wifiResults(true, ap(-50, 100))
        idle(300)
        wifiResults(true, ap(-55, 200, ssid = ""))
        assertEquals(listOf(-50, -55), seen().map { it.rssiDbm })
        assertNull(seen().last().name)
        assertEquals(5180, seen().last().frequencyMhz)
        assertEquals(3, events.count { it is ScanEvent.SweepDone })
    }

    @Test fun refusedWifiSweepIsNotCounted() {
        listen(WifiSource(app))
        wifiResults(false, ap(-50, 100))
        assertEquals(0, events.count { it is ScanEvent.SweepDone })
        assertEquals(1, events.count { it is ScanEvent.SweepFailed })
    }

    @Test fun bleReportsStrengthAndFailure() {
        listen(BleSource(app))
        val scanner = shadowOf(adapter.bluetoothLeScanner)
        val callback = scanner.scanCallbacks.single()
        val device = adapter.getRemoteDevice("00:11:22:33:44:55")
        callback.onScanResult(1, ScanResult(device, 0, 1, 0, 0, 0, -61, 0, null, 5_000_000))
        callback.onScanResult(1, ScanResult(device, 0, 1, 0, 0, 0, 127, 0, null, 6_000_000))
        idle()
        assertEquals(listOf(-61 to 5L), seen().map { it.rssiDbm to it.at })

        callback.onScanFailed(2)
        idle()
        assertTrue(failure is ScanException)
        assertTrue(scanner.scanCallbacks.isEmpty())
    }

    @Test fun bleNoticesBluetoothTurningOff() {
        listen(BleSource(app))
        app.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_TURNING_OFF),
        )
        idle()
        assertTrue(failure is ScanException)
    }

    @Test fun reportsWhatBlocksScanning() {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(adapter).setEnabled(false)
        assertTrue(scanProblems(app).containsAll(listOf(ScanProblem.PERMISSION, ScanProblem.BLUETOOTH_OFF)))
    }
}
