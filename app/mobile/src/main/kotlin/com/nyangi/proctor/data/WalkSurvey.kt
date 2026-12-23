package com.nyangi.proctor.data

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.FoundDevice
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.route.Step
import com.nyangi.proctor.route.WalkPath
import com.nyangi.proctor.route.WalkTrack
import com.nyangi.proctor.route.follow
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import java.time.Instant
import kotlin.math.floor
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 걷는 동안 한 번 들은 세기. [atMs]는 부팅 뒤 지난 시간이다. */
@Serializable
data class Heard(val atMs: Long, val rssiDbm: Int)

/** 이만큼(m) 걷는 동안 들은 것을 한 지점에서 잰 것으로 묶는다. 이보다 가까운 곳은 같은 것에 가려서 따로 셀 수 없다. */
internal const val SPOT_M = 1.5
/** 한 지점으로 치는 데 필요한 값의 수. */
private const val LEAST_HEARD = 3
private const val LEAST_STEPS = 6
/** 방향이 어긋난 걸음이 이보다 많으면 다른 길로 걸은 것이다. */
private const val ASTRAY = .4

/** 걷기 시작한 뒤 모은 값. 한 스레드에서만 쓴다. */
class WalkRecord(val startMs: Long, val steps: List<Step> = emptyList(), val heard: List<Heard> = emptyList())

class WalkResult(val track: WalkTrack, val spots: Int, val devices: List<FoundDevice>, /** 위치를 믿을 수 없는 이유 */ val error: String?)

/** 걸은 길을 [SPOT_M]씩 나누고 구간마다 하나로 묶어 위치를 구한다. 오래 걸리므로 화면 스레드에서 부르지 않는다. */
fun ClassroomLayout.locate(path: WalkPath, record: WalkRecord, finished: Boolean, at: Long, reading: (List<Int>) -> DeviceReading?): WalkResult {
    val track = path.follow(record.startMs, record.steps, finished)
    val spots = record.heard.groupBy { floor(track.metersAt(it.atMs) / SPOT_M).toInt() }.filterValues { it.size >= LEAST_HEARD }.toSortedMap()
        .map { (_, heard) -> path.pointAt(heard.map { track.metersAt(it.atMs) }.average()) to reading(heard.map { it.rssiDbm }) }
        .mapNotNull { (point, reading) -> reading?.let { point to it } }
    val error = when {
        !finished -> null
        record.steps.size < LEAST_STEPS -> "걸음을 거의 세지 못했습니다. 휴대폰을 몸 앞에 들고 다시 걸어 주세요."
        spots.size < SurveyState.MIN_STOPS -> "핫스팟을 들은 곳이 너무 적습니다. 보드와 핫스팟을 확인하고 다시 걸어 주세요."
        track.astray > ASTRAY -> "정해진 길과 다르게 걸은 것 같아 위치를 구하지 않았습니다. 휴대폰을 앞으로 향한 채 다시 걸어 주세요."
        else -> null
    }
    if (error != null || spots.size < SurveyState.MIN_STOPS) return WalkResult(track, spots.size, emptyList(), error)
    val zones = spots.mapIndexed { i, (_, reading) -> i to ZoneMeasurement("$i", Instant.ofEpochMilli(at), 0, 0, setOf(SignalKind.BLE), listOf(reading)) }.toMap()
    return WalkResult(track, spots.size, findDevices(spots.map { it.first }, zones, at), null)
}

/** 나중에 다시 계산해 볼 수 있게 남기는 기록. 이 휴대폰에만 둔다. */
@Serializable
private data class SavedWalk(
    val layout: ClassroomLayout, val stops: List<List<Float>>, val startMs: Long, val stepMs: List<Long>, val yawDeg: List<Double>, val heard: List<Heard>,
    val strideM: Double, val walkedM: List<Double>, val astray: Double, val place: String?, val center: List<Float>?,
)

fun WalkRecord.toJson(layout: ClassroomLayout, path: WalkPath, result: WalkResult): String {
    val place = result.devices.firstOrNull()?.place
    return Json.encodeToString(
        SavedWalk(
            layout, path.stops.map { listOf(it.x, it.y) }, startMs, steps.map { it.atMs }, steps.map { it.yawDeg }, heard,
            result.track.strideM, result.track.meters, result.track.astray, place?.label, place?.center?.let { listOf(it.x, it.y) },
        ),
    )
}
