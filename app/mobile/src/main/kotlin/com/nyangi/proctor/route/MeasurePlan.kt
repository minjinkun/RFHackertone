package com.nyangi.proctor.route

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.seats
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 신호 세기가 거리에 따라 줄어드는 정도와 흔들림. 실제 교실에서 재지 않은 가정값이므로 재고 나면 바꾼다.
 * 세기 = 1m 기준 세기 - 10 * [pathLoss] * log10(거리) + 흔들림.
 */
data class SignalModel(
    val pathLoss: Double = 2.5,
    /** 벽과 사람 때문에 자리마다 생기는 차이(dB). 한곳에 오래 서 있어도 줄지 않는다. */
    val placeDb: Double = 4.0,
    /** 같은 자리에서 측정 한 번마다 흔들리는 정도(dB). 여러 번 재서 평균하면 줄어든다. */
    val windowDb: Double = 3.0,
    /** 측정 한 번의 길이(초). 수집 계약의 창 길이와 같다. */
    val windowSeconds: Int = 2,
    /** 손에 든 센서와 책상 위 기기의 높이 차이(m). */
    val heightM: Double = 0.5,
) {
    /** 더 서 있어도 전체 흔들림이 10% 넘게 줄지 않는 측정 횟수. */
    val windows = ceil((windowDb / placeDb).let { it * it } / (1.1 * 1.1 - 1)).toInt().coerceIn(2, 10)
    val dwellSeconds = windows * windowSeconds
    val stopDb = sqrt(placeDb * placeDb + windowDb * windowDb / windows)
}

data class MeasurePlan(
    /** 재는 순서대로. 모든 지점에서 [dwellSeconds]초씩 멈춘다. */
    val stops: List<GridPoint>,
    val dwellSeconds: Int,
    /** 교탁에서 마지막 지점까지 걷는 길. */
    val route: List<GridPoint>,
    /** 걷는 시간과 멈추는 시간의 합. */
    val totalSeconds: Int,
    /** 신호 모델이 맞을 때 책상마다 예상되는 위치 오차의 평균(m). 실제 정확도가 아니다. */
    val expectedErrorM: Double,
)

/** 기기의 가로·세로 위치와 세기 세 가지를 모르므로 세 곳이 필요하고, 잘못 잰 값을 알아챌 한 곳을 더한다. */
private const val MIN_STOPS = 4
private const val MAX_STOPS = 6

/** 한 곳을 늘려도 오차가 이 비율만큼 줄지 않으면 늘리지 않는다. */
private const val WORTH = 0.10
private const val WALK_M_PER_S = 0.8

/** 한 방향으로만 재서 위치를 정할 수 없는 경우까지 견줄 수 있게 두는 상한(m). */
private const val MAX_ERROR_M = 20.0
private const val MAX_SOURCES = 64

/**
 * 센서를 들고 다니며 신호원의 위치를 찾을 때 멈춰서 잴 곳을 고른다.
 *
 * 걸을 수 있는 곳 가운데, 세기로 위치를 구할 때 나올 수 있는 오차의 하한(크라메르-라오)이 가장 작은 조합이다.
 * [suspects]에 좌석 이름이 있으면 그 자리만, 없으면 모든 책상을 기준으로 한다. 잴 수 없는 구조도면 null.
 */
fun ClassroomLayout.planMeasurement(
    suspects: Collection<String> = emptyList(),
    signal: SignalModel = SignalModel(),
    blocked: List<Blocked> = emptyList(),
    /** 걸을 자리가 있으면 적어도 이만큼 고른다. */
    atLeast: Int = MIN_STOPS,
): MeasurePlan? {
    if (!isUsable) return null
    val walk = WalkGraph(this, blocked = blocked)
    val start = walk.find(podiumPoint) ?: return null
    val reach = walk.shortest(start).length
    val spots = walk.nodes.indices.filter { reach[it].isFinite() }
    if (spots.size < MIN_STOPS) return null
    val named = seats().filter { it.id in suspects }.map { it.desk }.distinct()
    val all = named.ifEmpty { desks.filter { it.found } }.map { GridPoint(it.col.toFloat(), it.row.toFloat()) }
    val sources = if (all.size <= MAX_SOURCES) all else List(MAX_SOURCES) { all[it * all.size / MAX_SOURCES] }
    val score = Score(this, spots.map { walk.nodes[it] }, sources, signal)

    val fewest = atLeast.coerceIn(MIN_STOPS, minOf(MAX_STOPS, spots.size))
    var best = score.choose(fewest)
    for (count in fewest + 1..minOf(MAX_STOPS, spots.size)) {
        val more = score.choose(count)
        if (score.error(more) > score.error(best) * (1 - WORTH)) break
        best = more
    }
    val order = shortestOrder(walk, start, best.map { spots[it] })
    val stops = order.map { walk.nodes[it] }
    val route = planRoute(RouteRequest(this, 0, podiumPoint, stops, blocked))
    return MeasurePlan(
        stops = stops,
        dwellSeconds = signal.dwellSeconds,
        route = route.points,
        totalSeconds = ceil(route.meters / WALK_M_PER_S).toInt() + stops.size * signal.dwellSeconds,
        expectedErrorM = score.error(best),
    )
}

/** [stops]에서 쟀을 때 책상마다 예상되는 위치 오차의 평균(m). */
fun ClassroomLayout.expectedErrorM(stops: List<GridPoint>, signal: SignalModel = SignalModel()): Double =
    Score(this, stops, desks.filter { it.found }.map { GridPoint(it.col.toFloat(), it.row.toFloat()) }, signal).error(stops.indices.toList())

/** 고른 지점들이 신호원 후보마다 위치를 얼마나 잘 가려내는지. */
private class Score(room: ClassroomLayout, private val spots: List<GridPoint>, sources: List<GridPoint>, signal: SignalModel) {
    /** 신호원이 1m 움직일 때 지점마다 세기가 바뀌는 정도. 흔들림의 크기로 나눈 값이다. */
    private val slopes = sources.map { source ->
        val (sx, sy) = room.metersOf(source)
        spots.map { spot ->
            val (x, y) = room.metersOf(spot)
            val dx = sx - x
            val dy = sy - y
            val k = -10 * signal.pathLoss / ln(10.0) / (dx * dx + dy * dy + signal.heightM * signal.heightM) / signal.stopDb
            k * dx to k * dy
        }
    }

    fun error(chosen: List<Int>) = slopes.sumOf { at ->
        // 기기의 세기를 모르므로 지점마다의 값이 아니라 지점 사이의 차이만 쓸 수 있다.
        val mx = chosen.sumOf { at[it].first } / chosen.size
        val my = chosen.sumOf { at[it].second } / chosen.size
        var xx = 0.0
        var yy = 0.0
        var xy = 0.0
        for (i in chosen) {
            val x = at[i].first - mx
            val y = at[i].second - my
            xx += x * x
            yy += y * y
            xy += x * y
        }
        val det = xx * yy - xy * xy
        if (det < 1e-9) MAX_ERROR_M else sqrt((xx + yy) / det).coerceAtMost(MAX_ERROR_M)
    } / slopes.size

    /** 멀리 떨어진 곳들에서 시작해, 한 곳씩 바꿔 봐도 더 나아지지 않을 때까지 고친다. */
    fun choose(count: Int): List<Int> = listOf(0, spots.size / 2).map { first ->
        val chosen = mutableListOf(first)
        while (chosen.size < count) {
            chosen += spots.indices.filter { it !in chosen }.maxBy { i ->
                chosen.minOf { j -> (spots[i].x - spots[j].x).let { it * it } + (spots[i].y - spots[j].y).let { it * it } }
            }
        }
        var error = error(chosen)
        do {
            var better = false
            for (slot in chosen.indices) for (spot in spots.indices) {
                if (spot in chosen) continue
                val old = chosen[slot]
                chosen[slot] = spot
                val next = error(chosen)
                if (next < error - 1e-9) {
                    error = next
                    better = true
                } else {
                    chosen[slot] = old
                }
            }
        } while (better)
        chosen.toList()
    }.minBy(::error)
}

/** [start]에서 출발해 모두 들르는 가장 짧은 순서. 거리가 같으면 먼저 지나는 곳부터 잰다. 많아야 여섯 곳이라 모두 따져 본다. */
private fun shortestOrder(walk: WalkGraph, start: Int, stops: List<Int>): List<Int> {
    val length = (stops + start).associateWith { walk.shortest(it).length }
    var best = stops
    var bestCost = Double.POSITIVE_INFINITY
    fun visit(path: List<Int>, so: Double, arrivals: Double) {
        val cost = so + arrivals * 1e-4
        if (cost >= bestCost) return
        if (path.size == stops.size) {
            best = path
            bestCost = cost
            return
        }
        for (next in stops) if (next !in path) {
            val at = so + length.getValue(path.lastOrNull() ?: start)[next]
            visit(path + next, at, arrivals + at)
        }
    }
    visit(emptyList(), 0.0, 0.0)
    return best
}
