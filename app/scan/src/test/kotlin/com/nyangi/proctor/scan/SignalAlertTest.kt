package com.nyangi.proctor.scan

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class SignalAlertTest {
    private fun heard(rssi: Double, key: String = "a") =
        listOf(LiveReading(DeviceReading(key, SignalKind.BLE, null, rssi, rssi.toInt(), 1, emptyList()), rssi, 0))

    private fun check(vararg readings: List<LiveReading>, threshold: Double = ALERT_DBM, expected: List<Boolean>) = runTest {
        assertEquals(expected, readings.toList().asFlow().strongerThan("a", threshold).toList())
    }

    @Test
    fun alertsAtTheThreshold() {
        check(heard(-11.0), heard(-10.0), heard(-9.0), expected = listOf(false, true))
        check(heard(-36.0), heard(-35.0), threshold = -35.0, expected = listOf(false, true))
    }

    @Test
    fun wobbleNearTheThresholdDoesNotRepeat() = check(heard(-9.0), heard(-13.0), heard(-9.0), heard(-15.0), heard(-9.0), expected = listOf(true, false, true))

    @Test
    fun silenceAndOtherDevicesDoNotAlert() = check(heard(-5.0, "b"), heard(-8.0), emptyList(), expected = listOf(false, true, false))
}
