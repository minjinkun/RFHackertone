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
    return if (heard == null && !listenedFor(deviceKey, kind)) null else StopReading(x, y, heard?.medianRssiDbm)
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

/** 사람과 책상에 막히고 반사되어 생기는 흔들림(dB). ESP32 5초 중앙값 기준. */
private const val NOISE_DB = 3.5
/** 감독관이 표시된 지점에서 벗어나 선 거리(m). 너무 크면 가장 가까운(가장 센) 지점 바로 아래에 강한 페널티가 걸려 원이 밀려난다. */
private const val STANDING_ERROR_M = 0.2
/** 폰·ESP32를 든 손 높이와 책상 위 기기의 높이 차이(m). */
private const val HEIGHT_GAP_M = 0.8
/** 작을수록 한 지점이 크게 틀려도 덜 끌려간다. */
private const val TAIL = 4.0
/** 이보다 약하면 폰이 듣지 못한다고 본다(dBm). */
private const val HEARING_LIMIT_DBM = -95.0
/** 충분히 센데도 놓칠 확률 */
const val MISS_CHANCE = 0.1

private const val LN10 = 2.302585092994046
private const val TEN_OVER_LN10 = 10.0 / LN10
private const val HALF_TAIL_PLUS_ONE = (TAIL + 1) / 2
private const val HIT_CHANCE = 1.0 - MISS_CHANCE

/** 1m에서의 세기와 실내 2.4GHz 감쇠 지수로 넣어 볼 값 */
private val powers = (-85..-20 step 2).map(Int::toDouble).toDoubleArray()
private val decays = doubleArrayOf(2.0, 2.4, 2.8, 3.2)

internal val LIKELIHOOD_SCRATCH_SIZE = powers.size * decays.size

internal class PointGeometry(
    val loss: Array<DoubleArray>,
    val invSpread: Array<DoubleArray>,
    val logSpread: Array<DoubleArray>,
)

internal fun pointGeometry(x: Double, y: Double, stopXs: DoubleArray, stopYs: DoubleArray): PointGeometry {
    val count = stopXs.size
    val distances = DoubleArray(count) { i -> hypot(hypot(stopXs[i] - x, stopYs[i] - y), HEIGHT_GAP_M) }
    val loss = Array(decays.size) { d ->
        val n = decays[d]
        DoubleArray(count) { i -> 10.0 * n * log10(distances[i]) }
    }
    val invSpread = Array(decays.size) { DoubleArray(count) }
    val logSpread = Array(decays.size) { DoubleArray(count) }
    for (d in decays.indices) {
        val factor = TEN_OVER_LN10 * decays[d] * STANDING_ERROR_M
        val inv = invSpread[d]
        val logS = logSpread[d]
        for (i in 0 until count) {
            val s = hypot(NOISE_DB, factor / distances[i])
            inv[i] = 1.0 / s
            logS[i] = ln(s)
        }
    }
    return PointGeometry(loss, invSpread, logSpread)
}

internal fun logLikelihood(geom: PointGeometry, rssi: DoubleArray, logs: DoubleArray): Double {
    var idx = 0
    var best = Double.NEGATIVE_INFINITY
    val stopCount = rssi.size
    var peakRssi = Double.NEGATIVE_INFINITY
    for (i in 0 until stopCount) {
        val v = rssi[i]
        if (!v.isNaN() && v > peakRssi) peakRssi = v
    }
    for (d in decays.indices) {
        val loss = geom.loss[d]
        val invSpread = geom.invSpread[d]
        val logSpread = geom.logSpread[d]
        for (p in powers.indices) {
            val power = powers[p]
            var sum = 0.0
            for (i in 0 until stopCount) {
                val expected = power - loss[i]
                val heard = rssi[i]
                sum += if (heard.isNaN()) {
                    // 로지스틱으로 근사한 정규분포의 누적확률
                    val tooWeak = 1.0 / (1.0 + exp(-1.7 * (HEARING_LIMIT_DBM - expected) * invSpread[i]))
                    ln(MISS_CHANCE + HIT_CHANCE * tooWeak)
                } else {
                    // 최강 지점보다 훨씬 약한 원거리 신호는 벽·사람 반사 오차가 크므로 비중을 완화한다.
                    val drop = (peakRssi - heard - 12.0).coerceAtLeast(0.0)
                    val effInv = if (drop > 0.0) 1.0 / (1.0 / invSpread[i] + 0.15 * drop) else invSpread[i]
                    val z = (heard - expected) * effInv
                    -logSpread[i] - HALF_TAIL_PLUS_ONE * ln(1.0 + z * z / TAIL)
                }
            }
            logs[idx++] = sum
            if (sum > best) best = sum
        }
    }
    var sumExp = 0.0
    for (k in 0 until idx) sumExp += exp(logs[k] - best)
    return best + ln(sumExp / idx)
}

internal fun logLikelihood(x: Double, y: Double, stops: List<StopReading>): Double {
    val count = stops.size
    val stopXs = DoubleArray(count) { stops[it].x }
    val stopYs = DoubleArray(count) { stops[it].y }
    val rssi = DoubleArray(count) { stops[it].rssiDbm ?: Double.NaN }
    return logLikelihood(pointGeometry(x, y, stopXs, stopYs), rssi, DoubleArray(LIKELIHOOD_SCRATCH_SIZE))
}

internal fun locateDeskWithGrid(
    desks: List<DeskSpot>,
    deskGeoms: List<PointGeometry>,
    outsideLogs: DoubleArray,
    deskPrior: Double,
    rssi: DoubleArray,
    scratch: DoubleArray,
): DeskEstimate? {
    if (desks.isEmpty()) return null
    val inRoom = DoubleArray(desks.size) { logLikelihood(deskGeoms[it], rssi, scratch) + deskPrior }
    var best = Double.NEGATIVE_INFINITY
    for (v in inRoom) if (v > best) best = v
    for (v in outsideLogs) if (v > best) best = v
    var insideSum = 0.0
    for (v in inRoom) insideSum += exp(v - best)
    var awaySum = 0.0
    for (v in outsideLogs) awaySum += exp(v - best)
    val total = insideSum + awaySum
    return DeskEstimate(
        desks.indices.map { i -> DeskChance(desks[i], exp(inRoom[i] - best) / total) }.sortedByDescending { it.chance },
        awaySum / total,
    )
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
