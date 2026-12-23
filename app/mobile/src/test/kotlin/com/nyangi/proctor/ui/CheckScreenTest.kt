package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.HeardDevice
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.RoomCheck
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.data.SessionInfo
import com.nyangi.proctor.data.SessionStatus
import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.SignalKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 시험 전에 교실의 신호를 기억해 두는 화면과 그리로 가는 길. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CheckScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private var check by mutableStateOf(RoomCheck())
    private var monitor by mutableStateOf<MonitorState?>(null)
    private val calls = mutableListOf<String>()
    private val actions = object : AppActions by Samples.NoActions {
        override fun openCheck() { calls += "open" }
        override fun measureCheck() { calls += "measure" }
        override fun closeCheck() { calls += "close" }
        override fun clearCheck() { calls += "clear"; check = RoomCheck() }
    }

    private val before = Samples.quiet.run { copy(mode = SourceMode.SERVER, snapshot = snapshot.copy(session = SessionInfo.NONE, recentEvents = emptyList())) }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun shoot(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("build/screens/$name.png")
    }

    private fun open(state: RoomCheck, events: MonitorState? = before, at: Long = Samples.now) {
        check = state
        monitor = events
        compose.setContent {
            NyangiTheme { Surface { CheckScreen(check, monitor, actions::openCheck, actions::measureCheck, actions::clearCheck, { calls += "back" }, clock = { at }) } }
        }
        compose.waitForIdle()
        assertEquals("열면 바로 들을 수 있는지 확인한다", "open", calls.first())
        calls.clear()
    }

    private fun openApp(events: MonitorState, state: RoomCheck = RoomCheck()) {
        check = state
        monitor = events
        compose.setContent { NyangiApp(SetupState(layout = Samples.large), monitor, actions, null, check) { Box(it) } }
    }

    /** 교실에서 들리는 것과 비슷한 수. 대부분 학교 공유기다. [named]가 false면 이름을 거의 알리지 않는다. */
    private fun crowd(named: Boolean = true): RoomCheck {
        val names = listOf(
            "예시대학교 와이파이" to 44, "예시대학교 와이파이 5G" to 38, "eduroam" to 26, "예시도서관" to 9,
            "아주 긴 이름을 붙인 예시 실습실 무선 공유기 2호" to 2, "iPhone" to 3, "AndroidAP_4821" to 1, "예시네 집" to 1,
        )
        var i = 0
        fun many(name: String?, bluetooth: Boolean, count: Int) = List(count) { HeardDevice("k${i++}", bluetooth, name.takeIf { named }, -44 - i * 7 % 46) }
        val devices = names.flatMap { (name, count) -> many(name, false, count) } +
            many("예시 이어폰 Pro", true, 1) + many("예시 시계", true, 1) + many(null, false, 9) + many(null, true, 17)
        return RoomCheck(RoomCheck.GOOD_SPOTS, Samples.now - 60_000, devices.size, devices.sortedByDescending { it.strongestDbm })
    }

    @Test
    fun `처음에는 교실 앞에서 재게 한다`() {
        open(RoomCheck())
        compose.onNodeWithText("교실 앞 먼저 재기").assertExists()
        compose.onNodeWithText("학생 휴대폰을 끄게 한 뒤에 재세요").assertExists()
        compose.onNodeWithText("시험이 시작된 뒤입니다").assertDoesNotExist()
        shoot("check-start")
        compose.onNodeWithText("여기서 재기").performClick()
        assertEquals(listOf("measure"), calls)
    }

    @Test
    fun `앞에서 재면 가운데, 뒤 순서로 안내한다`() {
        open(Samples.checkDone.copy(spots = 1))
        compose.onNodeWithText("교실 가운데 이어서 재기").assertExists()
        compose.onNodeWithContentDescription("앞 쟀음").assertExists()
        // 갈 곳이 남아 있으면 목록은 아직 보여 주지 않는다.
        compose.onNodeWithText("지금까지 신호 5개를 기억했습니다").assertExists()
        compose.onNodeWithText("예시 핫스팟").assertDoesNotExist()
        shoot("check-second")
        check = check.copy(spots = 2)
        compose.onNodeWithText("교실 뒤 마지막으로 재기").assertExists()
    }

    @Test
    fun `재는 동안에는 멈춰 있으라고 한다`() {
        open(Samples.checkMeasuring)
        compose.onNodeWithText("교실 가운데 재는 중").assertExists()
        compose.onNodeWithText("4초").assertExists()
        compose.onNodeWithText("이 자리에 가만히 서 있어 주세요", substring = true).assertExists()
        compose.onNodeWithText("재는 중").assertIsNotEnabled()
        shoot("check-measuring")
    }

    @Test
    fun `다 재면 결과와 학생 핫스팟을 끄라는 말을 보여 준다`() {
        open(Samples.checkDone)
        compose.onNodeWithText("5개 신호 기억함").assertExists()
        compose.onNodeWithText("예시 핫스팟").assertExists()
        compose.onNodeWithText("학생 것으로 보이는 이름이 있으면 끄게 하세요").assertIsDisplayed()
        shoot("check-done")
        compose.onNodeWithText("처음부터 다시").performClick()
        shoot("check-clear-ask")
        assertTrue(calls.isEmpty())
        compose.onNodeWithText("지우고 처음부터").performClick()
        assertEquals(listOf("clear"), calls)
        compose.onNodeWithText("교실 앞 먼저 재기").assertExists()
    }

    @Test
    fun `백 개가 넘어도 이름을 묶어 학생 핫스팟일 수 있는 것부터 보여 준다`() {
        open(crowd())
        compose.onNodeWithText("152개 신호 기억함").assertExists()
        for (name in listOf("iPhone", "AndroidAP_4821", "예시네 집")) compose.onNodeWithText(name).assertIsDisplayed()
        shoot("check-crowd")
    }

    @Test
    fun `이름이 거의 없어도 읽을 만하다`() {
        open(crowd(named = false))
        compose.onNodeWithText("이름을 알린 기기가 없습니다").assertIsDisplayed()
        compose.onNodeWithText("이름 없는 신호 152개").assertIsDisplayed()
        shoot("check-nameless")
    }

    @Test
    @Config(qualifiers = "w411dp-h1800dp-420dpi")
    fun crowd_whole() {
        open(crowd())
        compose.onNodeWithText("44대, ", substring = true).assertIsDisplayed()
        compose.onNodeWithText("이름 없는 신호 26개").assertIsDisplayed()
        shoot("check-crowd-whole")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun crowd_tiny() { open(crowd()); shoot("tiny-check") }

    @Test
    fun crowd_big() { RuntimeEnvironment.setFontScale(1.5f); open(crowd(), Samples.quiet); shoot("big-check") }

    @Test
    fun `앱을 다시 켜면 개수만 남고 재지 못한 것을 없다고 하지 않는다`() {
        open(Samples.checkRemembered)
        compose.onNodeWithText("134개 신호 기억함").assertExists()
        compose.onNodeWithText("이름은 저장하지 않아 개수만 남았습니다").assertExists()
        compose.onNodeWithText("Wi-Fi는 재지 못했습니다").assertExists()
        compose.onNodeWithText("신호가 없는 것이 아니라 모르는 것입니다", substring = true).assertExists()
        // 오래 지난 뒤 이어서 재면 앞의 것이 지워진다.
        compose.onNodeWithText("한 번 더 재기").assertDoesNotExist()
        shoot("check-remembered")
        // 다 쟀으면 돌아가는 것이 먼저다.
        val main = { compose.onNodeWithText("감독 화면으로").fetchSemanticsNode().boundsInRoot.left < compose.onNodeWithText("처음부터 다시").fetchSemanticsNode().boundsInRoot.left }
        assertFalse(main())
        check = check.copy(unmeasured = emptySet())
        compose.waitForIdle()
        assertTrue(main())
    }

    @Test
    fun `끝난 시험 뒤에 점검하면 시험 중이라고 하지 않는다`() {
        open(RoomCheck(), Samples.quiet.run { copy(snapshot = snapshot.copy(session = snapshot.session.copy(status = SessionStatus.FINISHED))) })
        compose.onNodeWithText("시험이 시작된 뒤입니다").assertDoesNotExist()
        compose.onNodeWithText("여기서 재기").assertExists()
    }

    @Test
    fun `방금 쟀는데 재지 못한 것이 있으면 한 번 더 재게 한다`() {
        open(Samples.checkDone.copy(unmeasured = setOf(SignalKind.WIFI_AP)))
        shoot("check-again")
        compose.onNodeWithText("시험이 시작된 뒤입니다").assertDoesNotExist()
        compose.onNodeWithText("한 번 더 재기").performClick()
        assertEquals(listOf("measure"), calls)
        monitor = Samples.quiet
        compose.onNodeWithText("시험이 시작된 뒤입니다").assertExists()
    }

    @Test
    fun `시간이 지나면 이어서 재지 않는다`() {
        val one = Samples.checkDone.copy(spots = 1)
        assertEquals(1, one.next(one.at!! + 60_000))
        // 재는 동안 시간이 넘어가도 앞의 것이 지워지므로 조금 일찍 끊는다.
        assertEquals(null, one.next(one.at!! + RoomCheck.ADD_WITHIN_MS - 10_000))
        assertEquals(0, RoomCheck().next(0))
        assertEquals(listOf("앞", "가운데", "뒤"), List(RoomCheck.GOOD_SPOTS, ::checkSpot))
        open(one, at = one.at!! + RoomCheck.ADD_WITHIN_MS)
        compose.onNodeWithText("1곳에서 점검했습니다", substring = true).assertExists()
        compose.onNodeWithText("여기서 재기").assertDoesNotExist()
        compose.onNodeWithText("감독 화면으로").performClick()
        assertEquals(listOf("back"), calls)
    }

    @Test
    fun `시험이 시작된 뒤에는 무엇을 기억하게 되는지 먼저 알린다`() {
        open(RoomCheck(), Samples.alert)
        compose.onNodeWithText("시험이 시작된 뒤입니다").assertIsDisplayed()
        compose.onNodeWithText("확인할 이벤트 1건").assertExists()
        shoot("check-started")
        check = Samples.checkDone
        compose.onNodeWithText("처음부터 다시").performClick()
        compose.onNodeWithText("지금 켜진 기기까지 원래 있던 것으로", substring = true).assertExists()
    }

    /** 재는 장비를 바꿀 때 한 곳만 고치도록 재는 화면과 같은 안내를 쓴다. */
    @Test
    fun `권한과 설정 안내는 재는 화면과 같다`() {
        open(Samples.checkBlocked)
        compose.onNodeWithText("권한 필요").assertExists()
        compose.onNodeWithText("권한 허용하기").assertExists()
        compose.onNodeWithText("여기서 재기").assertDoesNotExist()
        shoot("check-permission")
        check = Samples.checkRemembered.copy(problems = setOf(ScanProblem.WIFI_OFF))
        compose.onNodeWithText("앞서 점검한 신호 134개는 그대로 기억하고 있습니다").assertExists()
        compose.onNodeWithText("Wi-Fi가 꺼져 있습니다").assertExists()
    }

    @Test
    fun `시작 전 감독 화면에서 바로 점검하고 결과를 본다`() {
        openApp(before)
        shoot("monitor-check-before")
        compose.onNodeWithText("시험 전 점검").assertIsDisplayed().performClick()
        compose.onNodeWithText("교실 앞 먼저 재기").assertExists()
        compose.onNodeWithContentDescription("뒤로").performClick()
        assertEquals(listOf("open", "close"), calls)
        check = crowd()
        compose.onNodeWithText("${clockTime(Samples.now - 60_000)}에 점검, 신호 152개 기억함").assertIsDisplayed()
        shoot("monitor-check-done")
    }

    @Test
    fun `시험 중에는 조용히 두고 확인할 이벤트가 있으면 감춘다`() {
        openApp(Samples.allChecked)
        compose.onNodeWithText("하지 않았습니다").assertExists()
        shoot("monitor-check-running")
        monitor = Samples.alert
        compose.onNodeWithText("시험 전 점검").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun before_tiny() { openApp(before); shoot("tiny-monitor-before") }

    @Test
    fun `이름이 같은 것을 묶고 센 것부터 늘어놓는다`() {
        val heard = crowd().devices.byName()
        assertEquals(setOf("iPhone", "AndroidAP_4821", "예시네 집", "아주 긴 이름을 붙인 예시 실습실 무선 공유기 2호"), heard.few.map { it.name }.toSet())
        assertEquals(heard.few.sortedByDescending { it.strongestDbm }, heard.few)
        assertEquals(listOf(44, 38, 26, 9), heard.many.map { it.count })
        assertEquals(listOf(9, 17), listOf(heard.namelessWifi, heard.namelessBluetooth))
        assertFalse(heard.bluetooth.any { it.name == "iPhone" })
        // 모든 기기가 어느 한 곳에만 센다.
        assertEquals(152, (heard.few + heard.bluetooth + heard.many).sumOf { it.count } + heard.namelessWifi + heard.namelessBluetooth)
    }
}
