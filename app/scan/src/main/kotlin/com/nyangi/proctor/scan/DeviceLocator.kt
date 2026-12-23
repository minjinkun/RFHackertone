package com.nyangi.proctor.scan

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 좌표(m). 이름은 contracts/location.estimate.schema.json의 position과 같다. */
@Serializable
data class PositionM(@SerialName("x_m") val x: Double, @SerialName("y_m") val y: Double)

/** 기기가 [confidence]의 확률로 들어 있는 타원. 축은 전체 길이이고, 각도는 x축에서 y축 쪽으로 잰다. 위 계약의 uncertainty와 같다. */
@Serializable
data class UncertaintyM(
    val confidence: Double,
    @SerialName("major_axis_m") val majorAxis: Double,
    @SerialName("minor_axis_m") val minorAxis: Double,
    @SerialName("angle_deg") val angleDeg: Double,
)

/** [position][DeviceLocation.position]을 중심으로 그릴 원. 기기가 이 안에 있을 추정 확률이 [chance]다. */
@Serializable
data class CircleM(val chance: Double, @SerialName("radius_m") val radius: Double)

@Serializable
data class LikelyDesk(@SerialName("desk_id") val deskId: String, val chance: Double)

/** 기기 하나의 추정 위치. */
@Serializable
data class DeviceLocation(
    @SerialName("device_key") val deviceKey: String,
    @SerialName("type") val kind: SignalKind,
    val name: String?,
    /** 구조도에 점을 찍을 곳. 측정 지점과 같은 좌표계다. */
    val position: PositionM,
    val uncertainty: UncertaintyM,
    /** 구조도에 그릴 원. 작은 것부터 [CIRCLE_CHANCES] 순서다. */
    val circles: List<CircleM>,
    /** 교실 바깥일 추정 확률. 크면 점을 믿지 않는다. */
    @SerialName("outside_chance") val outsideChance: Double,
    @SerialName("heard_zone_ids") val heardZoneIds: List<String>,
    /** 책상 좌표를 넘겼을 때만 채운다. 가능성이 큰 순서로 최대 [MAX_DESKS]개다. */
    @SerialName("likely_desks") val likelyDesks: List<LikelyDesk>,
)

/**
 * 구역마다 잰 결과로 기기들의 위치를 추정한다. [MIN_HEARD]곳 이상에서 들린 기기만 돌려주며, 세게 들린 순서다.
 *
 * 구조도가 없어도 먼저 재어 [ZoneMeasurement]를 저장해 두고, 나중에 구역별 좌표 [positions]를 받아 계산할 수 있다.
 * 좌표가 없는 구역은 쓰지 않는다. 들리지 않은 구역은 신호가 약한 곳으로 보되, [couldMiss]가 참이면 놓친 것일 수 있어 쓰지 않는다. 같은 구역을 여러 번 쟀으면 마지막 것을 쓴다. 기기가 많으면 1초 넘게 걸리므로 백그라운드에서 부른다.
 */
fun locateDevices(
    zones: List<ZoneMeasurement>,
    positions: Map<String, PositionM>,
    desks: List<DeskSpot> = emptyList(),
    couldMiss: (ZoneMeasurement, deviceKey: String) -> Boolean = { _, _ -> false },
): List<DeviceLocation> {
    val used = zones.filter { it.zoneId in positions }.associateBy { it.zoneId }.values.toList()
    val zoneCoords = used.map { positions.getValue(it.zoneId) }
    val zoneMaps = used.map { zone -> zone.devices.associateBy { it.deviceKey } }
    val devices = used.flatMap { it.devices }.groupBy { it.deviceKey }.values.filter { it.size >= MIN_HEARD }
    val gridCache = HashMap<List<Int>, PrecomputedGrid>()
    val scratch = DoubleArray(LIKELIHOOD_SCRATCH_SIZE)

    return devices.sortedByDescending { heard -> heard.maxOf { it.medianRssiDbm } }.mapNotNull { heard ->
        val device = heard.first()
        val activeIndices = ArrayList<Int>(used.size)
        val rssiValues = ArrayList<Double>(used.size)
        val heardZoneIds = ArrayList<String>(used.size)
        var heardCount = 0
        for (i in used.indices) {
            val found = zoneMaps[i][device.deviceKey]
            if (found == null && (!used[i].listenedFor(device.deviceKey, device.kind) || couldMiss(used[i], device.deviceKey))) continue
            activeIndices += i
            if (found != null) {
                rssiValues += found.medianRssiDbm
                heardZoneIds += used[i].zoneId
                heardCount++
            } else {
                rssiValues += Double.NaN
            }
        }
        if (heardCount < MIN_HEARD) return@mapNotNull null

        val grid = gridCache.getOrPut(activeIndices) {
            buildGrid(activeIndices, zoneCoords, desks)
        }
        val rssi = DoubleArray(rssiValues.size) { rssiValues[it] }
        val outsideLogs = DoubleArray(grid.outsideGeoms.size) {
            logLikelihood(grid.outsideGeoms[it], rssi, scratch) + grid.outsidePrior
        }
        val area = locateAreaWithGrid(grid, outsideLogs, rssi, scratch) ?: return@mapNotNull null
        val likelyDesks = locateDeskWithGrid(desks, grid.deskGeoms, outsideLogs, grid.deskPrior, rssi, scratch)
            ?.desks.orEmpty().take(MAX_DESKS).map { LikelyDesk(it.desk.id, it.chance) }
        DeviceLocation(
            device.deviceKey, device.kind, heard.firstNotNullOfOrNull { it.name },
            area.position, area.uncertainty, area.circles, area.outsideChance,
            heardZoneIds,
            likelyDesks,
        )
    }
}

private class PrecomputedGrid(
    val inside: List<Pair<Double, Double>>,
    val insideGeoms: List<PointGeometry>,
    val outsideGeoms: List<PointGeometry>,
    val deskGeoms: List<PointGeometry>,
    val insidePrior: Double,
    val outsidePrior: Double,
    val deskPrior: Double,
)

private fun buildGrid(activeIndices: List<Int>, zoneCoords: List<PositionM>, desks: List<DeskSpot>): PrecomputedGrid {
    val stopXs = DoubleArray(activeIndices.size) { zoneCoords[activeIndices[it]].x }
    val stopYs = DoubleArray(activeIndices.size) { zoneCoords[activeIndices[it]].y }
    val dummyStops = List(activeIndices.size) { StopReading(stopXs[it], stopYs[it], null) }
    val xs = grid(desks.map { it.x } + stopXs.asList())
    val ys = grid(desks.map { it.y } + stopYs.asList())
    val inside = xs.flatMap { x -> ys.map { y -> x to y } }
    val outside = outsideSpots(desks, dummyStops)
    return PrecomputedGrid(
        inside = inside,
        insideGeoms = inside.map { (x, y) -> pointGeometry(x, y, stopXs, stopYs) },
        outsideGeoms = outside.map { (x, y) -> pointGeometry(x, y, stopXs, stopYs) },
        deskGeoms = desks.map { pointGeometry(it.x, it.y, stopXs, stopYs) },
        insidePrior = ln((1 - OUTSIDE_PRIOR) / inside.size),
        outsidePrior = ln(OUTSIDE_PRIOR / outside.size),
        deskPrior = if (desks.isEmpty()) 0.0 else ln((1 - OUTSIDE_PRIOR) / desks.size),
    )
}

private fun locateAreaWithGrid(
    grid: PrecomputedGrid,
    outsideLogs: DoubleArray,
    rssi: DoubleArray,
    scratch: DoubleArray,
): Area? {
    val inside = grid.inside
    val inRoom = DoubleArray(inside.size) { logLikelihood(grid.insideGeoms[it], rssi, scratch) + grid.insidePrior }
    var best = Double.NEGATIVE_INFINITY
    for (v in inRoom) if (v > best) best = v
    for (v in outsideLogs) if (v > best) best = v
    val weights = DoubleArray(inside.size) { exp(inRoom[it] - best) }
    var insideSum = 0.0
    var maxWeight = 0.0
    for (w in weights) {
        insideSum += w
        if (w > maxWeight) maxWeight = w
    }
    if (insideSum == 0.0) return null
    // 교실 전체 평균 대신 가장 확률이 모인 봉우리(최대값의 절반 이상) 무게중심을 잡아
    // 대칭·다봉 분포에서 원 중심이 교실 빈 한가운데로 끌리는 현상을 줄인다.
    val peakCut = maxWeight * 0.5
    var xSum = 0.0
    var ySum = 0.0
    var peakSum = 0.0
    for (i in inside.indices) {
        val w = weights[i]
        if (w >= peakCut) {
            xSum += w * inside[i].first
            ySum += w * inside[i].second
            peakSum += w
        }
    }
    val x = xSum / peakSum
    val y = ySum / peakSum
    var xxSum = 0.0
    var yySum = 0.0
    var xySum = 0.0
    for (i in inside.indices) {
        val w = weights[i]
        val dx = inside[i].first - x
        val dy = inside[i].second - y
        xxSum += w * dx * dx
        yySum += w * dy * dy
        xySum += w * dx * dy
    }
    val cell = GRID_STEP * GRID_STEP / 12
    val xx = xxSum / insideSum + cell
    val yy = yySum / insideSum + cell
    val xy = xySum / insideSum
    val half = (xx + yy) / 2
    val swing = sqrt((xx - yy) * (xx - yy) / 4 + xy * xy)
    val byDistance = inside.indices.map { hypot(inside[it].first - x, inside[it].second - y) to weights[it] }.sortedBy { it.first }
    val circles = CIRCLE_CHANCES.map { chance ->
        var sum = 0.0
        val radius = byDistance.first { sum += it.second; sum >= chance * insideSum * (1 - 1e-9) }.first.coerceAtLeast(GRID_STEP)
        CircleM(chance, radius)
    }
    var awaySum = 0.0
    for (v in outsideLogs) awaySum += exp(v - best)
    return Area(
        PositionM(x, y),
        UncertaintyM(0.95, 2 * sqrt(CHI2_95 * (half + swing)), 2 * sqrt(CHI2_95 * (half - swing).coerceAtLeast(0.0)), atan2(2 * xy, xx - yy) / 2 * 180 / PI),
        circles,
        awaySum / (awaySum + insideSum),
    )
}

fun List<DeviceLocation>.toJson(): String = Json.encodeToString(this)

/** 저장해 둔 [ZoneMeasurement.toJson]을 다시 읽는다. */
fun zoneMeasurementFromJson(text: String): ZoneMeasurement = Json.decodeFromString(text)

private const val MAX_DESKS = 4

/** 교실 안을 이 간격(m)으로 나눠 따져 본다. */
private const val GRID_STEP = 0.5
/** 맨 바깥 지점이나 책상에서 이만큼 더 나간 곳까지 교실 안으로 본다(m). */
private const val INSIDE_MARGIN = 1.0

/** 2차원 정규분포에서 95%가 들어가는 거리의 제곱 */
private const val CHI2_95 = 5.991

val CIRCLE_CHANCES = listOf(0.5, 0.8)

internal class Area(val position: PositionM, val uncertainty: UncertaintyM, val circles: List<CircleM>, val outsideChance: Double)

/** 책상을 모르는 채 교실 안의 어느 점인지 추정한다. 점은 가능한 위치의 평균이라 평균 오차가 가장 작다. */
internal fun locateArea(stops: List<StopReading>, desks: List<DeskSpot> = emptyList()): Area? {
    if (stops.count { it.rssiDbm != null } < MIN_HEARD) return null
    val xs = grid(desks.map { it.x } + stops.map { it.x })
    val ys = grid(desks.map { it.y } + stops.map { it.y })
    val inside = xs.flatMap { x -> ys.map { y -> x to y } }
    val outside = outsideSpots(desks, stops)
    val inRoom = inside.map { (x, y) -> logLikelihood(x, y, stops) + ln((1 - OUTSIDE_PRIOR) / inside.size) }
    val away = outside.map { (x, y) -> logLikelihood(x, y, stops) + ln(OUTSIDE_PRIOR / outside.size) }
    val best = max(inRoom.max(), away.max())
    val weights = inRoom.map { exp(it - best) }
    val insideSum = weights.sum()
    if (insideSum == 0.0) return null
    val peakCut = weights.max() * 0.5
    val peakIdx = inside.indices.filter { weights[it] >= peakCut }
    val peakSum = peakIdx.sumOf { weights[it] }
    fun mean(value: (Pair<Double, Double>) -> Double) = inside.indices.sumOf { weights[it] * value(inside[it]) } / insideSum
    val x = peakIdx.sumOf { weights[it] * inside[it].first } / peakSum
    val y = peakIdx.sumOf { weights[it] * inside[it].second } / peakSum
    // 격자 한 칸 안의 어디인지는 알 수 없으므로 그만큼 더한다.
    val cell = GRID_STEP * GRID_STEP / 12
    val xx = mean { (it.first - x) * (it.first - x) } + cell
    val yy = mean { (it.second - y) * (it.second - y) } + cell
    val xy = mean { (it.first - x) * (it.second - y) }
    val half = (xx + yy) / 2
    val swing = sqrt((xx - yy) * (xx - yy) / 4 + xy * xy)
    val byDistance = inside.indices.map { hypot(inside[it].first - x, inside[it].second - y) to weights[it] }.sortedBy { it.first }
    val circles = CIRCLE_CHANCES.map { chance ->
        var sum = 0.0
        val radius = byDistance.first { sum += it.second; sum >= chance * insideSum * (1 - 1e-9) }.first.coerceAtLeast(GRID_STEP)
        CircleM(chance, radius)
    }
    return Area(
        PositionM(x, y),
        UncertaintyM(0.95, 2 * sqrt(CHI2_95 * (half + swing)), 2 * sqrt(CHI2_95 * (half - swing).coerceAtLeast(0.0)), atan2(2 * xy, xx - yy) / 2 * 180 / PI),
        circles,
        away.sumOf { exp(it - best) }.let { it / (it + insideSum) },
    )
}

private fun grid(all: List<Double>): List<Double> {
    val from = all.min() - INSIDE_MARGIN
    return List(((all.max() + INSIDE_MARGIN - from) / GRID_STEP).toInt() + 1) { from + it * GRID_STEP }
}
