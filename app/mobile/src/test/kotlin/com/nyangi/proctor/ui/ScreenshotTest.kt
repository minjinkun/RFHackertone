package com.nyangi.proctor.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SetupState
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

    private fun shoot(name: String, monitor: MonitorState?, layout: ClassroomLayout? = Samples.small) {
        compose.setContent { NyangiApp(SetupState(layout = layout), monitor, Samples.NoActions) {} }
        compose.onRoot().captureRoboImage("build/screens/$name.png")
    }

    @Test
    fun alert() = shoot("alert", Samples.alert)

    @Test
    fun quiet() = shoot("quiet", Samples.quiet)
}
