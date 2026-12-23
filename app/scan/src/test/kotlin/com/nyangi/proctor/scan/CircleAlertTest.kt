package com.nyangi.proctor.scan

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class CircleAlertTest {
    private val circle = CircleM(0.8, 2.0, -50.0)

    private fun heard(rssi: Double, key: String = "a") =
        listOf(LiveReading(DeviceReading(key, SignalKind.BLE, null, rssi, rssi.toInt(), 1, emptyList()), rssi, 0))

    private fun check(vararg readings: List<LiveReading>, expected: List<Boolean>) = runTest {
        assertEquals(expected, readings.toList().asFlow().insideCircle("a", circle).toList())
    }

    @Test
    fun entersOnlyWhenClearlyStronger() = check(heard(-60.0), heard(-48.0), heard(-46.0), expected = listOf(false, true))

    @Test
    fun wobbleNearTheEdgeDoesNotRepeat() = check(heard(-45.0), heard(-49.0), heard(-45.0), heard(-51.0), heard(-48.0), expected = listOf(true, false))

    @Test
    fun silenceAndOtherDevicesAreOutside() = check(heard(-30.0, "b"), heard(-40.0), emptyList(), heard(-40.0), expected = listOf(false, true, false, true))
}
