package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.data.findDevices
import com.nyangi.proctor.route.metersOf
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.ScanProblem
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
    private val calls = mutableListOf<String>()

    private val actions = object : AppActions by Samples.NoActions {
        override fun startSurvey(stops: List<GridPoint>) { calls += "start"; survey = SurveyState(stops) }
        override fun measureStop(stop: Int) { calls += "measure $stop"; survey = survey?.copy(measuring = stop, startedAt = Samples.now) }
        override fun recheckSurvey() { calls += "recheck" }
        override fun endSurvey() { calls += "end"; survey = null }
    }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun shoot(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("build/screens/$name.png")
    }

    /** 재는 화면만 띄운다. [seconds]는 재기 시작한 예시에서 지난 시간이다. */
    private fun open(state: SurveyState, waiting: Int = 0, seconds: Long = 4) {
        survey = state
        val at = (state.startedAt ?: Samples.now) + seconds * 1000
        compose.setContent {
            NyangiTheme {
                Surface {
                    survey?.let { SurveyScreen(Samples.large, it, waiting, actions::measureStop, actions::recheckSurvey, actions::endSurvey, { calls += "back" }, clock = { at }) }
                }
            }
        }
        // 지점 사이의 길은 따로 계산한다.
        compose.waitForIdle()
        Thread.sleep(300)
    }

    private fun openApp(monitor: MonitorState) =
        compose.setContent { NyangiApp(SetupState(layout = Samples.large), monitor, actions, survey) { Box(it) } }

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
        assertEquals(4, survey!!.stops.size)
        shoot("survey-start")
        compose.onNodeWithText("여기서 재기").performClick()
        assertEquals(listOf("start", "measure 0"), calls)
        compose.onNodeWithText("재는 중").assertIsNotEnabled()
        // 뒤로 가도 재던 것은 남고, 감독 화면에서 이어서 연다.
        compose.onNodeWithText("확인 전 이벤트 1건").performClick()
        compose.onNodeWithText("확인함").assertExists()
        compose.onNodeWithText("재기 0/4").performClick()
        compose.onNodeWithText("주변 기기 재기").assertExists()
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
        open(located(4), waiting = 1)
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
        open(Samples.surveyMeasuring, waiting = 1)
        compose.onNodeWithText("4번 재는 중 멈춰 있기").assertExists()
        compose.onNodeWithText("4초").assertExists()
        tapStop(1)
        compose.onNodeWithText("재는 중").assertIsNotEnabled()
        shoot("survey-measuring")
    }

    @Test
    fun `최소 시간이 지나면 왜 더 기다리는지 말한다`() {
        open(Samples.surveyMeasuring, seconds = 14)
        compose.onNodeWithText("길면 25초까지 걸립니다", substring = true).assertExists()
    }

    @Test
    fun `권한이 없으면 먼저 풀게 한다`() {
        open(Samples.surveyBlocked)
        compose.onNodeWithText("권한 허용하기").assertExists()
        compose.onNodeWithText("여기서 재기").assertDoesNotExist()
        assertTrue("설정에 다녀오면 다시 확인한다", "recheck" in calls)
        shoot("survey-permission")
    }

    @Test
    fun `꺼진 것을 알려 주고 검색 제한은 막지 않는다`() {
        open(SurveyState(Samples.survey.stops, problems = setOf(ScanProblem.BLUETOOTH_OFF, ScanProblem.LOCATION_OFF, ScanProblem.WIFI_OFF)))
        shoot("survey-off")
        calls.clear()
        compose.onNodeWithText("다시 확인").performClick()
        assertEquals(listOf("recheck"), calls)
        survey = SurveyState(Samples.survey.stops, problems = setOf(ScanProblem.WIFI_THROTTLED))
        compose.onNodeWithText("여기서 재기").assertExists()
        shoot("survey-throttled")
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
        open(Samples.surveyMeasuring, waiting = 1)
        shoot("tiny-survey")
    }

    @Test
    fun big() {
        RuntimeEnvironment.setFontScale(1.5f)
        open(Samples.survey, waiting = 1)
        shoot("big-survey")
    }
}
