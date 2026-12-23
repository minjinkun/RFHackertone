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
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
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
    fun invalidOrStaleLayoutsCannotBeApplied() {
        ScanBlock.entries.forEach { assertNull(good.copy(blocked = it).draft()) }
        ScanLost.entries.forEach { assertNull(good.copy(lost = it).draft()) }
        assertNull(good.copy(ready = false).draft())
        assertNull(good.copy(layout = gridLayout(21, 2)).draft())
        assertNull(good.copy(layout = room.copy(desks = emptyList())).draft())
    }

    @Test
    fun onlyReviewAfterTrackingRecovers() {
        open(good.copy(lost = ScanLost.TOO_FAST))
        compose.onNodeWithText("구조도 검토하기").assertIsNotEnabled()
        compose.runOnIdle { scan.state.value = good }
        compose.onNodeWithText("구조도 검토하기").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(listOf(room), edits)
    }

    @Test
    fun unsupportedPhoneCanUsePhotosWithoutApplyingLayout() {
        open(good.copy(blocked = ScanBlock.UNSUPPORTED))
        compose.onNodeWithText("구조도 검토하기").assertIsNotEnabled()
        compose.onNodeWithText("사진으로 만들기").performClick()
        compose.onNodeWithTag("photo").assertExists()
        assertTrue(edits.isEmpty())
    }
}
