package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.Listening
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.Search
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.core.WalkPhase
import com.nyangi.proctor.core.WalkState
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.findDevices
import com.nyangi.proctor.place.searchBand
import com.nyangi.proctor.route.WalkPath
import com.nyangi.proctor.route.metersOf
import com.nyangi.proctor.route.walkStops
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import java.time.Instant
import kotlin.math.hypot
import kotlin.math.log10
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 휴대폰을 들고 돌며 주변 기기를 재는 화면. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SurveyTest {
    @get:Rule
    val compose = createComposeRule()

    private var survey by mutableStateOf<SurveyState?>(null)
    private var monitor by mutableStateOf<MonitorState?>(null)
    private val calls = mutableListOf<String>()

    private val actions = object : AppActions by Samples.NoActions {
        override fun startSurvey(stops: List<GridPoint>) { calls += "start"; survey = SurveyState(stops) }
        override fun measureStop(stop: Int) { calls += "measure $stop"; survey = survey?.copy(measuring = stop, startedAt = Samples.now) }
        override fun askForBoard() { calls += "recheck" }
        override fun endSurvey() { calls += "end"; survey = null }
        override fun pinDevice(eventId: String, key: String) {
            calls += "pin $eventId $key"
            val place = survey!!.devices.first { it.key == key }.place.copy(measuredAt = Samples.now - 20_000, pinned = true)
            monitor = monitor!!.run { copy(places = places + (eventId to place)) }
        }
        override fun unpin(eventId: String) {
            calls += "unpin $eventId"
            monitor = monitor!!.run { copy(places = places - eventId) }
        }
        override fun prepareWalk(backOpen: Boolean) { calls += "walk $backOpen"; survey = walking(WalkPhase.READY, backOpen) }
        override fun startWalk() { calls += "go"; survey = walking(WalkPhase.WALKING) }
        override fun walkFor(key: String?) {
            calls += "only $key"
            survey = walking(WalkPhase.READY).copy(listening = Listening(focus = key, name = "예시 핫스팟".takeIf { key != null }))
        }
        override fun searchFor(event: RfEvent) {
            calls += "search ${event.eventId}"
            if (survey?.busy != true) survey = walking(WalkPhase.READY).copy(devices = emptyList(), listening = Listening(event.searchBand.board ?: BoardBand.HOTSPOT), search = Search(event.eventId, event.searchBand))
        }
        override fun finishWalk() { calls += "finish"; survey = walking(WalkPhase.DONE) }
    }

    private fun walking(phase: WalkPhase, backOpen: Boolean = true): SurveyState {
        val path = WalkPath(Samples.large, Samples.large.walkStops(backOpen)!!)
        val found = if (phase == WalkPhase.READY) emptyList() else Samples.survey.devices
        val passed = when (phase) { WalkPhase.READY -> emptySet(); WalkPhase.WALKING -> setOf(0); else -> path.stops.indices.toSet() }
        return SurveyState(path.stops, passed, devices = found, walk = WalkState(path.points, path.meters, backOpen, phase, path.pointAt(5.0), 5.0, 9, 4))
    }

    @Test
    fun `걸으면서 재기는 시작과 종료만 누른다`() {
        survey = SurveyState(Samples.survey.stops)
        openApp(Samples.alert)
        compose.onNodeWithText("재기 0/6").performClick()
        compose.onNodeWithText("걸으면서 재기").performClick()
        shoot("walk-ready")
        compose.onNodeWithText("뒤가 막힘").performClick()
        shoot("walk-ready-back")
        compose.onNodeWithText("뒤가 뚫림").performClick()
        compose.onNodeWithText("측정 시작").performClick()
        compose.onNodeWithText("아직 임시 위치입니다", substring = true).assertExists()
        shoot("walk-walking")
        // 걷는 동안에도 볼 기기를 고를 수 있다.
        compose.onNodeWithText("이름 없는 블루투스 기기").performClick()
        compose.onNode(hasContentDescription("고른 기기는 D6 부근", substring = true)).assertExists()
        survey = survey!!.copy(problem = MeterProblem.SILENT)
        compose.onNodeWithText("보드의 응답을 기다리는 중입니다. 보드가", substring = true).assertExists()
        survey = survey!!.copy(problem = null)
        compose.onNodeWithText("측정 종료").performClick()
        compose.onNodeWithText("기기 3대의 위치를 어림했습니다", substring = true).assertExists()
        shoot("walk-done")
        assertEquals(listOf("walk true", "walk false", "walk true", "go", "finish"), calls)
        survey = survey!!.copy(problem = MeterProblem.UNPLUGGED, walk = survey!!.walk!!.copy(phase = WalkPhase.READY))
        compose.onNodeWithText("ESP32를 꽂아 주세요").assertExists()
        compose.onNodeWithText("측정 시작").assertDoesNotExist()
    }

    @Test
    fun `다 걸은 뒤 핫스팟 하나만 골라 다시 걷고 모두 듣기로 돌아온다`() {
        survey = walking(WalkPhase.DONE)
        openApp(Samples.quiet)
        compose.onNodeWithText("걸으면서 재기").performClick()
        // 블루투스는 하나만 들어도 더 자주 들리지 않아 권하지 않는다.
        compose.onNodeWithText("이름 없는 블루투스 기기").performClick()
        compose.onNodeWithText("이 기기만 다시 걷기").assertDoesNotExist()
        compose.onNodeWithText("예시 핫스팟").performClick()
        compose.onNodeWithText("이 기기만 다시 걷기").performClick()
        compose.onNodeWithText("하나만 훨씬 자주 듣습니다", substring = true).assertExists()
        shoot("walk-only-ready")
        survey = survey!!.copy(problem = MeterProblem.FOCUS_LOST)
        compose.onNodeWithText("신호 안 들림").assertExists()
        shoot("walk-only-lost")
        survey = survey!!.copy(problem = null)
        compose.onNodeWithText("모두 듣기").performClick()
        compose.onNodeWithText("2.4GHz 핫스팟을 찾습니다").assertExists()
        assertEquals(listOf("only a", "only null"), calls)
    }

    @Test
    fun `걷기 시작하고 끝내도 구조도는 움직이지 않는다`() {
        survey = walking(WalkPhase.READY)
        openApp(Samples.alert)
        compose.onNodeWithText("걸으면서 재기").performClick()
        val places = WalkPhase.entries.map {
            survey = walking(it)
            compose.waitForIdle()
            compose.onNode(hasContentDescription("책상 구조도", substring = true)).fetchSemanticsNode().boundsInRoot
        }
        assertEquals(places.toString(), 1, places.toSet().size)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun walk_tiny() {
        survey = walking(WalkPhase.DONE)
        openApp(one)
        compose.onNodeWithText("걸으면서 재기").performClick()
        shoot("tiny-walk-done")
    }

    @Test
    fun walk_big() {
        RuntimeEnvironment.setFontScale(1.5f)
        survey = walking(WalkPhase.READY)
        openApp(one)
        compose.onNodeWithText("걸으면서 재기").performClick()
        shoot("big-walk-ready")
        survey = walking(WalkPhase.DONE)
        shoot("big-walk-done")
    }

    /** 자리를 모르는 경고 하나. */
    private fun unknown(band: String, id: String = oneId) = one.run { copy(snapshot = snapshot.copy(activeEvents = snapshot.activeEvents.map { it.copy(eventId = id, bandName = band) })) }

    @Test
    fun `자리를 모르는 경고에서 대역을 맞춰 바로 걷고, 무엇을 왜 듣는지와 못 듣는 것을 알린다`() {
        openApp(unknown("ble"))
        compose.onNodeWithText("경고, 블루투스", substring = true).assertExists()
        shoot("search-alert")
        compose.onNodeWithText("걸으며 위치 찾기").performClick()
        assertEquals(listOf("search $oneId"), calls)
        compose.onNodeWithText("블루투스 신호를 찾습니다").assertExists()
        compose.onNodeWithText("경고의 대역에 맞췄습니다. 연결된 채 광고를 끈 이어폰은", substring = true).assertExists()
        compose.onNodeWithText("안 들려도 없다는 뜻은 아닙니다", substring = true).assertExists()
        shoot("search-ready")
        // 대역을 바꾸면 보드가 다시 켜진다.
        survey = survey!!.copy(problem = MeterProblem.SWITCHING)
        compose.onNodeWithText("듣는 대역을 바꾸는 중입니다").assertExists()
        compose.onNodeWithText("블루투스 신호를 찾습니다").assertExists()
        compose.onNodeWithText("측정 시작").assertDoesNotExist()
        shoot("search-switching")
        // 손으로 바꾸면 경고에 맞췄다고 하지 않는다.
        survey = survey!!.copy(problem = null, listening = Listening(BoardBand.HOTSPOT))
        compose.onNodeWithText("경고의 대역과 다릅니다. 5GHz로", substring = true).assertExists()
        survey = survey!!.copy(listening = Listening(BoardBand.BLE), measured = setOf(0), devices = Samples.survey.devices, walk = survey!!.walk!!.copy(phase = WalkPhase.DONE))
        compose.onNodeWithText("광고를 끈 이어폰은 여기에 없습니다", substring = true).assertExists()
        shoot("search-done")
    }

    @Test
    fun `걷기 전에 경고의 추정이 바뀌면 맞출지 묻고, 걷는 도중에는 그대로 둔다`() {
        openApp(unknown("wifi-2g"))
        compose.onNodeWithText("걸으며 위치 찾기").performClick()
        monitor = unknown("ble", "next")
        compose.onNodeWithText("지금 확인할 경고는 블루투스입니다").assertExists()
        shoot("search-changed")
        compose.onNodeWithText("경고에 맞추기").performClick()
        assertEquals("search next", calls.last())
        compose.onNodeWithText("블루투스 신호를 찾습니다").assertExists()
        survey = walking(WalkPhase.WALKING)
        monitor = unknown("wifi-2g", "third")
        compose.onNodeWithText("경고에 맞추기").assertDoesNotExist()
        compose.onNodeWithText("확인할 이벤트 1건").performClick()
        compose.onNodeWithText("재던 화면으로").performClick()
        compose.onNodeWithText("측정 종료").assertExists()
        assertEquals("search next", calls.last())
    }

    @Test
    fun `들을 수 없는 신호는 직접 둘러보게 한다`() {
        openApp(unknown("lte"))
        compose.onNodeWithText("LTE는 이 장비로 위치를 찾을 수 없습니다").assertExists()
        compose.onNodeWithText("걸으며 위치 찾기").assertDoesNotExist()
        compose.onNodeWithText("측정 경로").assertDoesNotExist()
        compose.onNodeWithText("확인함").assertExists()
        shoot("search-lte")
        compose.onNodeWithText("자세히").performClick()
        compose.onNodeWithText("직접 둘러보세요").assertExists()
        shoot("search-lte-event")
        monitor = unknown("wifi-5g")
        compose.onNodeWithText("5GHz Wi-Fi는 이 장비로 위치를 찾을 수 없습니다").assertExists()
        monitor = unknown("wifi-2g")
        compose.onNodeWithText("걸으며 위치 찾기").performClick()
        assertEquals(listOf("search $oneId"), calls)
    }

    @Test
    fun `이미 잰 것이 있으면 지우기 전에 묻는다`() {
        survey = walking(WalkPhase.DONE)
        openApp(unknown("ble"))
        compose.onNodeWithText("걸으며 위치 찾기").performClick()
        compose.onNodeWithText("재던 것을 지우고 새로 찾을까요?").assertExists()
        assertTrue(calls.isEmpty())
        compose.onNodeWithText("지우고 새로 찾기").performClick()
        assertEquals(listOf("search $oneId"), calls)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun search_tiny() {
        openApp(unknown("ble"))
        shoot("tiny-search-alert")
        compose.onNodeWithText("걸으며 위치 찾기").performClick()
        shoot("tiny-search-ready")
    }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun shoot(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("build/screens/$name.png")
    }

    /** 재는 화면만 띄운다. [seconds]는 재기 시작한 예시에서 지난 시간이다. */
    private fun open(state: SurveyState, events: MonitorState? = null, seconds: Long = 4) {
        survey = state
        monitor = events
        val at = (state.startedAt ?: Samples.now) + seconds * 1000
        compose.setContent {
            NyangiTheme {
                Surface {
                    survey?.let { SurveyScreen(Samples.large, it, monitor, actions::measureStop, { id, device -> actions.pinDevice(id, device.key) }, actions::askForBoard, actions::endSurvey, { calls += "back" }, clock = { at }) }
                }
            }
        }
        // 지점 사이의 길은 따로 계산한다.
        compose.waitForIdle()
        Thread.sleep(300)
    }

    private fun openApp(events: MonitorState) {
        monitor = events
        compose.setContent { NyangiApp(SetupState(layout = Samples.large), monitor, actions, survey) { Box(it) } }
    }

    /** 자리를 모르는 이벤트 하나뿐이고 최근에 끝난 것이 없다. */
    private val one = Samples.alert.run {
        copy(
            snapshot = snapshot.copy(activeEvents = snapshot.activeEvents.map { it.copy(locationHint = null) }, recentEvents = emptyList()),
            places = emptyMap(),
        )
    }
    private val oneId = one.snapshot.activeEvents.single().eventId

    private fun tapStop(stop: Int) {
        compose.onNode(hasContentDescription("책상 구조도", substring = true)).performTouchInput {
            val g = MapGeometry(Samples.large, Size(width.toFloat(), height.toFloat()), minOf(32.dp.toPx(), height * 0.11f), 104.dp.toPx(), 24.dp.toPx(), 24.dp.toPx())
            click(g.walk(survey!!.stops[stop]) + Offset(2f, 2f))
        }
        // 두 번 눌러 확대하는 것인지 기다렸다가 한 번 누른 것으로 본다.
        compose.mainClock.advanceTimeBy(500)
    }

    @Test
    fun `측정 경로에서 재기 시작해 첫 지점을 잰다`() {
        openApp(Samples.alert)
        compose.onNodeWithText("측정 경로").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("번호 순서로", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("확인함").assertDoesNotExist()
        compose.onNodeWithText("재기 시작").performClick()
        assertEquals(6, survey!!.stops.size)
        shoot("survey-start")
        compose.onNodeWithText("여기서 재기").performClick()
        assertEquals(listOf("start", "measure 0"), calls)
        compose.onNodeWithText("재는 중").assertIsNotEnabled()
        // 뒤로 가도 재던 것은 남고, 감독 화면에서 이어서 연다.
        compose.onNodeWithText("확인할 이벤트 1건").performClick()
        compose.onNodeWithText("확인함").assertExists()
        compose.onNodeWithText("재기 0/6").performClick()
        compose.onNodeWithText("기기 위치 찾기").assertExists()
    }

    @Test
    fun `지점을 옮기고 목록과 알림이 나와도 구조도는 움직이지 않는다`() {
        val start = SurveyState(Samples.survey.stops)
        open(start)
        val places = listOf(start, start.copy(measuring = 0, startedAt = Samples.now), Samples.survey, Samples.survey.copy(measured = start.stops.indices.toSet())).flatMap { state ->
            listOf(null, one).map { events ->
                survey = state
                monitor = events
                compose.waitForIdle()
                compose.onNode(hasContentDescription("책상 구조도", substring = true)).fetchSemanticsNode().boundsInRoot
            }
        }
        assertEquals(places.toString(), 1, places.toSet().size)
    }

    @Test
    fun `세 곳을 재면 가장 센 기기가 골라져 있고 다른 기기를 고를 수 있다`() {
        open(Samples.survey)
        compose.onNode(hasContentDescription("고른 기기는 B3 부근", substring = true)).assertExists()
        shoot("survey-devices")
        compose.onNodeWithText("이름 없는 블루투스 기기").performClick()
        compose.onNode(hasContentDescription("고른 기기는 D6 부근", substring = true)).assertExists()
        shoot("survey-device-2")
    }

    @Test
    fun `점검했으면 새로 나타난 기기를 구분하고 어느 쪽도 넘겨짚지 않는다`() {
        open(Samples.surveyAfterCheck)
        compose.onNodeWithText("점검 뒤 새로 나타남, Wi-Fi").assertExists()
        compose.onNodeWithText("점검 때도 있었음, Wi-Fi").assertExists()
        compose.onNodeWithText("점검 뒤에 나타났을 뿐, 시험에 썼다는 뜻은 아닙니다.", substring = true).assertExists()
        shoot("survey-arrival-new")
        compose.onNodeWithText("예시 학교 와이파이").performClick()
        compose.onNodeWithText("이미 켜 둔 학생 기기일 수 있지만", substring = true).assertExists()
        shoot("survey-arrival-before")
        compose.onNodeWithText("이름이 아주 긴 무선 이어폰 Pro 3세대").performClick()
        compose.onNodeWithText("점검 때 있었는지 모름, 블루투스").assertExists()
        compose.onNodeWithText("새로 나타난 기기인지 알 수 없고", substring = true).assertExists()
        // 점검하지 않았으면 전과 같다.
        survey = Samples.survey
        compose.onNodeWithText("점검", substring = true).assertDoesNotExist()
        compose.onNodeWithText("신호가 잡혔을 뿐, 시험에 썼다는 뜻은 아닙니다.", substring = true).assertExists()
    }

    /** 예시 대신 실제 계산으로 구한 원을 그린다. [count]곳에서 쟀다. */
    private fun located(count: Int): SurveyState {
        val room = Samples.large
        val stops = Samples.survey.stops
        fun heard(key: String, name: String?, kind: SignalKind, at: GridPoint, stop: GridPoint, power: Double): DeviceReading {
            val (x, y) = room.metersOf(at)
            val (sx, sy) = room.metersOf(stop)
            val rssi = power - 24 * log10(hypot(hypot(x - sx, y - sy), .5))
            return DeviceReading(key, kind, name, rssi, rssi.toInt(), 3, emptyList())
        }
        val zones = (0 until count).associateWith {
            ZoneMeasurement("", Instant.EPOCH, 10_000, 2, emptySet(), listOf(
                heard("a", "예시 핫스팟", SignalKind.WIFI_AP, GridPoint(2f, 1f), stops[it], -40.0),
                heard("b", null, SignalKind.BLE, GridPoint(5f, 3f), stops[it], -52.0),
            ))
        }
        return SurveyState(stops, zones.keys, devices = room.findDevices(stops, zones, 0))
    }

    @Test
    fun `찾은 기기의 원이 몇 퍼센트인지 쓴다`() {
        open(located(3))
        compose.onNodeWithText("흰 원 안에 있을 가능성 약 80%.", substring = true).assertExists()
        compose.onNodeWithText("95%", substring = true).assertDoesNotExist()
        shoot("survey-circle-3")
        survey = located(6)
        shoot("survey-circle-6")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun circle_tiny() {
        open(located(4), one)
        shoot("survey-circle-tiny")
    }

    @Test
    fun `교실 밖일 수 있는 기기는 구조도에 찍지 않는다`() {
        open(Samples.survey)
        compose.onNodeWithText("이름이 아주 긴 무선 이어폰 Pro 3세대").performClick()
        compose.onNode(hasContentDescription("고른 기기는", substring = true)).assertDoesNotExist()
        compose.onNodeWithText("교실 밖일 수 있음").assertExists()
        // 그린 원이 없으면 원 이야기도 하지 않는다.
        compose.onNodeWithText("흰 원 안에", substring = true).assertDoesNotExist()
        compose.onNodeWithText("교실 뒤쪽 오른쪽", substring = true).assertDoesNotExist()
        shoot("survey-outside")
    }

    @Test
    fun `잰 지점을 누르면 다시 잰다`() {
        open(Samples.survey)
        tapStop(1)
        shoot("survey-again")
        compose.onNodeWithText("여기서 다시 재기").performClick()
        assertEquals(listOf("measure 1"), calls)
    }

    @Test
    fun `재는 동안에는 멈춰 있으라고 하고 지난 시간을 보여 준다`() {
        open(Samples.surveyMeasuring, one)
        compose.onNodeWithText("4번 재는 중 멈춰 있기").assertExists()
        compose.onNodeWithText("4초").assertExists()
        tapStop(1)
        compose.onNodeWithText("재는 중").assertIsNotEnabled()
        shoot("survey-measuring")
    }

    @Test
    fun `다 재면 계산 중이라고 말한다`() {
        open(Samples.surveyMeasuring, seconds = 14)
        compose.onNodeWithText("위치를 계산하는 중입니다").assertExists()
    }

    @Test
    fun `권한이 없으면 먼저 풀게 한다`() {
        open(Samples.surveyBlocked)
        compose.onNodeWithText("여기서 재기").assertDoesNotExist()
        shoot("survey-permission")
        compose.onNodeWithText("USB 사용 허용").performClick()
        assertEquals(listOf("recheck"), calls)
    }

    @Test
    fun `보드를 꽂고 신호가 들리면 잴 수 있다`() {
        open(SurveyState(Samples.survey.stops, problem = MeterProblem.UNPLUGGED))
        compose.onNodeWithText("ESP32를 꽂아 주세요").assertExists()
        shoot("survey-unplugged")
        survey = survey!!.copy(problem = MeterProblem.NOTHING_HEARD)
        compose.onNodeWithText("들리지 않아도 기기가 없다는 뜻은 아닙니다", substring = true).assertExists()
        shoot("survey-nothing-heard")
        survey = survey!!.copy(problem = null)
        compose.onNodeWithText("여기서 재기").assertExists()
    }

    @Test
    fun `기기가 없다고 하지 않는다`() {
        open(Samples.survey.copy(devices = emptyList()))
        compose.onNodeWithText("위치를 구할 만큼 들린 기기가 없습니다").assertExists()
        shoot("survey-none")
    }

    @Test
    fun `모두 쟀으면 끝내기 전에 묻는다`() {
        open(Samples.survey.copy(measured = Samples.survey.stops.indices.toSet()))
        compose.onNodeWithText("6곳 모두 쟀습니다").assertExists()
        shoot("survey-done")
        compose.onNodeWithText("끝내기").performClick()
        shoot("survey-end-ask")
        assertTrue(calls.isEmpty())
        compose.onNodeWithText("끝내고 지우기").performClick()
        assertEquals(listOf("end"), calls)
        assertNull(survey)
    }

    @Test
    fun `실패하면 이유를 보여 주고 다시 잴 수 있다`() {
        open(Samples.survey.copy(error = "신호를 받지 못했습니다. 다시 재 주세요."))
        compose.onNodeWithText("신호를 받지 못했습니다. 다시 재 주세요.").assertExists()
        compose.onNodeWithText("여기서 재기").assertExists()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun tiny() {
        open(Samples.surveyMeasuring, one)
        shoot("tiny-survey")
    }

    @Test
    fun big() {
        RuntimeEnvironment.setFontScale(1.5f)
        open(Samples.survey, one)
        shoot("big-survey")
    }

    @Test
    fun `이벤트가 하나면 바로 붙이고 결과를 보여 준 뒤 되돌릴 수 있다`() {
        survey = Samples.survey
        openApp(one)
        compose.onNodeWithText("재기 3/6").performClick()
        shoot("survey-pin")
        compose.onNodeWithText("자리 붙이기").performClick()
        assertEquals(listOf("pin $oneId a"), calls)
        // 붙인 이벤트가 바로 열린다.
        compose.onNodeWithText("진행 중인 이벤트").assertExists()
        compose.onNodeWithText("20초 전에 직접 잰 자리").assertExists()
        shoot("event-pinned-now")
        // 굴리지 않아도 뗄 수 있다.
        compose.onNodeWithText("자리 떼기").assertIsDisplayed().performClick()
        shoot("event-unpin-ask")
        assertEquals(1, calls.size)
        compose.onAllNodesWithText("자리 떼기").onLast().performClick()
        assertEquals("unpin $oneId", calls.last())
        compose.onNodeWithText("자리 떼기").assertDoesNotExist()
        compose.onNodeWithText("자리는 아직 모릅니다").assertExists()
        // 뒤로 가면 재던 화면이다.
        compose.onNodeWithContentDescription("뒤로").performClick()
        compose.onNodeWithText("기기 위치 찾기").assertExists()
    }

    @Test
    fun `다 걸은 뒤에만 찾은 자리를 이벤트에 붙인다`() {
        survey = walking(WalkPhase.WALKING)
        openApp(one)
        compose.onNodeWithText("걸으면서 재기").performClick()
        compose.onNodeWithText("이벤트에 자리 붙이기").assertDoesNotExist()
        compose.onNodeWithText("측정 종료").performClick()
        compose.onNodeWithText("이벤트에 자리 붙이기").performClick()
        assertEquals("pin $oneId a", calls.last())
        compose.onNodeWithText("20초 전에 직접 잰 자리").assertExists()
        // 뒤로 가면 걷던 화면이다.
        compose.onNodeWithContentDescription("뒤로").performClick()
        compose.onNodeWithText("이 기기만 다시 걷기").assertExists()
    }

    @Test
    fun `이벤트가 여럿이면 고르게 한다`() {
        open(Samples.survey.copy(measured = Samples.survey.stops.indices.toSet()), Samples.busy)
        shoot("survey-done-pin")
        compose.onNodeWithText("이벤트에 자리 붙이기").performClick()
        shoot("survey-pick-event")
        assertTrue(calls.isEmpty())
        // 최근에 끝난 것도 고를 수 있다.
        compose.onNodeWithText("에 끝남", substring = true).assertExists()
        compose.onNodeWithText("A4 부근").performClick()
        val target = Samples.busy.snapshot.activeEvents.first { Samples.busy.places[it.eventId]?.label == "A4 부근" }
        assertEquals(listOf("pin ${target.eventId} a"), calls)
        compose.onNodeWithText("어느 이벤트의 자리인가요?").assertDoesNotExist()
        // 이미 붙인 이벤트는 바꾸는 것이라고 알린다.
        compose.onNodeWithText("이벤트에 자리 붙이기").performClick()
        compose.onNodeWithText("붙인 자리를 바꿉니다", substring = true).assertExists()
    }

    @Test
    fun `붙일 수 없으면 버튼이 없다`() {
        val button = "자리 붙이기"
        open(Samples.survey, one.run { copy(snapshot = snapshot.copy(activeEvents = emptyList())) })
        compose.onNodeWithText(button).assertDoesNotExist()
        monitor = one
        compose.onNodeWithText(button).assertExists()
        // 교실 밖일 수 있는 기기.
        compose.onNodeWithText("이름이 아주 긴 무선 이어폰 Pro 3세대").performClick()
        compose.onNodeWithText(button).assertDoesNotExist()
        // 자리를 구하지 못한 기기.
        survey = Samples.survey.run { copy(devices = devices.take(1).map { it.copy(place = Place("위치 모름")) }) }
        compose.onNodeWithText(button).assertDoesNotExist()
        survey = Samples.surveyMeasuring
        compose.onNodeWithText(button).assertDoesNotExist()
    }
}
