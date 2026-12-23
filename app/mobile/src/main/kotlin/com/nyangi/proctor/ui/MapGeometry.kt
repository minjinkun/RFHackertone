package com.nyangi.proctor.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.PatrolLeg
import kotlin.math.floor

private const val AISLE = 0.55f
private const val MIN_ROW = 1.0f
private const val MAX_ROW = 1.6f

/**
 * 구조도를 화면의 어디에 그릴지 계산한다. 교탁이 아래라서 row가 커질수록 위로 간다.
 *
 * 통로와 긴 책상 때문에 칸 간격이 서로 다르므로, 칸 사이의 좌표는 두 칸의 가운데를 이어서 구한다.
 * [head]는 맨 뒷줄 위에, [side]는 양옆에 비워 두는 자리다.
 */
class MapGeometry(
    private val layout: ClassroomLayout,
    val area: Size,
    podium: Float,
    maxPitch: Float,
    private val head: Float = 0f,
    private val side: Float = 0f,
) {
    private val widths = List(layout.cols) { c ->
        0.35f + 0.65f * (layout.desks.filter { it.col == c }.maxOfOrNull(Desk::seats) ?: 1)
    }
    private val gaps = List(layout.cols) { c -> if (c in layout.aisles && c < layout.cols - 1) AISLE else 0f }
    private val units = widths.sum() + gaps.sum()
    // 화면을 돌리는 순간처럼 자리가 거의 없어도 크기가 음수가 되지 않게 한다.
    private val rowsHeight = (area.height - podium * 1.35f - head).coerceAtLeast(1f)

    /** 1인 책상 한 칸의 폭. */
    val pitch = minOf((area.width - side * 2).coerceAtLeast(1f) / units, rowsHeight / (layout.rows * MIN_ROW), maxPitch)
    private val rowPitch = (rowsHeight / layout.rows).coerceIn(pitch * MIN_ROW, pitch * MAX_ROW)
    private val left = (area.width - units * pitch) / 2
    private val top = head + (rowsHeight - rowPitch * layout.rows) / 2

    private val starts = List(layout.cols) { c -> left + (widths.take(c).sum() + gaps.take(c).sum()) * pitch }
    private val centers = List(layout.cols) { c -> starts[c] + widths[c] * pitch / 2 }
    private val firstRow = top + rowPitch * (layout.rows - 0.5f)

    val podium = Rect(
        Offset(left + units * pitch * 0.28f, top + rowPitch * layout.rows + podium * 0.35f),
        Size(units * pitch * 0.44f, podium),
    )

    fun cell(row: Int, col: Int) = Rect(
        starts[col],
        firstRow - (row + 0.5f) * rowPitch,
        starts[col] + widths[col] * pitch,
        firstRow - (row - 0.5f) * rowPitch,
    )

    fun point(p: GridPoint): Offset {
        val c = floor(p.x).toInt().coerceIn(0, (layout.cols - 2).coerceAtLeast(0))
        val gap = if (layout.cols > 1) centers[c + 1] - centers[c] else pitch
        return when {
            p.x < 0 -> Offset(centers.first() + p.x * pitch, rowY(p.y))
            p.x > layout.cols - 1 -> Offset(centers.last() + (p.x - layout.cols + 1) * pitch, rowY(p.y))
            else -> Offset(centers[c] + (p.x - c) * gap, rowY(p.y))
        }
    }

    private fun rowY(y: Float) = firstRow - y * rowPitch

    /** 책상 사각형. 의자는 그 위에 놓인다. */
    fun desk(row: Int, col: Int): Rect {
        val cell = cell(row, col)
        val block = minOf(rowPitch * 0.86f, pitch * 1.15f)
        val bottom = cell.center.y + block / 2
        return Rect(cell.left + pitch * 0.1f, bottom - block * 0.52f, cell.right - pitch * 0.1f, bottom)
    }

    /** 책상 안에서 [index]번째 좌석의 자리. */
    fun seat(desk: Desk, index: Int): Rect {
        val r = desk(desk.row, desk.col)
        val w = r.width / desk.seats
        return Rect(r.left + w * index, r.top, r.left + w * (index + 1), r.bottom)
    }

    fun chair(desk: Desk, index: Int): Rect {
        val s = seat(desk, index)
        val h = s.height * 0.86f
        val w = minOf(h * 0.74f, s.width * 0.6f)
        val bottom = s.top - s.height * 0.1f
        return Rect(s.center.x - w / 2, bottom - h, s.center.x + w / 2, bottom)
    }

    /** [col]번 칸과 그 오른쪽 칸 사이의 가운데. */
    fun boundary(col: Int) = starts[col] + (widths[col] + gaps[col] / 2) * pitch

    fun cellAt(p: Offset): Pair<Int, Int>? {
        for (row in 0 until layout.rows) for (col in 0 until layout.cols) if (cell(row, col).contains(p)) return row to col
        return null
    }

    fun boundaryAt(x: Float): Int? = (0 until layout.cols - 1).minByOrNull { kotlin.math.abs(boundary(it) - x) }
        ?.takeIf { kotlin.math.abs(boundary(it) - x) < pitch * 0.6f }

    /** 순찰 경로를 잇는 점. 비워 둔 [head]와 [side], 표시한 통로로만 지나가서 책상과 겹치지 않는다. */
    fun patrol(legs: List<PatrolLeg>): List<Offset> {
        if (legs.isEmpty()) return emptyList()
        val back = top - head / 2
        val front = podium.top - desk(0, 0).bottom
        // 교탁을 오가는 길과 통로에서 통로로 건너가는 길이 겹치지 않게 높이를 나눈다.
        val near = podium.top - front * 0.3f
        val far = podium.top - front * 0.7f
        fun x(i: Int): Float {
            val gap = legs[i].gap
            val middle = when (gap) {
                -1 -> left - side / 2
                layout.cols - 1 -> boundary(gap) + side / 2
                else -> boundary(gap)
            }
            // 같은 길을 되돌아오면 두 줄로 나란히 그린다.
            return if (legs.count { it.gap == gap } == 1) middle else middle + (if (legs[i].toBack) -side else side) / 4
        }
        return buildList {
            add(Offset(podium.center.x - side / 2, podium.top))
            add(Offset(podium.center.x - side / 2, near))
            for (i in legs.indices) {
                val low = if (i == 0 || i == legs.lastIndex) near else far
                val ends = listOf(Offset(x(i), low), Offset(x(i), back))
                addAll(if (legs[i].toBack) ends else ends.reversed())
            }
            add(Offset(podium.center.x + side / 2, near))
            add(Offset(podium.center.x + side / 2, podium.top))
        }
    }

    val rowsTop get() = top
    val rowsBottom get() = top + rowPitch * layout.rows
}
