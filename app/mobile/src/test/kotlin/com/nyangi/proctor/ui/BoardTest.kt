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
import com.nyangi.proctor.core.Arrival
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.data.BoardCue
import com.nyangi.proctor.data.BoardPanel
import com.nyangi.proctor.data.BoardWatch
import com.nyangi.proctor.data.DistanceStore
import com.nyangi.proctor.data.NearDevice
import com.nyangi.proctor.data.NearDevices
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.Strength
import com.nyangi.proctor.data.isSchoolWifi
import com.nyangi.proctor.data.problem
import com.nyangi.proctor.data.sharedNames
import com.nyangi.proctor.data.strengthOf
import com.nyangi.proctor.data.suggestedBoardCue
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.BoardSighting
import com.nyangi.proctor.scan.BoardState
import com.nyangi.proctor.scan.BoardTarget
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val ID = "000000000001"

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BoardTest {
    @get:Rule
    val compose = createComposeRule()

    private class Fake(
        override val state: BoardState,
        band: BoardBand = BoardBand.HOTSPOT,
        focus: String? = null,
        override val busy: Boolean = false,
        override val cue: BoardCue? = null,
    ) : BoardPanel {
        override val history = List(200) { if (it in 60..75) null else -72 + it / 5 }
        override val target = BoardTarget(-35, band, focus)
        override val focusName = "예시 핫스팟".takeIf { focus != null }
        override val near = listOf(
            NearDevice(ID, "예시 핫스팟", -58, 6, Arrival.NEW),
            NearDevice("000000000002", "예시대학교 와이파이", -44, 1, Arrival.BEFORE),
            NearDevice("000000000003", null, -79, 11, Arrival.UNKNOWN),
        ).map { if (band == BoardBand.BLE) it.copy(channel = null) else it }
        override val strengths = if (focus == null) emptyMap() else mapOf(1 to Strength(-35, -38, -33), 3 to Strength(-52, -57, -49))
        override val measuring: Int? = null
        override val message: String? = null
        val calls = mutableListOf<String>()
        override fun alertFrom(dbm: Int) { calls += "alert $dbm" }
        override fun measure(meters: Int) { calls += "measure $meters" }
        override fun listenTo(band: BoardBand) { calls += "$band" }
        override fun follow(id: String?) { calls += "follow $id" }
        override fun skipNearby(skip: Boolean) { calls += "skip $skip" }
        override fun askPermission() = Unit
    }

    private val near = BoardState.Hearing(-33, 80, 6, -35, true, name = "예시 핫스팟", devices = 99)

    private fun show(name: String, state: BoardState, band: BoardBand = BoardBand.HOTSPOT, focus: String? = null, busy: Boolean = false) = Fake(state, band, focus, busy).also { panel ->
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

    @Test @Config(qualifiers = "w411dp-h1500dp-420dpi")
    fun picksOneToFollow() {
        val panel = show("board-hotspots", near.copy(rssiDbm = -48, alarm = false))
        compose.onNodeWithText("가장 센 기기: 예시 핫스팟, 들리는 기기 99대").assertExists()
        // 하나를 추적할 때만 뜻이 있다.
        compose.onNodeWithText("거리별로 재기").assertDoesNotExist()
        compose.onNodeWithText("점검 뒤 새로 나타남, 6번 채널, -58 dBm").assertExists()
        compose.onNodeWithText("이름 없는 Wi-Fi 기기").assertExists()
        compose.onNodeWithText("예시 핫스팟").performClick()
        compose.onNodeWithText("블루투스 (BLE)").performClick()
        compose.onNodeWithText("지금 들리는 것 등록").performClick()
        assertEquals(listOf("follow $ID", "BLE", "skip true"), panel.calls)
    }

    @Test @Config(qualifiers = "w411dp-h1500dp-420dpi")
    fun followsOneAndMeasuresByDistance() {
        val panel = show("board-following", near.copy(rssiDbm = -48, alarm = false, id = ID, devices = null), focus = ID)
        compose.onNodeWithText("하나만 추적하는 중").assertExists()
        compose.onNodeWithText("경보 기준").assertIsNotEnabled()
        compose.onNodeWithText("여기부터 경보").performClick()
        compose.onAllNodesWithText("재기")[0].performClick()
        compose.onNodeWithText("모두 듣기").performClick()
        assertEquals(listOf("alert -52", "measure 2", "follow null"), panel.calls)
    }

    @Test fun cannotChangeWhileLocating() {
        val panel = show("board-busy", near, focus = ID, busy = true)
        compose.onNodeWithText("블루투스 (BLE)").performScrollTo().performClick()
        compose.onNodeWithText("모두 듣기").performScrollTo().assertIsNotEnabled()
        assertEquals(emptyList<String>(), panel.calls)
    }

    @Test @Config(qualifiers = "w411dp-h1500dp-420dpi")
    fun bluetooth() {
        show("board-ble", near.copy(rssiDbm = -61, alarm = false, band = BoardBand.BLE, name = null, devices = 296), BoardBand.BLE)
        // 블루투스는 늘 "모름"이라 줄마다 되풀이하지 않는다.
        compose.onNodeWithText("점검", substring = true).assertDoesNotExist()
        compose.onNodeWithText("이름 없는 블루투스 기기").assertExists()
    }

    @Test fun unplugged() {
        show("board-unplugged", BoardState.Unplugged)
        compose.onNodeWithText("--").assertExists()
    }

    @Test fun oldFirmwareIsNotPassedOffAsHearingEverything() {
        show("board-outdated", BoardState.Outdated)
        compose.onNodeWithText("보드의 펌웨어가 예전 것입니다").assertExists()
    }

    @Test fun tellsWhatKeepsTheBoardFromMeasuring() {
        val hotspots = BoardTarget(-35)
        val ble = BoardTarget(-45, BoardBand.BLE)
        assertNull(near.copy(band = BoardBand.BLE).problem(ble))
        assertEquals(MeterProblem.OUTDATED, BoardState.Outdated.problem(hotspots))
        assertEquals(MeterProblem.NOTHING_HEARD, BoardState.Searching().problem(hotspots))
        assertEquals(MeterProblem.FOCUS_LOST, BoardState.Searching().problem(hotspots.copy(focus = ID)))
        // 대역을 바꾸면 보드가 다시 켜지느라 잠깐 빠진다. 꽂아 달라고 하지 않고, 옛 대역의 값으로 재지도 않는다.
        assertEquals(MeterProblem.SWITCHING, near.problem(ble))
        assertEquals(MeterProblem.SWITCHING, BoardState.Searching().problem(ble))
        assertEquals(MeterProblem.SWITCHING, BoardState.Unplugged.problem(ble, switching = true))
        assertEquals(MeterProblem.SWITCHING, BoardState.Silent.problem(ble, switching = true))
        assertEquals(MeterProblem.PERMISSION, BoardState.NeedsPermission.problem(ble, switching = true))
        assertEquals(MeterProblem.UNPLUGGED, BoardState.Unplugged.problem(ble))
    }

    @Test fun saysItIsSwitchingInsteadOfUnplugged() {
        val panel = object : BoardPanel by Fake(BoardState.Unplugged, BoardBand.BLE) { override val switching = true }
        compose.setContent { NyangiTheme { Surface { BoardScreen(panel, {}) } } }
        compose.onRoot().captureRoboImage("build/screens/board-switching.png")
        compose.onNodeWithText("대역을 바꾸는 중").assertExists()
        compose.onNodeWithText("보드를 꽂아 주세요").assertDoesNotExist()
    }

    /** 감독 화면을 보는 동안에도 알리고, 누르면 감시 화면이 열린다. 보드가 없으면 감독 화면은 그대로다. */
    @Test fun barOpensTheScreen() {
        compose.setContent { NyangiApp(SetupState(layout = Samples.small), Samples.quiet, Samples.NoActions, board = Fake(near)) { Box(it) } }
        compose.onRoot().captureRoboImage("build/screens/board-bar.png")
        compose.onNodeWithText("2.4GHz 신호가 가까이 있음").performClick()
        compose.onNodeWithText("하나만 추적하기").assertExists()
    }

    @Test fun barHidesWithoutABoardExceptOnSensors() {
        compose.setContent { NyangiApp(SetupState(layout = Samples.small), Samples.quiet, Samples.NoActions, board = Fake(BoardState.Unplugged)) { Box(it) } }
        compose.onNodeWithText("신호 감시", substring = true).assertDoesNotExist()
        compose.onNodeWithText("센서").performClick()
        compose.onNodeWithText("신호 감시: 보드를 꽂아 주세요").assertExists()
    }

    @Test fun showsOnlyAFewWithTheNewOnesFirst() {
        val near = NearDevices()
        fun heard(id: Int, dbm: Int, at: Long) = BoardSighting("%012x".format(id), BoardBand.HOTSPOT, dbm, 6, at)
        near.add(List(100) { heard(it, -40 - it / 2, 1_000) } + heard(200, -74, 1_000) + heard(200, -20, 1_100) + heard(200, -72, 1_200))
        val fresh = "%012x".format(200)
        val shown = near.strongest(2_000, { null }) { id, _ -> if (id == fresh) Arrival.NEW else Arrival.BEFORE }
        assertEquals("한 번 튄 값은 쓰지 않는다", fresh to -72, shown.first().run { id to rssiDbm })
        assertEquals(listOf(-40, -40, -41, -41, -42), shown.drop(1).map { it.rssiDbm })
        assertTrue(near.strongest(20_000, { null }) { _, _ -> null }.isEmpty())
        assertTrue("지금 안 들려도 이 보드로 들은 적은 있다", near.hasHeard(setOf(fresh, "없음")))
        near.clear()
        assertFalse(near.hasHeard(setOf(fresh)))
    }

    @Test fun registersOnlyNamesThatManyAccessPointsShare() {
        val names = mapOf("a" to "예시대학교", "b" to "예시대학교", "c" to "iPhone", "d" to "", "e" to "")
        assertEquals("흔한 이름 하나로 학생 핫스팟까지 빼지 않는다", setOf("예시대학교"), sharedNames(names.keys + "f", names::get))
        val near = NearDevices()
        near.add(listOf(BoardSighting("a", BoardBand.HOTSPOT, -50, 6, 1_000), BoardSighting("c", BoardBand.HOTSPOT, -50, 6, 9_000)))
        assertEquals("보드가 등록하는 10초와 같다", setOf("c"), near.ids(12_000))
        assertEquals(listOf("c"), near.strongest(9_500, names::get, { names[it] == "예시대학교" }) { _, _ -> null }.map { it.id })
    }

    @Test @Config(qualifiers = "w411dp-h1500dp-420dpi")
    fun tellsHowManyAreRegistered() {
        val panel = object : BoardPanel by Fake(near.copy(rssiDbm = -48, alarm = false)) { override val registered = 87 }
        compose.setContent { NyangiTheme { Surface { BoardScreen(panel, {}) } } }
        compose.onRoot().captureRoboImage("build/screens/board-registered.png")
        compose.onNodeWithText("등록해서 뺀 기기 87대").assertExists()
        compose.onNodeWithText("더 등록하기").assertExists()
    }

    @Test fun onlyRegisteredDevicesAroundDoesNotStopTheMeasuring() {
        assertNull(BoardState.Searching(leftOut = 3).problem(BoardTarget(-35)))
        show("board-registered-only", BoardState.Searching(leftOut = 3))
        compose.onNodeWithText("등록한 것 말고는 아직 없습니다").assertExists()
    }

    @Test fun strengthIgnoresGapsAndRefusesMostlySilence() {
        assertEquals(Strength(-50, -58, -42), strengthOf(List(100) { if (it % 5 == 0) null else -(40 + it % 21) }))
        assertNull(strengthOf(List(100) { if (it < 60) null else -50 }))
    }

    @Test fun strengthsAreKeptPerDevice() {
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

        // HackRF가 지목한 채널에 머문다.
        val wifiCue = BoardCue("e-ch6", BoardBand.HOTSPOT, 6, "HackRF 제안: 2.4GHz 6번 채널")
        watch.followCue(wifiCue)
        assertEquals(6, watch.target.cueChannel)
        // 하나만 추적하면 그 기기가 다른 채널일 수 있다.
        watch.follow(ID)
        assertEquals(0, watch.target.cueChannel)
        watch.follow(null)
        assertEquals(6, watch.target.cueChannel)
        // 위치를 재는 동안에는 모든 채널을 듣고, 끝나면 돌아온다.
        watch.hold(true)
        assertEquals(0, watch.target.cueChannel)
        watch.hold(false)
        assertEquals(6, watch.target.cueChannel)
        watch.followCue(null)
        assertEquals("이벤트가 끝나면 푼다", 0, watch.target.cueChannel)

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
        assertEquals(BoardBand.HOTSPOT to 6, watch.target.run { band to cueChannel })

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

    @Test fun schoolWifiFilterExcludesKnownCampusNetworksOnly() {
        for (name in listOf("sejong", "SEJONG", "sejong-guest", "eduroam", "sejong-help", "sejongcopy", "[LG_Aircon]", "Samsung AirPurifier 1")) {
            assertTrue("should exclude $name", isSchoolWifi(name))
        }
        for (name in listOf("iPhone", "Galaxy S25", "my-sejong-hotspot", "test1234", "")) {
            assertFalse("should keep $name", isSchoolWifi(name))
        }
    }
}
