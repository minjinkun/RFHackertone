package com.nyangi.proctor.scan

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max

/** 구조도의 책상 하나. 좌표는 미터이고, 원점과 방향은 [StopReading]과 같기만 하면 된다. */
data class DeskSpot(val id: String, val x: Double, val y: Double)

/** 측정 지점 하나에서 들은 대상 기기의 세기. 재었는데 들리지 않았으면 [rssiDbm]이 null이다. 재지 못한 지점은 넣지 않는다. */
data class StopReading(val x: Double, val y: Double, val rssiDbm: Double?)

data class DeskChance(val desk: DeskSpot, val chance: Double)

/** [desks]는 가능성이 큰 순서다. 모든 책상과 [outsideChance]를 더하면 1이다. */
data class DeskEstimate(val desks: List<DeskChance>, /** 책상이 있는 구역 바깥, 예를 들어 옆 교실일 가능성 */ val outsideChance: Double) {
    /** 가능성을 더해 [coverage]를 넘기는 가장 적은 책상. 바깥일 가능성이 커서 넘길 수 없으면 비어 있다. */
    fun candidates(coverage: Double = 0.8): List<DeskChance> {
        var sum = 0.0
        val picked = desks.takeWhile { d -> (sum < coverage).also { sum += d.chance } }
        return if (picked.sumOf { it.chance } >= coverage) picked else emptyList()
    }
}

/** 이 구역에서 [deviceKey]를 들은 세기. 해당 신호를 제대로 재지 못해서 들었는지 알 수 없으면 null이다. */
fun ZoneMeasurement.at(x: Double, y: Double, deviceKey: String, kind: SignalKind): StopReading? {
    val heard = devices.firstOrNull { it.deviceKey == deviceKey }
    return if (heard == null && kind in unmeasured) null else StopReading(x, y, heard?.medianRssiDbm)
}

/**
 * 여러 지점에서 잰 세기로 대상 기기가 있을 만한 책상을 찾는다. 교실마다 미리 학습하지 않고 책상과 지점의 좌표만 쓴다.
 *
 * 기기의 송신 세기와 거리에 따라 약해지는 정도를 모르므로, 가능한 값을 모두 넣어 보고 평균을 낸다.
 * 지점은 6개가 아니어도 된다. 후보 책상 옆에서 더 재어 함께 넣으면 정확해진다.
 * 들린 지점이 [MIN_HEARD]곳보다 적으면 null이다.
 */
fun locateDesk(desks: List<DeskSpot>, stops: List<StopReading>): DeskEstimate? {
    if (desks.isEmpty() || stops.count { it.rssiDbm != null } < MIN_HEARD) return null
    val outside = outsideSpots(desks, stops)
    val inRoom = desks.map { logLikelihood(it.x, it.y, stops) + ln((1 - OUTSIDE_PRIOR) / desks.size) }
    val away = outside.map { (x, y) -> logLikelihood(x, y, stops) + ln(OUTSIDE_PRIOR / outside.size) }
    val best = max(inRoom.max(), away.max())
    val total = (inRoom + away).sumOf { exp(it - best) }
    return DeskEstimate(
        desks.zip(inRoom) { d, l -> DeskChance(d, exp(l - best) / total) }.sortedByDescending { it.chance },
        away.sumOf { exp(it - best) } / total,
    )
}

const val MIN_HEARD = 3

internal const val OUTSIDE_PRIOR = 0.15
/** 책상과 측정 지점에서 이만큼 떨어진 곳부터 교실 바깥으로 본다(m). */
private const val WALL_MARGIN = 1.5
private const val OUTSIDE_REACH = 7.5
private const val OUTSIDE_STEP = 1.5

/** 사람과 책상에 막히고 반사되어 생기는 흔들림(dB) */
private const val NOISE_DB = 5.0
/** 감독관이 표시된 지점에서 벗어나 선 거리(m). 가까울수록 세기에 크게 영향을 준다. */
private const val STANDING_ERROR_M = 0.4
/** 폰과 기기의 높이 차이 때문에 이보다 가까워지지 않는다(m). */
private const val HEIGHT_GAP_M = 0.4
/** 작을수록 한 지점이 크게 틀려도 덜 끌려간다. */
private const val TAIL = 4.0
/** 이보다 약하면 폰이 듣지 못한다고 본다(dBm). */
private const val HEARING_LIMIT_DBM = -95.0
/** 충분히 센데도 놓칠 확률 */
private const val MISS_CHANCE = 0.1

/** 1m에서의 세기와 감쇠 지수로 넣어 볼 값 */
private val powers = (-85..-20 step 2).map(Int::toDouble)
private val decays = listOf(1.6, 2.0, 2.4, 2.8, 3.2, 3.6)

internal fun logLikelihood(x: Double, y: Double, stops: List<StopReading>): Double {
    val logs = modelLogs(x, y, stops)
    val best = logs.max()
    return best + ln(logs.sumOf { exp(it - best) } / logs.size)
}

/** 기기가 (x, y)에 있다면, 수평으로 [distance]m 떨어진 곳에서 들릴 세기(dBm). 여러 지점에서 잰 값에 맞는 송신 세기와 감쇠로 계산한다. */
internal fun expectedRssi(x: Double, y: Double, stops: List<StopReading>, distance: Double): Double {
    val logs = modelLogs(x, y, stops)
    val best = logs.max()
    val weights = logs.map { exp(it - best) }
    val far = 10 * log10(hypot(distance, HEIGHT_GAP_M))
    val values = decays.flatMap { n -> powers.map { it - n * far } }
    return weights.indices.sumOf { weights[it] * values[it] } / weights.sum()
}

/** 감쇠와 송신 세기의 조합마다 구한 로그 가능도. [decays]를 바깥, [powers]를 안쪽으로 돈다. */
private fun modelLogs(x: Double, y: Double, stops: List<StopReading>): List<Double> {
    val distances = stops.map { hypot(hypot(it.x - x, it.y - y), HEIGHT_GAP_M) }
    val logs = ArrayList<Double>(powers.size * decays.size)
    for (n in decays) {
        val loss = distances.map { 10 * n * log10(it) }
        val spread = distances.map { hypot(NOISE_DB, 10 / ln(10.0) * n * STANDING_ERROR_M / it) }
        for (power in powers) {
            var sum = 0.0
            for (i in stops.indices) {
                val expected = power - loss[i]
                val heard = stops[i].rssiDbm
                sum += if (heard == null) {
                    // 로지스틱으로 근사한 정규분포의 누적확률
                    val tooWeak = 1 / (1 + exp(-1.7 * (HEARING_LIMIT_DBM - expected) / spread[i]))
                    ln(MISS_CHANCE + (1 - MISS_CHANCE) * tooWeak)
                } else {
                    val z = (heard - expected) / spread[i]
                    -ln(spread[i]) - (TAIL + 1) / 2 * ln(1 + z * z / TAIL)
                }
            }
            logs += sum
        }
    }
    return logs
}

internal fun outsideSpots(desks: List<DeskSpot>, stops: List<StopReading>): List<Pair<Double, Double>> {
    val xs = desks.map { it.x } + stops.map { it.x }
    val ys = desks.map { it.y } + stops.map { it.y }
    fun steps(all: List<Double>) =
        generateSequence(all.min() - OUTSIDE_REACH) { it + OUTSIDE_STEP }.takeWhile { it <= all.max() + OUTSIDE_REACH }.toList()
    val insideX = xs.min() - WALL_MARGIN..xs.max() + WALL_MARGIN
    val insideY = ys.min() - WALL_MARGIN..ys.max() + WALL_MARGIN
    return steps(xs).flatMap { x -> steps(ys).map { y -> x to y } }.filter { (x, y) -> x !in insideX || y !in insideY }
}
