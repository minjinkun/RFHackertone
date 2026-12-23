package com.nyangi.proctor.live

import kotlin.math.tan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoomProjectionTest {
    @Test
    fun sideStepMovesNearDesksMoreThanFarDesks() {
        val look = Look(0.25, 0.0, 0.0, 0.0, 0.0, tan(Math.toRadians(35.0)), 0.5)
        fun shift(meters: Double): Double {
            val ahead = look.ahead(0.0, meters, -0.75)
            return 800 * look.x(0.0, meters, ahead) / look.tanX
        }
        assertEquals(-142.815, shift(2.0), 0.001)
        assertEquals(-57.126, shift(5.0), 0.001)
    }

    @Test
    fun sameDesksStayInOneGridAcrossViews() {
        val room = RoomMap()
        room.axis.force(0.0)
        repeat(12) { frame ->
            val x = (frame - 5.5) * 0.05
            val look = Look(x, 0.0, 0.0, -x / 5, -0.18, 1.0, 0.7)
            val boxes = buildList {
                for (u in listOf(-1.8, 0.0, 1.8)) for (v in listOf(3.5, 4.8, 6.1)) {
                    val box = checkNotNull(look.show(u, v, 1.2, 0.4, -0.75))
                    add(SeenBox(box.left, box.right, box.top, false, false, 0.95))
                }
            }
            room.add(look, boxes)
            if (frame == 0) assertNull(room.plan().grid)
        }
        val layout = checkNotNull(room.plan().grid).toLayout()
        assertEquals(3, layout.rows)
        assertEquals(3, layout.cols)
        assertEquals(9, layout.desks.count { it.found })
        assertNull(layout.scale)
    }
}
