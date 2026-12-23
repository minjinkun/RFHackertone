package com.nyangi.proctor.data

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.FoundDevice
import com.nyangi.proctor.core.Listening
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.route.Step
import com.nyangi.proctor.route.WalkPath
import com.nyangi.proctor.route.WalkTrack
import com.nyangi.proctor.route.follow
import com.nyangi.proctor.scan.BoardBand
import java.time.Instant
import kotlin.math.floor
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 이만큼(m) 걷는 동안 들은 것을 한 지점에서 잰 것으로 묶는다. 이보다 가까운 곳은 같은 것에 가려서 따로 셀 수 없다. */
internal const val SPOT_M = 1.5
private const val LEAST_STEPS = 6
/** 방향이 어긋난 걸음이 이보다 많으면 다른 길로 걸은 것이다. */
private const val ASTRAY = .4
/** 구간마다 머문 시간을 이 간격(ms)으로 센다. */
private const val TICK_MS = 100L

/** 걷기 시작한 뒤 모은 값. 한 스레드에서만 쓴다. */
class WalkRecord(val startMs: Long, val steps: List<Step> = emptyList(), val heard: List<Heard> = emptyList(), val listening: Listening = Listening())

class WalkResult(val track: WalkTrack, val spots: Int, val devices: List<FoundDevice>, /** 위치를 믿을 수 없는 이유 */ val error: String?)

/** 걸은 길을 [SPOT_M]씩 나누고 구간마다 기기별로 묶어 위치를 구한다. 오래 걸리므로 화면 스레드에서 부르지 않는다. */
fun ClassroomLayout.locate(path: WalkPath, record: WalkRecord, finished: Boolean, at: Long, before: Baseline? = null, nameOf: (String) -> String? = { null }): WalkResult {
    val track = path.follow(record.startMs, record.steps, finished)
    fun spotAt(ms: Long) = floor(track.metersAt(ms) / SPOT_M).toInt()
    val spots = record.heard.groupBy { spotAt(it.atMs) }.toSortedMap()
    val error = when {
        !finished -> null
        record.steps.size < LEAST_STEPS -> "걸음을 거의 세지 못했습니다. 휴대폰을 몸 앞에 들고 다시 걸어 주세요."
        spots.size < SurveyState.MIN_STOPS -> "신호를 들은 곳이 너무 적습니다. 보드를 확인하고 다시 걸어 주세요."
        track.astray > ASTRAY -> "정해진 길과 다르게 걸은 것 같아 위치를 구하지 않았습니다. 휴대폰을 앞으로 향한 채 다시 걸어 주세요."
        else -> null
    }
    if (error != null || spots.size < SurveyState.MIN_STOPS) return WalkResult(track, spots.size, emptyList(), error)
    val stayed = (record.startMs..record.heard.maxOf { it.atMs } step TICK_MS).groupingBy(::spotAt).eachCount()
    val zones = spots.entries.mapIndexed { i, (spot, heard) ->
        i to zoneOf("$i", Instant.ofEpochMilli(at), (stayed[spot] ?: 1) * TICK_MS, heard, record.listening, nameOf)
    }.toMap()
    val points = spots.values.map { heard -> path.pointAt(heard.map { track.metersAt(it.atMs) }.average()) }
    return WalkResult(track, spots.size, if (finished) findDevices(points, zones, at, before) else findDevices(points, zones, at, before, MOST_WHILE_WALKING), null)
}

/**
 * 나중에 다시 계산해 볼 수 있게 남기는 기록. 이 휴대폰에만 둔다.
 * 주변 기기의 이름은 누구의 것인지 드러날 수 있어 남기지 않는다. 기기는 보드가 해시한 주소로만 가린다.
 */
@Serializable
private data class SavedWalk(
    val format: Int, val layout: ClassroomLayout, val stops: List<List<Float>>, val startMs: Long, val stepMs: List<Long>, val yawDeg: List<Double>,
    val band: BoardBand, val focus: String?, val heard: Map<String, SavedHeard>,
    val strideM: Double, val walkedM: List<Double>, val astray: Double, val found: List<SavedDevice>,
)

/** 기기 하나를 들은 것. 기기가 많으면 수만 줄이 되므로 때([atMs], 걷기 시작한 뒤)와 세기를 나란히 적는다. */
@Serializable
private data class SavedHeard(val channel: Int?, val atMs: List<Long>, val dbm: List<Int>)

/** 화면에 보인 순서 그대로다. */
@Serializable
private data class SavedDevice(val id: String, val strongestDbm: Int, val place: String, val center: List<Float>?, val outsideChance: Double)

fun WalkRecord.toJson(layout: ClassroomLayout, path: WalkPath, result: WalkResult): String = Json.encodeToString(
    SavedWalk(
        2, layout, path.stops.map { listOf(it.x, it.y) }, startMs, steps.map { it.atMs }, steps.map { it.yawDeg },
        listening.band, listening.focus,
        heard.groupBy { it.id }.mapValues { (_, all) -> SavedHeard(all.last().channel, all.map { it.atMs - startMs }, all.map { it.rssiDbm }) },
        result.track.strideM, result.track.meters, result.track.astray,
        result.devices.map { d -> SavedDevice(d.key, d.strongestDbm, d.place.label, d.place.center?.let { listOf(it.x, it.y) }, d.outsideChance) },
    ),
)
