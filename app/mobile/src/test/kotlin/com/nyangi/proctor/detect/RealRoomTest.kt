package com.nyangi.proctor.detect

import com.nyangi.proctor.layout.Cell
import com.nyangi.proctor.layout.LayoutSolution
import com.nyangi.proctor.layout.LayoutSolver
import com.nyangi.proctor.layout.PhotoPose
import com.nyangi.proctor.layout.axes
import com.nyangi.proctor.layout.photoPose
import com.nyangi.proctor.layout.rad
import com.nyangi.proctor.layout.toLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 실제 교실에서 찾은 상자로 푼다. 보통 카메라로 찍은 사진이라 센서값이 없어서, 화각과 기울기는
 * 사진 속 책상 배열에서 거꾸로 구한 값을 쓴다. 휴대폰에서 센서까지 쓴 결과를 대신하지는 못한다.
 */
class RealRoomTest {
    private val truth = realRoom.map { it.second }

    private fun solve(pitch: Double, fov: Float, rows: Int?, cols: Int?, seen: List<Pair<Area, Cell?>> = realRoom): LayoutSolution {
        val boxes = boxesForLayout(listOf(PhotoDetections(773, 580, seen.map { Detection(it.first, .9f, true) }))).single()
        assertEquals(seen.map { it.first }, boxes)
        val (right, down, forward) = axes(yaw = .0, pitch = rad(pitch), roll = rad(-1.5))
        return LayoutSolver.solve(listOf(PhotoPose(right, down, forward)), boxes.map { sightingOf(0, it, 773, 580, fov) }, rows, cols)!!
    }

    private fun LayoutSolution.placed() = truth.indices.count { truth[it] != null && cells[it] == truth[it] }

    @Test
    fun `most desks land in their seats even if the angles are a little off`() {
        for ((pitch, fov) in listOf(-17.25 to 75f, -15.25 to 75f, -19.25 to 75f, -17.25 to 69f, -17.25 to 82f)) {
            val solution = solve(pitch, fov, 7, 5)
            assertTrue("기울기 $pitch, 화각 $fov: ${solution.placed()}/33", solution.placed() >= 31)
        }
    }

    /** 학생에 가려 뒷줄이 안 보여도 앞줄은 제자리에 있고, 넣은 줄 수만큼 뒤에 빈 줄이 남아야 한다. */
    @Test
    fun `hidden back rows are left blank`() {
        for (hidden in 1..3) {
            val seen = realRoom.filter { (_, cell) -> cell == null || cell.row < 7 - hidden }
            val solution = solve(-17.25, 75f, 7, 5, seen)
            assertTrue(seen.indices.all { seen[it].second == null || seen[it].second == solution.cells[it] })
            val layout = solution.toLayout()
            assertEquals(7 to 5, layout.rows to layout.cols)
            assertTrue(layout.desks.filter { it.row >= 7 - hidden }.none { it.found })
        }
    }

    /** 줄·칸 수를 모르면 맨 뒤에 한 줄이 더 나올 때가 있다. */
    @Test
    fun `counts are close without help`() {
        val solution = solve(-17.25, 75f, null, null)
        assertEquals(5, solution.colCenters.size)
        assertTrue(solution.rowCenters.size in 7..8)
        assertTrue("${solution.placed()}/33", solution.placed() >= 31)
    }

    /**
     * 자리를 아는 상자 가운데 제자리에 놓인 비율. 한 번만 풀면 아슬아슬하게 맞은 것을 모르니,
     * 상자를 사진 크기의 0.15%쯤 흔들며 여러 번 풀어 평균을 낸다.
     */
    private fun share(photos: List<RealPhoto>, rows: Int?, cols: Int?): Double {
        val random = java.util.Random(7)
        fun shake(v: Float) = if (v <= .005f || v >= .995f) v else v + (random.nextGaussian() * .0015).toFloat()
        val trials = List(12) {
            photos.map { p -> p.desks.map { (a, seat) -> Area(shake(a.left), shake(a.top), shake(a.right), shake(a.bottom)) to seat } }
        }
        return trials.parallelStream().mapToDouble { desks -> shareOnce(photos, desks, rows, cols) }.average().asDouble
    }

    private fun shareOnce(photos: List<RealPhoto>, desks: List<List<Pair<Area, Cell?>>>, rows: Int?, cols: Int?): Double {
        val boxes = boxesForLayout(photos.mapIndexed { i, p -> PhotoDetections(p.width, p.height, desks[i].map { Detection(it.first, .9f, true) }) })
        val sightings = boxes.flatMapIndexed { i, own -> own.map { sightingOf(i, it, photos[i].width, photos[i].height, photos[i].fovDeg) } }
        val seats = boxes.flatMapIndexed { i, own -> own.map { box -> desks[i].first { it.first == box }.second } }
        val solution = LayoutSolver.solve(photos.map { photoPose(it.rotation) }, sightings, rows, cols)!!
        val known = seats.indices.filter { seats[it] != null }
        return known.count { solution.cells[it] == seats[it] }.toDouble() / known.size
    }

    @Test
    fun `the aisle of a real lecture room is found`() {
        for (photos in listOf(roomB, roomBSingle)) {
            val boxes = boxesForLayout(photos.map { p -> PhotoDetections(p.width, p.height, p.desks.map { Detection(it.first, .9f, true) }) })
            val sightings = boxes.flatMapIndexed { i, own -> own.map { sightingOf(i, it, photos[i].width, photos[i].height, photos[i].fovDeg) } }
            assertEquals(setOf(2), LayoutSolver.solve(photos.map { photoPose(it.rotation) }, sightings, 11, 6)!!.toLayout().aisles)
        }
    }

    @Test
    fun `app photos of real lecture rooms become the right layout`() {
        val sets = listOf(
            Triple("A", roomA, 4 to 4), Triple("A 0.5배", roomAWide, 4 to 4),
            Triple("B", roomB, 11 to 6), Triple("B 한 장", roomBSingle, 11 to 6),
        )
        val shares = sets.flatMap { (name, photos, size) ->
            listOf(name to share(photos, size.first, size.second), "$name 자동" to share(photos, null, null))
        }.toMap()
        println(shares.entries.joinToString("\n") { (name, share) -> "실제 강의실 $name: 제자리 ${"%.1f".format(share * 100)}%" })
        assertTrue("$shares", shares.values.all { it >= .75 })
        assertTrue("$shares", shares.values.average() >= .87)
    }
}
