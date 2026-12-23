package com.nyangi.proctor.route

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.GridPoint
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/** 걸음 하나. [atMs]는 부팅 뒤 지난 시간, [yawDeg]는 위에서 볼 때 시계 반대 방향으로 돈 각도다. 기준 방향은 정해져 있지 않다. */
data class Step(val atMs: Long, val yawDeg: Double)

/**
 * 걸으면서 잴 때 지나갈 곳. 통로를 하나씩 오가며 모두 지난다.
 *
 * 통로가 하나뿐이면 앞과 뒤를 옆으로도 걷는다. 한 줄로만 걸으면 왼쪽과 오른쪽을 가릴 수 없다.
 * [backOpen]이 false면 맨 뒤로는 옆 통로로 넘어가지 않고 되돌아 나온다. 걸을 수 없는 구조도면 null.
 */
fun ClassroomLayout.walkStops(backOpen: Boolean = true): List<GridPoint>? {
    if (!isUsable) return null
    val front = -OUTSIDE
    val back = rows - 1 + OUTSIDE
    val end = rows - 1f
    val inner = aisles.filter { it in 0 until cols - 1 }.sorted().map { it + .5f }
    val lanes = inner.ifEmpty { listOf(-OUTSIDE, cols - 1 + OUTSIDE) }
    if (inner.size == 1) {
        val x = inner.single()
        val sides = GridPoint(0f, front) to GridPoint(cols - 1f, if (backOpen) back else front)
        return listOf(sides.first) + (if (backOpen) listOf(GridPoint(x, front), GridPoint(x, back)) else listOf(GridPoint(x, end))) + sides.second
    }
    // 뒤가 막혔으면 다음 통로의 앞으로 가는 가장 짧은 길이 온 길을 되돌아 나오는 길이다.
    return lanes.flatMapIndexed { i, x ->
        if (backOpen) listOf(GridPoint(x, front), GridPoint(x, back)).let { if (i % 2 == 0) it else it.reversed() } else listOf(GridPoint(x, front), GridPoint(x, end))
    }
}

/** 걸을 길. 길이는 미터다. */
class WalkPath(layout: ClassroomLayout, val stops: List<GridPoint>) {
    /** 꺾이는 곳까지 모두 든 길. 갈 수 없으면 비어 있다. */
    val points = planRoute(RouteRequest(layout, 0, stops.first(), stops.drop(1))).points.let { all -> all.filterIndexed { i, p -> i == 0 || p != all[i - 1] } }
    private val at = points.map(layout::metersOf)

    /** 꺾이는 곳마다 출발점에서 걸은 거리. */
    private val reach = at.zipWithNext { (ax, ay), (bx, by) -> hypot(bx - ax, by - ay) }.runningFold(0.0, Double::plus)
    val meters = reach.last()

    /** [stops]마다 출발점에서 걸은 거리. 같은 곳을 두 번 지나도 순서대로 찾는다. */
    val stopMeters: List<Double> = buildList {
        var from = 0
        for (stop in stops) {
            from += points.drop(from).indexOf(stop).coerceAtLeast(0)
            add(reach[from])
        }
    }

    private fun leg(m: Double) = (1 until points.size).firstOrNull { m <= reach[it] } ?: points.lastIndex

    fun pointAt(m: Double): GridPoint {
        if (points.size < 2) return points.first()
        val i = leg(m)
        val share = ((m - reach[i - 1]) / (reach[i] - reach[i - 1])).coerceIn(0.0, 1.0).toFloat()
        val (a, b) = points[i - 1] to points[i]
        return GridPoint(a.x + (b.x - a.x) * share, a.y + (b.y - a.y) * share)
    }

    /** 그 자리에서 걷는 방향. 구조도는 위에서 본 모양이라 시계 반대 방향이 플러스다. */
    fun headingAt(m: Double): Double {
        val i = leg(m)
        return Math.toDegrees(atan2(at[i].second - at[i - 1].second, at[i].first - at[i - 1].first))
    }
}

/** 걸음마다 길의 어디에 있었는지. */
class WalkTrack(private val startMs: Long, private val steps: List<Step>, /** 걸음마다 출발점에서 걸은 거리(m) */ val meters: List<Double>, val strideM: Double, /** 걷는 방향이 길과 크게 다른 걸음의 비율 */ val astray: Double) {
    /** 그때의 자리(m). 멈춰 있던 동안에는 움직이지 않는다. */
    fun metersAt(ms: Long): Double {
        val next = steps.binarySearchBy(ms) { it.atMs }.let { if (it >= 0) it else -it - 1 }
        if (next == steps.size) return meters.lastOrNull() ?: 0.0
        val before = if (next == 0) 0.0 else meters[next - 1]
        val left = maxOf(if (next == 0) startMs else steps[next - 1].atMs, steps[next].atMs - STEP_MS)
        val share = ((ms - left).toDouble() / (steps[next].atMs - left).coerceAtLeast(1)).coerceIn(0.0, 1.0)
        return before + (meters[next] - before) * share
    }
}

/** 한 걸음을 떼는 데 걸리는 시간의 상한. 이보다 오래 걸음이 없으면 서 있던 것이다. */
private const val STEP_MS = 800L
private const val CELL_M = 0.2
private const val USUAL_STRIDE_M = 0.6

/** 출발할 때와 걸을 때 휴대폰을 든 방향은 알 수 없으므로 모두 넣어 본다(도). */
private const val TURN_STEP = 15
private const val YAW_ERROR = 25.0
/** 모퉁이를 돌거나 두리번거린 걸음 하나가 전체를 끌고 가지 못하게 한다. */
private const val YAW_CAP = 4.0
private const val ASTRAY_DEG = 60.0
/** 끝에 이르지 못한 채 끝냈다고 보는 데 드는 값. */
private const val EARLY = 6f

/**
 * 걸음의 수와 방향을 정해진 길에 맞춘다. 보폭은 사람마다 달라서 함께 구한다.
 *
 * 걸음마다 [CELL_M] 간격의 자리 가운데 어디였는지를, 한 걸음의 길이와 걷는 방향이 가장 잘 맞게 고른다(비터비).
 * [finished]면 길의 끝까지 걸었을 가능성을 크게 본다.
 */
fun WalkPath.follow(startMs: Long, steps: List<Step>, finished: Boolean): WalkTrack {
    if (steps.isEmpty() || points.size < 2) return WalkTrack(startMs, steps, steps.map { 0.0 }, USUAL_STRIDE_M, 0.0)
    val cells = (meters / CELL_M).roundToInt() + 1
    val step = meters / (cells - 1)
    val headings = DoubleArray(cells) { headingAt(it * step) }
    val strides = if (finished) (35..90 step 5).map { it / 100.0 } else listOf(.45, .6, .75)

    // 걷는 방향이 어긋난 값은 보폭과 무관하므로 방향마다 한 번만 구한다.
    val kinds = headings.distinct()
    val kind = IntArray(cells) { kinds.indexOf(headings[it]) }
    var best: List<Int> = emptyList()
    var bestCost = Float.POSITIVE_INFINITY
    var bestStride = USUAL_STRIDE_M
    var bestTurn = 0
    for (turn in 0 until 360 step TURN_STEP) {
        val yaw = Array(steps.size) { i ->
            FloatArray(kinds.size) { k -> (gap(steps[i].yawDeg + turn, kinds[k]) / YAW_ERROR).let { minOf(it * it / 2, YAW_CAP) }.toFloat() }
        }
        for (stride in strides) {
            val most = (2.2 * stride / step).toInt()
            // 잘못 센 걸음은 나아가지 않고, 놓친 걸음은 두 배로 나아간다.
            val move = FloatArray(most + 1) { n -> ((n * step - stride) / (.35 * stride)).let { minOf(it * it / 2, 5.0) }.toFloat() }
            val prior = ((stride - USUAL_STRIDE_M) / .12).let { it * it / 2 }.toFloat()
            var cost = FloatArray(cells) { if (it == 0) prior else Float.POSITIVE_INFINITY }
            val from = Array(steps.size) { ByteArray(cells) }
            for (i in steps.indices) {
                val next = FloatArray(cells) { Float.POSITIVE_INFINITY }
                for (cell in 0 until minOf(cells, (i + 1) * most + 1)) {
                    for (n in 0..minOf(most, cell)) {
                        val c = cost[cell - n] + move[n]
                        if (c < next[cell]) {
                            next[cell] = c
                            from[i][cell] = n.toByte()
                        }
                    }
                    next[cell] += yaw[i][kind[cell]]
                }
                cost = next
            }
            if (finished) for (cell in cost.indices) if ((cells - 1 - cell) * step > stride) cost[cell] += EARLY
            val end = cost.indices.minBy { cost[it] }
            if (cost[end] < bestCost) {
                bestCost = cost[end]
                bestStride = stride
                bestTurn = turn
                var cell = end
                best = steps.indices.reversed().map { i -> cell.also { cell -= from[i][cell] } }.reversed()
            }
        }
    }
    val astray = steps.indices.count { gap(steps[it].yawDeg + bestTurn, headings[best[it]]) > ASTRAY_DEG }.toDouble() / steps.size
    return WalkTrack(startMs, steps, best.map { it * step }, bestStride, astray)
}

/** 두 방향 사이의 각도(0~180). */
private fun gap(a: Double, b: Double) = abs(((a - b) % 360 + 540) % 360 - 180)
