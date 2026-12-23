package com.nyangi.proctor.live

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.layout.group
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 좌석 하나의 폭(m). */
private const val SEAT_WIDTH = 0.6
private const val MOST_SEATS = 4

/** 줄 사이가 이보다 좁으면(m) 사람이 앉을 수 없다. */
private const val ROW_GAP = 0.7

/** 책상을 줄과 칸에서 이만큼(m) 어긋나게 놓는 일은 흔하다. */
private const val CARELESS = 0.12

/** 칸 사이가 이만큼(m) 비면 사람이 지나다니는 통로다. */
private const val AISLE = 0.45

/** 줄이나 칸을 하나 늘릴 때의 벌점. 책상 하나를 버리는 벌점(7)보다 작아서 책상이 하나뿐인 줄도 살린다. */
private const val LINE = 5.0

/** 구조도의 칸 하나가 방 어디에 있는지. desk가 null이면 아직 책상을 찾지 못한 칸이다. */
class GridCell(val row: Int, val col: Int, val u: Double, val v: Double, val width: Double, val desk: MappedDesk?)

/** 찾은 책상을 줄과 칸으로 묶은 것. 줄은 앞에서부터, 칸은 왼쪽부터다. */
class RoomGrid(val rows: List<Double>, val cols: List<Double>, val widths: List<Double>, val cells: List<GridCell>, val aisles: Set<Int>) {
    /** 책상마다 몇 명이 앉는지. */
    fun seatsOf(cell: GridCell) = ((cell.desk?.width ?: cell.width) / SEAT_WIDTH).roundToInt().coerceIn(1, MOST_SEATS)

    val rowGap get() = rows.zipWithNext { a, b -> b - a }.middle() ?: 1.2
    val colGap get() = cols.zipWithNext { a, b -> b - a }.middle() ?: (widths.middle() ?: 1.3) + 0.6

    fun toLayout() = ClassroomLayout(
        rows.size, cols.size, cells.map { Desk(it.row, it.col, seatsOf(it), found = it.desk != null) }, aisles,
    )
}

/** 믿을 수 있는 책상만 줄과 칸으로 묶는다. 책상이 없으면 null이다. */
fun gridOf(all: List<MappedDesk>): RoomGrid? {
    val desks = all.filter { it.sure }
    if (desks.isEmpty()) return null
    val usual = checkNotNull(desks.map { it.width }.middle())
    val rows = lines(desks, { it.v }, { it.sv }, ROW_GAP) { gap -> if (gap <= 0) 0.0 else 3 * min(4.0, sq((gap - 1.2) / 0.5)) }
    val cols = lines(desks, { it.u }, { it.su }, max(0.5, 0.75 * usual)) { 0.0 }
    if (rows.isEmpty() || cols.isEmpty()) return null

    fun nearest(of: List<Double>, x: Double) = of.indices.minBy { abs(of[it] - x) }
    val widths = cols.indices.map { c -> desks.filter { nearest(cols, it.u) == c }.map { it.width }.middle() ?: usual }
    val placed = HashMap<Pair<Int, Int>, MappedDesk>()
    // 자리가 확실한 책상부터 넣는다. 한 칸에는 하나만 들어간다.
    for (d in desks.sortedBy { hypot(it.su, it.sv) }) {
        val row = nearest(rows, d.v)
        val col = nearest(cols, d.u)
        if (abs(rows[row] - d.v) > 0.5 || abs(cols[col] - d.u) > 0.5 * max(widths[col], usual)) continue
        placed.putIfAbsent(row to col, d)
    }
    val cells = rows.indices.flatMap { r ->
        cols.indices.map { c -> placed[r to c].let { GridCell(r, c, it?.u ?: cols[c], it?.v ?: rows[r], it?.width ?: widths[c], it) } }
    }
    val free = cols.indices.drop(1).map { c -> cols[c] - widths[c] / 2 - (cols[c - 1] + widths[c - 1] / 2) }
    return RoomGrid(rows, cols, widths, cells, free.indices.filter { free[it] > AISLE }.toSet())
}

private fun lines(desks: List<MappedDesk>, at: (MappedDesk) -> Double, spread: (MappedDesk) -> Double, least: Double, gapCost: (Double) -> Double) =
    group(desks.map(at).toDoubleArray(), desks.map { hypot(spread(it), CARELESS) }.toDoubleArray(), null, least, LINE, gapCost).groups.map { it.mean }

private fun List<Double>.middle() = if (isEmpty()) null else sorted()[size / 2]

private fun sq(x: Double) = x * x
