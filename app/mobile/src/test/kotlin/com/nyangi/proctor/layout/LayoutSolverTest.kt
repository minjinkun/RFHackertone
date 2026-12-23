package com.nyangi.proctor.layout

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutSolverTest {
    /** 긴 책상은 책상 수가 적어 교실마다 결과가 크게 달라서 더 많이 만든다. */
    private fun roomCount(kind: RoomKind) = if (kind == RoomKind.LONG || kind == RoomKind.WIDE) 60 else 24

    /**
     * 기준은 실제 사진(RealRoomTest)이고, 여기서는 여러 모양의 교실에서 크게 무너지지 않는지만 본다.
     * 가상 교실은 엉뚱한 상자가 사진마다 세 개씩 섞이고 크기도 제각각이라 실제보다 어렵다.
     */
    private fun check(rates: List<Double>, hiddenRows: Int = 0) {
        val random = Random(47)
        val report = StringBuilder()
        var worst = 1.0
        for (kind in RoomKind.entries) for (rate in rates) {
            val photos = List(roomCount(kind)) { random.photograph(kind, rate, random.uniform(-PI, PI)).without(hiddenRows) }
            val share = photos.parallelStream().mapToDouble { it.placed(it.solve(kind.rows, kind.xs.size)) }.average().asDouble
            report.appendLine("$kind 가려진 줄 $hiddenRows 장당 인식률 $rate: 제자리 ${"%.1f".format(share * 100)}%")
            worst = minOf(worst, share)
        }
        println(report)
        assertTrue(report.toString(), worst >= .6)
    }

    @Test
    fun `known counts put most seen desks in place`() = check(listOf(.7, .95))

    /** 앞사람에 가려 맨 뒷줄이 안 찍혔는데 감독관이 진짜 줄 수를 넣은 경우. */
    @Test
    fun `hidden back row does not disturb the rows in front`() = check(listOf(.85), hiddenRows = 1)

    @Test
    fun `layout has every cell with seats`() {
        val expectedSeats = mapOf(RoomKind.SMALL to 1, RoomKind.FLAT to 1, RoomKind.LONG to 3, RoomKind.PAIR to 2, RoomKind.WIDE to 3, RoomKind.STAIRS to 1)
        for (kind in RoomKind.entries) {
            val random = Random(5)
            val layouts = List(9) { random.photograph(kind, .85).solve(kind.rows, kind.xs.size)!!.toLayout() }
            for (layout in layouts) {
                assertEquals(kind.rows * kind.xs.size, layout.desks.map { it.row to it.col }.toSet().size)
            }
            val desks = layouts.flatMap { it.desks }
            assertTrue("$kind 좌석", desks.count { it.seats == expectedSeats[kind] } >= .85 * desks.size)
        }
    }

    @Test
    fun `desks nobody saw are marked not found`() {
        val photos = Random(5).photograph(RoomKind.SMALL, .85)
        val hidden = Cell(1, 2)
        val shown = VirtualPhotos(photos.rotations, photos.shots.filter { it.desk != null && it.desk.cell != hidden }, photos.desks)
        val missing = shown.solve(3, 4)!!.toLayout().desks.filterNot { it.found }.map { Cell(it.row, it.col) }
        assertTrue("$missing", hidden in missing)
    }

    @Test
    fun `too few desks give no layout`() {
        val photos = Random(5).photograph(RoomKind.SMALL, .85)
        assertNull(LayoutSolver.solve(photos.rotations.map(::photoPose), photos.sightings.take(3), 3, 4))
        assertNull(LayoutSolver.solve(photos.rotations.map(::photoPose), photos.sightings.take(5), 6, 8))
        assertNull(LayoutSolver.solve(emptyList(), emptyList(), null, null))
    }

    /** 벽만 찍힌 사진이 섞여도 멈추지 않고 나머지로 풀어야 한다. */
    @Test(timeout = 20_000)
    fun `a photo without desks is ignored`() {
        val photos = Random(5).photograph(RoomKind.SMALL, .95)
        val solution = LayoutSolver.solve(photos.rotations.map(::photoPose), photos.sightings.filter { it.photo != 0 }, 3, 4)
        assertEquals(3 to 4, solution!!.rowCenters.size to solution.colCenters.size)
    }

    /** 북쪽(y)을 보며 똑바로 든 휴대폰. 어느 쪽을 위로 들어도 사진 방향은 같아야 한다. */
    @Test
    fun `photo stays upright however the phone is held`() {
        for (quarter in 0..3) {
            // 화면을 보는 사람 쪽에서 반시계로 돌린다.
            val a = quarter * PI / 2
            val x = doubleArrayOf(cos(a), .0, sin(a))
            val y = doubleArrayOf(-sin(a), .0, cos(a))
            val z = doubleArrayOf(.0, -1.0, .0)
            val rotation = FloatArray(9) { listOf(x, y, z)[it % 3][it / 3].toFloat() }
            assertEquals(quarter, uprightQuarter(rotation))
            val pose = photoPose(rotation)
            assertArrayEquals(doubleArrayOf(1.0, .0, .0), pose.right, 1e-6)
            assertArrayEquals(doubleArrayOf(.0, .0, -1.0), pose.down, 1e-6)
            assertArrayEquals(doubleArrayOf(.0, 1.0, .0), pose.forward, 1e-6)
        }
    }

    @Test
    fun `front is halfway between the outer photos even across south`() {
        fun facing(deg: Double) = PhotoPose(DoubleArray(3), DoubleArray(3), doubleArrayOf(sin(rad(deg)), cos(rad(deg)), .0))
        val yaws = facingFront(listOf(facing(160.0), facing(-170.0), facing(-140.0))).map { it.yaw * 180 / PI }
        assertArrayEquals(doubleArrayOf(-30.0, .0, 30.0), yaws.toDoubleArray(), 1e-6)
    }
}
