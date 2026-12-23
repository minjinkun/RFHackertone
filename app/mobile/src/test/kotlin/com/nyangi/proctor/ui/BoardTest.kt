package com.nyangi.proctor.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.data.BoardCue
import com.nyangi.proctor.data.BoardPanel
import com.nyangi.proctor.data.BoardWatch
import com.nyangi.proctor.data.DistanceStore
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.Strength
import com.nyangi.proctor.data.strengthOf
import com.nyangi.proctor.data.problem
import com.nyangi.proctor.data.suggestedBoardCue
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.BoardState
import com.nyangi.proctor.scan.BoardTarget
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BoardTest {
    @get:Rule
    val compose = createComposeRule()

    private class Fake(
        override val state: BoardState,
        band: BoardBand = BoardBand.HOTSPOT,
        override val cue: BoardCue? = null,
    ) : BoardPanel {
        override val history = List(200) { if (it in 60..75) null else -72 + it / 5 }
        override val target = BoardTarget("ms1234", -35, band)
        override val strengths = mapOf(1 to Strength(-35, -38, -33), 3 to Strength(-52, -57, -49))
        override val measuring: Int? = null
        override val message: String? = null
        var aimed: BoardTarget? = null
        var measured: Int? = null
        override fun aim(target: BoardTarget) { aimed = target }
        override fun measure(meters: Int) { measured = meters }
        val calls = mutableListOf<String>()
        override fun listenTo(band: BoardBand) { calls += "$band" }
        override fun skipNearby(skip: Boolean) { calls += "skip $skip" }
        override fun askPermission() = Unit
    }

    private val near = BoardState.Hearing("ms1234", -33, 80, 6, -35, true)

    private fun show(name: String, state: BoardState, band: BoardBand = BoardBand.HOTSPOT) = Fake(state, band).also { panel ->
        compose.setContent { NyangiTheme { Surface { BoardScreen(panel, {}) } } }
        compose.onRoot().captureRoboImage("build/screens/$name.png")
    }

    @Test fun alarm() {
        show("board-alarm", near)
        compose.onNodeWithText("-33").assertExists()
        compose.onNodeWithText("가까움").assertExists()
    }

    @Test fun oldValueIsNotShownAsCurrent() {
        show("board-lost", near.copy(heardMsAgo = 1500))
        compose.onNodeWithText("신호가 끊겼습니다").assertExists()
        compose.onNodeWithText("-33").assertDoesNotExist()
    }

    @Test fun choosesTheBand() {
        val panel = show("board-hotspot", near)
        compose.onNodeWithText("지금 들리는 기기 빼기").performScrollTo().performClick()
        compose.onNodeWithText("블루투스 (BLE)").performScrollTo().performClick()
        assertEquals(listOf("skip true", "BLE"), panel.calls)
    }

    @Test fun bluetoothHasNoNameToFillIn() {
        val panel = show("board-ble", near.copy(band = BoardBand.BLE, name = "Buds", devices = 4), BoardBand.BLE)
        compose.onNodeWithText("가장 센 기기: Buds", substring = true).assertDoesNotExist()
        compose.onNodeWithText("특정 핫스팟 이름 필터 (선택)").assertDoesNotExist()
        compose.onNodeWithText("지금 들리는 기기 빼기").performScrollTo().performClick()
        assertEquals(listOf("skip true"), panel.calls)
        assertEquals(MeterProblem.WRONG_BAND, panel.state.problem())
    }

    @Test fun unplugged() {
        show("board-unplugged", BoardState.Unplugged)
        compose.onNodeWithText("--").assertExists()
    }

    @Test fun usesTheStrengthAtADistanceAsTheThreshold() {
        val panel = show("board-watching", near.copy(rssiDbm = -48, alarm = false))
        compose.onNodeWithText("경보 기준").assertIsNotEnabled()
        compose.onNodeWithText("여기부터 경보").performScrollTo().performClick()
        assertEquals(BoardTarget("ms1234", -52), panel.aimed)
        compose.onAllNodesWithText("재기")[0].performScrollTo().performClick()
        assertEquals(2, panel.measured)
        compose.onNodeWithContentDescription("감시할 핫스팟 이름").performScrollTo().performTextReplacement("다른 폰")
        compose.onNodeWithText("적용").performClick()
        assertEquals(BoardTarget("다른 폰", -35), panel.aimed)
    }

    /** 감독 화면을 보는 동안에도 알리고, 누르면 감시 화면이 열린다. 보드가 없으면 감독 화면은 그대로다. */
    @Test fun barOpensTheScreen() {
        compose.setContent { NyangiApp(SetupState(layout = Samples.small), Samples.quiet, Samples.NoActions, board = Fake(near)) { Box(it) } }
        compose.onRoot().captureRoboImage("build/screens/board-bar.png")
        compose.onNodeWithText("핫스팟이 가까이 있음").performClick()
        compose.onNodeWithText("거리별로 재기").assertExists()
    }

    @Test fun barHidesWithoutABoardExceptOnSensors() {
        compose.setContent { NyangiApp(SetupState(layout = Samples.small), Samples.quiet, Samples.NoActions, board = Fake(BoardState.Unplugged)) { Box(it) } }
        compose.onNodeWithText("신호 감시", substring = true).assertDoesNotExist()
        compose.onNodeWithText("센서").performClick()
        compose.onNodeWithText("신호 감시: 보드를 꽂아 주세요").assertExists()
    }

    @Test fun strengthIgnoresGapsAndRefusesMostlySilence() {
        assertEquals(Strength(-50, -58, -42), strengthOf(List(100) { if (it % 5 == 0) null else -(40 + it % 21) }))
        assertNull(strengthOf(List(100) { if (it < 60) null else -50 }))
    }

    @Test fun strengthsAreKeptPerHotspot() {
        val saved = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("t", Context.MODE_PRIVATE)
        DistanceStore(saved).save("a", 2, Strength(-50, -55, -45))
        assertEquals(mapOf(2 to Strength(-50, -55, -45)), DistanceStore(saved).load("a"))
        assertEquals(emptyMap<Int, Strength>(), DistanceStore(saved).load("b"))
    }

    private fun rfEvent(
        id: String,
        hint: String?,
        state: RfState = RfState.ALERT,
        status: EventStatus = EventStatus.ACTIVE,
        review: ReviewStatus = ReviewStatus.UNREVIEWED,
        band: String = "2.4GHz",
        reasons: List<String> = emptyList(),
        updatedAtSec: Long = 100L,
    ) = RfEvent(
        eventId = id,
        status = status,
        state = state,
        reviewStatus = review,
        startedAt = Instant.ofEpochSecond(50L),
        updatedAt = Instant.ofEpochSecond(updatedAtSec),
        endedAt = null,
        durationSeconds = 10.0,
        anomalyScore = 0.9,
        bandName = band,
        sensorIds = listOf("hackrf-pro-01"),
        locationHint = hint,
        reasonCodes = reasons,
        explanation = "HackRF 감지",
        evidence = emptyList(),
    )

    @Test fun hackRfEventsSuggestExpectedEsp32BandAndChannel() {
        val wifi = rfEvent("e-wifi", "2.4GHz ch6 (83%)")
        val ble = rfEvent("e-ble", "2.4GHz 광대역 FHSS", reasons = listOf("WIDEBAND_FHSS"))
        val dismissed = rfEvent("e-dis", "2.4GHz ch11 (90%)", review = ReviewStatus.DISMISSED)
        val closed = rfEvent("e-end", "2.4GHz ch1 (90%)", status = EventStatus.RESOLVED)

        val wifiCue = wifi.suggestedBoardCue()
        assertEquals(BoardBand.HOTSPOT, wifiCue?.band)
        assertEquals(6, wifiCue?.channel)

        val bleCue = ble.suggestedBoardCue()
        assertEquals(BoardBand.BLE, bleCue?.band)
        assertNull(bleCue?.channel)

        assertNull(dismissed.suggestedBoardCue())
        assertNull(closed.suggestedBoardCue())
        assertEquals("e-ble", listOf(dismissed, closed, wifi.copy(state = RfState.WATCH), ble).suggestedBoardCue()?.eventId)
    }

    @Test fun boardWatchAutoSwitchesBandOnNewCueWithoutFightingManualOverride() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("board", Context.MODE_PRIVATE).edit().clear().commit()
        val watch = BoardWatch(ctx)
        assertEquals(BoardBand.HOTSPOT, watch.target.band)
        assertEquals("", watch.target.ssid)
        assertEquals(0, watch.target.cueChannel)

        val wifiCue = BoardCue("e-wifi", BoardBand.HOTSPOT, 6, "HackRF 제안: 2.4GHz 6번 채널")
        watch.followCue(wifiCue)
        assertEquals(BoardBand.HOTSPOT, watch.target.band)
        assertEquals("", watch.target.ssid)
        assertEquals(6, watch.target.cueChannel)

        val bleCue = BoardCue("e-ble", BoardBand.BLE, null, "HackRF 제안: 블루투스(BLE) 대역")
        watch.followCue(bleCue)
        assertEquals(BoardBand.BLE, watch.target.band)
        assertEquals(0, watch.target.cueChannel)
        assertEquals(bleCue, watch.cue)

        // 감독관이 수동으로 핫스팟으로 되돌리면 같은 이벤트로 다시 덮어쓰지 않는다.
        watch.listenTo(BoardBand.HOTSPOT)
        watch.followCue(bleCue)
        assertEquals(BoardBand.HOTSPOT, watch.target.band)

        // 새 이벤트가 오면 다시 자동 전환한다.
        val bleCue2 = BoardCue("e-ble-2", BoardBand.BLE, null, "HackRF 제안: 블루투스(BLE) 대역")
        watch.followCue(bleCue2)
        assertEquals(BoardBand.BLE, watch.target.band)

        // 이벤트 종료 시 제안을 비우고 채널 집중을 해제한다.
        watch.followCue(wifiCue.copy(eventId = "e-wifi-2"))
        assertEquals(6, watch.target.cueChannel)
        watch.followCue(null)
        assertNull(watch.cue)
        assertEquals(0, watch.target.cueChannel)
    }

    @Test fun boardScreenShowsHackRfCueNoticeAndQuickSwitchButton() {
        val cue = BoardCue("e-ble", BoardBand.BLE, null, "HackRF 제안: 블루투스(BLE) 대역")
        val panel = Fake(near, band = BoardBand.HOTSPOT, cue = cue)
        compose.setContent { NyangiTheme { Surface { BoardScreen(panel, {}) } } }
        compose.onNodeWithText("HackRF 제안: 블루투스(BLE) 대역").assertExists()
        compose.onNodeWithText("맞추기").performScrollTo().performClick()
        assertEquals(listOf("BLE"), panel.calls)
    }
}
