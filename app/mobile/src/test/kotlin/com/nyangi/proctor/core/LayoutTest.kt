package com.nyangi.proctor.core

import com.nyangi.proctor.place.toGrid
import com.nyangi.proctor.place.toMeters
import org.junit.Assert.assertEquals
import org.junit.Test

class LayoutTest {
    @Test
    fun `가까운 줄이 A이고 번호는 왼쪽부터다`() {
        val ids = gridLayout(3, 4).seats().map { it.id }
        assertEquals(listOf("A1", "A2", "A3", "A4", "B1"), ids.take(5))
        assertEquals("C4", ids.last())
    }

    @Test
    fun `긴 책상은 좌석마다 번호를 센다`() {
        val ids = gridLayout(2, 3, seats = 3).seats().map { it.id }
        assertEquals(18, ids.size)
        assertEquals("A9", ids[8])
        assertEquals("B1", ids[9])
    }

    @Test
    fun `책상이 빠져도 같은 칸의 번호는 그대로다`() {
        val full = gridLayout(2, 4)
        val gap = full.copy(desks = full.desks.map { if (it.row == 0 && it.col == 1) it.copy(found = false) else it })
        assertEquals(listOf("A1", "A3", "A4", "B1", "B2", "B3", "B4"), gap.seats().map { it.id })
    }

    @Test
    fun `미터 좌표를 구조도 좌표로 바꾼다`() {
        val room = Samples.small // A1은 (1, 1.5)m, C4는 (7, 4.5)m
        assertEquals(GridPoint(0f, 0f), room.toGrid(1.0, 1.5))
        assertEquals(GridPoint(3f, 2f), room.toGrid(7.0, 4.5))
        val mirrored = room.copy(scale = RoomScale(7f, 1.5f, 1f, 4.5f))
        assertEquals(GridPoint(3f, 0f), mirrored.toGrid(1.0, 1.5))
    }

    @Test
    fun `미터로 바꿨다가 되돌려도 같은 자리다`() {
        val (x, y) = Samples.large.toMeters(GridPoint(2.5f, 1.25f))!!
        val back = Samples.large.toGrid(x, y)!!
        assertEquals(2.5f, back.x, 1e-4f)
        assertEquals(1.25f, back.y, 1e-4f)
    }

    @Test
    fun `줄과 칸을 바꿔도 고친 책상과 책상 간격은 그대로다`() {
        val edited = Samples.small.copy(desks = Samples.small.desks.map { if (it.row == 0 && it.col == 1) it.copy(found = false) else it }, aisles = setOf(1, 2))
        val wider = edited.resized(4, 5)
        assertEquals(20, wider.desks.size)
        assertEquals(1, wider.desks.count { !it.found })
        assertEquals(RoomScale(1f, 1.5f, 9f, 6f), wider.scale) // 2m와 1.5m 간격을 지킨다.
        val narrower = wider.resized(3, 3)
        assertEquals(9, narrower.desks.size)
        assertEquals(setOf(1), narrower.aisles)
        assertEquals(RoomScale(1f, 1.5f, 5f, 4.5f), narrower.scale)
    }
}
