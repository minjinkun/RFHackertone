package com.nyangi.proctor

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.Pin
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.SignalMeter
import com.nyangi.proctor.data.example
import com.nyangi.proctor.place.withPins
import com.nyangi.proctor.route.metersOf
import com.nyangi.proctor.route.planMeasurement
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.log10
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** 직접 재어 찾은 자리를 이벤트에 붙이는 일. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PinTest {
    private val room = Samples.large
    private val stops = room.planMeasurement()!!.stops
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("pin", Context.MODE_PRIVATE)
    private val eventId = "evt-20261223-0042"

    /** 이벤트 하나가 진행 중인 서버. 서버 시계는 예시 파일의 시각이라 휴대폰과 많이 다르다. */
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/v1/dashboard/snapshot" -> MockResponse.Builder().addHeader("Content-Type", "application/json").body(example("snapshot.live.json")).build()
                "/api/v1/dashboard/stream" -> MockResponse.Builder().addHeader("Content-Type", "text/event-stream")
                    .body(": keep-alive\n\n".repeat(200)).throttleBody(14, 1, TimeUnit.SECONDS).build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
        start()
    }
    private val address get() = "${server.hostName}:${server.port}"

    private fun heard(at: GridPoint, stop: GridPoint): DeviceReading {
        val (x, y) = room.metersOf(at)
        val (sx, sy) = room.metersOf(stop)
        val rssi = -45 - 24 * log10(hypot(hypot(x - sx, y - sy), .5))
        return DeviceReading("a", SignalKind.WIFI_AP, "갤럭시 핫스팟", rssi, rssi.toInt(), 3, emptyList())
    }

    private var device = GridPoint(2f, 2f)
    private val meter = object : SignalMeter {
        override val band = MutableStateFlow(SignalKind.WIFI_AP)
        override val problem = flowOf(null)
        override fun askPermission() = Unit
        override suspend fun measure(zoneId: String) = ZoneMeasurement("", Instant.EPOCH, 10_000, 2, emptySet(), listOf(heard(device, stops[zoneId.toInt()])))
    }

    private fun start() = AppViewModel(
        prefs,
        object : PhotoCamera {
            @Composable
            override fun Preview(modifier: Modifier) = Unit
            override suspend fun take(): CapturedPhoto = error("카메라 없음")
        },
        object : DeskRecognizer {
            override suspend fun recognize(photos: List<CapturedPhoto>, rows: Int?, cols: Int?): ClassroomLayout = error("모델 없음")
        },
        ::example, meter = meter,
    )

    private fun AppViewModel.until(condition: (MonitorState) -> Boolean) = runBlocking { withTimeout(20_000) { monitor.first { it != null && condition(it) }!! } }
    private fun AppViewModel.untilPinned(pinned: Boolean = true) = until { it.places[eventId]?.pinned == pinned }

    private fun AppViewModel.survey(): Place {
        startSurvey(stops)
        for (i in 0..2) {
            measureStop(i)
            runBlocking { withTimeout(20_000) { survey.first { i in it!!.measured } } }
        }
        return survey.value!!.devices.single().place
    }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        server.close()
    }

    @Test
    fun `잰 자리를 이벤트에 붙이면 재기를 끝내고 앱을 다시 켜도 남고, 떼면 돌아온다`() {
        val model = start()
        model.editLayout(room)
        model.useServer(address)
        val before = model.untilPinned(false).places.getValue(eventId)
        val found = model.survey()
        model.pinDevice(eventId, "없는 기기")
        assertFalse(model.until { true }.places.getValue(eventId).pinned)

        model.pinDevice(eventId, "a")
        model.endSurvey()
        val state = model.untilPinned()
        val place = state.places.getValue(eventId)
        assertEquals(found.label to found.seatIds, place.label to place.seatIds)
        assertEquals(found.outline, place.outline)
        assertFalse(place.stale)
        // 잰 때도 서버 시계로 바꿔야 "몇 초 전"이 맞는다.
        assertTrue("${state.now - place.measuredAt!!}", state.now - place.measuredAt!! in 0..15_000)
        assertFalse("기기 이름은 남기지 않는다", prefs.all.values.any { "갤럭시" in "$it" })

        val again = start()
        assertEquals(place, again.untilPinned().places.getValue(eventId))
        again.unpin(eventId)
        assertEquals(before, again.untilPinned(false).places.getValue(eventId))
        assertFalse(start().until { it.places[eventId] != null }.places.getValue(eventId).pinned)
    }

    @Test
    fun `다시 재어 붙이면 바뀌고, 구조도가 바뀌면 그리지 않는다`() {
        val model = start()
        model.editLayout(room)
        model.useServer(address)
        model.untilPinned(false)
        val first = model.survey()
        model.pinDevice(eventId, "a")
        model.untilPinned()
        device = GridPoint(6f, 4f)
        val second = model.survey()
        assertTrue(first.center != second.center)
        model.pinDevice(eventId, "a")
        assertEquals(second.center, model.until { it.places[eventId]?.center == second.center }.places.getValue(eventId).center)

        model.setCounts(3, 3)
        model.untilPinned(false)
        model.editLayout(room)
        model.untilPinned()
    }

    @Test
    fun `예시에 붙인 자리는 실제 서버로 넘어가지 않는다`() {
        val model = start()
        model.editLayout(room)
        model.useExample()
        model.until { it.places[eventId] != null }
        model.survey()
        model.pinDevice(eventId, "a")
        model.untilPinned()
        model.useServer(address)
        assertFalse(model.until { it.snapshot.activeEvents.isNotEmpty() && it.mode == com.nyangi.proctor.core.SourceMode.SERVER }.places.getValue(eventId).pinned)
    }

    @Test
    fun `이벤트가 시작되기 전에 붙인 것은 지난 재생의 것이다`() {
        val snapshot = Samples.alert.snapshot
        val event = snapshot.activeEvents.single()
        val at = event.startedAt.toEpochMilli()
        fun shown(pinnedAt: Long, id: String = event.eventId) =
            Samples.alert.places.withPins(listOf(Pin(id, Place("A1 부근", pinned = true), room, pinnedAt)), room, snapshot)
        assertTrue(shown(at + 5_000).getValue(event.eventId).pinned)
        assertFalse(shown(at - 60_000).getValue(event.eventId).pinned)
        assertEquals(Samples.alert.places, shown(at, "없는 이벤트"))
    }

    @Test
    fun `놓친 이벤트와 자리를 붙일 이벤트를 고른다`() {
        assertEquals(3, Samples.missed.missed.size)
        assertTrue(Samples.allChecked.missed.isEmpty())
        assertTrue(Samples.quiet.missed.all { it.reviewStatus == ReviewStatus.UNREVIEWED })
        // 598초 전에 끝난 것은 되고 1385초 전에 끝난 것은 안 된다.
        val alert = Samples.alert
        assertEquals(alert.snapshot.activeEvents + alert.snapshot.recentEvents.first(), alert.pinnable)
    }
}
