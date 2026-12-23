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

/**
 * 사진에서 찾은 책상 하나. (x, y)는 상자 윗변의 가운데다.
 * 사진 한가운데가 원점이고 모든 길이는 초점거리로 나눈 값이다.
 */
data class Sighting(val photo: Int, val x: Double, val y: Double, val width: Double)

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
 * 여러 장에서 찾은 책상을 바닥면에 투영해 줄과 칸으로 묶는다. 원본은 tools/layout_sim.mjs다.
 *
 * 교실이 카메라 앞쪽에서 얼마나 돌아가 있는지(각도)와 바닥이 얼마나 올라가는지(기울기)를 바꿔 가며
 * 책상이 줄과 칸에 가장 잘 모이는 값을 고른다. 원본에 없는 것은 [narrow] 벌점 하나다.
 */
object LayoutSolver {
    /** 묶음을 하나 늘릴 때와 책상 하나를 버릴 때의 벌점. */
    private const val NEW_GROUP = 12.0
    private const val DROP = 7.0

    /** 휴대폰을 든 팔 길이. 몸을 축으로 도니까 카메라가 이만큼 앞에 있다. */
    private const val ARM = 0.45

    /** 센서 방위와 기울기의 오차(라디안). */
    private const val YAW_NOISE = 0.012
    private const val PITCH_NOISE = 0.0045

    /** 칸 간격은 책상 폭의 이 배수보다, 줄 간격은 이 길이보다 좁을 수 없다. 어긴 만큼 벌점을 준다. */
    private const val MIN_COL_GAP = 0.8
    private const val MIN_ROW_GAP = 0.6
    private const val NARROW = 80.0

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
        val rays = raysOf(facingFront(poses), sightings)
        if (rays.size < 4) return null

        // limit보다 나쁜 것이 확실해지면 끝까지 계산하지 않는다.
        fun cost(angle: Double, slope: Double, limit: Double): Double {
            val p = project(rays, angle, slope)
            if (p.size < 0.45 * rays.size || p.size < max(rows ?: 1, cols ?: 1)) return IMPOSSIBLE
            var total = DROP * 2 * (rays.size - p.size) + p.widthCost + (slope / 0.25) * (slope / 0.25)
            total += group(p.u, p.su, cols).let { if (cols == null) it.cost else it.cost + narrow(it.groups, MIN_COL_GAP * p.usualWidth) }
            if (total > limit) return total
            return total + group(p.v, p.sv, rows).let { if (rows == null) it.cost else it.cost + narrow(it.groups, MIN_ROW_GAP) }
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

        val p = project(rays, best.angle, best.slope)
        val colGroups = group(p.u, p.su, cols).groups.let { if (cols == null) tidy(it) else it }
        val rowGroups = group(p.v, p.sv, rows).groups.let { if (rows == null) tidy(it) else it }
        if (colGroups.isEmpty() || rowGroups.isEmpty()) return null

        val colOf = assign(p.u, p.su, colGroups)
        val rowOf = assign(p.v, p.sv, rowGroups)
        val cells = arrayOfNulls<Cell>(rays.size)
        val widths = arrayOfNulls<Double>(rays.size)
        for (k in 0 until p.size) if (rowOf[k] >= 0 && colOf[k] >= 0) {
            cells[p.index[k]] = Cell(rowOf[k], colOf[k])
            widths[p.index[k]] = p.width[k]
        }
        return LayoutSolution(rowGroups.map(Group::mean), colGroups.map(Group::mean), cells.asList(), widths.asList())
    }

    private class Guess(val cost: Double, val angle: Double, val slope: Double)

    /** 카메라에서 책상으로 뻗은 선. nx와 ny는 상자 위치의 오차다. */
    private class Ray(
        val dx: Double, val dy: Double, val dz: Double,
        val ox: Double, val oy: Double,
        val nx: Double, val ny: Double, val width: Double,
    )

    private fun raysOf(poses: List<PhotoPose>, sightings: List<Sighting>) = sightings.map { s ->
        val pose = poses[s.photo]
        fun world(i: Int) = s.x * pose.right[i] + s.y * pose.down[i] + pose.forward[i]
        Ray(
            world(0), world(1), world(2),
            ARM * sin(pose.yaw), ARM * cos(pose.yaw),
            max(0.0014, 0.03 * s.width), max(0.0014, 0.04 * min(s.width, 0.1)), s.width,
        )
    }

    /** 바닥면에 놓은 책상들. u는 오른쪽, v는 뒤쪽이고 su와 sv는 각각의 오차다. */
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

        fun trim() {
            u = u.copyOf(size)
            v = v.copyOf(size)
            su = su.copyOf(size)
            sv = sv.copyOf(size)
            width = width.copyOf(size)
        }
    }

    private fun project(rays: List<Ray>, angle: Double, slope: Double): Projected {
        val c = cos(angle)
        val n = sin(angle)
        val p = Projected(rays.size)
        rays.forEachIndexed { i, r ->
            val a = r.dx * c - r.dy * n
            val b = r.dx * n + r.dy * c
            val ou = r.ox * c - r.oy * n
            val ov = r.ox * n + r.oy * c
            val k = slope * b - r.dz
            if (k < 0.03 || b <= 0) return@forEachIndexed
            val t = (1 - slope * ov) / k
            if (t * b > 25) return@forEachIndexed
            val sa = hypot(r.nx, YAW_NOISE)
            val sb = hypot(r.ny, PITCH_NOISE)
            val j = p.size++
            p.u[j] = ou + t * a
            p.v[j] = ov + t * b
            p.su[j] = hypot(hypot(t * b * sa, t * a / k * sb), 0.02 * t)
            p.sv[j] = hypot(hypot(t * b / k * sb, t * a * sa), 0.02 * t)
            p.width[j] = r.width * t
            p.index[j] = i
        }
        if (p.size >= 4) dropOddWidths(p)
        p.trim()
        return p
    }

    /** 폭이 가운데값과 1.5배 넘게 다른 상자는 책상이 아닌 것으로 본다. */
    private fun dropOddWidths(p: Projected) {
        val median = p.width.copyOf(p.size).apply(DoubleArray::sort)[p.size / 2]
        p.usualWidth = median
        var kept = 0
        for (i in 0 until p.size) {
            val e = ln(p.width[i] / median)
            if (abs(e) >= 0.4) continue
            p.widthCost += 0.5 * min(9.0, (e / 0.12) * (e / 0.12))
            p.u[kept] = p.u[i]
            p.v[kept] = p.v[i]
            p.su[kept] = p.su[i]
            p.sv[kept] = p.sv[i]
            p.width[kept] = p.width[i]
            p.index[kept] = p.index[i]
            kept++
        }
        p.size = kept
    }

    private fun narrow(groups: List<Group>, least: Double): Double {
        var total = 0.0
        for (i in 1 until groups.size) {
            val gap = groups[i].mean - groups[i - 1].mean
            if (gap < least) total += NARROW * (1 - gap / least)
        }
        return total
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

    private fun assign(x: DoubleArray, s: DoubleArray, groups: List<Group>): IntArray {
        val gap = groups.zipWithNext { p, q -> q.mean - p.mean }.minOrNull() ?: 2.0
        return IntArray(x.size) { i ->
            val k = groups.indices.minBy { abs(groups[it].mean - x[i]) }
            if (abs(groups[k].mean - x[i]) < max(0.5 * gap, 2 * s[i])) k else -1
        }
    }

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
