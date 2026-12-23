package com.nyangi.proctor.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.core.GridPoint
import kotlin.math.abs
import kotlin.math.floor

private const val AISLE = 0.55f

/** 보통 줄 간격. 1인 책상 폭의 몇 배인지. */
private const val ROW = 1.2f
private const val MIN_ROW = 0.72f
private const val MAX_ROW = 1.6f

/** 칸마다의 폭. 1인 책상이 1이다. */
private fun ClassroomLayout.widths() = List(cols) { c -> 0.35f + 0.65f * (desks.filter { it.col == c }.maxOfOrNull(Desk::seats) ?: 1) }

private fun ClassroomLayout.aisleWidths() = List(cols) { c -> if (c in aisles && c < cols - 1) AISLE else 0f }

/** 폭이 [width]일 때 책상 줄들이 차지할 높이. 남는 자리가 아니라 교실의 모양으로 정한다. */
fun ClassroomLayout.rowsHeight(width: Float, maxPitch: Float) = minOf(width / (widths().sum() + aisleWidths().sum()), maxPitch) * ROW * rows

/**
 * 구조도를 화면의 어디에 그릴지 계산한다. 교탁이 아래라서 row가 커질수록 위로 간다.
 *
 * 통로와 긴 책상 때문에 칸 간격이 서로 다르므로, 칸 사이의 좌표는 두 칸의 가운데를 이어서 구한다.
 * [head]는 맨 뒷줄 위에, [side]는 양옆에, [lead]는 왼쪽에만 더 비워 두는 자리다.
 */
class MapGeometry(
    private val layout: ClassroomLayout,
    val area: Size,
    podium: Float,
    maxPitch: Float,
    private val head: Float = 0f,
    private val side: Float = 0f,
    lead: Float = 0f,
) {
    private val widths = layout.widths()
    private val gaps = layout.aisleWidths()
    private val units = widths.sum() + gaps.sum()
    // 화면을 돌리는 순간처럼 자리가 거의 없어도 크기가 음수가 되지 않게 한다.
    private val rowsHeight = (area.height - podium * 1.35f - head).coerceAtLeast(1f)

    /** 1인 책상 한 칸의 폭. */
    val pitch = minOf((area.width - side * 2 - lead).coerceAtLeast(1f) / units, rowsHeight / (layout.rows * MIN_ROW), maxPitch)
    private val rowPitch = (rowsHeight / layout.rows).coerceIn(pitch * MIN_ROW, pitch * MAX_ROW)
    private val left = lead + (area.width - lead - units * pitch) / 2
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

    /** 걷는 길 위의 점. 비워 둔 [head]와 [side], 통로의 가운데에 놓아 책상과 겹치지 않게 한다. */
    fun walk(p: GridPoint) = Offset(
        when {
            p.x < 0 -> left - side / 2
            p.x > layout.cols - 1 -> boundary(layout.cols - 1) + side / 2
            abs(p.x % 1f - 0.5f) < 1e-3f && p.x.toInt() in layout.aisles -> boundary(p.x.toInt())
            else -> point(p).x
        },
        when {
            p.y < 0 -> (desk(0, 0).bottom + podium.top) / 2
            p.y > layout.rows - 1 -> top - head / 2
            else -> desk(0, 0).center.y - p.y * rowPitch
        },
    )

    private fun rowY(y: Float) = firstRow - y * rowPitch

    fun desk(row: Int, col: Int): Rect {
        val cell = cell(row, col)
        val half = minOf(rowPitch * 0.8f, pitch * 0.8f) / 2
        return Rect(cell.left + pitch * 0.07f, cell.center.y - half, cell.right - pitch * 0.07f, cell.center.y + half)
    }

    /** 책상 아래쪽 끝에서 앞줄 책상의 이름까지의 거리. */
    val nextName get() = desk(0, 0).height.let { rowPitch - it + it * 0.27f }

    /** 책상 안에서 [index]번째 좌석의 자리. */
    fun seat(desk: Desk, index: Int): Rect {
        val r = desk(desk.row, desk.col)
        val w = r.width / desk.seats
        return Rect(r.left + w * index, r.top, r.left + w * (index + 1), r.bottom)
    }

    /** [col]번 칸과 그 오른쪽 칸 사이의 가운데. */
    fun boundary(col: Int) = starts[col] + (widths[col] + gaps[col] / 2) * pitch

    fun cellAt(p: Offset): Pair<Int, Int>? {
        for (row in 0 until layout.rows) for (col in 0 until layout.cols) if (cell(row, col).contains(p)) return row to col
        return null
    }

    /** [strip]의 책상을 모두 둘러싼 네모. */
    fun strip(strip: Strip) = if (strip.isRow) {
        Rect(starts.first(), cell(strip.index, 0).top, cell(0, layout.cols - 1).right, cell(strip.index, 0).bottom)
    } else {
        cell(0, strip.index).run { Rect(left, rowsTop, right, rowsBottom) }
    }

    /** 왼쪽에 적은 줄 이름이나 위에 적은 칸 이름을 눌렀으면 그 줄이나 칸. */
    fun stripAt(p: Offset): Strip? = when {
        p.x < left && p.y >= rowsTop -> (0 until layout.rows).firstOrNull { p.y in cell(it, 0).run { top..bottom } }?.let { Strip(true, it) }
        p.y < rowsTop && p.x >= left -> (0 until layout.cols).firstOrNull { p.x in cell(0, it).run { left..right } }?.let { Strip(false, it) }
        else -> null
    }

    fun boundaryAt(x: Float): Int? = (0 until layout.cols - 1).minByOrNull { kotlin.math.abs(boundary(it) - x) }
        ?.takeIf { kotlin.math.abs(boundary(it) - x) < pitch * 0.6f }

    val rowsTop get() = top
    val rowsBottom get() = top + rowPitch * layout.rows
}
