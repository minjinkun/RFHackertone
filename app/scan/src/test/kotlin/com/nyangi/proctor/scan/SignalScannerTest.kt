package com.nyangi.proctor.scan

import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SignalScannerTest {
    private class Fake(override val kind: SignalKind, private val body: suspend FlowCollector<ScanEvent>.() -> Unit) : SignalSource {
        override fun events(): Flow<ScanEvent> = flow(body)
    }

    private fun TestScope.scanner(ble: suspend FlowCollector<ScanEvent>.() -> Unit, wifi: suspend FlowCollector<ScanEvent>.() -> Unit) =
        SignalScanner(
            listOf(Fake(SignalKind.BLE, ble), Fake(SignalKind.WIFI_AP, wifi)),
            DeviceKeys(ByteArray(32)), { currentTime }, { Instant.ofEpochMilli(currentTime) },
        )

    private fun seen(kind: SignalKind, address: String, rssi: Int, at: Long, name: String? = null) =
        ScanEvent.Seen(Sighting(kind, address, name, rssi, at))

    /** 1초마다 한 번 들린다. 5초부터는 가까워져서 세진다. */
    private fun TestScope.steadyBle(): suspend FlowCollector<ScanEvent>.() -> Unit = {
        emit(ScanEvent.Started)
        while (true) {
            emit(seen(SignalKind.BLE, "AA", if (currentTime < 5000) -80 else -50, currentTime))
            delay(1000)
        }
    }

    private fun TestScope.steadyWifi(): suspend FlowCollector<ScanEvent>.() -> Unit = {
        emit(ScanEvent.Started)
        while (true) {
            val started = currentTime
            delay(3000)
            emit(seen(SignalKind.WIFI_AP, "BB", -60, currentTime - 500, "hotspot"))
            emit(ScanEvent.SweepDone(started))
        }
    }

    @Test fun measuresOnlyWhatWasHeardInTheZone() = runTest {
        val scanner = scanner(steadyBle(), steadyWifi())
        val scanning = launch { scanner.run() }
        advanceTimeBy(5500)
        val zone = scanner.measure("front-left")
        scanning.cancel()

        val ble = zone.devices.single { it.kind == SignalKind.BLE }
        assertEquals(-50.0, ble.medianRssiDbm, 0.0)
        assertEquals(10, ble.sampleCount)
        assertNull(ble.name)
        assertEquals(2, zone.devices.size)
        assertEquals(-50, zone.devices.first().maxRssiDbm)
        // 5.5초 전에 시작한 검색은 세지 않는다.
        assertEquals(3, zone.wifiScanCount)
        assertEquals(emptySet<SignalKind>(), zone.unmeasured)
        assertEquals(10_000L, zone.durationMs)
    }

    /** S26 Ultra에서 잰 속도. 10초만 기다리면 한 번도 끝나지 않을 수 있다. */
    @Test fun waitsForSlowWifi() = runTest {
        val scanner = scanner(steadyBle()) {
            emit(ScanEvent.Started)
            while (true) {
                val started = currentTime
                delay(6000)
                emit(seen(SignalKind.WIFI_AP, "BB", -60, currentTime))
                emit(ScanEvent.SweepDone(started))
            }
        }
        val scanning = launch { scanner.run() }
        advanceTimeBy(1000)
        val zone = scanner.measure("front-left")
        scanning.cancel()
        assertEquals(2, zone.wifiScanCount)
        assertEquals(17_000L, zone.durationMs)
        assertEquals(emptySet<SignalKind>(), zone.unmeasured)
    }

    @Test fun saysUnmeasuredInsteadOfEmpty() = runTest {
        val scanner = scanner({ throw ScanException("블루투스가 꺼져 있음") }, { emit(ScanEvent.Started); delay(Long.MAX_VALUE) })
        val scanning = launch { scanner.run() }
        runCurrent()
        val zone = scanner.measure("front-left")
        assertEquals(SourceState.Failed("블루투스가 꺼져 있음"), scanner.states.value[SignalKind.BLE])
        scanning.cancel()

        assertTrue(zone.devices.isEmpty())
        assertEquals(setOf(SignalKind.BLE, SignalKind.WIFI_AP), zone.unmeasured)
    }

    @Test fun scanStoppingMidwayIsUnmeasured() = runTest {
        var tries = 0
        val scanner = scanner(
            { emit(ScanEvent.Started); if (tries++ == 0) { delay(4000); throw SecurityException() } else delay(Long.MAX_VALUE) },
            steadyWifi(),
        )
        val scanning = launch { scanner.run() }
        runCurrent()
        val zone = scanner.measure("front-left")
        assertEquals(setOf(SignalKind.BLE), zone.unmeasured)
        assertEquals(SourceState.Failed("권한이 없음"), scanner.states.value[SignalKind.BLE])
        // 원인이 풀리면 스스로 다시 시작한다.
        advanceTimeBy(5000)
        assertEquals(SourceState.Running, scanner.states.value[SignalKind.BLE])
        scanning.cancel()
    }

    @Test fun measuringWithoutScanningIsUnmeasured() = runTest {
        val zone = scanner(steadyBle(), steadyWifi()).measure("front-left", 1.seconds)
        assertEquals(setOf(SignalKind.BLE, SignalKind.WIFI_AP), zone.unmeasured)
    }

    @Test fun liveFollowsRecentSignalAndForgetsLostDevices() = runTest {
        val scanner = scanner(
            { emit(ScanEvent.Started); repeat(10) { emit(seen(SignalKind.BLE, "AA", if (it < 5) -80 else -50, currentTime)); delay(1000) }; delay(Long.MAX_VALUE) },
            { emit(ScanEvent.Started); delay(Long.MAX_VALUE) },
        )
        val live = ArrayList<Pair<Long, List<LiveReading>>>()
        val watching = launch { scanner.live().collect { live += currentTime to it } }
        runCurrent()
        val scanning = launch { scanner.run() }
        advanceTimeBy(20_000)
        watching.cancel()
        scanning.cancel()

        assertEquals(-80.0, live.last { it.first < 4000 }.second.single().rssiDbm, 0.0)
        assertEquals(-50.0, live.last { it.first < 9500 }.second.single().rssiDbm, 0.0)
        assertTrue(live.last().second.isEmpty())
    }

    @Test fun refusesToRunTwice() = runTest {
        val scanner = scanner(steadyBle(), steadyWifi())
        val scanning = launch { scanner.run() }
        runCurrent()
        val second = async { runCatching { scanner.run() } }
        runCurrent()
        assertTrue(second.await().exceptionOrNull() is IllegalStateException)
        scanning.cancel()
        scanning.join()
        assertEquals(SourceState.Stopped, scanner.states.value[SignalKind.BLE])
    }
}
