package com.nyangi.proctor.ui

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Samples
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** 휴대폰 없이 화면을 그려 mobile/build/screens에 PNG로 저장한다. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private fun shoot(name: String, content: @Composable () -> Unit) {
        compose.setContent { NyangiTheme { Surface { content() } } }
        compose.onRoot().captureRoboImage("build/screens/$name.png")
    }

    private fun monitor(name: String, state: MonitorState, layout: ClassroomLayout = Samples.small) =
        shoot("monitor-$name") { MonitorScreen(layout, state, {}, { _, _ -> }, {}) }

    @Test
    fun monitorAlert() = monitor("alert", Samples.alert)

    @Test
    fun monitorQuiet() = monitor("quiet", Samples.quiet)
}
