package com.nyangi.hotspot

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import com.nyangi.proctor.scan.ScanProblem
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h1500dp-xhdpi")
class ScreenTest {
    @get:Rule val compose = createComposeRule()

    private val ap = DeviceView("a1b2c3d4e5f60718", "교실 공유기", 2437, false, false, -61, null, List(20) { it * 6_000L to -60 - it % 4 })
    private val hot = DeviceView("0f9e8d7c6b5a4321", "시험용 폰", 5180, true, false, -44, null, List(5) { 90_000L + it * 6_000L to -45 + it % 3 })

    private fun show(view: SessionView?, problems: Set<ScanProblem> = emptySet(), actions: Actions = Actions(), saved: List<String> = emptyList()) =
        compose.setContent { CollectorScreen(view, saved, problems, null, actions) }

    @Test
    fun `준비 화면은 권한이 없으면 시작할 수 없다`() {
        show(null, setOf(ScanProblem.PERMISSION, ScanProblem.WIFI_THROTTLED), saved = listOf("hotspot-20261223T060000"))
        compose.onNodeWithText("정상 측정 시작").performScrollTo().assertIsNotEnabled()
        compose.onRoot().captureRoboImage("build/shots/ready.png")
    }

    @Test
    fun `대기 화면에서 새로 나타난 AP를 고르고 시작한다`() {
        val done = ArrayList<String>()
        show(
            SessionView("s", Setup(), Stage.WAITING, scans = 20, normalWindows = 12, rawCount = 40, rowCount = 24, quality = Quality.SLOW, devices = listOf(hot, ap), now = 120_000),
            actions = Actions(setTarget = { key, on -> done += "$key $on" }, startHotspot = { done += "start" }, extend = { done += "extend" }),
        )
        compose.onNodeWithText("정상 데이터가 부족합니다", substring = true).assertIsDisplayed()
        compose.onNodeWithText("1분 연장").performClick()
        compose.onNodeWithContentDescription("시험용 폰 시험용 핫스팟").performScrollTo().performClick()
        compose.onNodeWithContentDescription("교실 공유기 시험용 핫스팟").assertDoesNotExist()
        compose.onNodeWithText("핫스팟 측정 시작").performScrollTo().performClick()
        assertEquals(listOf("extend", "${hot.key} true", "start"), done)
        compose.onRoot().captureRoboImage("build/shots/waiting.png")
    }

    @Test
    fun `측정 중과 끝난 화면`() {
        val row = FeatureRow("s", 61, "t", "watch", hot.key, 5180, -44.5, -44, -44.5, 1.5, 2, 2, 10, Status.VALID, Phase.HOTSPOT_ON, Truth.ANOMALY, true)
        val target = hot.copy(isTarget = true, row = row)
        show(SessionView("s", Setup(), Stage.HOTSPOT, elapsedMs = 25_000, remainingMs = 35_000, scans = 104, normalWindows = 60, hotspotWindows = 2, quality = Quality.GOOD, devices = listOf(target, ap), now = 120_000))
        compose.onNodeWithText("측정 중단").assertIsDisplayed()
        compose.onNodeWithText("변화 +1.5dB", substring = true).assertExists()
        compose.onRoot().captureRoboImage("build/shots/measuring.png")
    }

    @Test
    fun `핫스팟을 고르지 않고 끝내면 알린다`() {
        show(SessionView("s", Setup(), Stage.DONE, normalWindows = 60, hotspotWindows = 6, devices = listOf(hot, ap), now = 120_000))
        compose.onNodeWithText("ANOMALY 라벨이 없습니다", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("결과 공유").assertExists()
        compose.onRoot().captureRoboImage("build/shots/done.png")
    }
}
