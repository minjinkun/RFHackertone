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

/** 가운데 칸의 책상 수가 다른 칸의 이 비율보다 적으면 칸으로 보지 않는다. */
private const val FEW = 0.35

/** 줄이나 칸을 하나 늘릴 때의 벌점. 책상 하나를 버리는 벌점(7)보다 작아서 책상이 하나뿐인 줄도 살린다. */
private const val LINE = 5.0

/** 구조도의 칸 하나가 방 어디에 있는지. desk가 null이면 아직 책상을 찾지 못한 칸이다. */
class GridCell(val row: Int, val col: Int, val u: Double, val v: Double, val width: Double, val desk: MappedDesk?)

/** 찾은 책상을 줄과 칸으로 묶은 것. 줄은 앞에서부터, 칸은 왼쪽부터다. */
class RoomGrid(val rows: List<Double>, val cols: List<Double>, val widths: List<Double>, val cells: List<GridCell>, val aisles: Set<Int>) {
    /** 책상마다 몇 명이 앉는지. */
    fun seatsOf(cell: GridCell) = (cell.width / SEAT_WIDTH).roundToInt().coerceIn(1, MOST_SEATS)

    val rowGap get() = rows.zipWithNext { a, b -> b - a }.middle() ?: 1.2
    val colGap get() = cols.zipWithNext { a, b -> b - a }.middle() ?: ((widths.middle() ?: 1.3) + 0.6)

    fun toLayout() = ClassroomLayout(
        rows.size, cols.size, cells.map { Desk(it.row, it.col, seatsOf(it), found = it.desk != null) }, aisles,
    )
}

/** 책상이나, 묶여 잡힌 책상을 나눈 조각. */
private class Piece(val desk: MappedDesk, val u: Double, val v: Double, val width: Double) {
    val left get() = u - width / 2
    val right get() = u + width / 2
}

/** 믿을 수 있는 책상만 줄과 칸으로 묶는다. 책상이 없으면 null이다. */
fun gridOf(all: List<MappedDesk>): RoomGrid? {
    val desks = all.filter { it.sure }
    if (desks.isEmpty()) return null
    val pieces = desks.flatMap { split(it, desks) }
    val usual = checkNotNull(pieces.map { it.width }.middle())
    val rows = lines(pieces, { it.v }, { it.desk.sv }, ROW_GAP) { gap -> if (gap <= 0) 0.0 else 3 * min(4.0, sq((gap - 1.1) / 0.5)) }
    val cols = withoutStray(apart(lines(pieces, { it.u }, { it.desk.su }, max(0.4, 0.7 * usual)) { 0.0 }, pieces), pieces)
    if (rows.isEmpty() || cols.isEmpty()) return null

    fun row(p: Piece) = rows.indices.minBy { abs(rows[it] - p.v) }
    // 폭이 다른 책상이 한 칸에 섞여 한쪽으로 붙어 있어도 가장 많이 겹치는 칸이다.
    fun col(p: Piece) = cols.indices.minBy { c -> abs(cols[c] - p.u) }
    val widths = cols.indices.map { c -> pieces.filter { col(it) == c }.map { it.width }.middle() ?: usual }
    val placed = HashMap<Pair<Int, Int>, Piece>()
    // 자리가 확실한 책상부터 넣는다. 한 칸에는 하나만 들어간다.
    for (p in pieces.sortedBy { hypot(it.desk.su, it.desk.sv) }) {
        val row = row(p)
        val col = col(p)
        if (abs(rows[row] - p.v) > 0.5 || abs(cols[col] - p.u) > 0.5 * max(widths[col], usual)) continue
        placed.putIfAbsent(row to col, p)
    }
    val cells = rows.indices.flatMap { r ->
        cols.indices.map { c ->
            val p = placed[r to c]
            // 폭은 조금씩 다르게 재지므로, 확실히 다른 책상만 그 폭으로 하고 나머지는 같은 칸의 가운데값을 쓴다.
            val width = if (p != null && abs(p.width - widths[c]) > 0.35) p.width else widths[c]
            GridCell(r, c, p?.u ?: cols[c], p?.v ?: rows[r], width, p?.desk)
        }
    }
    val free = cols.indices.drop(1).map { c -> cols[c] - widths[c] / 2 - (cols[c - 1] + widths[c - 1] / 2) }
    return RoomGrid(rows, cols, widths, cells, free.indices.filter { free[it] > AISLE }.toSet())
}

/**
 * 멀리 있는 줄에서는 나란히 붙은 책상이 하나로 묶여 잡힌다. 다른 줄의 같은 자리에 좁은 책상이 나란히 있으면
 * 그 폭으로 나눈다. 원래 넓은 책상은 그대로 둔다.
 */
private fun split(desk: MappedDesk, all: List<MappedDesk>): List<Piece> {
    val left = desk.u - desk.width / 2
    val whole = listOf(Piece(desk, desk.u, desk.v, desk.width))
    val narrow = all.filter { it.width < 0.72 * desk.width && it.u > left && it.u < left + desk.width }
    if (narrow.size < 3) return whole
    val each = checkNotNull(narrow.map { it.width }.middle())
    val count = (desk.width / each).roundToInt()
    if (count < 2 || abs(desk.width / each - count) > 0.35) return whole
    val part = desk.width / count
    // 나눈 조각마다 다른 줄에 짝이 있어야 한다. 짝이 없으면 폭이 다른 책상이 섞인 것이다.
    val pieces = List(count) { Piece(desk, left + (it + 0.5) * part, desk.v, part) }
    return if (pieces.all { p -> narrow.any { abs(it.u - p.u) < 0.35 * part } }) pieces else whole
}

private fun lines(pieces: List<Piece>, at: (Piece) -> Double, spread: (Piece) -> Double, least: Double, gapCost: (Double) -> Double) =
    group(pieces.map(at).toDoubleArray(), pieces.map { hypot(spread(it), CARELESS) }.toDoubleArray(), null, least, LINE, gapCost).groups.map { it.mean }

/** 옆 칸의 책상과 겹치는 칸은 잘못 나뉜 것이다. 2인용과 4인용이 한 칸에 섞이면 가운데가 달라서 생긴다. 책상이 적은 쪽을 뺀다. */
private fun apart(found: List<Double>, pieces: List<Piece>): List<Double> {
    val cols = found.toMutableList()
    while (cols.size > 1) {
        val own = cols.map { c -> pieces.filter { p -> cols.minBy { abs(it - p.u) } == c } }
        val widths = own.map { of -> of.map { it.width }.middle() ?: 0.0 }
        val i = (1 until cols.size).minBy { (cols[it] - cols[it - 1]) / max(0.1, widths[it] + widths[it - 1]) }
        if (cols[i] - cols[i - 1] > 0.38 * (widths[i] + widths[i - 1])) break
        cols.removeAt(if (own[i].size < own[i - 1].size) i else i - 1)
    }
    return cols
}

/** 가운데 칸인데 책상이 다른 칸보다 훨씬 적으면 통로에 잘못 잡힌 것이다. 양 끝 칸은 덜 비췄을 수 있어 그대로 둔다. */
private fun withoutStray(cols: List<Double>, pieces: List<Piece>): List<Double> {
    if (cols.size < 3) return cols
    val sizes = cols.map { c -> pieces.count { p -> cols.minBy { abs(it - p.u) } == c } }
    val usual = sizes.sorted()[sizes.size / 2]
    return cols.filterIndexed { i, _ -> i == 0 || i == cols.lastIndex || sizes[i] >= FEW * usual }
}

private fun List<Double>.middle() = if (isEmpty()) null else sorted()[size / 2]

private fun sq(x: Double) = x * x
