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
data class CircleM(
    val chance: Double,
    @SerialName("radius_m") val radius: Double,
    /** 원의 가장자리에서 들릴 것으로 보는 세기. 이보다 세게 들리면 원 안에 들어온 것으로 본다. */
    @SerialName("edge_rssi_dbm") val edgeRssiDbm: Double,
)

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
 * 좌표가 없는 구역은 쓰지 않는다. 같은 구역을 여러 번 쟀으면 마지막 것을 쓴다. 기기가 많으면 1초 넘게 걸리므로 백그라운드에서 부른다.
 */
fun locateDevices(zones: List<ZoneMeasurement>, positions: Map<String, PositionM>, desks: List<DeskSpot> = emptyList()): List<DeviceLocation> {
    val used = zones.filter { it.zoneId in positions }.associateBy { it.zoneId }.values.toList()
    val devices = used.flatMap { it.devices }.groupBy { it.deviceKey }.values.filter { it.size >= MIN_HEARD }
    return devices.sortedByDescending { heard -> heard.maxOf { it.medianRssiDbm } }.mapNotNull { heard ->
        val device = heard.first()
        val stops = used.mapNotNull { zone -> positions.getValue(zone.zoneId).let { zone.at(it.x, it.y, device.deviceKey, device.kind) } }
        val area = locateArea(stops, desks) ?: return@mapNotNull null
        DeviceLocation(
            device.deviceKey, device.kind, heard.firstNotNullOfOrNull { it.name },
            area.position, area.uncertainty, area.circles, area.outsideChance,
            used.filter { zone -> zone.devices.any { it.deviceKey == device.deviceKey } }.map { it.zoneId },
            locateDesk(desks, stops)?.desks.orEmpty().take(MAX_DESKS).map { LikelyDesk(it.desk.id, it.chance) },
        )
    }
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
    fun mean(value: (Pair<Double, Double>) -> Double) = inside.indices.sumOf { weights[it] * value(inside[it]) } / insideSum
    val x = mean { it.first }
    val y = mean { it.second }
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
        CircleM(chance, radius, expectedRssi(x, y, stops, radius))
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
