package com.nyangi.proctor.layout

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** 사진 가장자리에서 잘린 쪽. */
enum class Cut { NONE, LEFT, RIGHT }

/**
 * 사진에서 찾은 책상 하나의 상자. 아래쪽 변은 쓰지 않는다.
 * 사진 한가운데가 원점이고 모든 길이는 초점거리로 나눈 값이다.
 */
data class Sighting(val photo: Int, val left: Double, val right: Double, val top: Double, val cut: Cut = Cut.NONE)

data class Cell(val row: Int, val col: Int)

/**
 * 계산 결과. 길이 단위는 카메라가 책상 면보다 높은 만큼이다.
 *
 * cells와 widths는 입력한 책상과 같은 순서이고, 쓰지 않은 책상은 null이다.
 */
class LayoutSolution(
    val rowCenters: List<Double>,
    val colCenters: List<Double>,
    val cells: List<Cell?>,
    val widths: List<Double?>,
)

/**
 * 여러 장에서 찾은 책상을 바닥면에 투영해 줄과 칸으로 묶는다. 처음 만든 계산은 tools/layout_sim.mjs에 있다.
 *
 * 교실이 카메라 앞쪽에서 얼마나 돌아가 있는지(각도)와 바닥이 얼마나 올라가는지(기울기)를 바꿔 가며
 * 책상이 줄과 칸에 가장 잘 모이는 값을 고른다. 그다음 잘린 책상까지 모두 놓고 줄과 칸을 다시 나눈다.
 */
object LayoutSolver {
    /** 묶음을 하나 늘릴 때와 책상 하나를 버릴 때의 벌점. */
    private const val NEW_GROUP = 12.0
    private const val DROP = 7.0

    /** 휴대폰을 든 팔 길이. 몸을 축으로 도니까 카메라가 이만큼 앞에 있다. */
    private const val ARM = 0.45

    /**
     * 상자에 드러나는 책상 앞뒤 길이. 실제(약 0.4)보다 짧게 잡는다.
     * 앞사람이나 앞 책상에 가려 덜 보일 때가 있고, 짧게 잡아도 덜 가려진 책상은 여전히 제자리에 놓인다.
     */
    private const val DEPTH = 0.2

    /** 실제 교실에서 책상이 줄과 칸에서 어긋나게 놓이는 정도. */
    private const val MISPLACED = 0.1

    /** 폭이 보통 책상과 이만큼(로그) 다르면 책상이 아닌 것으로 본다. 0.4는 1.5배, 0.7은 2배다. */
    private const val ODD_WIDTH = 0.4
    private const val VERY_ODD_WIDTH = 0.7

    /** 센서 방위와 기울기의 오차(라디안). */
    private const val YAW_NOISE = 0.012
    private const val PITCH_NOISE = 0.0045

    /** 칸 간격은 책상 폭의 이 배수보다, 줄 간격과 책상 폭은 이 길이보다 좁을 수 없다. 어긴 만큼 벌점을 준다. */
    private const val MIN_COL_GAP = 0.8
    private const val MIN_ROW_GAP = 0.6
    private const val NARROW = 80.0

    private const val MIN_WIDTH = 0.4

    /** 보통 교실의 줄 간격. */
    private const val USUAL_ROW_GAP = 1.0

    private const val IMPOSSIBLE = 1e9

    /**
     * rows나 cols가 null이면 그쪽 수는 스스로 정한다. 책상이 모자라 풀 수 없으면 null을 돌려준다.
     * 계산하는 동안 checkpoint를 자주 부른다. 그만두려면 거기서 예외를 던진다.
     */
    fun solve(
        poses: List<PhotoPose>,
        sightings: List<Sighting>,
        rows: Int?,
        cols: Int?,
        checkpoint: () -> Unit = {},
    ): LayoutSolution? {
        require((rows ?: 1) > 0 && (cols ?: 1) > 0) { "줄과 칸은 1 이상이어야 한다" }
        val front = facingFront(poses)
        val whole = sightings.indices.filter { sightings[it].cut == Cut.NONE }
        if (whole.size < 4) return null

        // limit보다 나쁜 것이 확실해지면 끝까지 계산하지 않는다.
        fun cost(angle: Double, slope: Double, limit: Double): Double {
            val p = project(front, sightings, whole, angle, slope)
            if (p.size < 0.45 * whole.size || p.size < max(rows ?: 1, cols ?: 1)) return IMPOSSIBLE
            var total = DROP * 2 * (whole.size - p.size) + p.widthCost + (slope / 0.25) * (slope / 0.25)
            total += tooNarrow(p.usualWidth, MIN_WIDTH)
            total += group(p.u, p.su, cols).let { it.cost + tooClose(it.groups, MIN_COL_GAP * p.usualWidth) }
            if (total > limit) return total
            val inRows = group(p.v, p.sv, rows)
            return total + inRows.cost + tooClose(inRows.groups, MIN_ROW_GAP) + unusual(inRows.groups)
        }

        val top = mutableListOf<Guess>()
        for (t in -13..13) for (s in -4..22) {
            checkpoint()
            val angle = rad(t * 2.0)
            val slope = s * 0.02
            top += Guess(cost(angle, slope, if (top.size < 6) IMPOSSIBLE else top.last().cost), angle, slope)
            top.sortBy(Guess::cost)
            if (top.size > 6) top.removeAt(6)
        }
        var best = top.first()
        for (g in top) for (i in -4..4) for (j in -4..4) {
            checkpoint()
            val angle = g.angle + rad(i * 0.45)
            val slope = g.slope + j * 0.005
            val c = cost(angle, slope, best.cost)
            if (c < best.cost) best = Guess(c, angle, slope)
        }
        if (best.cost >= IMPOSSIBLE) return null

        // 각도와 기울기를 정했으니 잘린 책상까지 놓고 줄과 칸을 나눈다.
        val usualWidth = project(front, sightings, whole, best.angle, best.slope).usualWidth
        fun placeAll(oddWidth: Double) = project(front, sightings, sightings.indices.toList(), best.angle, best.slope, usualWidth, oddWidth)
        val p = placeAll(ODD_WIDTH)
        val colGroups = group(p.u, p.su, cols).groups.let { if (cols == null) tidy(it) else it }
        val rowGroups = group(p.v, p.sv, rows).groups.let { if (rows == null) tidy(it) else it }
        if (colGroups.isEmpty() || rowGroups.isEmpty()) return null

        val cells = arrayOfNulls<Cell>(sightings.size)
        val widths = arrayOfNulls<Double>(sightings.size)
        fun put(p: Projected, k: Int, row: Int, col: Int) {
            val i = p.index[k]
            cells[i] = Cell(row, col)
            if (sightings[i].cut == Cut.NONE) widths[i] = p.width[k]
        }
        // 사진 한 장에서는 한 칸에 책상이 하나씩만 보인다.
        val colOf = IntArray(p.size) { nearest(p.u[it], p.su[it], colGroups) }
        for (line in (0 until p.size).filter { colOf[it] >= 0 }.groupBy { sightings[p.index[it]].photo to colOf[it] }.values) {
            val ordered = line.sortedBy { p.v[it] }
            val rowOf = inDistinctRows(ordered.map { p.v[it] }, rowGroups)
            ordered.forEachIndexed { i, k -> if (rowOf[i] >= 0) put(p, k, rowOf[i], colOf[k]) }
        }
        // 뒷줄은 옆 책상까지 묶여 상자가 넓게 잡히기도 한다. 폭이 두 배 안쪽이고 빈칸에 맞으면 넣는다.
        val loose = placeAll(VERY_ODD_WIDTH)
        val taken = cells.filterNotNullTo(HashSet())
        for (k in 0 until loose.size) if (cells[loose.index[k]] == null) {
            val col = nearest(loose.u[k], loose.su[k], colGroups)
            val row = rowGroups.indices.minBy { abs(rowGroups[it].mean - loose.v[k]) }
            if (col < 0 || abs(rowGroups[row].mean - loose.v[k]) >= 0.5 * rowGroups.meanGap()) continue
            if (taken.add(Cell(row, col))) put(loose, k, row, col)
        }
        return LayoutSolution(rowGroups.map(Group::mean), colGroups.map(Group::mean), cells.asList(), widths.asList())
    }

    private class Guess(val cost: Double, val angle: Double, val slope: Double)

    /** 바닥면에 놓은 책상들. (u, v)는 책상에서 먼 쪽 변의 가운데이고 u는 오른쪽, v는 뒤쪽이다. su와 sv는 각각의 오차다. */
    private class Projected(capacity: Int) {
        var size = 0
        var u = DoubleArray(capacity)
        var v = DoubleArray(capacity)
        var su = DoubleArray(capacity)
        var sv = DoubleArray(capacity)
        var width = DoubleArray(capacity)
        val index = IntArray(capacity)
        var widthCost = 0.0
        var usualWidth = 0.0

        fun add(u: Double, v: Double, su: Double, sv: Double, width: Double, index: Int) {
            this.u[size] = u
            this.v[size] = v
            this.su[size] = su
            this.sv[size] = sv
            this.width[size] = width
            this.index[size++] = index
        }

        fun trim() {
            u = u.copyOf(size)
            v = v.copyOf(size)
            su = su.copyOf(size)
            sv = sv.copyOf(size)
            width = width.copyOf(size)
        }
    }

    /** knownWidth가 있으면 잘린 책상도 그 폭으로 보고 놓는다. 폭은 [oddWidth]까지 다른 것만 남긴다. */
    private fun project(
        poses: List<PhotoPose>, sightings: List<Sighting>, use: List<Int>,
        angle: Double, slope: Double, knownWidth: Double? = null, oddWidth: Double = ODD_WIDTH,
    ): Projected {
        val turned = poses.map { it.turnedLeft(angle) }
        val all = Projected(use.size)
        for (i in use) place(turned[sightings[i].photo], sightings[i], i, slope, knownWidth, all)
        all.trim()
        if (all.size < 4) return all
        val usual = knownWidth ?: all.width.sorted()[all.size / 2]
        val kept = Projected(all.size)
        kept.usualWidth = usual
        for (i in 0 until all.size) {
            val e = ln(all.width[i] / usual)
            if (abs(e) >= oddWidth) continue
            kept.widthCost += 0.5 * min(9.0, (e / 0.12) * (e / 0.12))
            kept.add(all.u[i], all.v[i], all.su[i], all.sv[i], all.width[i], all.index[i])
        }
        kept.trim()
        return kept
    }

    /**
     * 상자 하나를 바닥면에 놓는다.
     *
     * 옆에서 비스듬히 본 책상은 앞뒤 길이까지 보여서 상자가 책상보다 넓어지고 가운데도 밀린다.
     * 책상 네 모서리를 사진에 되비춰 본 상자가 실제 상자와 같아지도록 자리와 폭을 고쳐 간다.
     */
    private fun place(pose: PhotoPose, s: Sighting, index: Int, slope: Double, knownWidth: Double?, into: Projected) {
        val (r0, r1, r2) = pose.right
        val (d0, d1, d2) = pose.down
        val (f0, f1, f2) = pose.forward
        val yaw = pose.yaw
        val ou = ARM * sin(yaw)
        val ov = ARM * cos(yaw)
        // 먼 쪽 변의 가운데가 보이는 자리.
        var x = (s.left + s.right) / 2
        var y = s.top
        var width = if (s.cut == Cut.NONE) 0.0 else knownWidth ?: return
        var step = 0
        while (true) {
            val a = x * r0 + y * d0 + f0
            val b = x * r1 + y * d1 + f1
            val down = -(x * r2 + y * d2 + f2)
            val k = slope * b + down
            if (k < 0.03 || b <= 0) return
            val t = (1 - slope * ov) / k
            if (t * b > 25) return
            if (step == 0 && s.cut == Cut.NONE) width = (s.right - s.left) * t
            if (step == 5) {
                val boxWidth = s.right - s.left
                val sa = hypot(max(0.0014, 0.03 * boxWidth), YAW_NOISE)
                val sb = hypot(max(0.0014, 0.04 * min(boxWidth, 0.1)), PITCH_NOISE)
                val still = hypot(0.02 * t, MISPLACED)
                into.add(
                    u = ou + t * a, v = ov + t * b,
                    su = hypot(hypot(t * b * sa, t * a / k * sb), still),
                    sv = hypot(hypot(t * b / k * sb, t * a * sa), still),
                    width = width, index = index,
                )
                return
            }
            step++

            var left = Double.MAX_VALUE
            var right = -Double.MAX_VALUE
            var top = Double.MAX_VALUE
            var nearest = Double.MAX_VALUE
            for (corner in 0..3) {
                val u = t * a + if (corner % 2 == 0) -width / 2 else width / 2
                val v = t * b - if (corner < 2) 0.0 else DEPTH
                val h = -t * down
                val ahead = u * f0 + v * f1 + h * f2
                if (ahead < 0.15) return
                val cx = (u * r0 + v * r1 + h * r2) / ahead
                left = min(left, cx)
                right = max(right, cx)
                top = min(top, (u * d0 + v * d1 + h * d2) / ahead)
                nearest = min(nearest, ahead)
            }
            // 가까운 쪽 변은 먼 쪽 변보다 크게 움직인다. 지나치지 않게 그만큼 줄여 고친다.
            val calm = 2 * nearest / (nearest + t)
            y += s.top - top
            when (s.cut) {
                Cut.NONE -> {
                    x += calm * ((s.left + s.right) - (left + right)) / 2
                    width = max(0.05, width + t * calm * ((s.right - s.left) - (right - left)))
                }
                Cut.LEFT -> x += calm * (s.right - right)
                Cut.RIGHT -> x += calm * (s.left - left)
            }
        }
    }

    private fun tooNarrow(length: Double, least: Double) = if (length < least) NARROW * (1 - length / least) else 0.0

    private fun tooClose(groups: List<Group>, least: Double): Double {
        var total = 0.0
        for (i in 1 until groups.size) total += tooNarrow(groups[i].mean - groups[i - 1].mean, least)
        return total
    }

    /** 줄 간격이 보통 교실과 다른 만큼의 벌점. 없으면 교실 전체를 아주 작게 줄인 답도 그럴듯해진다. */
    private fun unusual(rows: List<Group>): Double {
        val gaps = rows.zipWithNext { p, q -> q.mean - p.mean }.sorted()
        if (gaps.isEmpty()) return 0.0
        val e = ln(gaps[gaps.size / 2] / USUAL_ROW_GAP) / 0.35
        return 10 * e * e
    }

    private class Group(val mean: Double, val count: Int)

    private class Grouping(val cost: Double, val groups: List<Group>)

    private fun group(x: DoubleArray, s: DoubleArray, count: Int?) =
        if (count == null) groupFreely(Sums(x, s)) else groupInto(Sums(x, s), count)

    /** 크기순으로 세운 값의 누적합. 이어진 구간 하나를 한 묶음으로 봤을 때의 어긋난 정도를 바로 구한다. */
    private class Sums(x: DoubleArray, s: DoubleArray) {
        val n = x.size
        private val a = DoubleArray(n + 1)
        private val b = DoubleArray(n + 1)
        private val c = DoubleArray(n + 1)

        init {
            x.indices.sortedBy { x[it] }.forEachIndexed { k, i ->
                val w = 1 / (s[i] * s[i])
                a[k + 1] = a[k] + w
                b[k + 1] = b[k] + w * x[i]
                c[k + 1] = c[k] + w * x[i] * x[i]
            }
        }

        fun spread(from: Int, to: Int): Double {
            val db = b[to] - b[from]
            return c[to] - c[from] - db * db / (a[to] - a[from])
        }

        fun group(from: Int, to: Int) = Group((b[to] - b[from]) / (a[to] - a[from]), to - from)
    }

    private fun groupFreely(x: Sums): Grouping {
        val best = DoubleArray(x.n + 1)
        val prev = IntArray(x.n + 1)
        for (j in 1..x.n) {
            best[j] = best[j - 1] + DROP
            prev[j] = -1
            for (i in j - 1 downTo 0) {
                val e = x.spread(i, j)
                if (e > 150) break
                val t = best[i] + e + NEW_GROUP
                if (t < best[j]) {
                    best[j] = t
                    prev[j] = i
                }
            }
        }
        val groups = ArrayDeque<Group>()
        var j = x.n
        while (j > 0) {
            val i = prev[j]
            if (i < 0) {
                j--
            } else {
                groups.addFirst(x.group(i, j))
                j = i
            }
        }
        return Grouping(best[x.n], groups)
    }

    private fun groupInto(x: Sums, count: Int): Grouping {
        var before = DoubleArray(x.n + 1) { it * DROP }
        val prevs = List(count) { IntArray(x.n + 1) { -1 } }
        for (prev in prevs) {
            val best = DoubleArray(x.n + 1) { IMPOSSIBLE }
            for (j in 1..x.n) {
                best[j] = best[j - 1] + DROP
                for (i in j - 1 downTo 0) {
                    val e = x.spread(i, j)
                    if (e > 400) break
                    val t = before[i] + e
                    if (t < best[j]) {
                        best[j] = t
                        prev[j] = i
                    }
                }
            }
            before = best
        }
        val groups = ArrayDeque<Group>()
        var j = x.n
        var k = count
        while (k > 0 && j > 0) {
            val i = prevs[k - 1][j]
            if (i < 0) {
                j--
            } else {
                groups.addFirst(x.group(i, j))
                j = i
                k--
            }
        }
        return Grouping(before[x.n], groups)
    }

    /** 수를 모를 때, 너무 가까운 묶음은 합치고 책상이 몇 개 안 되는 묶음은 버린다. */
    private fun tidy(found: List<Group>): List<Group> {
        val groups = found.toMutableList()
        while (groups.size > 2) {
            val gaps = groups.zipWithNext { p, q -> q.mean - p.mean }
            val usual = gaps.sorted()[floor(gaps.size * 0.6).toInt()]
            val i = gaps.indices.minBy { gaps[it] }
            if (gaps[i] >= 0.5 * usual) break
            val q = groups.removeAt(i + 1)
            val p = groups[i]
            groups[i] = Group((p.mean * p.count + q.mean * q.count) / (p.count + q.count), p.count + q.count)
        }
        val median = groups.map(Group::count).sorted().getOrElse(groups.size / 2) { 0 }
        return groups.filter { it.count >= max(2.0, 0.3 * median) }
    }

    /** 가장 가까운 칸의 번호. 너무 멀면 -1이다. */
    private fun nearest(x: Double, s: Double, groups: List<Group>): Int {
        val gap = groups.zipWithNext { p, q -> q.mean - p.mean }.minOrNull() ?: 2.0
        val k = groups.indices.minBy { abs(groups[it].mean - x) }
        return if (abs(groups[k].mean - x) < max(0.5 * gap, 2 * s)) k else -1
    }

    private fun List<Group>.meanGap() = if (size > 1) (last().mean - first().mean) / (size - 1) else 2.0

    /** 앞에서부터 놓인 책상들([v])을 서로 다른 줄에 넣는다. 돌려주는 값은 줄 번호이고, 넣지 못하면 -1이다. */
    private fun inDistinctRows(v: List<Double>, rows: List<Group>): IntArray {
        val reach = 0.5 * rows.meanGap()
        val best = Array(v.size + 1) { DoubleArray(rows.size + 1) }
        val how = Array(v.size + 1) { IntArray(rows.size + 1) }
        for (i in 1..v.size) for (r in 0..rows.size) {
            best[i][r] = best[i - 1][r] + SKIP
            if (r == 0) continue
            val e = (v[i - 1] - rows[r - 1].mean) / reach
            if (abs(e) < 2 && best[i - 1][r - 1] + e * e < best[i][r]) {
                best[i][r] = best[i - 1][r - 1] + e * e
                how[i][r] = PUT
            }
            if (best[i][r - 1] < best[i][r]) {
                best[i][r] = best[i][r - 1]
                how[i][r] = NEXT_ROW
            }
        }
        val rowOf = IntArray(v.size) { -1 }
        var i = v.size
        var r = rows.size
        while (i > 0) when (how[i][r]) {
            PUT -> rowOf[--i] = --r
            NEXT_ROW -> r--
            else -> i--
        }
        return rowOf
    }

    private const val SKIP = 4.0
    private const val PUT = 1
    private const val NEXT_ROW = 2

    private fun rad(deg: Double) = deg * PI / 180
}

/** 카메라가 책상 면보다 높은 만큼(m). 어른이 서서 들었을 때의 어림값이다. */
const val CAMERA_ABOVE_DESK_M = 1.1

private const val SEAT_WIDTH_M = 0.6

fun LayoutSolution.toLayout(): ClassroomLayout {
    val rows = rowCenters.size
    val cols = colCenters.size
    val found = cells.filterNotNull().toSet()
    // 좌석 수는 같은 칸이면 모든 줄이 같다고 보고, 칸마다 책상 폭의 가운데값으로 정한다.
    val seats = List(cols) { c ->
        cells.indices.filter { cells[it]?.col == c }.mapNotNull { widths[it] }.lowerMedian()?.let(::seatsFor)
    }
    val usual = seats.filterNotNull().groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: 1
    val gaps = colCenters.zipWithNext { a, b -> b - a }
    val usualGap = gaps.lowerMedian() ?: 0.0
    return ClassroomLayout(
        rows = rows,
        cols = cols,
        desks = List(rows * cols) { i ->
            val cell = Cell(i / cols, i % cols)
            Desk(cell.row, cell.col, seats[cell.col] ?: usual, cell in found)
        },
        aisles = gaps.indices.filter { gaps[it] > 1.5 * usualGap }.toSet(),
    )
}

private fun seatsFor(width: Double) = (width * CAMERA_ABOVE_DESK_M / SEAT_WIDTH_M).roundToInt().coerceIn(1, 3)

private fun List<Double>.lowerMedian() = if (isEmpty()) null else sorted()[(size - 1) / 2]
