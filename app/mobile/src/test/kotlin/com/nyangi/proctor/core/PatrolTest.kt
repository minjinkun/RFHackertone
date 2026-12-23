package com.nyangi.proctor.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PatrolTest {
    private fun ClassroomLayout.steps() = patrol().map { it.gap to it.toBack }

    @Test
    fun `왼쪽 끝부터 통로마다 앞뒤를 번갈아 걷는다`() {
        assertEquals(listOf(-1 to true, 1 to false, 5 to true, 7 to false), Samples.large.steps())
    }

    @Test
    fun `뒤쪽에서 끝나면 마지막 길을 되돌아 내려온다`() {
        assertEquals(listOf(-1 to true, 1 to false, 3 to true, 3 to false), gridLayout(3, 4).copy(aisles = setOf(1)).steps())
    }

    @Test
    fun `통로 표시가 없으면 바깥쪽만 돈다`() {
        assertEquals(listOf(-1 to true, 3 to false), Samples.small.steps())
        assertTrue(Samples.small.patrolWords().startsWith("바깥쪽만"))
    }

    @Test
    fun `어떤 구조도든 모든 통로를 지나고 앞쪽에서 끝난다`() {
        for (cols in 1..8) for (bits in 0 until (1 shl (cols - 1))) {
            val aisles = (0 until cols - 1).filterTo(HashSet()) { bits shr it and 1 == 1 }
            val legs = gridLayout(2, cols).copy(aisles = aisles).patrol()
            assertEquals(aisles + setOf(-1, cols - 1), legs.map { it.gap }.toSet())
            assertEquals(legs.indices.map { it % 2 == 0 }, legs.map { it.toBack })
            assertTrue(!legs.last().toBack)
        }
    }

    @Test
    fun `책상이 없으면 경로도 없고 범위를 벗어난 통로는 무시한다`() {
        assertTrue(ClassroomLayout(0, 0, emptyList()).patrol().isEmpty())
        assertTrue(gridLayout(1, 1).run { copy(desks = desks.map { it.copy(found = false) }) }.patrol().isEmpty())
        assertEquals(gridLayout(2, 3).steps(), gridLayout(2, 3).copy(aisles = setOf(2, 9)).steps())
    }

    @Test
    fun `통로는 양옆 좌석 번호로 부른다`() {
        assertEquals("교탁에서 왼쪽 끝, 2·3번 사이, 6·7번 사이, 오른쪽 끝 순서로 돌고 돌아옵니다", Samples.large.patrolWords())
        assertEquals("교탁에서 왼쪽 끝, 3·4번 사이, 6·7번 사이, 오른쪽 끝 순서로 돌고 돌아옵니다", Samples.longDesks.patrolWords())
    }
}
