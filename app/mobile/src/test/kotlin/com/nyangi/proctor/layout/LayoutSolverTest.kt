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
    /** 긴 책상은 책상 수가 적어 교실마다 결과가 크게 다르다. 30개로는 평균이 5%p 가까이 흔들린다. */
    private fun roomCount(kind: RoomKind) = if (kind == RoomKind.LONG) 300 else 60

    private fun check(model: BoxModel, misplaced: Double, least: Double) {
        val random = Random(47)
        val report = StringBuilder()
        var worst = 1.0
        for (kind in RoomKind.entries) for (rate in listOf(.7, .85)) {
            val photos = List(roomCount(kind)) { random.photograph(kind, rate, random.uniform(-PI, PI), model, misplaced) }
            val share = photos.parallelStream().mapToDouble { it.placed(it.solve(kind.rows, kind.xs.size)) }.average().asDouble
            report.appendLine("$model $kind 장당 인식률 $rate: 제자리 ${"%.1f".format(share * 100)}%")
            worst = minOf(worst, share)
        }
        println(report)
        assertTrue(report.toString(), worst >= least)
    }

    @Test
    fun `known counts put at least 87 percent of seen desks in place`() = check(BoxModel.CORNERS, misplaced = .07, least = .87)

    /**
     * 처음 가상 교실은 상자 가운데가 늘 책상 가운데라고 본다. 옆에서 비스듬히 본 실제 상자는 그렇지 않아서
     * 이 모델에 맞출수록 실제 사진에는 나빠진다. 상자가 예상과 달라도 크게 무너지지 않는지만 본다.
     */
    @Test
    fun `boxes of the first simulation still mostly work`() = check(BoxModel.BAR, misplaced = .04, least = .85)

    @Test
    fun `layout has every cell with aisles and seats`() {
        val expectedSeats = mapOf(RoomKind.SMALL to 1, RoomKind.FLAT to 1, RoomKind.LONG to 3, RoomKind.STAIRS to 1)
        for (kind in RoomKind.entries) {
            val random = Random(5)
            val layouts = List(9) { random.photograph(kind, .85).solve(kind.rows, kind.xs.size)!!.toLayout() }
            for (layout in layouts) {
                assertEquals(kind.rows * kind.xs.size, layout.desks.map { it.row to it.col }.toSet().size)
            }
            assertTrue("$kind 통로 ${layouts.map { it.aisles }}", layouts.count { it.aisles == kind.aisles } >= 7)
            assertTrue("$kind 좌석", layouts.count { l -> l.desks.all { it.seats == expectedSeats[kind] } } >= 7)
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
