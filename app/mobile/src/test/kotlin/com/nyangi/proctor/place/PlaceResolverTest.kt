package com.nyangi.proctor.place

import com.nyangi.proctor.core.SearchBand
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.LocateMethod
import com.nyangi.proctor.core.LocationResult
import com.nyangi.proctor.core.MeterArea
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.core.TrackingState
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.data.LocationEstimate
import com.nyangi.proctor.data.MonitorStore
import com.nyangi.proctor.data.Snapshot
import com.nyangi.proctor.data.example
import com.nyangi.proctor.data.parseContract
import com.nyangi.proctor.data.toResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceResolverTest {
    private val room = Samples.small // 3줄 × 4칸, A1은 (1, 1.5)m, C4는 (7, 4.5)m
    private val snapshot = parseContract<Snapshot>(example("snapshot.live.json"))
    private val event = snapshot.activeEvents.single()
    private val fixed = parseContract<LocationEstimate>(example("location.estimate.json")).toResult()
    private val missing = parseContract<LocationEstimate>(example("location.unavailable.json")).toResult()

    private fun hint(text: String?, layout: ClassroomLayout = room) =
        resolvePlaces(layout, snapshot.copy(activeEvents = listOf(event.copy(locationHint = text))), emptyMap(), 0).getValue(event.eventId)

    private fun locate(vararg results: LocationResult, layout: ClassroomLayout = room, now: Long = 1000): Place {
        val store = MonitorStore(SourceMode.SERVER)
        results.forEach { store.apply(it, receivedAt = 1000) }
        return resolvePlaces(layout, snapshot, store.feed.value.tracks, now).getValue(event.eventId)
    }

    @Test
    fun `구역 이름을 좌석으로 바꾼다`() {
        assertEquals(listOf("A1", "A2", "A3", "A4"), hint("교실 앞쪽").seatIds)
        assertEquals(listOf("A2", "A3"), hint("교실 중앙 앞쪽").seatIds)
        assertEquals(listOf("C1", "C2", "C3", "C4"), hint("교실 뒤쪽").seatIds)
        assertEquals(listOf("A3", "A4"), hint("앞쪽 오른쪽").seatIds)
        assertEquals("교실 앞쪽", hint("교실 앞쪽").label)
    }

    @Test
    fun `좌석 이름이 오면 그 좌석을 후보로 쓴다`() {
        val place = hint("A4, A3, B4")
        assertEquals("A4 부근", place.label)
        assertEquals(listOf("A4", "A3", "B4"), place.seatIds)
    }

    @Test
    fun `힌트가 없으면 감지한 센서의 위치를 쓰고, 그것도 없으면 모른다고 한다`() {
        assertEquals(listOf("A1", "A2", "A3", "A4"), hint(null).seatIds) // sensor-01은 "교실 앞쪽"
        val noSensor = snapshot.copy(activeEvents = listOf(event.copy(locationHint = null, sensorIds = listOf("sensor-01", "sensor-02"))))
        val place = resolvePlaces(room, noSensor, emptyMap(), 0).getValue(event.eventId)
        assertEquals(UNKNOWN_PLACE, place.label)
        assertTrue(place.seatIds.isEmpty())
        assertEquals("보건실 옆", hint("보건실 옆").label)
        assertTrue(hint("보건실 옆").seatIds.isEmpty())
    }

    @Test
    fun `위치 칸에 채널이 오면 좌석으로 읽지 않는다`() {
        val large = gridLayout(rows = 10, cols = 10)
        assertEquals("H6 부근", hint("H6", large).label)
        // HackRF 실측을 팀 서버로 재생했을 때 오는 글이다. 센서가 하나여도 센서 자리를 대지 않는다.
        for (text in listOf("2.4GHz ch6 (83%)", "2.4GHz 광대역 FHSS", "ch 11")) {
            assertEquals(text, UNKNOWN_PLACE, hint(text, large).label)
            assertTrue(text, hint(text, large).seatIds.isEmpty())
        }
        assertEquals("B3 부근", hint("B3, B4 (2.4GHz ch6)", large).label)
        assertEquals(listOf(6, null, 11), listOf("2.4GHz ch6 (83%)", "2.4GHz 광대역 FHSS", "ch 11").map { event.copy(locationHint = it).channel })
        assertEquals(listOf(false, true), listOf("2.4GHz ch6 (83%)", "2.4GHz 광대역 FHSS").map { event.copy(locationHint = it).isHopping })
    }

    @Test
    fun `경고의 대역으로 보드가 들을 대역을 정한다`() {
        fun band(name: String, hint: String? = null) = event.copy(bandName = name, locationHint = hint).searchBand
        assertEquals(SearchBand.HOTSPOT, band("wifi-2g"))
        assertEquals(SearchBand.HOTSPOT, band("wifi-2g", "2.4GHz ch6 (83%)"))
        assertEquals(SearchBand.BLUETOOTH, band("ble"))
        // 예전 재생기는 대역을 채널이나 FHSS로만 알려 준다.
        assertEquals(SearchBand.HOTSPOT, band("2.4GHz", "2.4GHz ch6 (100%)"))
        assertEquals(SearchBand.BLUETOOTH, band("2.4GHz", "2.4GHz 광대역 FHSS"))
        assertEquals(SearchBand.UNKNOWN, band("2.4GHz"))
        assertEquals(SearchBand.LTE, band("lte"))
        assertEquals(SearchBand.WIFI_5G, band("wifi-5g", "ch 36"))
        assertEquals(listOf(BoardBand.HOTSPOT, BoardBand.BLE, null, null, null), SearchBand.entries.map { it.board })
        assertEquals(listOf(SearchBand.WIFI_5G, SearchBand.LTE), SearchBand.entries.filterNot { it.canHear })
    }

    @Test
    fun `기기 여러 대로 찾은 위치는 점과 범위로 표시한다`() {
        val place = locate(fixed)
        assertEquals("B3 부근", place.label)
        assertEquals("B3", place.seatIds.first())
        assertTrue("B2" in place.seatIds)
        assertEquals(GridPoint(1.6f, .8f).x, place.center!!.x, .01f)
        assertTrue(place.outline.size > 20)
        assertEquals(TrackingState.TRACKING, place.tracking)
        assertEquals(.78f, place.quality!!, .001f)
        assertFalse(place.stale)
    }

    @Test
    fun `휴대폰 하나로 찾은 후보 좌석도 같은 모양으로 표시한다`() {
        val place = locate(LocationResult(null, LocateMethod.ONE_PHONE, fixed.measuredAt, seatIds = listOf("C2", "C1", "B2")))
        assertEquals("C2 부근", place.label)
        assertEquals(listOf("C2", "C1", "B2"), place.seatIds)
        assertNull(place.center)
    }

    @Test
    fun `놓치면 마지막 확인 위치라고 표시한다`() {
        val place = locate(fixed, missing)
        assertEquals("B3 부근", place.label)
        assertTrue(place.stale)
        assertEquals(TrackingState.LOST, place.tracking)
        assertEquals(fixed.measuredAt, place.measuredAt)
        assertNull("지금 품질이 아니므로 보이지 않는다", place.quality)
    }

    @Test
    fun `새 위치가 한동안 안 와도 지금 위치로 보이지 않는다`() {
        assertFalse(locate(fixed, now = 1000 + 9_000).stale)
        assertTrue(locate(fixed, now = 1000 + 11_000).stale)
    }

    @Test
    fun `한 번도 위치를 못 구했으면 힌트를 쓴다`() {
        val place = locate(missing)
        assertEquals("교실 앞쪽", place.label)
        assertEquals(TrackingState.LOST, place.tracking)
    }

    @Test
    fun `범위가 넓으면 좌석 이름을 대지 않는다`() {
        val place = locate(fixed.copy(area = MeterArea(x = 2.0, y = 2.0, major = 9.0, minor = 7.0, angleDeg = 0.0)))
        assertTrue(place.seatIds.size > 6)
        assertEquals("교실 앞쪽 왼쪽", place.label)
    }

    @Test
    fun `책상 사이의 좁은 범위는 가장 가까운 좌석을 댄다`() {
        val between = locate(fixed.copy(area = MeterArea(x = 3.9, y = 3.1, major = .2, minor = .2, angleDeg = 0.0)))
        assertEquals(listOf("B2"), between.seatIds)
    }

    @Test
    fun `교실 밖의 위치는 좌석으로 말하지 않는다`() {
        val place = locate(fixed.copy(area = MeterArea(x = 30.0, y = 3.0, major = 2.0, minor = 2.0, angleDeg = 0.0)))
        assertEquals("좌석 구역 밖", place.label)
        assertTrue(place.seatIds.isEmpty())
        assertNull(place.center)
    }

    @Test
    fun `책상 위치를 재지 않았으면 좌표 대신 힌트를 쓴다`() {
        val place = locate(fixed, layout = gridLayout(3, 4))
        assertEquals("교실 앞쪽", place.label)
        assertNull(place.center)
    }

    @Test
    fun `긴 책상은 가까운 자리만 고른다`() {
        val long = gridLayout(3, 2, seats = 3).copy(scale = room.scale)
        val a3 = locate(fixed.copy(area = MeterArea(x = 2.6, y = 1.5, major = .4, minor = .4, angleDeg = 0.0)), layout = long)
        assertEquals("A3", a3.seatIds.first())
    }
}
