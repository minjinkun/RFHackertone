package com.nyangi.proctor.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.route.planMeasurement
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkPathTest {
    @Test
    fun `화면에 그린 길은 책상과 의자를 지나지 않고 화면 안에 있다`() {
        val mixed = Samples.large.copy(desks = Samples.large.desks.map { if (it.col == 2) it.copy(seats = 2) else it })
        for (room in listOf(Samples.small, Samples.large, Samples.longDesks, gridLayout(5, 3, seats = 4).copy(aisles = setOf(0)), Samples.withGaps, mixed, gridLayout(1, 1), gridLayout(10, 6).copy(aisles = setOf(0, 1, 2, 3, 4)))) {
            for (area in listOf(Size(340f, 300f), Size(387f, 560f))) {
                val g = MapGeometry(room, area, podium = 34f, maxPitch = 104f, head = 24f, side = 24f)
                val blocks = room.desks.filter { it.found }.flatMap { d -> List(d.seats) { g.chair(d, it) } + g.desk(d.row, d.col) }
                for ((a, b) in room.planMeasurement()!!.route.map(g::walk).zipWithNext()) {
                    val line = Rect(minOf(a.x, b.x) - 0.5f, minOf(a.y, b.y) - 0.5f, maxOf(a.x, b.x) + 0.5f, maxOf(a.y, b.y) + 0.5f)
                    assertTrue("$line", line.left >= 0 && line.top >= 0 && line.right <= area.width && line.bottom <= area.height)
                    for (block in blocks) assertFalse("${room.rows}x${room.cols} $line $block", line.overlaps(block))
                }
            }
        }
    }
}
