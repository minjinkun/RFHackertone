package com.nyangi.proctor.layout

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.route.RouteRequest
import com.nyangi.proctor.route.RouteStatus
import com.nyangi.proctor.route.planMeasurement
import com.nyangi.proctor.route.planRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutCheckTest {
    private val room = gridLayout(3, 4).copy(aisles = setOf(1))

    @Test
    fun `멀쩡한 구조도와 빈 칸이 있는 구조도는 그대로 쓴다`() {
        for (layout in listOf(room, Samples.large, Samples.longDesks, Samples.withGaps)) {
            assertEquals(emptySet<LayoutProblem>(), layout.problems())
            assertEquals(layout, layout.repaired())
        }
        assertEquals(listOf(Cell(4, 6), Cell(5, 1), Cell(5, 7)), Samples.withGaps.unconfirmed())
    }

    @Test
    fun `한 책상에 4석까지 쓸 수 있다`() {
        val four = gridLayout(3, 2, seats = 4).copy(aisles = setOf(0))
        assertEquals(emptySet<LayoutProblem>(), four.problems())
        assertEquals(four, four.repaired())
        assertTrue(four.planMeasurement() != null)
        assertEquals(setOf(LayoutProblem.BAD_SEATS), gridLayout(3, 2, seats = 5).problems())
        assertEquals(gridLayout(3, 2, seats = 4), gridLayout(3, 2, seats = 5).repaired())
    }

    @Test
    fun `잘못된 구조도는 이유를 알리고 고칠 수 있으면 고친다`() {
        val bad = room.copy(
            desks = room.desks.drop(1) + Desk(1, 1, found = false) + Desk(7, 0) + Desk(0, 1, seats = 9),
            aisles = setOf(1, 3, -1),
        )
        assertEquals(
            setOf(LayoutProblem.DESK_OUTSIDE, LayoutProblem.DUPLICATE_DESK, LayoutProblem.BAD_SEATS, LayoutProblem.BAD_AISLE),
            bad.problems(),
        )
        val fixed = bad.repaired()
        assertEquals(emptySet<LayoutProblem>(), fixed.problems())
        assertEquals(room.aisles, fixed.aisles)
        assertEquals("책상이 있던 칸은 남고 없던 칸은 미확인이다", listOf(Cell(0, 0)), fixed.unconfirmed())
    }

    @Test
    fun `고칠 수 없는 구조도로는 경로를 만들지 않는다`() {
        val empty = ClassroomLayout(0, 0, emptyList())
        assertEquals(setOf(LayoutProblem.BAD_SIZE, LayoutProblem.NO_DESKS), empty.repaired().problems())
        val route = planRoute(RouteRequest(room.copy(desks = room.desks + room.desks.first()), 3, GridPoint(1.5f, 0f), listOf(GridPoint(1.5f, 1f))))
        assertEquals(RouteStatus.NEEDS_LAYOUT, route.status)
        assertTrue(route.points.isEmpty())
    }

    /** 이웃한 사진에 같은 책상이 겹쳐 찍히고, 한 장 안에서도 두 번 잡힌 경우. */
    @Test
    fun `같은 책상을 여러 번 찍어도 한 칸에 하나만 놓는다`() {
        for (kind in RoomKind.entries) {
            val photos = Random(11).photograph(kind, .9)
            val overlapped = photos.shots.groupBy { it.desk }.count { (desk, shots) -> desk != null && shots.size > 1 }
            assertTrue("$kind 겹친 책상이 있어야 한다", overlapped > 0)
            val twice = VirtualPhotos(photos.rotations, photos.shots + photos.shots.filter { it.desk != null }, photos.desks)
            for (seen in listOf(photos, twice)) {
                val layout = seen.solve(kind.rows, kind.xs.size)!!.toLayout()
                assertEquals("$kind", emptySet<LayoutProblem>(), layout.problems())
                assertEquals(kind.rows * kind.xs.size, layout.desks.size)
            }
        }
    }

    @Test
    fun `사진을 어떤 순서로 찍어도 같은 구조도가 나온다`() {
        for (kind in RoomKind.entries) {
            val photos = Random(11).photograph(kind, .9)
            val last = photos.rotations.lastIndex
            val reversed = VirtualPhotos(
                photos.rotations.reversed(),
                photos.shots.map { Shot(it.sighting.copy(photo = last - it.sighting.photo), it.desk) },
                photos.desks,
            )
            assertEquals("$kind", photos.solve(kind.rows, kind.xs.size)!!.toLayout(), reversed.solve(kind.rows, kind.xs.size)!!.toLayout())
        }
    }
}
