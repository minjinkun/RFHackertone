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

/** 보통 교실의 줄 간격(m)과, 사람이 앉을 수 있는 가장 좁은 간격과 가장 넓은 간격. */
private const val USUAL_ROW = 1.15
private const val CLOSEST_ROW = 0.65
private const val WIDEST_ROW = 2.0

/** 책상을 칸에서 이만큼(m) 어긋나게 놓는 일은 흔하다. */
private const val CARELESS = 0.12

/** 칸 사이가 이만큼(m) 비면 사람이 지나다니는 통로다. */
private const val AISLE = 0.38

/** 모델이 자신 있게 책상이라고 하는 점수와, 의심스러운 점수. */
private const val CONFIDENT = 0.72
private const val DOUBTFUL = 0.6

/**
 * 옆 칸에 없는 줄을 하나 늘리거나 칸 안에서 줄을 하나 건너뛸 때마다 이만큼(m) 어긋난 것으로 친다. 책상 덩어리마다 반 줄쯤 앞뒤로
 * 밀려 있어도 앞줄은 앞줄끼리 짝이 맞게 한다. 한 줄 간격보다는 작아야 진짜로 한 줄 더 있는 칸을 살린다.
 */
private const val EXTRA_ROW = 1.4
private const val SKIPPED = 0.8

/** 칸 사이가 이보다 좁고(m) 앞뒤로 이만큼도(m) 어긋나지 않으면 붙여 놓은 책상이다. */
private const val ADJACENT = 0.3
private const val EVEN = 0.2

/** 가운데 칸의 책상 수가 다른 칸의 이 비율보다 적으면 칸으로 보지 않는다. */
private const val FEW = 0.35

/** 책상 가운데 이만큼이 같은 폭이면 모두 같은 책상을 쓰는 방이다. */
private const val ALIKE = 0.6

/** 같은 책상을 쓰는 방에서 폭이 이 배를 넘으면 붙은 책상 둘이다. */
private const val PAIR = 1.6

/** 책상이 몇 개 없는 끝 칸이 다른 칸에서 이만큼(m) 떨어져 있으면 방 바깥이다. */
private const val OUTSIDE = 2.6

/** 두 칸의 책상이 앞뒤로 이만큼(m) 안에 있으면 한 줄이다. 그런 줄이 [TWICE]번은 있어야 나란한 칸으로 본다. */
private const val SAME_LINE = 0.35
private const val TWICE = 2

/** 칸을 하나 늘릴 때의 벌점. 책상 하나를 버리는 벌점(7)보다 작아서 책상이 하나뿐인 칸도 살린다. */
private const val LINE = 5.0

/**
 * 구조도의 칸 하나가 방 어디에 있는지. desk가 null이면 아직 책상을 찾지 못한 칸이다. 붙은 책상이 묶여 잡혔으면 여러 칸이 같은 desk를 가진다.
 * width는 좌석을 셀 때 쓰는 폭이고 drawn은 눈앞의 책상에 그릴 폭이다.
 */
class GridCell(val row: Int, val col: Int, val u: Double, val v: Double, val width: Double, val desk: MappedDesk?, val drawn: Double = width)

/** 찾은 책상을 줄과 칸으로 묶은 것. 줄은 앞에서부터, 칸은 왼쪽부터다. */
class RoomGrid(val rows: Int, val cols: List<Double>, val widths: List<Double>, val cells: List<GridCell>, val aisles: Set<Int>, val rowGap: Double, private val lines: List<Line>) {
    /** 책상마다 몇 명이 앉는지. */
    fun seatsOf(cell: GridCell) = (cell.width / SEAT_WIDTH).roundToInt().coerceIn(1, MOST_SEATS)

    val colGap get() = cols.zipWithNext { a, b -> b - a }.middle() ?: ((widths.middle() ?: 1.3) + 0.6)

    /** [col]번 칸의 [row]번째 줄이 있을 만한 앞뒤 자리. 줄은 바깥까지 물어도 된다. */
    fun rowAt(row: Int, col: Int) = lines[col].rowAt(row)

    /** 책상을 못 찾은 칸도 있다고 보고 채운다. 여러 번 봐도 없던 [blank]의 (줄, 칸)만 비워 둔다. */
    fun toLayout(blank: Set<Pair<Int, Int>> = emptySet()) = ClassroomLayout(
        rows, cols.size,
        cells.map { (it.row to it.col !in blank).let { real -> Desk(it.row, it.col, seatsOf(it), found = real, guessed = real && it.desk == null) } },
        aisles,
    )
}

/** 책상이나, 묶여 잡힌 책상을 나눈 조각. */
class Piece(val desk: MappedDesk, val u: Double, val v: Double, val width: Double)

/** 앞에서부터 놓인 줄들. [at]은 줄마다의 앞뒤 자리이고 [order]는 줄 번호다. */
class Line(private val at: List<Double>, private val order: List<Int>, private val gap: Double) {
    val first get() = order.first()
    val last get() = order.last()

    /** [row]번째 줄이 있을 만한 자리. 줄 사이는 두 줄을 잇고, 바깥은 같은 간격으로 이어진다고 본다. */
    fun rowAt(row: Int): Double {
        val next = order.indexOfFirst { it >= row }
        return when {
            order.isEmpty() -> row * gap
            next == 0 -> at.first() - (first - row) * gap
            next < 0 -> at.last() + (row - last) * gap
            order[next] == row -> at[next]
            else -> at[next - 1] + (row - order[next - 1]).toDouble() / (order[next] - order[next - 1]) * (at[next] - at[next - 1])
        }
    }
}

/** 통로 없이 붙은 칸들의 덩어리에서, 나란히 놓인 책상 한 줄. 키는 칸 번호다. */
private class Bench(val pieces: Map<Int, Piece>) {
    val v = pieces.values.sumOf { it.v } / pieces.size
}

/**
 * 믿을 수 있는 책상만 줄과 칸으로 묶는다. 책상이 없으면 null이다.
 *
 * 통로 없이 붙은 덩어리마다 앞에서부터 줄을 세고, 옆 덩어리와 견주어 줄 번호를 맞춘다. 덩어리마다 줄이 반 줄쯤 어긋나 있거나
 * 벽 쪽 책상만 간격이 다른 강의실이 있어서, 방 전체를 한 번에 줄로 자르면 한 줄이 둘로 세어진다.
 */
fun gridOf(all: List<MappedDesk>): RoomGrid? {
    val desks = all.filter { it.sure }
    if (desks.isEmpty()) return null
    // 붙은 책상이 묶여 잡힌 것은 가운데가 칸 사이에 있으므로, 칸을 정한 다음에 넣는다.
    val (joined, alone) = desks.partition { it.joins(desks) }
    // 거의 모든 책상이 같은 폭인데 하나만 두 배로 넓으면, 붙은 책상 둘을 가까이서 보지 못해 하나로 안 것이다.
    val one = checkNotNull(desks.map { it.width }.middle())
    val alike = desks.count { it.width < 1.35 * one } > ALIKE * desks.size
    val single = alone.flatMap {
        if (alike && it.score >= DOUBTFUL && it.width / one in PAIR..2.4) listOf(-1, 1).map { side -> Piece(it, it.u + side * it.width / 4, it.v, it.width / 2) } else listOf(Piece(it, it.u, it.v, it.width))
    }
    val usual = checkNotNull(single.map { it.width }.middle())
    val found = group(
        single.map { it.u }.toDoubleArray(), single.map { hypot(it.desk.su, CARELESS) }.toDoubleArray(), null, max(0.4, 0.7 * usual), LINE,
    ).groups.map { it.mean }
    val kept = withoutShelves(withoutStray(apart(found, single), single), single)
    // 칸을 고른 다음, 그 칸에 든 책상들로 가운데를 다시 잰다.
    val cols = kept.map { c -> single.filter { nearest(kept, it.u) == c && abs(it.u - c) < 0.4 }.map { it.u }.middle() ?: c }
    if (cols.isEmpty()) return null

    // 모두 같은 책상이면 조금 넓게 잰 것은 옆 책상이 걸친 것이다. 좌석이 늘지 않게 같은 폭으로 센다.
    fun counted(width: Double) = if (alike && width < PAIR * one) min(width, 1.2 * one) else width
    val widths = cols.map { c -> counted(single.filter { nearest(cols, it.u) == c }.map { it.width }.middle() ?: usual) }
    val pieces = single + joined.flatMap { d ->
        val margin = 0.1 * d.width
        cols.indices.filter { cols[it] > d.u - d.width / 2 + margin && cols[it] < d.u + d.width / 2 - margin }.map { Piece(d, cols[it], d.v, widths[it]) }
    }
    // 칸에서 많이 벗어난 것은 통로에 잘못 잡힌 것이다.
    val own = cols.mapIndexed { i, c ->
        pieces.filter { nearest(cols, it.u) == c && abs(it.u - c) < 0.5 * max(widths[i], usual) }.sortedBy { it.v }
    }
    val gap = rowGap(own)
    val lines = own.map { withoutStuff(withoutDoubles(it, gap), usual, gap) }
    val free = cols.indices.drop(1).map { c -> cols[c] - widths[c] / 2 - (cols[c - 1] + widths[c - 1] / 2) }
    // 바로 붙어 있고 앞뒤 자리도 나란한 칸끼리 한 덩어리다.
    val blocks = cols.indices.fold(emptyList<List<Int>>()) { all, c ->
        if (c > 0 && free[c - 1] < ADJACENT && areEven(lines[c - 1], lines[c], gap)) all.dropLast(1) + listOf(all.last() + c) else all + listOf(listOf(c))
    }
    val benches = blocks.map { benchesOf(it, lines, gap) }
    val orders = withoutLoners(benches, alignRows(blocks.map { b -> b.sumOf { cols[it] } / b.size }, benches.map { b -> b.map { it.v } }, gap), usual, gap)
    val front = orders.flatten().filterNotNull().minOrNull() ?: return null
    val placed = HashMap<Pair<Int, Int>, Piece>()
    val spots = arrayOfNulls<Line>(cols.size)
    for ((k, block) in blocks.withIndex()) {
        val kept = benches[k].zip(orders[k]).mapNotNull { (bench, row) -> row?.let { bench to it - front } }
        for ((bench, row) in kept) for ((c, piece) in bench.pieces) placed[row to c] = piece
        // 이 칸의 책상이 빠진 줄은 붙어 있는 옆 책상의 자리로 짐작한다.
        for (c in block) spots[c] = Line(kept.map { (bench, _) -> bench.pieces[c]?.v ?: bench.v }, kept.map { it.second }, gap)
    }
    val rows = placed.keys.maxOf { it.first } + 1

    val cells = (0 until rows).flatMap { r ->
        cols.indices.map { c ->
            val p = placed[r to c]
            // 폭은 조금씩 다르게 재지므로, 확실히 다른 책상만 그 폭으로 하고 나머지는 같은 칸의 가운데값을 쓴다.
            // 옆 칸까지 덮는 폭은 사람이나 짐에 가려 잘못 잰 것이다.
            val fits = p != null && listOf(c - 1, c + 1).none { n -> n in cols.indices && abs(cols[n] - p.u) < (p.width + widths[n]) / 2 - 0.2 }
            val width = if (p != null && fits && abs(counted(p.width) - widths[c]) > 0.35) counted(p.width) else widths[c]
            GridCell(r, c, if (fits) p.u else cols[c], checkNotNull(spots[c]).rowAt(r), width, p?.desk, if (fits) p.width else width)
        }
    }
    return RoomGrid(rows, cols, widths, cells, free.indices.filter { free[it] > AISLE }.toSet(), gap, spots.map(::checkNotNull))
}

private fun nearest(of: List<Double>, x: Double) = of.minBy { abs(it - x) }

/** 앞뒤로 이웃한 책상 사이의 보통 거리. */
private fun rowGap(own: List<List<Piece>>): Double {
    val gaps = own.flatMap { line -> line.zipWithNext { a, b -> b.v - a.v } }.filter { it in CLOSEST_ROW..WIDEST_ROW }.sorted()
    return if (gaps.isEmpty()) USUAL_ROW else gaps[(gaps.size - 1) / 2]
}

/** 사람이 앉을 틈도 없이 앞뒤로 붙은 것은 한 책상을 두 번 잡은 것이다. 덜 믿을 만한 쪽을 뺀다. */
private fun withoutDoubles(line: List<Piece>, gap: Double): List<Piece> {
    val kept = line.toMutableList()
    while (kept.size > 1) {
        val i = (1 until kept.size).minBy { kept[it].v - kept[it - 1].v }
        if (kept[i].v - kept[i - 1].v > 0.6 * gap) break
        kept.removeAt(if (kept[i].desk.trust < kept[i - 1].desk.trust) i else i - 1)
    }
    return kept
}

/** 폭이 책상 같지 않거나 모델이 자신 없어 한 것. */
private fun Piece.isOdd(usual: Double) = width < 0.72 * usual || width > 1.5 * usual || desk.score < DOUBTFUL

/**
 * 칸의 맨 앞이나 맨 뒤에서 한 줄 넘게 떨어져 있는 이상한 것은 교탁이나 짐이다. 교탁은 책상처럼 잘 잡힐 때도 있다.
 * 앞줄은 처음 선 자리에서 잘 보이므로, 앞쪽으로 두 줄쯤 떨어져 혼자 있으면 교탁으로 본다.
 */
private fun withoutStuff(line: List<Piece>, usual: Double, gap: Double): List<Piece> {
    val kept = line.toMutableList()
    while (kept.size > 1 && (kept[1].v - kept[0].v).let { it > 1.5 * gap || it > 1.4 * gap && kept.first().isOdd(usual) }) kept.removeAt(0)
    while (kept.size > 1 && kept.last().isOdd(usual) && kept[kept.lastIndex].v - kept[kept.lastIndex - 1].v > 1.4 * gap) kept.removeAt(kept.lastIndex)
    return kept
}

/** 두 칸의 책상이 앞뒤로 나란한지. 한쪽에서 빠진 책상은 짝이 없으므로 빼고 견준다. 견줄 책상이 없으면 나란하다고 본다. */
private fun areEven(left: List<Piece>, right: List<Piece>, gap: Double): Boolean {
    val apart = left.mapNotNull { p -> right.minOfOrNull { abs(it.v - p.v) }?.takeIf { it < gap / 2 } }
    return (apart.middle() ?: 0.0) < EVEN
}

/** 덩어리 하나의 책상을 앞에서부터 나란한 것끼리 묶는다. */
private fun benchesOf(block: List<Int>, lines: List<List<Piece>>, gap: Double): List<Bench> {
    val benches = ArrayList<HashMap<Int, Piece>>()
    for ((c, piece) in block.flatMap { c -> lines[c].map { c to it } }.sortedBy { it.second.v }) {
        val last = benches.lastOrNull()
        if (last != null && c !in last && piece.v - last.values.first().v < 0.52 * gap) last[c] = piece else benches += hashMapOf(c to piece)
    }
    return benches.map { Bench(it) }
}

/**
 * 맨 앞줄이나 맨 뒷줄에 이상한 것 하나만 있으면 줄로 보지 않는다. 책상처럼 보여도 맨 앞에 혼자 떨어져 있으면 교탁이다.
 * 덩어리가 넉넉한 방에서만 가려낸다. 뺀 줄의 번호는 null이 된다.
 */
private fun withoutLoners(benches: List<List<Bench>>, orders: List<List<Int>>, usual: Double, gap: Double): List<List<Int?>> {
    val now = orders.map { it.toMutableList<Int?>() }
    while (true) {
        val rows = now.flatten().filterNotNull()
        if (rows.isEmpty() || now.count { of -> of.any { it != null } } < 3) return now
        val (block, i) = listOf(rows.min(), rows.max()).firstNotNullOfOrNull { row ->
            val at = now.indices.flatMap { b -> now[b].indices.filter { now[b][it] == row }.map { b to it } }
            at.singleOrNull()?.takeIf { (b, k) ->
                val behind = benches[b].getOrNull(k + 1)
                benches[b][k].pieces.values.all { it.isOdd(usual) } || row == rows.min() && benches[b][k].pieces.size == 1 && behind != null && behind.v - benches[b][k].v > 1.3 * gap
            }
        } ?: return now
        now[block][i] = null
    }
}

/** 줄이 많고 간격이 고른 덩어리에서 시작해 옆으로 가며, 앞뒤 자리가 가장 비슷한 줄 번호를 매긴다. */
private fun alignRows(centers: List<Double>, own: List<List<Double>>, gap: Double): List<List<Int>> {
    val orders = own.map { emptyList<Int>() }.toMutableList()
    val left = own.indices.filter { own[it].isNotEmpty() }.toMutableList()
    if (left.isEmpty()) return orders
    // 기둥 때문에 한 자리가 빈 덩어리를 기준으로 삼으면 다른 덩어리에 없는 줄이 생긴다.
    val first = left.maxBy { b -> own[b].zipWithNext { p, q -> if (q - p in 0.75 * gap..1.3 * gap) 1 else -1 }.sum() }.also(left::remove)
    orders[first] = own[first].zipWithNext { p, q -> max(1, ((q - p) / gap).roundToInt()) }.runningFold(0, Int::plus)
    val done = mutableListOf(first)
    while (left.isNotEmpty()) {
        val (next, by) = left.flatMap { c -> done.map { c to it } }.minBy { (c, d) -> abs(centers[c] - centers[d]) }
        orders[next] = orderBeside(own[next], Line(own[by], orders[by], gap), done.minOf { orders[it].first() }, done.maxOf { orders[it].last() }, gap)
        left.remove(next)
        done += next
    }
    return orders
}

/**
 * 앞에서부터 놓인 줄들 [own]마다, 옆 덩어리 [beside]의 줄 가운데 앞뒤 자리가 가까운 것을 순서대로 고른다. 벽 쪽만 간격이 다른
 * 강의실도 있으므로 간격이 꼭 맞을 필요는 없다. [from]줄보다 앞이나 [to]줄보다 뒤로 나가면 벌점을 준다.
 */
private fun orderBeside(own: List<Double>, beside: Line, from: Int, to: Int, gap: Double): List<Int> {
    val low = from - own.size
    val spots = (low..to + own.size).map(beside::rowAt)
    val best = Array(own.size) { DoubleArray(spots.size) { Double.MAX_VALUE } }
    val back = Array(own.size) { IntArray(spots.size) { -1 } }
    for (i in own.indices) for (r in i until spots.size) {
        val row = low + r
        val here = min(2.5, abs(own[i] - spots[r])) + EXTRA_ROW * (max(0, from - row) + max(0, row - to))
        if (i == 0) {
            best[i][r] = here
            continue
        }
        for (p in i - 1 until r) {
            if (best[i - 1][p] == Double.MAX_VALUE) continue
            // 옆 덩어리에 책상이 빠져 있어도 이 덩어리 안의 간격으로 줄을 건너뛴 것을 안다.
            val cost = best[i - 1][p] + here + 0.3 * abs(own[i] - own[i - 1] - (r - p) * gap) + SKIPPED * (r - p - 1)
            if (cost < best[i][r]) {
                best[i][r] = cost
                back[i][r] = p
            }
        }
    }
    val order = IntArray(own.size)
    var r = best.last().indices.minBy { best.last()[it] }
    for (i in own.indices.reversed()) {
        order[i] = low + r
        r = back[i][r]
    }
    return order.toList()
}

/** 옆 책상까지 묶여 잡힌 것. 다른 줄을 보면 이 책상의 왼쪽 절반과 오른쪽 절반에 좁은 책상이 따로 있다. */
private fun MappedDesk.joins(all: List<MappedDesk>): Boolean {
    var onLeft = 0
    var onRight = 0
    for (d in all) if (d.width < 0.72 * width) {
        val at = (d.u - u) / width
        if (at > -0.5 && at < -0.08) onLeft++ else if (at > 0.08 && at < 0.5) onRight++
    }
    return onLeft >= 2 && onRight >= 2
}

/** 옆 칸의 책상과 겹치는 칸은 잘못 나뉜 것이다. 2인용과 4인용이 한 칸에 섞이면 가운데가 달라서 생긴다. 책상이 적은 쪽을 뺀다. */
private fun apart(found: List<Double>, pieces: List<Piece>): List<Double> {
    val cols = found.toMutableList()
    while (cols.size > 1) {
        val own = cols.map { c -> pieces.filter { nearest(cols, it.u) == c } }
        val widths = own.map { of -> of.map { it.width }.middle() ?: 0.0 }
        val i = (1 until cols.size).minBy { (cols[it] - cols[it - 1]) / max(0.1, widths[it] + widths[it - 1]) }
        // 한 줄에 둘 다 있는 일이 거듭되면 잘못 나뉜 것이 아니라, 자리가 조금 틀리게 잰 옆 책상이다.
        val both = own[i].count { p -> own[i - 1].any { abs(it.v - p.v) < SAME_LINE } }
        if (cols[i] - cols[i - 1] > (if (both >= TWICE) 0.26 else 0.38) * (widths[i] + widths[i - 1])) break
        cols.removeAt(if (own[i].size < own[i - 1].size) i else i - 1)
    }
    return cols
}

/**
 * 창가 선반이나 벽에 붙은 턱도 책상으로 잡힌다. 진짜 책상은 가까이서 보면 모델이 자신 있어 하는데, 선반은 어디서 봐도 그렇지 않다.
 * 칸 전체가 그러면 칸으로 보지 않는다. 멀리서만 본 방에서는 모두 낮으므로 다른 칸이 높을 때만 뺀다.
 */
private fun withoutShelves(cols: List<Double>, pieces: List<Piece>): List<Double> {
    val best = cols.map { c -> pieces.filter { nearest(cols, it.u) == c }.maxOfOrNull { it.desk.score } ?: 0.0 }
    val usual = best.sorted().getOrElse(best.size / 2) { 0.0 }
    return if (usual < CONFIDENT) cols else cols.filterIndexed { i, _ -> best[i] >= DOUBTFUL }
}

/**
 * 가운데 칸인데 책상이 다른 칸보다 훨씬 적으면 통로에 잘못 잡힌 것이다. 양 끝 칸은 덜 비췄을 수 있어 그대로 두지만,
 * 방에서 멀리 떨어진 것은 밤 창문에 비친 책상이라 뺀다.
 */
private fun withoutStray(cols: List<Double>, pieces: List<Piece>): List<Double> {
    if (cols.size < 3) return cols
    val sizes = cols.map { c -> pieces.count { nearest(cols, it.u) == c } }
    val usual = sizes.sorted()[sizes.size / 2]
    val few = cols.indices.filter { sizes[it] < FEW * usual }.toSet()
    val sound = cols.indices.filterNot(few::contains)
    val wide = pieces.map { it.width }.middle() ?: return cols
    return cols.filterIndexed { i, c ->
        i !in few || (i == 0 || i == cols.lastIndex) && sound.minOf { abs(cols[it] - c) } < OUTSIDE &&
            // 끝 칸에 책상 같지 않은 폭만 있으면 창가 선반이나 비친 것이다.
            pieces.count { nearest(cols, it.u) == c && it.desk.width in 0.6 * wide..PAIR * wide } >= min(2, usual / 3)
    }
}

internal fun List<Double>.middle() = if (isEmpty()) null else sorted()[size / 2]
