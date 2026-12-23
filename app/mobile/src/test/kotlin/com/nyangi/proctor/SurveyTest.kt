package com.nyangi.proctor

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.data.SignalMeter
import com.nyangi.proctor.data.example
import com.nyangi.proctor.data.findDevices
import com.nyangi.proctor.route.metersOf
import com.nyangi.proctor.route.planMeasurement
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import java.time.Instant
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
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
    private val stops = room.planMeasurement()!!.stops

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

    private class FakeMeter : SignalMeter {
        var trouble = emptySet<ScanProblem>()
        var running = false
        var answer: (Int) -> ZoneMeasurement = { error("답 없음") }
        override fun problems() = trouble
        override suspend fun run() = try { running = true; awaitCancellation() } finally { running = false }
        override suspend fun measure(zoneId: String) = answer(zoneId.toInt())
    }

    private val meter = FakeMeter()

    private fun model() = AppViewModel(
        RuntimeEnvironment.getApplication().getSharedPreferences("survey", Context.MODE_PRIVATE),
        object : PhotoCamera {
            @Composable
            override fun Preview(modifier: Modifier) = Unit
            override suspend fun take(): CapturedPhoto = error("카메라 없음")
        },
        object : DeskRecognizer {
            override suspend fun recognize(photos: List<CapturedPhoto>, rows: Int?, cols: Int?): ClassroomLayout = error("모델 없음")
        },
        ::example, meter = meter,
    ).also { it.editLayout(room) }

    private fun AppViewModel.until(condition: (SurveyState) -> Boolean) = runBlocking { withTimeout(20_000) { survey.first { it != null && condition(it) }!! } }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `세 곳을 재면 위치가 나오고 끝내면 지운다`() {
        val at = GridPoint(2f, 2f)
        meter.answer = { zone(listOf(room.heard("a", at, stops[it]))) }
        val model = model()
        model.startSurvey(stops)
        assertTrue(meter.running)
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
        assertTrue(!meter.running)
    }

    @Test
    fun `권한이 없으면 재지 않고, 받은 뒤 다시 확인하면 잰다`() {
        meter.trouble = setOf(ScanProblem.PERMISSION)
        meter.answer = { zone(emptyList()) }
        val model = model()
        model.startSurvey(stops)
        model.measureStop(0)
        assertTrue(model.survey.value!!.measured.isEmpty() && !meter.running)
        meter.trouble = emptySet()
        model.recheckSurvey()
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

    @Test
    fun `구조도가 바뀌면 재던 것을 버린다`() {
        meter.answer = { zone(emptyList()) }
        val model = model()
        model.startSurvey(stops)
        model.setCounts(3, 3)
        assertNull(model.survey.value)
        assertTrue(!meter.running)
    }
}
