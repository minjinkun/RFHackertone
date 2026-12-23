package com.nyangi.proctor.scan

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ReadingTest {
    private val keys = DeviceKeys(ByteArray(32))

    private fun ble(address: String, rssi: Int, at: Long, name: String? = null, makers: Set<Int> = emptySet()) =
        Sighting(SignalKind.BLE, address, name, rssi, at, makers)

    @Test fun medianIgnoresSpikes() {
        val reading = summarize(listOf(ble("AA", -70, 1), ble("AA", -30, 2), ble("AA", -72, 3), ble("AA", -71, 4)), keys).single()
        assertEquals(-70.5, reading.medianRssiDbm, 0.0)
        assertEquals(-30, reading.maxRssiDbm)
        assertEquals(4, reading.sampleCount)
    }

    @Test fun keepsNameAndMakersHeardOnlyOnce() {
        val reading = summarize(listOf(ble("AA", -70, 1, "Buds"), ble("AA", -70, 2, makers = setOf(0x0075))), keys).single()
        assertEquals("Buds", reading.name)
        assertEquals(listOf(0x0075), reading.manufacturerIds)
    }

    @Test fun liveWifiShowsTheLastSweepNotTheOldPlace() {
        val far = Sighting(SignalKind.WIFI_AP, "BB", null, -70, 1_000)
        val near = Sighting(SignalKind.WIFI_AP, "BB", null, -35, 7_000)
        val live = summarizeLive(listOf(near, far), keys, now = 9_000).single()
        assertEquals(-35.0, live.rssiDbm, 0.0)
        assertEquals(2_000L, live.heardMsAgo)
    }

    @Test fun strongestFirst() {
        val names = summarize(listOf(ble("AA", -80, 1, "far"), ble("BB", -40, 1, "near")), keys).map { it.name }
        assertEquals(listOf("near", "far"), names)
    }

    @Test fun keysAreStableButDoNotRevealTheAddress() {
        val address = "12:34:56:78:9A:BC"
        assertEquals(keys.keyOf(SignalKind.BLE, address), keys.keyOf(SignalKind.BLE, address.lowercase()))
        assertNotEquals(keys.keyOf(SignalKind.BLE, address), keys.keyOf(SignalKind.WIFI_AP, address))
        assertNotEquals(keys.keyOf(SignalKind.BLE, address), DeviceKeys().keyOf(SignalKind.BLE, address))
        val json = ZoneMeasurement("z", Instant.EPOCH, 1, 0, emptySet(), summarize(listOf(ble(address, -50, 1)), keys)).toJson()
        assertFalse(json.contains(address))
    }

    @Test fun jsonFormat() {
        val zone = ZoneMeasurement(
            "front-left", Instant.parse("2026-12-23T05:00:00Z"), 10_000, 2, setOf(SignalKind.BLE),
            listOf(DeviceReading("a1", SignalKind.WIFI_AP, null, -52.5, -48, 2, emptyList())),
        )
        assertEquals(
            """{"zone_id":"front-left","started_at":"2026-12-23T05:00:00Z","duration_ms":10000,"wifi_scan_count":2,""" +
                """"unmeasured":["BLE"],"devices":[{"device_key":"a1","type":"WIFI_AP","name":null,"median_rssi_dbm":-52.5,""" +
                """"max_rssi_dbm":-48,"sample_count":2,"manufacturer_ids":[]}]}""",
            zone.toJson(),
        )
    }
}
