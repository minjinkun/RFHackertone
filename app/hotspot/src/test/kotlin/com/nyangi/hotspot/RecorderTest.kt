package com.nyangi.hotspot

import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.WifiEvent
import com.nyangi.proctor.scan.ZoneMeasurement
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 여기 나오는 신호는 모두 계산을 확인하려고 지어낸 값이다. */
class RecorderTest {
    private val raw = ArrayList<RawRow>()
    private val zones = ArrayList<ZoneMeasurement>()
    private val r = Recorder("s1", "watch", { Instant.EPOCH.plusMillis(it) }, onRaw = { raw += it }, onWindow = { z, _ -> zones += z })

    /** 초 단위로 [from]부터 [to]까지 도는 검색 한 번. 표본은 검색이 끝나야 도착한다. */
    private fun sweep(from: Double, to: Double, vararg heard: Triple<String, Double, Int>, ok: Boolean = true) {
        for ((key, at, rssi) in heard) r.onEvent(WifiEvent.Heard(key, "이름 $key", 2437, rssi, (at * 1000).toLong()), (to * 1000).toLong())
        r.onEvent(WifiEvent.Swept((from * 1000).toLong(), (to * 1000).toLong(), ok), (to * 1000).toLong())
    }

    private fun row(window: Int, key: String) = r.rows.single { it.windowId == window && it.deviceKey == key }

    @Test
    fun `평균과 최대와 중앙값은 실제 표본으로 계산한다`() {
        r.start(Phase.HOTSPOT_OFF, 0, 10_000)
        sweep(0.1, 3.0, Triple("a", 1.0, -40))
        sweep(3.1, 6.0, Triple("a", 4.0, -50))
        sweep(6.1, 9.0, Triple("a", 7.0, -66))
        sweep(9.1, 12.0, Triple("a", 11.0, -10))
        val a = r.rows.single()
        assertEquals(-52.0, a.mean!!, 0.0)
        assertEquals(-40, a.max)
        assertEquals(-50.0, a.median!!, 0.0)
        assertEquals(3, a.sampleCount)
        assertEquals(3, a.scanCount)
        assertEquals(Status.VALID, a.status)
        assertEquals("1970-01-01T00:00:00Z", a.timestamp)
        assertEquals("끝난 뒤에 들은 표본은 쓰지 않는다", 3, raw.size)
        assertNull(r.running)
    }

    @Test
    fun `변화량은 같은 기기의 직전 유효 윈도우와 비교하고 모르면 비운다`() {
        r.start(Phase.HOTSPOT_OFF, 0, 60_000)
        sweep(1.0, 7.0, Triple("a", 2.0, -60), Triple("b", 2.0, -70))
        sweep(11.0, 17.0, Triple("a", 12.0, -55))
        sweep(21.0, 27.0, Triple("a", 22.0, -57), Triple("b", 22.0, -71))
        sweep(31.0, 32.0, ok = false)
        sweep(41.0, 47.0, Triple("a", 42.0, -50))
        sweep(51.0, 57.0, Triple("a", 52.0, -51))
        r.onTick(72_000)
        assertNull(row(0, "a").delta)
        assertEquals(5.0, row(1, "a").delta!!, 0.0)
        assertEquals(-2.0, row(2, "a").delta!!, 0.0)
        assertNull("직전 윈도우에서 들리지 않았다", row(2, "b").delta)
        assertEquals("실패한 윈도우는 건너뛴다", 7.0, row(4, "a").delta!!, 0.0)
        assertEquals(-1.0, row(5, "a").delta!!, 0.0)
    }

    @Test
    fun `들리지 않은 것과 재지 못한 것을 구분하고 0으로 채우지 않는다`() {
        r.start(Phase.HOTSPOT_OFF, 0, 40_000)
        sweep(1.0, 7.0, Triple("a", 2.0, -60))
        sweep(11.0, 17.0)
        sweep(21.0, 22.0, ok = false)
        // 30초 앞뒤에 걸친 검색 하나로는 전체 채널을 훑었다고 할 수 없다.
        sweep(28.0, 36.0, Triple("a", 32.0, -61))
        r.onTick(60_000)
        assertEquals(listOf(Status.VALID, Status.NOT_DETECTED, Status.FAILED, Status.PARTIAL), (0..3).map { row(it, "a").status })
        for (w in 1..2) with(row(w, "a")) {
            assertEquals(listOf(null, null, null, null), listOf(mean, max, median, delta))
            assertEquals(0, sampleCount)
        }
        assertNull(row(3, "a").delta)
        assertEquals(listOf(false, false, true, true), zones.map { SignalKind.WIFI_AP in it.unmeasured })
        with(r.counts.getValue(Phase.HOTSPOT_OFF)) { assertEquals(listOf(2, 1, 1, 3, 1), listOf(valid, partial, failed, scans, failedScans)) }
    }

    @Test
    fun `쉬지 않고 검색하면 윈도우 경계에 걸쳐도 모두 유효하다`() {
        r.start(Phase.HOTSPOT_OFF, 0, 180_000)
        var t = 0.05
        while (t < 200) { sweep(t, t + 6.0, Triple("a", t + 1, -60)); t += 6.2 }
        assertEquals(18, r.counts.getValue(Phase.HOTSPOT_OFF).valid)
        assertTrue(r.rows.all { it.status == Status.VALID && it.scanCount in 1..2 })
    }

    @Test
    fun `같은 결과와 시작 전에 저장돼 있던 결과는 세지 않는다`() {
        r.start(Phase.HOTSPOT_OFF, 20_000, 10_000)
        sweep(20.1, 23.0, Triple("a", 21.0, -60), Triple("old", 3.0, -30))
        sweep(23.1, 26.0, Triple("a", 21.0, -60), Triple("a", 24.0, -62), Triple("bad", 24.0, 127))
        r.onTick(50_000)
        assertEquals(2, r.rows.single().sampleCount)
        assertEquals(3, r.discarded)
        assertEquals(listOf("a", "a"), raw.map { it.deviceKey })
    }

    @Test
    fun `새 AP는 모름이고 고른 핫스팟만 이상이며 단계가 바뀌면 변화량을 새로 센다`() {
        r.start(Phase.HOTSPOT_OFF, 0, 10_000)
        sweep(1.0, 7.0, Triple("old", 2.0, -60))
        r.onTick(22_000)
        sweep(23.0, 29.0, Triple("hot", 24.0, -30)) // 전환 대기
        r.setTarget("hot", true)
        r.setTarget("old", true)
        r.start(Phase.HOTSPOT_ON, 30_000, 20_000)
        sweep(31.0, 37.0, Triple("old", 32.0, -61), Triple("hot", 32.0, -41), Triple("other", 32.0, -80))
        sweep(41.0, 47.0, Triple("old", 42.0, -61), Triple("hot", 42.0, -40), Triple("other", 42.0, -80))
        r.onTick(62_000)
        assertEquals("정상 때 들린 AP는 고를 수 없다", setOf("hot"), r.targets)
        assertEquals(listOf(1, 1, 1, 2, 2, 2), r.rows.filter { it.windowId > 0 }.map { it.windowId })
        assertTrue(r.rows.filter { it.windowId == 1 }.all { it.delta == null })
        assertEquals(Truth.NORMAL to Phase.HOTSPOT_OFF, row(0, "old").let { it.truth to it.phase })
        assertEquals(Truth.NORMAL to Phase.HOTSPOT_ON, row(1, "old").let { it.truth to it.phase })
        assertEquals(Truth.ANOMALY to true, row(1, "hot").let { it.truth to it.isTarget })
        assertEquals(Truth.UNKNOWN to false, row(1, "other").let { it.truth to it.isTarget })
        assertEquals(1.0, row(2, "hot").delta!!, 0.0)
        assertFalse("전환 중의 표본은 저장하지 않는다", raw.any { it.rssi == -30 })

        r.setTarget("hot", false)
        r.setTarget("other", true)
        assertEquals(Truth.UNKNOWN, row(1, "hot").truth)
        assertEquals("나중에 골라도 앞 줄까지 바뀐다", Truth.ANOMALY, row(1, "other").truth)
    }

    @Test
    fun `멈추면 채운 윈도우만 남기고 번호는 겹치지 않는다`() {
        r.start(Phase.HOTSPOT_OFF, 0, 60_000)
        sweep(1.0, 7.0, Triple("a", 2.0, -60))
        sweep(11.0, 15.0, Triple("a", 12.0, -60))
        assertEquals(50_000, r.stop(16_000))
        assertEquals(listOf(0), r.rows.map { it.windowId })
        r.start(Phase.HOTSPOT_OFF, 100_000, 10_000)
        r.extend(10_000)
        sweep(101.0, 107.0, Triple("a", 102.0, -50))
        sweep(111.0, 117.0, Triple("a", 112.0, -51))
        r.onTick(140_000)
        assertEquals(listOf(0, 2, 3), r.rows.map { it.windowId })
        assertNull("쉬었다 재면 변화량을 새로 센다", row(2, "a").delta)
        assertEquals(1, raw.count { it.windowId == 1 })
    }
}
