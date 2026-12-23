package com.nyangi.proctor.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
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
import com.nyangi.proctor.data.isSchoolWifi
import com.nyangi.proctor.data.readings
import com.nyangi.proctor.data.withoutSchool
import com.nyangi.proctor.data.suggestedBoardCue
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.BoardSighting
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
        override val target = BoardTarget(-35, band)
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

    private val near = BoardState.Hearing(-33, 80, 6, -35, true, name = "예시 핫스팟", devices = 7)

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
        show("board-lost", near.copy(heardMsAgo = 2500))
        compose.onNodeWithText("신호가 끊겼습니다").assertExists()
        compose.onNodeWithText("-33").assertDoesNotExist()
    }

    @Test fun choosesTheBand() {
        val panel = show("board-hotspot", near)
        compose.onNodeWithText("기준보다 셉니다", substring = true).assertExists()
        compose.onNodeWithText("블루투스 (BLE)").performScrollTo().performClick()
        assertEquals(listOf("BLE"), panel.calls)
    }

    @Test fun devicesCanBeLeftOut() {
        val panel = show("board-ble", near.copy(band = BoardBand.BLE, name = "Buds", devices = 4), BoardBand.BLE)
        compose.onNodeWithText("가장 센 기기: Buds", substring = true).assertDoesNotExist()
        compose.onNodeWithText("지금 들리는 기기 빼기").performScrollTo().performClick()
        assertEquals(listOf("skip true"), panel.calls)
        assertNull("블루투스도 위치를 잰다", panel.state.problem())
    }

    @Test fun unplugged() {
        show("board-unplugged", BoardState.Unplugged)
        compose.onNodeWithText("--").assertExists()
    }

    @Test fun usesTheStrengthAtADistanceAsTheThreshold() {
        val panel = show("board-watching", near.copy(rssiDbm = -48, alarm = false))
        compose.onNodeWithText("경보 기준").assertIsNotEnabled()
        compose.onNodeWithText("여기부터 경보").performScrollTo().performClick()
        assertEquals(BoardTarget(-52), panel.aimed)
        compose.onAllNodesWithText("재기")[0].performScrollTo().performClick()
        assertEquals(2, panel.measured)
        compose.onNodeWithText("가장 센 기기: 예시 핫스팟, 들리는 기기 7대").assertExists()
        compose.onNodeWithText("이름", substring = true).assertDoesNotExist()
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

    @Test fun schoolWifiIsLeftOutByName() {
        for (name in listOf("eduroam", "sejong", "sejong-guest", "sejong-help", "[LG_CeilingCassette A/C]005d")) assertEquals(name, true, isSchoolWifi(name))
        for (name in listOf("ms1234", "sejong 학생 폰", "iPhone", "305", "AndroidHotspot1234")) assertEquals(name, false, isSchoolWifi(name))
        val heard = listOf("a", "b", "c").map { BoardSighting(it, BoardBand.HOTSPOT, -50, 0) } + BoardSighting("a", BoardBand.BLE, -50, 0)
        val left = heard.withoutSchool(mapOf("a" to "eduroam", "b" to "ms1234")::get)
        assertEquals(listOf("b", "c", "a"), left.map { it.id })
    }

    @Test fun everyDeviceGetsItsOwnReading() {
        val heard = listOf("a" to -50, "b" to -71, "a" to -40, "a" to -44).map { (id, rssi) -> BoardSighting(id, BoardBand.HOTSPOT, rssi, 0) }
        val (a, b) = readings(heard, mapOf("a" to "폰")::get) { "k-${it.id}" }
        assertEquals(listOf("k-a", "폰", -44.0, -40, 3), listOf(a.deviceKey, a.name, a.medianRssiDbm, a.maxRssiDbm, a.sampleCount))
        assertEquals(listOf("k-b", null, -71.0, 1), listOf(b.deviceKey, b.name, b.medianRssiDbm, b.sampleCount))
    }

    @Test fun strengthsAreKeptPerBand() {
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

        val bleCue = BoardCue("e-ble", BoardBand.BLE, null, "HackRF 제안: 블루투스(BLE) 대역")
        watch.followCue(bleCue)
        assertEquals(BoardBand.BLE, watch.target.band)
        assertEquals(bleCue, watch.cue)

        // 감독관이 수동으로 핫스팟으로 되돌리면 같은 이벤트로 다시 덮어쓰지 않는다.
        watch.listenTo(BoardBand.HOTSPOT)
        watch.followCue(bleCue)
        assertEquals(BoardBand.HOTSPOT, watch.target.band)

        // 새 이벤트가 오면 다시 자동 전환한다.
        val bleCue2 = BoardCue("e-ble-2", BoardBand.BLE, null, "HackRF 제안: 블루투스(BLE) 대역")
        watch.followCue(bleCue2)
        assertEquals(BoardBand.BLE, watch.target.band)

        // 위치를 재는 동안에는 미뤘다가 끝나면 바꾼다.
        watch.hold(true)
        watch.followCue(BoardCue("e-wifi", BoardBand.HOTSPOT, 6, "HackRF 제안: 2.4GHz 6번 채널"))
        assertEquals(BoardBand.BLE, watch.target.band)
        watch.hold(false)
        assertEquals(BoardBand.HOTSPOT, watch.target.band)

        // 이벤트 종료 시 제안을 비운다.
        watch.followCue(null)
        assertNull(watch.cue)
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
