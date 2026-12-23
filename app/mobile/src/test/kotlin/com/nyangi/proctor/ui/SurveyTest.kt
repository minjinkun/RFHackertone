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
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.core.WalkPhase
import com.nyangi.proctor.core.WalkState
import com.nyangi.proctor.route.WalkPath
import com.nyangi.proctor.route.walkStops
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
        override fun prepareWalk(backOpen: Boolean) { calls += "walk $backOpen"; survey = walking(WalkPhase.READY, backOpen) }
        override fun startWalk() { calls += "go"; survey = walking(WalkPhase.WALKING) }
        override fun finishWalk() { calls += "finish"; survey = walking(WalkPhase.DONE) }
    }

    private fun walking(phase: WalkPhase, backOpen: Boolean = true): SurveyState {
        val path = WalkPath(Samples.large, Samples.large.walkStops(backOpen)!!)
        val found = if (phase == WalkPhase.READY) emptyList() else Samples.survey.devices.take(1)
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
        survey = survey!!.copy(problem = MeterProblem.NO_HOTSPOT)
        compose.onNodeWithText("지금 핫스팟이 들리지 않습니다", substring = true).assertExists()
        survey = survey!!.copy(problem = null)
        compose.onNodeWithText("측정 종료").performClick()
        shoot("walk-done")
        assertEquals(listOf("walk true", "walk false", "walk true", "go", "finish"), calls)
        survey = survey!!.copy(problem = MeterProblem.UNPLUGGED, walk = survey!!.walk!!.copy(phase = WalkPhase.READY))
        compose.onNodeWithText("ESP32를 꽂아 주세요").assertExists()
        compose.onNodeWithText("측정 시작").assertDoesNotExist()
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
        assertEquals(6, survey!!.stops.size)
        shoot("survey-start")
        compose.onNodeWithText("여기서 재기").performClick()
        assertEquals(listOf("start", "measure 0"), calls)
        compose.onNodeWithText("재는 중").assertIsNotEnabled()
        // 뒤로 가도 재던 것은 남고, 감독 화면에서 이어서 연다.
        compose.onNodeWithText("확인 전 이벤트 1건").performClick()
        compose.onNodeWithText("확인함").assertExists()
        compose.onNodeWithText("재기 0/6").performClick()
        compose.onNodeWithText("핫스팟 위치 찾기").assertExists()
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
    fun `교실 밖일 수 있는 기기는 구조도에 찍지 않는다`() {
        open(Samples.survey)
        compose.onNodeWithText("이름이 아주 긴 무선 이어폰 Pro 3세대").performClick()
        compose.onNode(hasContentDescription("고른 기기는", substring = true)).assertDoesNotExist()
        compose.onNodeWithText("교실 밖일 수 있음").assertExists()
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
    fun `보드를 꽂고 핫스팟을 찾으면 잴 수 있다`() {
        open(SurveyState(Samples.survey.stops, problem = MeterProblem.UNPLUGGED))
        compose.onNodeWithText("ESP32를 꽂아 주세요").assertExists()
        shoot("survey-unplugged")
        survey = survey!!.copy(problem = MeterProblem.NO_HOTSPOT)
        compose.onNodeWithText("핫스팟을 찾는 중입니다").assertExists()
        shoot("survey-no-hotspot")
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
