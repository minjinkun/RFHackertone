package com.nyangi.proctor.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.patrol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PatrolPathTest {
    private val rooms = listOf(
        Samples.small, Samples.large, Samples.longDesks, Samples.withGaps,
        gridLayout(1, 1), gridLayout(3, 4).copy(aisles = setOf(1)), gridLayout(10, 6).copy(aisles = setOf(0, 1, 2, 3, 4)),
    )

    @Test
    fun `경로는 책상과 의자를 지나지 않고 화면 안에 있다`() {
        for (room in rooms) for (area in listOf(Size(340f, 300f), Size(387f, 560f))) {
            val g = MapGeometry(room, area, podium = 34f, maxPitch = 104f, head = 20f, side = 20f)
            val path = g.patrol(room.patrol())
            val blocks = room.desks.flatMap { d -> List(d.seats) { g.chair(d, it) } + g.desk(d.row, d.col) }
            for ((a, b) in path.zipWithNext()) {
                assertTrue("가로나 세로로만 걷는다", a.x == b.x || a.y == b.y)
                val line = Rect(minOf(a.x, b.x) - 0.5f, minOf(a.y, b.y) - 0.5f, maxOf(a.x, b.x) + 0.5f, maxOf(a.y, b.y) + 0.5f)
                assertTrue("$room $line", line.left >= 0 && line.top >= 0 && line.right <= area.width && line.bottom <= area.height)
                for (block in blocks) assertFalse("$room $line $block", line.overlaps(block))
            }
            for (end in listOf(path.first(), path.last())) assertEquals(g.podium.top, end.y, 0.01f)
        }
    }
}
