package com.nyangi.proctor.layout

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin

/** 돌며 찍을 때 카메라가 회전축보다 앞에 있는 만큼. 실제 사진에서는 팔을 뻗어 도는 것보다 손목에서 도는 것에 가까웠다. */
private const val ARM = 0.2

/** 두 사진에서 이만큼 안에 있으면 같은 책상으로 볼 수 있다. */
private const val SAME_V = 0.35
private const val SAME_EDGE = 0.45

/** 크기 비율(로그)과 선 자리가 예상에서 이만큼 벗어나는 것은 흔하다. */
private const val USUAL_SCALE = 0.12
private const val USUAL_SHIFT = 1.0

/** 겹친 책상이 이만큼도 안 맞으면 겹치지 않은 것으로 보고 제자리에서 돌며 찍었다고 여긴다. */
private const val ENOUGH = 1.5

private const val ANCHORS = 10

/** 이보다 먼 책상은 자리가 부정확해서 멀수록 덜 믿는다. */
private const val NEAR = 2.0

private val SCALES = DoubleArray(9) { exp((it - 4) * 0.06) }

/**
 * 사진마다 카메라가 서 있던 자리와 높이가 조금씩 다르다. 겹쳐 찍힌 책상을 맞춰 한 좌표로 옮기는 값을 구한다.
 * poses는 교실 방향으로 돌려 둔 것이고, desks는 사진마다 그 사진의 카메라를 원점으로 놓은 책상들이다.
 */
internal fun alignPhotos(poses: List<PhotoPose>, desks: List<List<FloorDesk>>): List<Move> {
    fun standing(i: Int) = poses[i].yaw.let { ARM * sin(it) to ARM * cos(it) }
    val moves = arrayOfNulls<Move>(desks.size)
    val first = desks.indices.maxByOrNull { desks[it].size } ?: return emptyList()
    moves[first] = standing(first).let { (u, v) -> Move(1.0, u, v) }
    val fits = HashMap<Pair<Int, Int>, Fit>()
    // 이미 옮긴 사진 가운데 가장 잘 맞는 사진에 하나씩 이어 붙인다.
    while (moves.any { it == null }) {
        var best: Triple<Int, Int, Fit>? = null
        for (i in desks.indices) if (moves[i] == null) for (j in desks.indices) if (moves[j] != null) {
            val fit = fits.getOrPut(i to j) {
                val (u, v) = standing(i)
                val (u0, v0) = standing(j)
                fit(desks[i], desks[j], u - u0, v - v0)
            }
            if (best == null || fit.score > best.third.score) best = Triple(i, j, fit)
        }
        val (i, j, fit) = best!!
        moves[i] = if (fit.score >= ENOUGH) fit.move.then(moves[j]!!) else standing(i).let { (u, v) -> Move(1.0, u, v) }
    }
    val scale = exp(moves.sumOf { ln(it!!.scale) } / moves.size)
    return moves.map { Move(it!!.scale / scale, it.du / scale, it.dv / scale) }
}

private class Fit(val score: Double, val move: Move)

/** [from]을 [to] 위에 가장 잘 겹치게 옮긴다. du와 dv는 제자리에서 돌며 찍었을 때의 예상값이다. */
private fun fit(from: List<FloorDesk>, to: List<FloorDesk>, du: Double, dv: Double): Fit {
    var best = Move(1.0, du, dv)
    if (from.isEmpty() || to.isEmpty()) return Fit(0.0, best)
    var bestScore = Double.NEGATIVE_INFINITY
    fun consider(m: Move): Boolean {
        val score = score(from, to, m, du, dv)
        if (score < bestScore + 1e-6) return false
        bestScore = score
        best = m
        return true
    }
    consider(best)
    // 가까운 책상일수록 자리가 정확하다. 책상이 많으면 가까운 것끼리만 짝지어 본다.
    val anchors = from.sortedBy(FloorDesk::v).take(ANCHORS)
    val targets = to.sortedBy(FloorDesk::v).take(2 * ANCHORS)
    for (a in anchors) for (b in targets) for (s in SCALES) {
        val shiftV = b.v - s * a.v
        if (abs(shiftV - dv) > 2.7) continue
        if (a.cut != Cut.LEFT && b.cut != Cut.LEFT) consider(Move(s, b.left - s * a.left, shiftV))
        if (a.cut != Cut.RIGHT && b.cut != Cut.RIGHT) consider(Move(s, b.right - s * a.right, shiftV))
    }
    var step = 0.1
    while (step > 0.01) {
        val m = best
        // 크기를 바꿀 때는 책상들이 있는 곳이 제자리에 있게 자리도 함께 옮긴다.
        val u = from.sumOf { it.u } / from.size
        val v = from.sumOf { it.v } / from.size
        val moved = listOf(
            Move(m.scale, m.du + step, m.dv), Move(m.scale, m.du - step, m.dv),
            Move(m.scale, m.du, m.dv + step), Move(m.scale, m.du, m.dv - step),
            Move(m.scale * (1 + step / 3), m.du - m.scale * step / 3 * u, m.dv - m.scale * step / 3 * v),
            Move(m.scale * (1 - step / 3), m.du + m.scale * step / 3 * u, m.dv + m.scale * step / 3 * v),
        ).count(::consider)
        if (moved == 0) step /= 2
    }
    return Fit(bestScore, best)
}

private fun score(from: List<FloorDesk>, to: List<FloorDesk>, m: Move, du: Double, dv: Double): Double {
    var total = -sq(ln(m.scale) / USUAL_SCALE) - sq((m.du - du) / USUAL_SHIFT) - sq((m.dv - dv) / USUAL_SHIFT)
    for (a in from) {
        val v = m.scale * a.v + m.dv
        val left = m.scale * a.left + m.du
        val right = m.scale * a.right + m.du
        var gain = 0.0
        for (b in to) {
            val ev = sq((v - b.v) / SAME_V)
            if (ev >= 1) continue
            // 폭이 다르게 잡히거나 한쪽이 잘려도 한쪽 끝은 맞는다.
            var e = Double.MAX_VALUE
            if (a.cut != Cut.LEFT && b.cut != Cut.LEFT) e = min(e, abs(left - b.left))
            if (a.cut != Cut.RIGHT && b.cut != Cut.RIGHT) e = min(e, abs(right - b.right))
            gain = maxOf(gain, 1 - ev - sq(e / SAME_EDGE))
        }
        total += gain * min(1.0, NEAR / a.v)
    }
    return total
}

private fun sq(x: Double) = x * x
