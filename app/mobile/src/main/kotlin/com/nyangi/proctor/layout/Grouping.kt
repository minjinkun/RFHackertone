package com.nyangi.proctor.layout

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

// 한 방향으로 늘어선 책상들을 줄이나 칸으로 묶는다.

/**
 * 줄이나 칸을 하나 늘릴 때의 벌점. 이만큼은 책상이 잘 모여야 줄이나 칸으로 인정한다.
 * 알려 준 수보다 적게 찾았을 때는 덜 따지지만, 0으로 두면 가려진 줄 대신 보이는 줄을 둘로 쪼갠다.
 */
internal const val NEW_GROUP = 12.0
internal const val EXPECTED_GROUP = 8.0

/** 책상 하나를 버릴 때의 벌점. */
internal const val DROP = 7.0

/** 줄이나 칸의 자리를 찾는 눈금. */
private const val STEP = 0.08

/** 책상 묶음을 어느 줄에도 넣지 않을 때의 벌점. */
private const val SKIP = 4.0
private const val PUT = 1
private const val NEXT_ROW = 2

/** support는 이 묶음을 얼마나 믿을 수 있는지다. 따로 정하지 않으면 책상 수와 같다. */
internal class Group(val mean: Double, val count: Int, val support: Double = count.toDouble())

internal class Grouping(val cost: Double, val groups: List<Group>)

/**
 * 책상 자리 [x]가 모인 곳을 찾는다. s는 자리의 오차, trust는 책상을 믿는 정도, least는 묶음 사이의 가장 좁은 간격, gapCost는 간격에 주는 벌점이다.
 */
internal fun group(
    x: DoubleArray, s: DoubleArray, trust: DoubleArray?, least: Double,
    newGroup: Double = NEW_GROUP, gapCost: (Double) -> Double = { 0.0 },
): Grouping {
    if (x.isEmpty()) return Grouping(0.0, emptyList())
    val start = x.min()
    val bins = ((x.max() - start) / STEP).toInt() + 2
    // 그 자리에 묶음을 두면 아끼는 벌점. 한 책상이 두 묶음에서 겹쳐 세이지 않게 간격의 절반 안에서만 본다.
    val gain = DoubleArray(bins) { -newGroup }
    for (i in x.indices) {
        val reach = min(0.5 * least, sqrt(DROP) * s[i])
        val from = max(0, ((x[i] - reach - start) / STEP).toInt() + 1)
        val to = min(bins - 1, ((x[i] + reach - start) / STEP).toInt())
        for (b in from..to) {
            val e = (start + b * STEP - x[i]) / s[i]
            gain[b] += DROP - e * e
        }
    }
    val near = max(1, (least / STEP).toInt())
    val costs = DoubleArray(max(near + 1, (4 * least / STEP).toInt())) { gapCost(it * STEP) }
    val chosen = chain(gain, near, costs)
    val centers = chosen.map { start + it * STEP }
    val saved = chosen.sumOf { gain[it] } - chosen.zipWithNext { p, q -> costs[min(q - p, costs.lastIndex)] }.sum()
    val groups = centers.map { c ->
        var weight = 0.0
        var sum = 0.0
        var size = 0
        var support = 0.0
        for (i in x.indices) if (abs(x[i] - c) < min(0.5 * least, sqrt(DROP) * s[i])) {
            val w = 1 / (s[i] * s[i])
            weight += w
            sum += w * x[i]
            size++
            support += trust?.get(i) ?: 1.0
        }
        Group(if (size == 0) c else sum / weight, size, support)
    }.fold(emptyList<Group>()) { kept, g ->
        // 가운데값을 다시 재면서 옆 묶음에 바짝 붙은 것은 같은 묶음이다.
        if (kept.isNotEmpty() && g.mean - kept.last().mean < 0.7 * least) kept else kept + g
    }
    return Grouping(DROP * x.size - saved, groups)
}

/** 아끼는 벌점의 합이 가장 큰 자리들을 고른다. 서로 [near]칸 이상 떨어져야 한다. */
private fun chain(gain: DoubleArray, near: Int, costs: DoubleArray): List<Int> {
    val best = DoubleArray(gain.size)
    val from = IntArray(gain.size) { -1 }
    // costs보다 먼 앞자리는 벌점이 모두 같으니 그중 가장 좋은 것만 기억한다.
    var farBest = -1
    for (b in gain.indices) {
        var value = 0.0
        val far = b - costs.size
        if (far >= 0 && (farBest < 0 || best[far] > best[farBest])) farBest = far
        if (farBest >= 0 && best[farBest] - costs.last() > value) {
            value = best[farBest] - costs.last()
            from[b] = farBest
        }
        for (d in near until min(costs.size, b + 1)) if (best[b - d] - costs[d] > value) {
            value = best[b - d] - costs[d]
            from[b] = b - d
        }
        best[b] = value + gain[b]
    }
    var b = best.indices.maxBy { best[it] }
    if (best[b] <= 0) return emptyList()
    val chosen = ArrayDeque<Int>()
    while (b >= 0) {
        chosen.addFirst(b)
        b = from[b]
    }
    return chosen
}

/** 덜 확실한 묶음 [maybe]에서 책상이 많은 것부터 더해 [count]개까지 채운다. */
internal fun List<Group>.addLikely(maybe: List<Group>, count: Int, least: Double): List<Group> {
    val all = toMutableList()
    for (g in maybe.sortedByDescending(Group::support)) {
        if (all.size >= count) break
        if (all.none { abs(it.mean - g.mean) < 0.9 * least }) all += g
    }
    return all.sortedBy(Group::mean)
}

/** 통째로 안 보인 줄을 보통 간격으로 끼워 넣어 [count]개로 만든다. 넓은 틈부터 채우고 나머지는 끝에 둔다. */
internal fun withUnseen(seen: List<Group>, count: Int, usualGap: Double, fillGaps: Boolean): List<Group> {
    val gaps = seen.zipWithNext { p, q -> q.mean - p.mean }.sorted()
    val usual = if (gaps.isEmpty()) usualGap else gaps[(gaps.size - 1) / 2]
    val all = seen.toMutableList()
    while (fillGaps && all.size < count) {
        val i = (1 until all.size).maxByOrNull { all[it].mean - all[it - 1].mean } ?: break
        val gap = all[i].mean - all[i - 1].mean
        val steps = (gap / usual).roundToInt()
        if (steps < 2) break
        all.add(i, Group(all[i - 1].mean + gap / steps, 0))
    }
    while (all.size < count) all += Group(all.last().mean + usual, 0)
    return all
}

internal fun List<Group>.meanGap() = if (size > 1) (last().mean - first().mean) / (size - 1) else 2.0

/** 앞에서부터 놓인 책상 묶음들([v])을 서로 다른 줄에 넣는다. 돌려주는 값은 줄 번호이고, 넣지 못하면 -1이다. */
internal fun inDistinctRows(v: List<Double>, rows: List<Group>): IntArray {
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
