package com.nyangi.proctor

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.Listening
import com.nyangi.proctor.core.MeterArea
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.Search
import com.nyangi.proctor.core.SearchBand
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.data.CIRCLE_CHANCE
import com.nyangi.proctor.core.WalkPhase
import com.nyangi.proctor.data.Heard
import com.nyangi.proctor.data.StepSource
import com.nyangi.proctor.data.example
import com.nyangi.proctor.data.findDevices
import com.nyangi.proctor.place.placeOf
import com.nyangi.proctor.place.toMeters
import com.nyangi.proctor.route.Step
import com.nyangi.proctor.route.WalkPath
import com.nyangi.proctor.route.metersOf
import com.nyangi.proctor.route.walkStops
import com.nyangi.proctor.route.planMeasurement
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.DeskSpot
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.PositionM
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import com.nyangi.proctor.scan.locateDevices
import java.time.Instant
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SurveyTest {
    private val room = Samples.large
    private val stops = room.planMeasurement(atLeast = SurveyState.PLANNED_STOPS)!!.stops

    /** 구조도의 [at]에 놓인 기기를 [stop]에서 들은 세기. */
    private fun ClassroomLayout.heard(key: String, at: GridPoint, stop: GridPoint, power: Double = -45.0): DeviceReading {
        val (x, y) = metersOf(at)
        val (sx, sy) = metersOf(stop)
        val rssi = power - 24 * log10(hypot(hypot(x - sx, y - sy), .5))
        return DeviceReading(key, SignalKind.WIFI_AP, "핫스팟 $key", rssi, rssi.toInt(), 3, emptyList())
    }

    private fun zone(devices: List<DeviceReading>, unmeasured: Set<SignalKind> = emptySet()) = ZoneMeasurement("", Instant.EPOCH, 10_000, 2, unmeasured, devices)

    @Test
    fun `여러 자리의 기기를 구조도의 제 자리 근처에 놓는다`() {
        for (at in listOf(GridPoint(1f, 1f), GridPoint(4f, 3f), GridPoint(7f, 5f), GridPoint(0f, 4f))) {
            val zones = stops.indices.associateWith { zone(listOf(room.heard("a", at, stops[it]))) }
            val found = room.findDevices(stops, zones, 7).single()
            val center = found.place.center!!
            assertTrue("$at → $center", abs(center.x - at.x) < 1.6 && abs(center.y - at.y) < 1.3)
            assertTrue(found.place.outline.isNotEmpty())
            assertEquals(7L, found.place.measuredAt)
            assertNull(found.place.tracking)
        }
    }

    @Test
    fun `두 곳에서만 들린 기기는 빼고 세게 들린 열두 개만 구한다`() {
        val zones = (0..2).associateWith { i ->
            zone(List(30) { room.heard("$it", GridPoint(3f, 3f), stops[i], power = -40.0 - it) } + if (i < 2) listOf(room.heard("두 곳", GridPoint(3f, 3f), stops[i], -20.0)) else emptyList())
        }
        val found = room.findDevices(stops, zones, 0)
        assertEquals(List(12) { "$it" }, found.map { it.key })
    }

    @Test
    fun `하나만 추적한 지점이나 드물게 들리는 기기는 안 들렸어도 약하다고 하지 않는다`() {
        val at = GridPoint(2f, 2f)
        fun place(last: ZoneMeasurement, count: Int): GridPoint {
            val zones = (0..2).associateWith { zone(listOf(room.heard("a", at, stops[it]).copy(sampleCount = count))) } + (3 to last)
            return room.findDevices(stops, zones, 0).single().place.center!!
        }
        val three = place(zone(emptyList(), SignalKind.entries.toSet()), 20)
        // 다른 기기만 추적한 곳은 듣지 않은 것과 같다.
        assertEquals(three, place(zone(listOf(room.heard("b", at, stops[3]))).copy(focusKey = "b"), 20))
        // 10초에 한 번 들리는 기기는 놓쳤을 수 있고, 스무 번 들리던 기기가 안 들린 것은 약한 것이다.
        assertEquals(three, place(zone(emptyList()), 1))
        assertNotEquals(three, place(zone(emptyList()), 20))
        // 그 기기를 추적한 곳에서 안 들렸으면 근거가 된다. 모두 들은 곳의 빈도와는 섞지 않는다.
        assertEquals(three, place(zone(emptyList()).copy(focusKey = "a"), 20))
    }

    @Test
    fun `80퍼센트 원을 그리고 이름은 95퍼센트 범위로 정한다`() {
        val desks = room.desks.filter { it.found }.map { d -> room.metersOf(GridPoint(d.col.toFloat(), d.row.toFloat())).let { (x, y) -> DeskSpot("${d.row},${d.col}", x, y) } }
        val positions = stops.mapIndexed { i, stop -> "$i" to room.metersOf(stop).let { (x, y) -> PositionM(x, y) } }.toMap()
        var kept = 0
        for (row in 0..5) for (col in listOf(0, 2, 4, 7)) {
            val zones = stops.indices.associateWith { zone(listOf(room.heard("a", GridPoint(col.toFloat(), row.toFloat()), stops[it]))) }
            val place = room.findDevices(stops, zones, 7).single().place
            val raw = locateDevices(zones.map { (i, z) -> z.copy(zoneId = "$i") }, positions, desks).single()

            // scan 모듈이 원의 확률을 바꾸면 앱에서 죽기 전에 여기서 걸린다.
            val radius = raw.circles.first { it.chance == CIRCLE_CHANCE }.radius
            assertEquals(48, place.outline.size)
            for (p in place.outline) {
                val (x, y) = room.toMeters(p)!!
                assertEquals("원의 반지름", radius, hypot(x - raw.position.x, y - raw.position.y), .01)
            }
            val wide = raw.run { MeterArea(position.x, position.y, uncertainty.majorAxis, uncertainty.minorAxis, uncertainty.angleDeg) }
            val circle = MeterArea(raw.position.x, raw.position.y, radius * 2, radius * 2, 0.0)
            assertEquals("이름은 95% 범위", room.placeOf(wide)!!.label, place.label)
            assertEquals("칠하는 좌석은 원", room.placeOf(circle)!!.seatIds, place.seatIds)
            if (room.placeOf(circle)!!.label != place.label) kept++
        }
        assertTrue("원으로 이름을 정했으면 달라졌을 자리가 있어야 이 시험이 뜻이 있다", kept > 0)
    }

    /** 길을 따라 걷는 사람. 앱의 시계보다 미리 적어 둔 걸음을 한꺼번에 준다. */
    private class FakeSteps(override val available: Boolean = true) : StepSource {
        override val steps = MutableSharedFlow<Step>(replay = 500)
    }

    private val steps = FakeSteps()
    private val main = UnconfinedTestDispatcher()

    /** 화면 스레드의 시계는 가짜라서 기다리는 동안 직접 돌린다. */
    private fun AppViewModel.walkUntil(condition: (SurveyState) -> Boolean): SurveyState {
        val limit = System.nanoTime() + 20_000_000_000
        while (System.nanoTime() < limit) {
            main.scheduler.advanceTimeBy(100)
            survey.value?.takeIf(condition)?.let { return it }
            Thread.sleep(10)
        }
        error("기다려도 바뀌지 않음: ${survey.value}")
    }
    private val kept = mutableMapOf<String, String>()

    private val meter = FakeMeter()

    private fun model(stepping: StepSource = steps) = AppViewModel(
        RuntimeEnvironment.getApplication().getSharedPreferences("survey", Context.MODE_PRIVATE),
        object : PhotoCamera {
            @Composable
            override fun Preview(modifier: Modifier) = Unit
            override suspend fun take(): CapturedPhoto = error("카메라 없음")
        },
        object : DeskRecognizer {
            override suspend fun recognize(photos: List<CapturedPhoto>, rows: Int?, cols: Int?): ClassroomLayout = error("모델 없음")
        },
        ::example, meter = meter, stepping = stepping, keepWalk = { name, json -> kept[name] = json },
    ).also { it.editLayout(room) }

    private fun AppViewModel.until(condition: (SurveyState) -> Boolean) = runBlocking { withTimeout(20_000) { survey.first { it != null && condition(it) }!! } }

    @Before
    fun setUp() = Dispatchers.setMain(main)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `세 곳을 재면 위치가 나오고 끝내면 지운다`() {
        val at = GridPoint(2f, 2f)
        meter.answer = { zone(listOf(room.heard("a", at, stops[it.toInt()]))) }
        val model = model()
        model.startSurvey(stops)
        assertEquals(0, model.survey.value!!.next)
        for (i in 0..2) {
            model.measureStop(i)
            model.until { i in it.measured }
        }
        val state = model.until { it.devices.isNotEmpty() }
        assertEquals(3, state.next)
        assertNull(state.measuring)
        assertNotNull(state.devices.single().place.center)
        model.endSurvey()
        assertNull(model.survey.value)
    }

    @Test
    fun `권한이 없으면 재지 않고, 허용하면 잰다`() {
        meter.problem.value = MeterProblem.PERMISSION
        meter.answer = { zone(emptyList()) }
        val model = model()
        model.startSurvey(stops)
        model.measureStop(0)
        assertEquals(MeterProblem.PERMISSION to emptySet<Int>(), model.survey.value!!.run { problem to measured })
        model.askForBoard()
        model.measureStop(0)
        assertEquals(setOf(0), model.until { it.measured.isNotEmpty() }.measured)
    }

    @Test
    fun `아무 신호도 재지 못한 지점은 잰 것으로 치지 않는다`() {
        meter.answer = { zone(emptyList(), SignalKind.entries.toSet()) }
        val model = model()
        model.startSurvey(stops)
        model.measureStop(0)
        val state = model.until { it.error != null }
        assertTrue(state.measured.isEmpty())
        assertNull(state.measuring)
    }

    /** 길을 걸으며 [devices]마다 0.5초에 한 번쯤 듣는다. */
    private fun walk(devices: Map<String, GridPoint>) {
        val path = WalkPath(room, room.walkStops()!!)
        val from = SystemClock.elapsedRealtime()
        for (i in 1..(path.meters / .6).toInt()) {
            val m = i * .6
            val (x, y) = room.metersOf(path.pointAt(m))
            steps.steps.tryEmit(Step(from + i * 700, path.headingAt(m) + 100))
            meter.heard.tryEmit(devices.map { (id, at) ->
                val (sx, sy) = room.metersOf(at)
                Heard(id, from + i * 700 - 100, (-45 - 24 * log10(hypot(hypot(x - sx, y - sy), .5))).toInt(), 6)
            })
        }
    }

    @Test
    fun `시작과 종료만 누르고 걸으면 들리는 기기 모두의 위치가 나온다`() {
        val model = model()
        meter.names["aaaaaaaaaaaa"] = "예시 핫스팟"
        model.startSurvey(stops)
        model.prepareWalk()
        assertEquals(WalkPhase.READY, model.survey.value!!.walk!!.phase)
        model.startWalk()
        val placed = mapOf("aaaaaaaaaaaa" to GridPoint(2f, 2f), "bbbbbbbbbbbb" to GridPoint(6f, 4f))
        walk(placed)
        val walking = model.walkUntil { it.devices.size == 2 }
        assertEquals(WalkPhase.WALKING, walking.walk!!.phase)
        assertNotNull(walking.walk!!.position)
        model.finishWalk()
        val done = model.walkUntil { it.walk?.phase == WalkPhase.DONE }
        assertNull(done.error)
        for (device in done.devices) {
            val center = device.place.center!!
            val at = placed.getValue(device.key)
            assertTrue("$at → $center", abs(center.x - at.x) < 1.6 && abs(center.y - at.y) < 1.3)
            assertEquals(6, device.channel)
        }
        assertEquals(setOf("예시 핫스팟", null), done.devices.map { it.name }.toSet())
        assertNull(done.next)
        val file = kept.values.single()
        assertTrue("기기마다 묶어 남긴다", "stepMs" in file && "bbbbbbbbbbbb" in file && "\"focus\":null" in file)
        assertFalse("주변 기기의 이름은 남기지 않는다", "예시 핫스팟" in file)

        // 하나를 골라 그것만 들으며 다시 걷는다.
        model.walkFor("bbbbbbbbbbbb")
        assertEquals(WalkPhase.READY to "bbbbbbbbbbbb", model.survey.value!!.run { walk!!.phase to listening.focus })
        assertTrue(model.survey.value!!.devices.isEmpty())
        model.walkFor(null)
        assertNull(model.survey.value!!.listening.focus)
        model.prepareWalk(false)
        assertEquals(WalkPhase.READY to false, model.survey.value!!.walk!!.run { phase to backOpen })
    }

    private fun alert(id: String, band: String, hint: String? = null) = Samples.alert.snapshot.activeEvents.single().copy(eventId = id, bandName = band, locationHint = hint)

    @Test
    fun `경고에 맞춰 보드의 대역을 정하고 바로 걸을 준비를 한다`() {
        val model = model()
        meter.follow("aaaaaaaaaaaa")
        model.searchFor(alert("e1", "ble"))
        with(model.survey.value!!) {
            assertEquals(WalkPhase.READY, walk!!.phase)
            assertEquals("하나만 추적하던 중이어도 모두 듣는다", Listening(BoardBand.BLE), listening)
            assertEquals(Search("e1", SearchBand.BLUETOOTH), search)
        }
        // 손으로 바꾼 대역은 다시 준비해도 되돌리지 않는다.
        meter.listenTo(BoardBand.HOTSPOT)
        model.prepareWalk(false)
        assertEquals(BoardBand.HOTSPOT to "e1", model.survey.value!!.run { listening.band to search?.eventId })
        // 다른 경고를 고르면 그것에 맞춘다. 뒤가 막혔다고 한 것은 남는다.
        model.searchFor(alert("e2", "2.4GHz", "2.4GHz 광대역 FHSS"))
        assertEquals(Triple(BoardBand.BLE, "e2", false), model.survey.value!!.run { Triple(listening.band, search?.eventId, walk!!.backOpen) })
        // 어느 쪽인지 모르면 듣던 대로 듣는다.
        model.searchFor(alert("e3", "2.4GHz"))
        assertEquals(BoardBand.BLE to SearchBand.UNKNOWN, model.survey.value!!.run { listening.band to search?.band })
        // 측정 경로로 시작한 것은 경고와 상관없다.
        model.startSurvey(stops)
        assertNull(model.survey.value!!.search)
        assertEquals(BoardBand.BLE, model.survey.value!!.listening.band)
    }

    @Test
    fun `들을 수 없는 신호는 걷게 하지 않고, 걷는 도중에는 다른 경고가 와도 바꾸지 않는다`() {
        val model = model()
        model.searchFor(alert("e1", "lte"))
        model.searchFor(alert("e2", "wifi-5g"))
        assertNull(model.survey.value)
        assertEquals(BoardBand.HOTSPOT, meter.listening.value.band)

        model.searchFor(alert("e3", "wifi-2g", "2.4GHz ch6 (83%)"))
        // 보드가 다시 켜질 때까지는 걷기 시작하지 않는다.
        meter.problem.value = MeterProblem.SWITCHING
        model.startWalk()
        assertEquals(WalkPhase.READY, model.survey.value!!.walk!!.phase)
        meter.problem.value = null
        model.startWalk()
        assertEquals(WalkPhase.WALKING, model.survey.value!!.walk!!.phase)
        model.searchFor(alert("e4", "ble"))
        with(model.survey.value!!) { assertEquals(Triple(WalkPhase.WALKING, "e3", BoardBand.HOTSPOT), Triple(walk!!.phase, search!!.eventId, listening.band)) }
        assertEquals(BoardBand.HOTSPOT, meter.listening.value.band)
        model.endSurvey()
    }

    @Test
    fun `걸음을 셀 수 없는 휴대폰이면 멈춰서 재게 한다`() {
        val model = model(FakeSteps(available = false))
        model.searchFor(alert("e1", "ble"))
        with(model.survey.value!!) {
            assertNull(walk)
            assertTrue(error!!.contains("멈춰서"))
            assertEquals(BoardBand.BLE, listening.band)
        }
    }

    @Test
    fun `보드가 없으면 걷기 시작하지 않는다`() {
        meter.problem.value = MeterProblem.UNPLUGGED
        val model = model()
        model.startSurvey(stops)
        model.prepareWalk()
        model.startWalk()
        assertEquals(WalkPhase.READY, model.survey.value!!.walk!!.phase)
    }

    @Test
    fun `구조도가 바뀌면 재던 것을 버린다`() {
        meter.answer = { zone(emptyList()) }
        val model = model()
        model.startSurvey(stops)
        model.setCounts(3, 3)
        assertNull(model.survey.value)
    }
}
