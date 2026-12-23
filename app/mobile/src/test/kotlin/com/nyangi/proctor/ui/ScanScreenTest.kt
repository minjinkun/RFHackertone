package com.nyangi.proctor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskScan
import com.nyangi.proctor.core.DeskScanState
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.ScanAim
import com.nyangi.proctor.core.ScanBlock
import com.nyangi.proctor.core.ScanLost
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.data.knownRooms
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w832dp-h384dp-land-420dpi")
class ScanScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val whole = knownRooms[1].layout

    /** 왼쪽 네 칸까지만 본 구조도. */
    private val half = whole.copy(desks = whole.desks.map { if (it.col < 4 && it.row < 7) it else it.copy(found = false) })
    private val following = DeskScanState(ready = true, lost = null)

    private class Pretend(state: DeskScanState) : DeskScan {
        override val state = MutableStateFlow(state)
        var restarts = 0

        @Composable
        override fun View(modifier: Modifier) = Box(modifier.background(Color(0xFF8C8778)))

        override fun restart() {
            restarts++
        }
    }

    private fun shoot(name: String, state: DeskScanState) {
        val scan = Pretend(state)
        compose.setContent { NyangiTheme { ScanScreen("대양AI센터 B107", state, {}, {}, {}, {}, { scan.View(it) }) } }
        compose.onRoot().captureRoboImage("build/screens/$name.png")
    }

    @Test fun start() = shoot("scan-start", DeskScanState())
    @Test fun find() = shoot("scan-find", following)
    @Test fun right() = shoot("scan-right", following.copy(aim = ScanAim.RIGHT, layout = half, checking = 3, inView = setOf(0 to 2, 0 to 3, 1 to 2, 1 to 3, 2 to 2, 2 to 3, 3 to 3)))
    @Test fun closer() = shoot("scan-closer", following.copy(aim = ScanAim.CLOSER, layout = half))
    @Test fun fast() = shoot("scan-fast", following.copy(lost = ScanLost.TOO_FAST, layout = half))
    @Test fun done() = shoot("scan-done", following.copy(aim = ScanAim.DONE, layout = knownRooms[0].layout))
    @Test fun install() = shoot("scan-install", following.copy(blocked = ScanBlock.NEEDS_INSTALL))

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-320dpi", fontScale = 1.3f)
    fun small() = shoot("scan-small", following.copy(aim = ScanAim.LEFT, layout = half, checking = 12))

    @Test
    fun `만든 구조도가 교실 화면으로 넘어간다`() {
        val scan = Pretend(following.copy(aim = ScanAim.DONE, layout = whole))
        var made: ClassroomLayout? = null
        val actions = object : com.nyangi.proctor.core.AppActions by Samples.NoActions {
            override fun editLayout(layout: ClassroomLayout) {
                made = layout
            }
        }
        compose.setContent { NyangiApp(SetupState(room = RoomName("세종대학교", "대양AI센터", "B107")), null, actions, scan = scan) { Box(it) } }
        compose.onNodeWithText("카메라로 책상 찾기").performClick()
        compose.onNodeWithText("처음부터 다시").performClick()
        assertEquals(1, scan.restarts)
        assertNull(made)
        compose.onNodeWithText("구조도 만들기").performClick()
        assertEquals(whole, made)
        compose.onNodeWithText("처음부터 다시").assertDoesNotExist()
    }

    @Test
    fun `책상을 찾기 전에는 만들 수 없다`() {
        shoot("scan-find", following)
        compose.onNodeWithText("여기까지로 만들기").assertIsNotEnabled()
    }

    @Test
    fun `ARCore를 쓸 수 없으면 사진으로 넘어간다`() {
        val scan = Pretend(DeskScanState(blocked = ScanBlock.UNSUPPORTED))
        compose.setContent { NyangiApp(SetupState(room = RoomName("세종대학교", "대양AI센터", "B107")), null, Samples.NoActions, scan = scan) { Box(it) } }
        compose.onNodeWithText("카메라로 책상 찾기").performClick()
        compose.onNodeWithText("사진으로 찾기").performClick()
        compose.onNodeWithText("교탁에서 왼쪽 자리가 모두 보이게 찍어 주세요").assertExists()
    }
}
