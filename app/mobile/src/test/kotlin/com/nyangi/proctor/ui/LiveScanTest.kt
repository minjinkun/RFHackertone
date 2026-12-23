package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskScan
import com.nyangi.proctor.core.DeskScanState
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.ScanBlock
import com.nyangi.proctor.core.ScanLost
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.gridLayout
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w832dp-h384dp-land-420dpi")
class LiveScanTest {
    @get:Rule val compose = createComposeRule()

    private val room = gridLayout(3, 4)
    private val good = DeskScanState(ready = true, lost = null, layout = room)
    private val edits = mutableListOf<ClassroomLayout>()
    private val scan = object : DeskScan {
        override val state = MutableStateFlow(good)
        @Composable override fun View(modifier: Modifier) = Box(modifier)
        override fun restart() = Unit
    }

    private fun open(initial: DeskScanState) {
        scan.state.value = initial
        val actions = object : AppActions by Samples.NoActions {
            override fun editLayout(layout: ClassroomLayout) { edits.add(layout) }
        }
        val setup = SetupState(room = RoomName("학교", "본관", "101"))
        compose.setContent {
            NyangiApp(setup, null, actions, newScan = { scan }) { Box(it.testTag("photo")) }
        }
        compose.onNodeWithText("실시간 책상 스캔").performClick()
    }

    @Test
    fun invalidLayoutsCannotBeApplied() {
        ScanBlock.entries.forEach { assertNull(good.copy(blocked = it).draft()) }
        assertNull(good.copy(ready = false).draft())
        assertNull(good.copy(layout = gridLayout(21, 2)).draft())
        assertNull(good.copy(layout = room.copy(desks = emptyList())).draft())
    }

    /** 버튼을 누르려고 휴대폰을 내리면 추적이 끊긴다. 이미 확인한 책상은 그대로이므로 막지 않는다. */
    @Test
    fun foundLayoutCanBeAppliedWhileTrackingIsLost() {
        open(good.copy(layout = null, lost = ScanLost.TOO_FAST))
        compose.onNodeWithText("여기까지로 만들기").assertIsNotEnabled()
        compose.runOnIdle { scan.state.value = good.copy(lost = ScanLost.TOO_PLAIN) }
        compose.onNodeWithText("여기까지로 만들기").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(listOf(room), edits)
    }

    @Test
    fun unsupportedPhoneCanUsePhotosWithoutApplyingLayout() {
        open(good.copy(blocked = ScanBlock.UNSUPPORTED))
        compose.onNodeWithText("여기까지로 만들기").assertDoesNotExist()
        compose.onNodeWithText("사진으로 만들기").performClick()
        compose.onNodeWithTag("photo").assertExists()
        assertTrue(edits.isEmpty())
    }
}
