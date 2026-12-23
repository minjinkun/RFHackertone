package com.nyangi.proctor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.SourceMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
        for (tap in taps) compose.onNodeWithText(tap).performClick()
        compose.onRoot().captureRoboImage("build/screens/$name.png")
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

    @Test fun room_start() = shoot("room-start", null, null)
    @Test fun room_edit() = shoot("room-edit-gaps", null, Samples.withGaps, "교실")
    @Test fun room_seats() = shoot("room-edit-seats", null, Samples.longDesks, "교실", "좌석 수")
    @Test fun room_aisles() = shoot("room-edit-aisles", null, Samples.large, "교실", "통로")
    @Test fun room_scale() = shoot("room-scale", null, Samples.small, "교실", "책상 위치 (선택)")

    private val photos = List(2) { CapturedPhoto("build/none-$it.jpg", FloatArray(9), 70f) }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-420dpi")
    fun camera() = shoot("room-camera", null, SetupState(photos), "교실 사진으로 만들기")

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-420dpi")
    fun camera_working() = shoot("room-camera-working", null, SetupState(photos, working = true), "교실 사진으로 만들기")
}
