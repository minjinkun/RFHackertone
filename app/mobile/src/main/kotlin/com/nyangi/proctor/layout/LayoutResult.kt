package com.nyangi.proctor.layout

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * 카메라가 책상 면보다 높은 만큼(m). 휴대폰을 가슴에서 눈 사이 높이로 들었을 때의 어림값이다.
 * 실제 강의실 두 곳의 줄 간격으로 거꾸로 구하니 0.75쯤이었다.
 */
const val CAMERA_ABOVE_DESK_M = 0.8

private const val SEAT_WIDTH_M = 0.6

/**
 * 폭으로 어림하는 가장 많은 좌석 수. 4까지 올리면 3인용의 1/4이 4인용으로 나온다(가상 교실, 96% -> 73%).
 * 4인용은 감독관이 화면에서 바꾼다.
 */
private const val MAX_SEATS = 3

fun LayoutSolution.toLayout(): ClassroomLayout {
    val rows = rowCenters.size
    val cols = colCenters.size
    val usual = widths.values.toList().lowerMedian()
    val gaps = colCenters.zipWithNext { a, b -> b - a }
    val usualGap = gaps.lowerMedian() ?: 0.0
    val desks = List(rows * cols) { i ->
        val cell = Cell(i / cols, i % cols)
        // 폭은 조금씩 다르게 재지므로, 확실히 다른 책상만 그 폭으로 정하고 나머지는 같은 칸의 가운데값을 쓴다.
        val inCol = widths.filterKeys { it.col == cell.col }.values.toList().lowerMedian() ?: usual
        val own = widths[cell]
        val width = if (own != null && inCol != null && abs(ln(own / inCol)) > 0.45) own else inCol
        Desk(cell.row, cell.col, width?.let(::seatsFor) ?: 1, cell in found)
    }
    return ClassroomLayout(rows, cols, desks, gaps.indices.filter { gaps[it] > 1.5 * usualGap }.toSet())
}

private fun seatsFor(width: Double) = (width * CAMERA_ABOVE_DESK_M / SEAT_WIDTH_M).roundToInt().coerceIn(1, MAX_SEATS)

private fun List<Double>.lowerMedian() = if (isEmpty()) null else sorted()[(size - 1) / 2]
