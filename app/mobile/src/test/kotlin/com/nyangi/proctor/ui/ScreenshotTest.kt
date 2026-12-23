package com.nyangi.proctor.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import com.github.takahirom.roborazzi.captureRoboImage
import com.nyangi.proctor.R
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.data.Evidence
import com.nyangi.proctor.data.ModelStatus
import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.SessionInfo
import com.nyangi.proctor.data.SessionStatus
import com.nyangi.proctor.data.SystemStatus
import com.nyangi.proctor.data.knownRooms
import com.nyangi.proctor.place.resolvePlaces
import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 휴대폰 없이 화면을 그려 mobile/build/screens에 PNG로 저장한다. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    /** 앱을 띄우고 [taps]의 글자를 차례로 누른 뒤 찍는다. */
    private fun shoot(name: String, monitor: MonitorState?, layout: ClassroomLayout? = Samples.small, vararg taps: String) =
        shoot(name, monitor, SetupState(layout = layout), *taps)

    private fun shoot(name: String, monitor: MonitorState?, setup: SetupState, vararg taps: String) {
        compose.setContent {
            NyangiApp(setup, monitor, Samples.NoActions) { Box(it.background(Color(0xFF6B7A80))) }
        }
        for (tap in taps) {
            compose.onNodeWithText(tap).performClick()
            // 잴 곳은 화면과 따로 계산하므로 다 고를 때까지 기다린다.
            if (tap == "측정 경로") compose.waitUntil(20_000) { compose.onAllNodesWithText("번호 순서로", substring = true).fetchSemanticsNodes().isNotEmpty() }
        }
        compose.onRoot().captureRoboImage("build/screens/$name.png")
    }

    /** 켜기만 한 서버는 센서와 모델이 없을 뿐 멈춘 것이 아니다. */
    @Test
    fun empty_server() {
        val now = Samples.quiet.snapshot
        val empty = now.copy(
            system = now.system.copy(status = SystemStatus.OFFLINE),
            session = SessionInfo.NONE,
            model = now.model.copy(status = ModelStatus.OFFLINE),
            summary = now.summary.copy(onlineSensorCount = 0, totalSensorCount = 0),
            sensors = emptyList(),
        )
        var shown by mutableStateOf(Samples.quiet.copy(mode = SourceMode.SERVER, snapshot = empty))
        compose.setContent { NyangiApp(SetupState(layout = Samples.small), shown, Samples.NoActions) { Box(it) } }
        compose.onNodeWithText("서버 연결됨, 센서 없음, 모델 꺼짐").assertExists()
        compose.onRoot().captureRoboImage("build/screens/empty-server.png")
        // 시험 중에 센서와 모델이 다 꺼지면 그대로 알린다.
        shown = shown.copy(snapshot = empty.copy(session = now.session))
        compose.onNodeWithText("서버 멈춤, 센서 없음, 모델 꺼짐").assertExists()
        // 연결이 끊긴 것이 먼저다.
        shown = shown.copy(connection = Connection.LOST, snapshot = empty)
        compose.onNodeWithText("서버 끊김, 센서 없음, 모델 꺼짐").assertExists()
    }

    /** 경고가 뜨거나 목록이 늘어도 감독관이 익힌 자리는 옮겨 가지 않는다. */
    private fun mapStays(layout: ClassroomLayout) {
        val zone = Samples.zoneOnly
        val states = mapOf(
            "평소" to Samples.allChecked, "놓친 이벤트" to Samples.missed, "경고" to Samples.alert, "구역만" to zone, "여러 건" to Samples.busy,
            "놓친 위치" to Samples.trackingLost, "붙인 자리" to pinnedLead, "시작 전" to Samples.quiet.run { copy(mode = SourceMode.SERVER, snapshot = snapshot.copy(session = SessionInfo.NONE)) },
            "모두 확인함" to Samples.busy.run { copy(snapshot = snapshot.copy(activeEvents = snapshot.activeEvents.map { it.copy(reviewStatus = ReviewStatus.ACKNOWLEDGED) })) },
            "1분 넘음" to Samples.alert.run { copy(snapshot = snapshot.copy(activeEvents = snapshot.activeEvents.map { it.copy(durationSeconds = 95.0) })) },
        )
        var shown by mutableStateOf(Samples.allChecked)
        compose.setContent { NyangiApp(SetupState(layout = layout), shown, Samples.NoActions) { Box(it) } }
        val places = states.mapValues { (_, state) ->
            shown = state
            compose.waitForIdle()
            compose.onNode(hasContentDescription("책상 구조도", substring = true)).fetchSemanticsNode().boundsInRoot
        }
        println("구조도의 자리: $places")
        assertEquals(places.toString(), 1, places.values.toSet().size)
        // 가장 많은 것이 나와도 누를 것이 밀려나지 않는다.
        shown = Samples.busy
        compose.onNodeWithText("자세히").assertIsDisplayed()
        assertTrue(compose.onNodeWithText("자세히").fetchSemanticsNode().boundsInRoot.height >= 48)
    }

    @Test fun map_stays_large() = mapStays(Samples.large)
    @Test fun map_stays_small() = mapStays(Samples.small)
    @Test fun map_stays_b107() = mapStays(knownRooms[1].layout)
    @Test @Config(qualifiers = "w360dp-h640dp-320dpi") fun map_stays_tiny() = mapStays(Samples.large)
    @Test @Config(qualifiers = "w360dp-h780dp-480dpi") fun map_stays_narrow() = mapStays(Samples.large)
    @Test fun map_stays_big_text() { RuntimeEnvironment.setFontScale(1.5f); mapStays(Samples.large) }

    /** 감지하고 있지 않은데 "평소"라고 하면 이상이 없는 것으로 읽힌다. */
    @Test
    fun not_watching() {
        val now = Samples.quiet.snapshot
        val cases = mapOf(
            "시작 전" to now.copy(session = SessionInfo.NONE),
            "종료" to now.copy(session = now.session.copy(status = SessionStatus.FINISHED)),
            "준비 중" to now.copy(model = now.model.copy(status = ModelStatus.WARMING)),
            "멈춤" to now.copy(model = now.model.copy(status = ModelStatus.OFFLINE)),
        )
        var shown by mutableStateOf(Samples.quiet)
        compose.setContent { NyangiApp(SetupState(layout = Samples.small), shown, Samples.NoActions) { Box(it) } }
        for ((i, case) in cases.entries.withIndex()) {
            shown = Samples.quiet.copy(snapshot = case.value)
            compose.onNodeWithText(case.key).assertExists()
            compose.onNodeWithText("평소").assertDoesNotExist()
            compose.onRoot().captureRoboImage("build/screens/not-watching-$i.png")
        }
    }

    private val empty = Samples.quiet.run {
        copy(
            snapshot = snapshot.copy(
                sensors = emptyList(),
                recentEvents = emptyList(),
                scoreHistory = emptyList(),
                session = snapshot.session.copy(displayName = ""),
            ),
            mode = SourceMode.SERVER,
            connection = Connection.LOST,
            lastReceivedAt = null,
            error = "서버에 연결할 수 없습니다. 주소와 와이파이를 확인해 주세요.",
        )
    }

    /** 팀 서버가 실제로 보내는 모양. 센서마다 이벤트가 따로 있고 근거와 센서 위치가 없다. */
    private val real = Samples.alert.run {
        val event = snapshot.activeEvents.single()
        val events = listOf("sensor-01" to "wifi-2g", "sensor-02" to "wifi-2g", "sensor-01" to "ble").mapIndexed { i, (sensor, band) ->
            event.copy(
                eventId = "real-$i",
                sensorIds = listOf(sensor),
                bandName = band,
                evidence = emptyList(),
                locationHint = null,
                explanation = "$band 대역에서 평소와 다른 신호가 관측됨 (주요 특징: 평균 세기 증가, 짧은 간격으로 반복, 점유 시간 증가)",
            )
        }
        copy(
            snapshot = snapshot.copy(
                activeEvents = events,
                sensors = snapshot.sensors.map { it.copy(displayName = it.sensorId, location = null) },
            ),
            places = events.associate { it.eventId to places.values.single() },
            mode = SourceMode.SERVER,
        )
    }

    /** 위치 팀 결과가 붙기 전에 모델 팀 코드가 보내는 모양. 대역마다 이벤트 하나이고 자리를 모른다. */
    private val unknown = Samples.alert.run {
        val ids = snapshot.sensors.map { it.sensorId }
        fun event(id: String, band: String, state: RfState, seconds: Double, ids: List<String>) = snapshot.activeEvents.single().copy(
            eventId = id,
            state = state,
            bandName = band,
            sensorIds = ids,
            durationSeconds = seconds,
            locationHint = null,
            reasonCodes = listOf("PERSISTENT_SIGNAL", "MULTI_SENSOR_CORROBORATION"),
            explanation = "센서 ${ids.size}개에서 $band 대역의 이상징후를 관찰 중입니다.",
            evidence = listOf(
                Evidence("경고 단계 센서 수", JsonPrimitive(ids.size), null, "count"),
                Evidence("sensor-01 대역 점유율", JsonPrimitive(0.3137), JsonPrimitive(0.0412), "ratio"),
                Evidence("sensor-02 평균 신호 세기", JsonPrimitive(-45.237), JsonPrimitive(-78.91), "dBm"),
                Evidence("sensor-03 평균 송신 시간", JsonPrimitive(18.42), JsonPrimitive(2.4), "ms"),
            ).take(ids.size + 1),
        )
        val events = listOf(
            event("6f1c2d3e-8a7b-5c4d-9e0f-1a2b3c4d5e6f", "wifi-2g", RfState.ALERT, 9.0, ids),
            event("0b9a8c7d-6e5f-5a4b-8c3d-2e1f0a9b8c7d", "ble", RfState.WATCH, 4.0, ids.take(1)),
        )
        copy(
            snapshot = snapshot.copy(
                activeEvents = events,
                recentEvents = snapshot.recentEvents.map { it.copy(locationHint = null) },
                sensors = snapshot.sensors.map { it.copy(displayName = it.sensorId, location = null) },
            ),
            places = (events + snapshot.recentEvents).associate { it.eventId to Place("위치 모름") },
            mode = SourceMode.SERVER,
        )
    }

    private val unknownOne = unknown.run { copy(snapshot = snapshot.copy(activeEvents = snapshot.activeEvents.drop(1).map { it.copy(bandName = "wifi-2g") })) }

    /** 고정한 HackRF의 실측(corner-active-01)을 팀 서버로 재생했을 때 온 이벤트. 위치 칸에 채널이 있다. */
    private val hackrf = Samples.alert.run {
        val event = snapshot.activeEvents.single().copy(
            eventId = "hackrf-0",
            bandName = "2.4GHz",
            sensorIds = listOf("hackrf-pro-01"),
            durationSeconds = 50.0,
            locationHint = "2.4GHz ch6 (100%)",
            explanation = "2.4GHz ch6 (확률 100%) 지속 이상 활동 감지 — E 휴대 채널 락온(CH 6) 및 근방 확인 권장",
            evidence = listOf(
                Evidence("유력 채널(ch6) 추론 확률", JsonPrimitive(0.998), JsonPrimitive(0.077), "ratio"),
                Evidence("HackRF 다변량 이상 점수", JsonPrimitive(20.82), JsonPrimitive(2.74), "score"),
                Evidence("ch6 95백분위 전력(p95)", JsonPrimitive(-45.97), JsonPrimitive(-53.55), "dB"),
                Evidence("ch6 +6dB 점유율", JsonPrimitive(0.139), JsonPrimitive(0.0845), "ratio"),
            ),
        )
        val sensor = snapshot.sensors.first().copy(sensorId = "hackrf-pro-01", displayName = "hackrf-pro-01", location = null)
        val now = snapshot.copy(activeEvents = listOf(event), sensors = listOf(sensor))
        copy(snapshot = now, places = resolvePlaces(knownRooms[1].layout, now, emptyMap(), 0), mode = SourceMode.SERVER)
    }

    /** B107에는 H6이 있다. 채널을 좌석으로 읽으면 엉뚱한 자리로 보내게 된다. */
    @Test
    fun hackrf_channel() {
        shoot("monitor-hackrf", hackrf, knownRooms[1].layout)
        compose.onNodeWithText("경고, 2.4GHz 6번 채널 추정", substring = true).assertExists()
        compose.onNodeWithText("H6 부근", substring = true).assertDoesNotExist()
        compose.onNodeWithText("자세히").performClick()
        compose.onNodeWithText("2.4GHz 6번 채널 추정").assertExists()
        compose.onNodeWithText("20.8").assertExists()
        compose.onRoot().captureRoboImage("build/screens/event-hackrf.png")
    }

    /** 끊긴 뒤에는 센서 시각도 마지막 수신보다 늦을 수 없다. */
    private val cut = Samples.disconnected.run {
        val gap = (now - lastReceivedAt!!) / 1000
        copy(
            snapshot = snapshot.copy(
                sensors = snapshot.sensors.map { it.copy(lastSeenAt = it.lastSeenAt?.minusSeconds(gap)) },
                scoreHistory = snapshot.scoreHistory.map { it.copy(timestamp = it.timestamp.minusSeconds(gap)) },
            ),
        )
    }

    @Test fun small_quiet() = shoot("monitor-12-quiet", Samples.quiet)
    @Test fun small_alert() = shoot("monitor-12-alert", Samples.alert)
    @Test fun small_zoneOnly() = shoot("monitor-12-zoneOnly", Samples.zoneOnly)
    @Test fun small_trackingLost() = shoot("monitor-12-trackingLost", Samples.trackingLost)
    @Test fun small_busy() = shoot("monitor-12-busy", Samples.busy)
    @Test fun small_disconnected() = shoot("monitor-12-disconnected", Samples.disconnected)

    @Test fun large_quiet() = shoot("monitor-48-quiet", Samples.quiet, Samples.large)
    @Test fun large_alert() = shoot("monitor-48-alert", Samples.alert, Samples.large)
    @Test fun large_zoneOnly() = shoot("monitor-48-zoneOnly", Samples.zoneOnly, Samples.large)
    @Test fun large_trackingLost() = shoot("monitor-48-trackingLost", Samples.trackingLost, Samples.large)
    @Test fun large_busy() = shoot("monitor-48-busy", Samples.busy, Samples.large)
    @Test fun large_disconnected() = shoot("monitor-48-disconnected", Samples.disconnected, Samples.large)

    @Test fun real_together() = shoot("monitor-real", real)
    @Test fun real_detail() = shoot("event-real", real, Samples.small, "B3 부근 확인 필요")
    /** 작은 휴대폰. */
    @Test @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun tiny_busy() = shoot("tiny-busy", Samples.busy, Samples.large)
    @Test @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun tiny_unknown() = shoot("tiny-unknown", unknown, Samples.large)
    @Test @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun tiny_room() = shoot("tiny-room", null, Samples.large, "교실", "좌석 수")
    @Test @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun tiny_event() = shoot("tiny-event", unknown, Samples.small, "센서 3개 감지, 확인 필요")

    /** 갤럭시 S처럼 폭이 좁은 휴대폰. */
    @Test @Config(qualifiers = "w360dp-h780dp-480dpi")
    fun narrow_alert() = shoot("narrow-alert", Samples.alert, Samples.large)
    @Test @Config(qualifiers = "w360dp-h780dp-480dpi")
    fun narrow_busy() = shoot("narrow-busy", Samples.busy, Samples.large)
    @Test @Config(qualifiers = "w360dp-h780dp-480dpi")
    fun narrow_unknown() = shoot("narrow-unknown", unknown, Samples.large)
    @Test @Config(qualifiers = "w360dp-h780dp-480dpi")
    fun narrow_unknown_one() = shoot("narrow-unknown-one", unknownOne)

    /** 휴대폰 설정에서 글자를 1.5배로 키웠을 때. */
    private fun big(name: String, monitor: MonitorState?, layout: ClassroomLayout?, vararg taps: String) {
        RuntimeEnvironment.setFontScale(1.5f)
        shoot(name, monitor, layout, *taps)
    }
    @Test fun big_busy() = big("big-busy", Samples.busy, Samples.large)
    @Test fun big_unknown() = big("big-unknown", unknown, Samples.small)
    @Test fun big_event() = big("big-event", Samples.busy, Samples.small, "A4 부근")
    @Test fun big_room() = big("big-room", null, Samples.large, "교실", "좌석 수")
    @Test fun big_sensors() = big("big-sensors", Samples.disconnected, Samples.small, "센서")
    @Test fun big_start() { RuntimeEnvironment.setFontScale(1.5f); shoot("big-start", null, SetupState(room = named)) }

    /** 새 이벤트가 온 순간. 위쪽이 빨강으로 물든다. */
    @Test
    fun flash() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NyangiApp(SetupState(layout = Samples.small), Samples.alert, Samples.NoActions) { Box(it) } }
        compose.mainClock.advanceTimeBy(96)
        compose.onRoot().captureRoboImage("build/screens/monitor-flash.png")
    }

    /** 확인함을 누른 직후. */
    @Test
    fun marked() {
        var monitor by mutableStateOf(Samples.alert)
        val actions = object : AppActions by Samples.NoActions {
            override fun review(eventId: String, action: ReviewAction) {
                val status = if (action == ReviewAction.RESET) ReviewStatus.UNREVIEWED else ReviewStatus.ACKNOWLEDGED
                monitor = monitor.copy(snapshot = monitor.snapshot.run { copy(activeEvents = activeEvents.map { it.copy(reviewStatus = status) }) })
            }
        }
        compose.setContent { NyangiApp(SetupState(layout = Samples.small), monitor, actions) { Box(it) } }
        compose.onNodeWithText("확인함").performClick()
        compose.onRoot().captureRoboImage("build/screens/monitor-marked.png")
        compose.onNodeWithText("되돌리기").performClick()
        compose.onNodeWithText("B3 부근 확인 필요").assertExists()
        compose.onNodeWithText("되돌리기").assertDoesNotExist()
        compose.onNodeWithText("확인함").performClick()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(7_000)
        compose.onNodeWithText("되돌리기").assertDoesNotExist()
    }

    @Test fun unknown_place() = shoot("monitor-unknown", unknown)
    @Test fun unknown_place_large() = shoot("monitor-48-unknown", unknown, Samples.large)
    @Test fun unknown_one_sensor() = shoot("monitor-unknown-one", unknownOne)
    @Test fun unknown_detail() = shoot("event-unknown", unknown, Samples.small, "센서 3개 감지, 확인 필요")
    @Test
    @Config(qualifiers = "w411dp-h1500dp-420dpi")
    fun unknown_detail_whole() = shoot("event-unknown-whole", unknown, Samples.small, "센서 3개 감지, 확인 필요")
    @Test fun unknown_records() = shoot("records-unknown", unknown, Samples.small, "기록")
    @Test fun nothing_yet() = shoot("monitor-nothing", empty)
    @Test fun no_layout() = shoot("monitor-no-layout", Samples.alert, null, "감독")

    @Test fun event_alert() = shoot("event-alert", Samples.alert, Samples.small, "B3 부근 확인 필요")
    @Test fun event_lost() = shoot("event-trackingLost", Samples.trackingLost, Samples.large, "B3 부근 확인 필요")
    @Test fun event_reviewed() = shoot("event-reviewed", Samples.busy, Samples.small, "A4 부근")
    @Test fun sensors_alert() = shoot("sensors-alert", Samples.alert, Samples.small, "센서")
    @Test fun sensors_busy() = shoot("sensors-busy", Samples.busy, Samples.small, "센서")
    @Test fun sensors_disconnected() = shoot("sensors-disconnected", cut, Samples.small, "센서")
    @Test fun records() = shoot("records", Samples.quiet, Samples.small, "기록")
    @Test fun records_detail() = shoot("records-detail", Samples.quiet, Samples.small, "기록", "교실 앞쪽")
    @Test fun choose_source() = shoot("connection-start", null)

    /** 자리를 붙인 이벤트가 맨 앞에 있는 때. */
    private val pinnedLead = Samples.pinned.run {
        val event = snapshot.activeEvents.last()
        copy(snapshot = snapshot.copy(activeEvents = listOf(event.copy(state = RfState.ALERT, reviewStatus = ReviewStatus.UNREVIEWED)), recentEvents = emptyList()))
    }
    @Test fun pinned_monitor() = shoot("monitor-48-pinned", Samples.pinned, Samples.large)
    @Test
    fun pinned_lead() {
        shoot("monitor-48-pinned-lead", pinnedLead, Samples.large)
        compose.onNodeWithText("1분 50초 전에 직접 잰 자리", substring = true).assertExists()
    }

    @Test
    @Config(qualifiers = "w411dp-h1500dp-420dpi")
    fun pinned_detail() {
        shoot("event-pinned-whole", pinnedLead, Samples.large, "B3 부근 확인 필요")
        compose.onNodeWithText("1분 50초 전에 직접 잰 자리").assertExists()
        compose.onNodeWithText("약 80%", substring = true).assertExists()
        compose.onNodeWithText("확인된 것은 아닙니다", substring = true).assertExists()
        compose.onNodeWithText("이 휴대폰에서만", substring = true).assertExists()
        for (word in listOf("95%", "위치 추적", "위치 품질", "추정 위치입니다", "지나온 길")) compose.onNodeWithText(word, substring = true).assertDoesNotExist()
    }

    /** 끝난 이벤트의 자리는 몇 분 전이 아니라 시각으로 쓴다. */
    @Test
    fun pinned_ended() {
        val missed = Samples.missed.run {
            val event = snapshot.recentEvents.first()
            copy(snapshot = snapshot.copy(recentEvents = listOf(event)), places = mapOf(event.eventId to Samples.pinned.places.values.first { it.pinned }))
        }
        shoot("event-pinned-ended", missed, Samples.large, "놓친 이벤트 1건")
        compose.onNodeWithText("${clockTime(Samples.now - 110_000)}에 직접 잰 자리").assertExists()
        compose.onNode(hasContentDescription("${clockTime(Samples.now - 110_000)}에 잰 자리", substring = true)).assertExists()
    }

    @Test
    fun missed_monitor() {
        shoot("monitor-48-missed", Samples.missed, Samples.large)
        compose.onNodeWithContentDescription("놓친 이벤트 3건", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("놓친 이벤트 3건").performClick()
        compose.onNodeWithText("확인하기 전에 끝난 이벤트입니다").assertExists()
        compose.onRoot().captureRoboImage("build/screens/records-missed.png")
        // 기록을 보고 있으면 같은 수를 탭에 또 붙이지 않는다.
        compose.onNodeWithContentDescription("놓친 이벤트 3건", useUnmergedTree = true).assertDoesNotExist()
    }

    /** 지금 확인할 것이 있으면 놓친 것은 그 아래에 둔다. */
    @Test
    fun missed_below_alert() {
        shoot("monitor-48-alert-missed", Samples.alert, Samples.large)
        val lead = compose.onNodeWithText("확인함").fetchSemanticsNode().boundsInRoot
        val missed = compose.onNodeWithText("놓친 이벤트 1건").fetchSemanticsNode().boundsInRoot
        assertTrue(missed.top > lead.bottom)
    }

    @Test
    fun all_checked() {
        shoot("monitor-48-allChecked", Samples.allChecked, Samples.large)
        compose.onNodeWithText("놓친 이벤트", substring = true).assertDoesNotExist()
        compose.onNodeWithText("기록").performClick()
        compose.onNodeWithText("끝난 이벤트 3건, 모두 표시함").assertExists()
    }

    /** 감독 탭의 수와 기록 탭의 수는 겹치지 않는다. */
    @Test
    fun counts_mean_one_thing() {
        shoot("badges", Samples.busy, Samples.large, "센서")
        val waiting = Samples.busy.snapshot.activeEvents.count { it.reviewStatus == ReviewStatus.UNREVIEWED }
        compose.onNodeWithContentDescription("확인할 이벤트 ${waiting}건", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("놓친 이벤트 1건", useUnmergedTree = true).assertExists()
    }

    @Test @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun tiny_missed() = shoot("tiny-missed", Samples.missed, Samples.large)
    @Test @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun tiny_pinned() = shoot("tiny-pinned", pinnedLead, Samples.large, "B3 부근 확인 필요")
    @Test fun big_missed() = big("big-missed", Samples.missed, Samples.large)
    @Test fun big_pinned() = big("big-pinned", pinnedLead, Samples.small, "B3 부근 확인 필요")

    @Test fun measure_large() = shoot("measure-48", Samples.quiet, Samples.large, "측정 경로")
    @Test fun measure_unknown() = shoot("measure-48-unknown", unknown, Samples.large, "측정 경로")
    @Test @Config(qualifiers = "w360dp-h780dp-480dpi")
    fun measure_narrow() = shoot("measure-narrow", Samples.busy, Samples.large, "측정 경로")
    @Test fun measure_event() = shoot("measure-48-alert", Samples.alert, Samples.large, "측정 경로")
    @Test fun measure_small() = shoot("measure-12-alert", Samples.alert, Samples.small, "측정 경로")
    @Test @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun measure_tiny() = shoot("measure-tiny", Samples.quiet, Samples.large, "측정 경로")

    /** 휴대폰이 아이콘을 읽는 방법 그대로 불러와 그린다. */
    @Test
    fun app_icon() {
        val icon = RuntimeEnvironment.getApplication().getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable
        val bitmap = createBitmap(432, 432)
        icon.setBounds(0, 0, 432, 432)
        icon.draw(Canvas(bitmap))
        File("build/screens").mkdirs()
        File("build/screens/app-icon.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val named = RoomName("예시대학교", "공학관", "202호")
    @Test fun room_start() = shoot("room-start", null, SetupState(room = named))
    @Test fun room_guessed() = shoot("room-edit-guessed", null, Samples.large.run { copy(desks = desks.map { if ((it.row * 3 + it.col) % 7 == 5) it.copy(guessed = true) else if (it.row == 0 && it.col == 0) it.copy(found = false) else it }) }, "교실")
    @Test fun room_edit() = shoot("room-edit-gaps", null, Samples.withGaps, "교실")
    /** 줄이나 칸의 이름을 누른다. 구조도는 그림이라 같은 계산으로 자리를 구한다. */
    private fun tapStrip(layout: ClassroomLayout, strip: Strip) = compose.onNode(hasContentDescription("책상 구조도", substring = true)).performTouchInput {
        val g = MapGeometry(layout, Size(width.toFloat(), height.toFloat()), minOf(32.dp.toPx(), height * 0.11f), 104.dp.toPx(), 34.dp.toPx(), 2.dp.toPx(), 38.dp.toPx())
        val area = g.strip(strip)
        click(if (strip.isRow) Offset(area.left - 19.dp.toPx(), area.center.y) else Offset(area.center.x, area.top - 17.dp.toPx()))
    }

    private fun shootStrip(name: String, start: ClassroomLayout, strip: Strip, vararg taps: String): ClassroomLayout {
        var setup by mutableStateOf(SetupState(layout = start))
        val actions = object : AppActions by Samples.NoActions {
            override fun editLayout(layout: ClassroomLayout) { setup = setup.copy(layout = layout) }
        }
        compose.setContent { NyangiApp(setup, null, actions) { Box(it) } }
        compose.onNodeWithText("교실").performClick()
        tapStrip(start, strip)
        for (tap in taps) compose.onNodeWithText(tap).performClick()
        compose.onRoot().captureRoboImage("build/screens/$name.png")
        return setup.layout!!
    }

    @Test fun strip_row() { shootStrip("room-strip-row", Samples.withGaps, Strip(true, 5)) }
    @Test fun strip_col() { shootStrip("room-strip-col", Samples.withGaps, Strip(false, 1)) }

    @Test
    fun strip_edit() {
        val room = shootStrip("room-strip-edited", Samples.withGaps, Strip(true, 5), "책상 모두 놓기", "뒤에 줄 넣기")
        assertEquals(7, room.rows)
        assertTrue(room.desksOf(Strip(true, 5)).all { it.found } && room.desksOf(Strip(true, 6)).all { it.found })
    }

    @Test @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun strip_tiny() { shootStrip("tiny-strip", Samples.withGaps, Strip(true, 5)) }

    /** 사진이 있어도 손으로 고친 뒤에는 다시 찾지 않고 줄만 늘린다. */
    @Test
    fun counts_keep_edits() {
        var setup by mutableStateOf(SetupState(List(3) { CapturedPhoto("build/none-$it.jpg", FloatArray(9), 70f) }, layout = Samples.withGaps))
        val searched = mutableListOf<Pair<Int, Int>>()
        val actions = object : AppActions by Samples.NoActions {
            override fun setCounts(rows: Int, cols: Int) { searched += rows to cols }
            override fun editLayout(layout: ClassroomLayout) { setup = setup.copy(layout = layout) }
        }
        compose.setContent { NyangiApp(setup, null, actions) { Box(it) } }
        compose.onNodeWithText("교실").performClick()
        compose.onNodeWithContentDescription("줄 늘리기").performClick()
        assertEquals(listOf(7 to 8), searched)
        tapStrip(Samples.withGaps, Strip(true, 5))
        compose.onNodeWithText("책상 모두 놓기").performClick()
        compose.onNodeWithContentDescription("줄 늘리기").performClick()
        assertEquals("고친 뒤에는 다시 찾지 않는다", 1, searched.size)
        assertEquals(7, setup.layout!!.rows)
        assertTrue(setup.layout!!.desksOf(Strip(true, 5)).all { it.found })
    }

    /** 4인 책상 3개씩 6줄, 72석. 좌석 이름이 "B12"처럼 세 글자다. */
    private val wide = gridLayout(6, 3, 4).copy(aisles = setOf(0, 1))
    private val wideAlert = Samples.alert.run {
        copy(places = places.mapValues { (_, place) -> Place("B12 부근", listOf("B12", "B11"), measuredAt = place.measuredAt) })
    }
    @Test fun wide_edit() = shoot("wide-edit", null, wide, "교실", "좌석 수")
    @Test fun wide_alert() = shoot("wide-alert", wideAlert, wide)
    @Test @Config(qualifiers = "w360dp-h780dp-480dpi")
    fun wide_narrow() = shoot("wide-narrow", wideAlert, wide)
    @Test fun wide_measure() = shoot("wide-measure", wideAlert, wide, "측정 경로")

    @Test fun known_b105() = shoot("known-b105", Samples.quiet, knownRooms[0].layout)
    @Test fun known_b107() = shoot("known-b107", Samples.quiet, knownRooms[1].layout)
    @Test fun known_b107_measure() = shoot("known-b107-measure", Samples.quiet, knownRooms[1].layout, "측정 경로")

    @Test fun room_seats() = shoot("room-edit-seats", null, Samples.longDesks, "교실", "좌석 수")
    @Test fun room_aisles() = shoot("room-edit-aisles", null, Samples.large, "교실", "통로")
    @Test fun room_scale() = shoot("room-scale", null, Samples.small, "교실", "책상 위치 (선택)")

    private val photos = List(2) { CapturedPhoto("build/none-$it.jpg", FloatArray(9), 70f) }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-420dpi")
    fun camera() = shoot("room-camera", null, SetupState(photos, room = named), "교실 사진으로 만들기")

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-420dpi")
    fun camera_full() = shoot("room-camera-full", null, SetupState(photos + photos.first(), room = named), "교실 사진으로 만들기")

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-420dpi")
    fun camera_working() = shoot("room-camera-working", null, SetupState(photos, working = true, room = named), "교실 사진으로 만들기")
}
