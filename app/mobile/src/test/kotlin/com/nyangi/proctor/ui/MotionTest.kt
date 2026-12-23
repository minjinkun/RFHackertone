package com.nyangi.proctor.ui

import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.DeskScan
import com.nyangi.proctor.core.DeskScanState
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 시험에서는 휴대폰이 돌지 않으므로, 도는 것을 기다리다 그만두는 때까지 시간을 보낸다. */
fun ComposeTestRule.passCurtain() {
    waitForIdle()
    mainClock.advanceTimeBy(1_000)
    waitForIdle()
}

/** 움직이는 도중을 멈춰서 본다. 그림은 mobile/build/screens/motion-*.png다. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MotionTest {
    @get:Rule
    val compose = createComposeRule()

    private fun shoot(name: String) = compose.onRoot().captureRoboImage("build/screens/motion-$name.png")

    /** 새 이벤트의 테두리가 좌석으로 좁혀 들고, 확인하면 옅어지며 되돌리기가 열린다. */
    @Test
    fun alert_then_acknowledge() {
        var monitor by mutableStateOf(Samples.quiet)
        val actions = object : AppActions by Samples.NoActions {
            override fun review(eventId: String, action: ReviewAction) {
                monitor = monitor.copy(snapshot = monitor.snapshot.run { copy(activeEvents = activeEvents.map { it.copy(reviewStatus = ReviewStatus.ACKNOWLEDGED) }) })
            }
        }
        compose.setContent { NyangiApp(SetupState(layout = Samples.small), monitor, actions) { Box(it) } }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        monitor = Samples.alert
        compose.mainClock.advanceTimeBy(64)
        shoot("alert-1")
        compose.mainClock.advanceTimeBy(160)
        shoot("alert-2")
        compose.mainClock.advanceTimeBy(300)
        shoot("alert-3")
        compose.mainClock.advanceTimeBy(1_500)
        shoot("alert-4")
        compose.onNodeWithText("확인함").performClick()
        compose.mainClock.advanceTimeBy(112)
        shoot("marked-1")
        compose.mainClock.advanceTimeBy(500)
        shoot("marked-2")
    }

    private class Pretend : DeskScan {
        override val state = MutableStateFlow(DeskScanState())

        @Composable
        override fun View(modifier: Modifier) = Box(modifier.background(Color(0xFF8C8778)))

        override fun restart() = Unit
    }

    /** 카메라가 첫 장면을 보이기 전에는 강의실 이름이 덮고 있다가, 보이면 걷힌다. */
    @Test
    @Config(qualifiers = "w832dp-h384dp-land-420dpi")
    fun camera_waits_behind_the_curtain() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA)
        val scan = Pretend()
        compose.setContent { NyangiApp(SetupState(room = RoomName("세종대학교", "대양AI센터", "B107")), null, Samples.NoActions, newScan = { scan }) { Box(it) } }
        compose.onNodeWithText("실시간 책상 스캔").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("휴대폰을 가로로 들어 주세요").assertIsDisplayed()
        shoot("curtain-1")
        compose.mainClock.autoAdvance = false
        scan.state.value = DeskScanState(showing = true)
        compose.mainClock.advanceTimeBy(800)
        shoot("curtain-2")
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("휴대폰을 가로로 들어 주세요").assertDoesNotExist()
        shoot("curtain-3")
    }

    /** 카메라가 끝내 켜지지 않아도 막은 걷힌다. */
    @Test
    @Config(qualifiers = "w832dp-h384dp-land-420dpi")
    fun curtain_never_stays() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA)
        val scan = Pretend()
        compose.setContent { NyangiApp(SetupState(room = RoomName("세종대학교", "대양AI센터", "B107")), null, Samples.NoActions, newScan = { scan }) { Box(it) } }
        compose.onNodeWithText("실시간 책상 스캔").performClick()
        compose.mainClock.advanceTimeBy(5_000)
        compose.onNodeWithText("휴대폰을 가로로 들어 주세요").assertDoesNotExist()
    }

    private fun spot(x: Float, reviewed: Boolean = false) =
        Spot("a", RfState.ALERT, Place("B3 부근", center = GridPoint(x, 1f), outline = listOf(GridPoint(x - 1, 1f), GridPoint(x + 1, 1f), GridPoint(x, 2f))), current = true, reviewed, note = null)

    /** 시계를 멈춘 동안 바꾼 값은 저절로 화면에 전해지지 않아서 직접 알린다. */
    private fun change(block: () -> Unit) = compose.runOnUiThread {
        block()
        Snapshot.sendApplyNotifications()
    }

    /** 추정 위치는 이전 자리에서 옮겨 가고, 범위도 함께 간다. 확인하면 옅어진다. */
    @Test
    fun estimate_glides() {
        var spot by mutableStateOf(spot(1f))
        lateinit var motion: SpotMotion
        compose.setContent { motion = rememberSpotMotion(listOf(spot), Unit) }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        assertEquals(1f, motion.moved(spot).place.center!!.x)
        change { spot = spot(3f) }
        val way = List(12) { compose.mainClock.advanceTimeByFrame(); motion.moved(spot).place.center!!.x }
        println("십자가 옮겨 가는 길 $way")
        assertEquals("뒤로 가지 않는다", way.sorted(), way)
        val middle = motion.moved(spot).place
        assertTrue("옮겨 가는 중 ${middle.center}", middle.center!!.x > 1f && middle.center!!.x < 3f)
        assertEquals(middle.center!!.x - 1, middle.outline[0].x, 1e-3f)
        compose.mainClock.advanceTimeBy(500)
        assertEquals(3f, motion.moved(spot).place.center!!.x)
        change { spot = spot(3f, reviewed = true) }
        compose.mainClock.advanceTimeBy(128)
        assertTrue(motion.urgency(spot) in 0.01f..0.99f)
        compose.mainClock.advanceTimeBy(300)
        assertEquals(0f, motion.urgency(spot))
    }
}
