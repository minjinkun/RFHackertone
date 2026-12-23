package com.nyangi.proctor.layout

import java.util.Optional
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

data class Cell(val row: Int, val col: Int)

/** 계산 결과. 길이 단위는 카메라가 책상 면보다 높은 만큼이다. */
class LayoutSolution(
    val rowCenters: List<Double>,
    val colCenters: List<Double>,
    /** 입력한 책상과 같은 순서이고, 쓰지 않은 책상은 null이다. */
    val cells: List<Cell?>,
    /** 책상이 있는 칸. 옆 책상까지 묶여 잡힌 상자는 여러 칸을 채운다. */
    val found: Set<Cell>,
    /** 폭을 잴 수 있었던 칸의 책상 폭. 나란히 붙은 책상은 합친 폭이다. */
    val widths: Map<Cell, Double>,
)

/**
 * 여러 장에서 찾은 책상을 바닥면에 투영해 줄과 칸으로 묶는다. 처음 만든 계산은 tools/layout_sim.mjs에 있다.
 *
 * 교실이 카메라 앞쪽에서 얼마나 돌아가 있는지(각도)와 바닥이 얼마나 올라가는지(기울기)를 바꿔 가며
 * 책상이 줄과 칸에 가장 잘 모이는 값을 고른다. 사진마다 조금씩 다른 촬영 위치는 겹친 책상으로 맞춘다.
 */
object LayoutSolver {
    /** 폭이 보통 책상의 절반, 한 배, 두 배, 세 배 가운데 어느 것과도 이만큼(로그) 다르면 책상이 아닌 것으로 본다. */
    private const val ODD_WIDTH = 0.4

    /** 보통 책상과 폭이 배수로 다른 상자에 주는 벌점. 2인용과 4인용이 섞였거나, 뒷줄에서 옆 책상과 묶여 잡힌 것이다. */
    private const val OTHER_SIZE = 3.0

    /** 칸 간격은 책상 폭의 이 배수보다, 줄 간격과 책상 폭은 이 길이보다 좁을 수 없다. 어긴 만큼 벌점을 준다. */
    private const val MIN_COL_GAP = 0.8
    private const val MIN_ROW_GAP = 0.7
    private const val MIN_WIDTH = 0.5
    private const val NARROW = 80.0

    /** 보통 교실의 줄 간격. */
    private const val USUAL_ROW_GAP = 1.4


    /** 가운데 칸인데 책상 수가 다른 칸의 이 비율도 안 되면 통로에 잘못 잡힌 것으로 본다. 양 끝 칸은 일부만 찍힐 수 있다. */
    private const val FEW = 0.35

    /** 이보다 먼 책상은 칸을 고를 때 멀수록 덜 믿는다. */
    private const val NEAR = 5.0

    /** 보통 책상의 fuzz. 책상을 많이 놓을수록 이득이나 손해가 되지 않게 뺀다. */
    private const val USUAL_FUZZ = -7.0

    /** 상자를 흔드는 정도. 초점거리로 나눈 값이고, 모델이 상자를 잡을 때의 오차쯤이다. */
    private const val SHAKE = 0.002

    private const val IMPOSSIBLE = 1e9

    /**
     * rows나 cols가 null이면 그쪽 수는 스스로 정한다. 보이는 것보다 많이 주면 모자란 만큼을 빈 줄이나 빈 칸으로 채운다.
     * 책상이 모자라 풀 수 없으면 null을 돌려준다.
     * 계산하는 동안 checkpoint를 자주, 여러 스레드에서 부른다. 그만두려면 거기서 예외를 던진다.
     *
     * 상자가 몇 픽셀만 달라도 칸 하나를 놓칠 때가 있다. 그래서 상자를 조금씩 흔들며 [tries]번 풀고
     * 나머지와 가장 많이 일치하는 답을 고른다.
     */
    fun solve(
        poses: List<PhotoPose>,
        sightings: List<Sighting>,
        rows: Int?,
        cols: Int?,
        tries: Int = 7,
        checkpoint: () -> Unit = {},
    ): LayoutSolution? {
        val random = Random(1)
        fun shake() = random.nextGaussian() * SHAKE
        val shaken = List(tries) { i ->
            if (i == 0) sightings else sightings.map { it.copy(left = it.left + shake(), right = it.right + shake(), top = it.top + shake()) }
        }
        val answers = shaken.parallelStream().map { Optional.ofNullable(solveOnce(poses, it, rows, cols, checkpoint)) }.toArray()
            .mapNotNull { (it as Optional<*>).orElse(null) as LayoutSolution? }
        return answers.maxByOrNull { a -> answers.sumOf { b -> a.cells.indices.count { a.cells[it] != null && a.cells[it] == b.cells[it] } } }
    }

    private fun solveOnce(
        poses: List<PhotoPose>,
        sightings: List<Sighting>,
        rows: Int?,
        cols: Int?,
        checkpoint: () -> Unit,
    ): LayoutSolution? {
        require((rows ?: 1) > 0 && (cols ?: 1) > 0) { "줄과 칸은 1 이상이어야 한다" }
        if (sightings.count { it.cut == Cut.NONE } < 4 || sightings.size < max(rows ?: 1, cols ?: 1)) return null
        val front = facingFront(poses)
        val byPhoto = poses.indices.map { p -> sightings.indices.filter { sightings[it].photo == p } }

        /** 사진마다 자기 카메라를 원점으로 놓은 책상들. */
        fun place(angle: Double, slope: Double) = front.mapIndexed { p, pose ->
            val turned = pose.turnedLeft(angle)
            byPhoto[p].mapNotNull { placeOnFloor(turned, sightings[it], it, slope) }
        }
        fun align(local: List<List<FloorDesk>>, angle: Double) = alignPhotos(front.map { it.turnedLeft(angle) }, local)
        fun joined(local: List<List<FloorDesk>>, moves: List<Move>) = local.flatMapIndexed { p, desks -> desks.map { it.moved(moves[p]) } }

        // 먼저 사진을 따로따로 보고 교실의 방향과 바닥 기울기를 찾는다. 촬영 위치를 몰라도 되는 계산이다.
        // 알려 준 줄·칸 수는 여기서 쓰지 않는다. 안 보이는 줄이 있으면 그 수에 맞추려다 방향까지 틀어진다.
        val apart = mutableListOf<Guess>()
        for (t in -20..20) for (k in -4..22) {
            checkpoint()
            val angle = rad(t * 2.0)
            val slope = k * 0.02
            val local = place(angle, slope)
            var total = sq(slope / 0.25)
            for ((p, desks) in local.withIndex()) if (byPhoto[p].isNotEmpty()) total += cost(desks, byPhoto[p].size)
            apart.keepBest(Guess(total, angle, slope))
        }
        // 그다음 겹친 책상으로 사진을 맞춰 모두 함께 본다.
        var best: Guess? = null
        var bestMoves = emptyList<Move>()
        for (g in apart) {
            val moves = align(place(g.angle, g.slope), g.angle)
            for (i in -6..6) for (k in -4..4) {
                checkpoint()
                val angle = g.angle + rad(i * 0.6)
                val slope = g.slope + k * 0.01
                val desks = joined(place(angle, slope), moves)
                val c = cost(desks, sightings.size) + sq(slope / 0.25)
                if (best == null || c < best.cost) {
                    best = Guess(c, angle, slope)
                    bestMoves = moves
                }
            }
        }
        if (best == null || best.cost >= IMPOSSIBLE) return null
        return assign(joined(place(best.angle, best.slope), bestMoves), sightings.size, rows, cols)
    }

    /** 이 배치가 그럴듯하지 않은 정도. count는 원래 있던 책상 수다. */
    private fun cost(desks: List<FloorDesk>, count: Int): Double {
        val sized = sized(desks)
        if (sized.desks.size < 0.45 * count) return IMPOSSIBLE
        return DROP * 2 * (count - sized.desks.size) + sized.cost + desks.sumOf { 2 * (it.fuzz - USUAL_FUZZ) } +
            tooNarrow(sized.usual, MIN_WIDTH) + inRows(sized.desks).cost + inCols(sized.desks.filter { it.cut == Cut.NONE }, sized.usual).cost
    }

    /** 서로 다른 답 네 개까지만 남긴다. 비슷한 각도와 기울기는 하나로 친다. */
    private fun MutableList<Guess>.keepBest(g: Guess) {
        val same = indexOfFirst { abs(it.angle - g.angle) < rad(5.0) && abs(it.slope - g.slope) < 0.05 }
        if (same >= 0) {
            if (g.cost < this[same].cost) this[same] = g
        } else {
            add(g)
        }
        sortBy(Guess::cost)
        if (size > 4) removeAt(4)
    }

    private class Guess(val cost: Double, val angle: Double, val slope: Double)

    /** 폭이 그럴듯한 책상만 남긴 것. usual은 가장 흔한 폭이다. */
    private class Sized(val desks: List<FloorDesk>, val usual: Double, val cost: Double)

    private fun sized(placed: List<FloorDesk>): Sized {
        val all = placed.filterNot { it.coversOthers(placed) }
        val widths = all.filter { it.cut == Cut.NONE }.map(FloorDesk::width).sorted()
        if (widths.isEmpty()) return Sized(emptyList(), 0.0, 0.0)
        val usual = widths[widths.size / 2]
        var cost = 0.0
        val kept = all.filter { desk ->
            // 잘린 책상은 폭을 모르니 너무 넓은 것만 뺀다.
            if (desk.cut != Cut.NONE) return@filter desk.width < 3 * usual
            val c = oddity(desk.width, usual)
            if (c < IMPOSSIBLE) cost += c
            c < IMPOSSIBLE
        }
        return Sized(kept, usual, cost)
    }

    /** 같은 사진의 같은 줄에서 좁은 상자 두 개 이상을 덮는 넓은 상자. 옆 책상까지 묶여 한 번 더 잡힌 것이다. */
    private fun FloorDesk.coversOthers(all: List<FloorDesk>) = all.count {
        it.photo == photo && it.width < 0.75 * width && abs(it.v - v) < 0.4 && min(it.right, right) - max(it.left, left) > 0.6 * it.width
    } >= 2

    private fun oddity(width: Double, usual: Double): Double {
        var least = IMPOSSIBLE
        for (times in doubleArrayOf(0.5, 1.0, 2.0, 3.0)) {
            val e = ln(width / (times * usual))
            if (abs(e) < ODD_WIDTH) least = min(least, 0.5 * min(9.0, sq(e / 0.12)) + if (times == 1.0) 0.0 else OTHER_SIZE)
        }
        return least
    }

    /** 줄 간격이 보통 교실과 다르면 벌점을 준다. 없으면 교실 전체를 작게 줄이거나 줄 하나를 둘로 쪼갠 답도 그럴듯해진다. */
    private fun inRows(desks: List<FloorDesk>, newGroup: Double = NEW_GROUP) =
        group(desks.map { it.v }.toDoubleArray(), desks.map { it.sv }.toDoubleArray(), null, MIN_ROW_GAP, newGroup) { gap ->
            if (gap <= 0) 0.0 else 4 * min(4.0, sq(ln(gap / USUAL_ROW_GAP) / 0.45))
        }

    /** 옆 책상과 묶인 상자는 가운데가 칸 사이에 있으므로 칸을 나눌 때는 쓰지 않는다. */
    private fun inCols(desks: List<FloorDesk>, usual: Double, newGroup: Double = NEW_GROUP): Grouping {
        val use = desks.filterNot { it.joins(desks) }
        // 먼 책상은 옆 칸으로 밀려 보이기 쉬우니 칸을 고를 때는 가까운 책상을 더 믿는다.
        val trust = use.map { min(1.0, sq(NEAR / it.v)) }.toDoubleArray()
        return group(use.map { it.u }.toDoubleArray(), use.map { it.su }.toDoubleArray(), trust, MIN_COL_GAP * usual, newGroup)
    }

    /** 옆 책상까지 묶여 잡힌 상자. 다른 줄을 보면 이 상자의 왼쪽 절반과 오른쪽 절반에 좁은 책상이 따로 있다. */
    private fun FloorDesk.joins(all: List<FloorDesk>): Boolean {
        var onLeft = 0
        var onRight = 0
        for (d in all) if (d.width < 0.7 * width) {
            val at = (d.u - u) / width
            if (at > -0.45 && at < -0.1) onLeft++ else if (at > 0.1 && at < 0.45) onRight++
        }
        return onLeft >= 2 && onRight >= 2
    }

    /** 각도와 기울기를 정한 뒤 줄과 칸을 나누고 책상을 넣는다. */
    private fun assign(all: List<FloorDesk>, count: Int, rows: Int?, cols: Int?): LayoutSolution? {
        val sized = sized(all)
        val desks = sized.desks.map { it.completed(sized.usual) }
        val clearRows = inRows(sized.desks).groups
        val clearCols = apart(inCols(desks, sized.usual).groups, desks).let(::withoutStray)
        if (clearRows.isEmpty() || clearCols.isEmpty()) return null
        // 알려 준 수와 다르면 맞춘다. 많으면 덜 확실한 뒷줄과 책상이 적은 칸을 빼고, 적으면 책상이 적은 줄과 칸도 인정한다.
        val seenRows = when {
            rows == null || clearRows.size == rows -> clearRows
            clearRows.size > rows -> clearRows.take(rows)
            else -> clearRows.addLikely(inRows(sized.desks, EXPECTED_GROUP).groups, rows, MIN_ROW_GAP)
        }
        val seenCols = when {
            cols == null || clearCols.size == cols -> clearCols
            clearCols.size > cols -> clearCols.sortedByDescending(Group::support).take(cols).sortedBy(Group::mean)
            else -> clearCols.addLikely(apart(inCols(desks, sized.usual, EXPECTED_GROUP).groups, desks), cols, MIN_COL_GAP * sized.usual)
        }
        // 줄 사이가 두 배로 벌어진 곳은 가려진 줄일 수 있다. 칸 사이가 벌어진 곳은 통로라서 빈 칸은 오른쪽 끝에만 둔다.
        val rowGroups = withUnseen(seenRows, rows ?: seenRows.size, USUAL_ROW_GAP, fillGaps = true)
        val colGroups = withUnseen(seenCols, cols ?: seenCols.size, 1.5 * sized.usual, fillGaps = false)

        val nearest = desks.groupBy { d -> colGroups.indices.minBy { abs(colGroups[it].mean - d.u) } }
        val colWidths = colGroups.indices.map { c -> nearest[c].orEmpty().map(FloorDesk::width).sorted().let { if (it.isEmpty()) sized.usual else it[it.size / 2] } }
        val gap = colGroups.zipWithNext { p, q -> q.mean - p.mean }.minOrNull() ?: 2.0
        // 묶여 잡힌 상자는 가운데를 품은 칸을 모두 채운다. 품은 칸이 없으면 가장 가까운 칸이다.
        fun colsOf(d: FloorDesk): List<Int> {
            val covered = colGroups.indices.filter { colGroups[it].mean > d.left + 0.1 * d.width && colGroups[it].mean < d.right - 0.1 * d.width }
            if (covered.isNotEmpty()) return covered
            // 4인용 칸에 2인용이 한쪽으로 붙어 있어도 그 칸이다.
            fun off(c: Int) = abs(d.u - colGroups[c].mean) - max(0.0, (colWidths[c] - d.width) / 2)
            val c = colGroups.indices.minBy(::off)
            return if (off(c) < max(0.5 * gap, 2 * d.su)) listOf(c) else emptyList()
        }

        val cells = arrayOfNulls<Cell>(count)
        val found = HashSet<Cell>()
        val widths = HashMap<Cell, MutableList<Double>>()
        val colsOf = desks.associateWith(::colsOf)
        val pushed = colGroups.indices.map { c -> pushedBack(desks.filter { c in colsOf.getValue(it) }, rowGroups) }
        for ((key, line) in desks.flatMap { d -> colsOf.getValue(d).map { it to d } }.groupBy({ (c, d) -> d.photo to c }, { it.second })) {
            val col = key.second
            val sets = sameRow(line, 0.35 * rowGroups.meanGap())
            val rowOf = inDistinctRows(sets.map { set -> set.sumOf { it.v } / set.size - pushed[col] }, rowGroups)
            sets.forEachIndexed { i, set ->
                if (rowOf[i] < 0) return@forEachIndexed
                val cell = Cell(rowOf[i], col)
                found += cell
                for (d in set) if (colsOf.getValue(d).minBy { abs(colGroups[it].mean - d.u) } == col) cells[d.index] = cell
                if (set.all { it.cut == Cut.NONE && colsOf.getValue(it).size == 1 }) {
                    widths.getOrPut(cell, ::mutableListOf) += set.maxOf { it.right } - set.minOf { it.left }
                }
            }
        }
        return LayoutSolution(
            rowGroups.map(Group::mean), colGroups.map(Group::mean), cells.asList(), found,
            widths.mapValues { (_, w) -> w.sorted()[(w.size - 1) / 2] },
        )
    }

    private fun withoutStray(cols: List<Group>): List<Group> {
        val usual = cols.map(Group::support).sorted().getOrElse(cols.size / 2) { 0.0 }
        return cols.filterIndexed { i, c -> i == 0 || i == cols.lastIndex || c.support >= FEW * usual }
    }

    /** 한 칸의 책상들이 다른 칸보다 통째로 뒤로 물러나 있는 정도. 벽 쪽 책상이 반 줄쯤 앞으로 나와 있는 강의실이 있다. */
    private fun pushedBack(col: List<FloorDesk>, rows: List<Group>): Double {
        val gap = rows.meanGap()
        fun cost(by: Double) = sq(by / gap) + col.sumOf { d -> min(1.0, sq(rows.minOf { abs(d.v - by - it.mean) } / (0.25 * gap))) } / max(1, col.size)
        return (-10..10).map { it * 0.05 * gap }.minBy(::cost)
    }

    /** 옆 칸의 책상과 겹치는 칸은 잘못 나뉜 것이라 책상이 적은 쪽을 뺀다. */
    private fun apart(found: List<Group>, desks: List<FloorDesk>): List<Group> {
        val cols = found.toMutableList()
        while (cols.size > 1) {
            val widths = cols.map { c -> desks.filter { abs(it.u - c.mean) < 0.5 }.map(FloorDesk::width).sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 4] } }
            val i = (1 until cols.size).minBy { (cols[it].mean - cols[it - 1].mean) / (widths[it] + widths[it - 1]) }
            if (cols[i].mean - cols[i - 1].mean > 0.35 * (widths[i] + widths[i - 1])) break
            cols.removeAt(if (cols[i].support < cols[i - 1].support) i else i - 1)
        }
        return cols
    }

    /** 앞뒤 자리가 거의 같은 책상끼리 묶는다. 나란히 붙은 책상이거나 같은 책상이 두 번 잡힌 것이다. 앞에 있는 것부터 돌려준다. */
    private fun sameRow(line: List<FloorDesk>, near: Double): List<List<FloorDesk>> {
        val sets = mutableListOf<MutableList<FloorDesk>>()
        for (d in line.sortedBy { it.v }) {
            if (sets.isNotEmpty() && d.v - sets.last().first().v < near) sets.last() += d else sets += mutableListOf(d)
        }
        return sets
    }

    private fun tooNarrow(length: Double, least: Double) = if (length < least) NARROW * (1 - length / least) else 0.0

    private fun sq(x: Double) = x * x

    private fun rad(deg: Double) = deg * PI / 180
}
