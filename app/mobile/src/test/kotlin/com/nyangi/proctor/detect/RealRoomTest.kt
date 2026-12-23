package com.nyangi.proctor.detect

import com.nyangi.proctor.layout.LayoutSolution
import com.nyangi.proctor.layout.LayoutSolver
import com.nyangi.proctor.layout.PhotoPose
import com.nyangi.proctor.layout.axes
import com.nyangi.proctor.layout.rad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 실제 교실에서 찾은 상자로 푼다. 보통 카메라로 찍은 사진이라 센서값이 없어서, 화각과 기울기는
 * 사진 속 책상 배열에서 거꾸로 구한 값을 쓴다. 휴대폰에서 센서까지 쓴 결과를 대신하지는 못한다.
 */
class RealRoomTest {
    private val boxes = boxesForLayout(listOf(PhotoDetections(773, 580, realRoom.map { Detection(it.first, .9f, true) }))).single()
    private val truth = boxes.map { box -> realRoom.first { it.first == box }.second }

    private fun solve(pitch: Double, fov: Float, rows: Int?, cols: Int?): LayoutSolution {
        val (right, down, forward) = axes(yaw = .0, pitch = rad(pitch), roll = rad(-1.5))
        return LayoutSolver.solve(listOf(PhotoPose(right, down, forward)), boxes.map { sightingOf(0, it, 773, 580, fov) }, rows, cols)!!
    }

    private fun LayoutSolution.placed() = truth.indices.count { truth[it] != null && cells[it] == truth[it] }

    @Test
    fun `most desks land in their seats even if the angles are a little off`() {
        for ((pitch, fov) in listOf(-17.25 to 75f, -15.25 to 75f, -19.25 to 75f, -17.25 to 69f, -17.25 to 82f)) {
            val solution = solve(pitch, fov, 7, 5)
            assertTrue("기울기 $pitch, 화각 $fov: ${solution.placed()}/33", solution.placed() >= 31)
            assertNull("교탁은 책상이 아니다", solution.cells[truth.indexOf(null)])
        }
    }

    @Test
    fun `row and column counts are found without help`() {
        val solution = solve(-17.25, 75f, null, null)
        assertEquals(7 to 5, solution.rowCenters.size to solution.colCenters.size)
        assertTrue("${solution.placed()}/33", solution.placed() >= 31)
    }
}
