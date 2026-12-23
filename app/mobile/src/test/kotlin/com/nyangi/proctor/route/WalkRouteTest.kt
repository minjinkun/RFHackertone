package com.nyangi.proctor.route

import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.gridLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** docs/ROOM_ROUTING.md의 공동 예시와 우회. */
class WalkRouteTest {
    private val room = gridLayout(3, 4).copy(aisles = setOf(1))
    private val straight = RouteRequest(room, 1, GridPoint(1.5f, 0f), listOf(GridPoint(1.5f, 1f), GridPoint(1.5f, 2f)), sidesOpen = false)
    private val firstStep = Blocked(GridPoint(1.5f, 0f), GridPoint(1.5f, 1f))

    @Test
    fun `통로를 따라 방문 순서대로 간다`() {
        val result = planRoute(straight)
        assertEquals(RouteStatus.READY, result.status)
        assertEquals(listOf(straight.start) + straight.visits, result.points)
    }

    @Test
    fun `그 통로뿐인데 막히면 경로가 없다`() {
        assertEquals(RouteResult(1, RouteStatus.NO_PATH), planRoute(straight.copy(blocked = listOf(firstStep))))
    }

    @Test
    fun `바깥쪽이 열려 있으면 돌아서 간다`() {
        val result = planRoute(straight.copy(blocked = listOf(firstStep), sidesOpen = true))
        assertEquals(RouteStatus.READY, result.status)
        assertTrue(result.points.any { it.x < 0 || it.x > 3 })
        assertTrue(result.points.zipWithNext().none { (a, b) -> a.x == 1.5f && b.x == 1.5f && minOf(a.y, b.y) < 1f && maxOf(a.y, b.y) > 0f })
    }

    @Test
    fun `배치가 없거나 통로가 아닌 곳이면 이유를 알린다`() {
        assertEquals(RouteStatus.NEEDS_LAYOUT, planRoute(straight.copy(layout = null)).status)
        assertEquals(RouteStatus.NO_PATH, planRoute(straight.copy(visits = listOf(GridPoint(0.5f, 1f)))).status)
        assertEquals(RouteStatus.NO_PATH, planRoute(straight.copy(visits = listOf(GridPoint(2f, 1f)))).status)
    }

    @Test
    fun `배치를 고치면 새 버전으로 다시 계산한다`() {
        val next = planRoute(straight.copy(blocked = emptyList(), layoutVersion = 2))
        assertEquals(2 to RouteStatus.READY, next.layoutVersion to next.status)
    }

    @Test
    fun `어느 구간도 책상을 가로지르지 않는다`() {
        for (layout in listOf(room, Samples.large, Samples.longDesks, gridLayout(1, 1))) {
            val points = layout.planMeasurement()!!.route
            for ((a, b) in points.zipWithNext()) {
                val lane = a.x == b.x && (a.x < 0 || a.x > layout.cols - 1 || (a.x - 0.5f).toInt() in layout.aisles && a.x % 1f == 0.5f)
                val rail = a.y == b.y && (a.y < 0 || a.y > layout.rows - 1)
                assertTrue("$a $b", lane || rail)
            }
        }
    }
}
