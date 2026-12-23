package com.nyangi.proctor.data

import com.nyangi.proctor.core.Arrival
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.FoundDevice
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.Listening
import com.nyangi.proctor.core.MeterArea
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.RoomScale
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.place.UNKNOWN_PLACE
import com.nyangi.proctor.place.placeOf
import com.nyangi.proctor.route.metersOf
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.DeskSpot
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.MISS_CHANCE
import com.nyangi.proctor.scan.PositionM
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import com.nyangi.proctor.scan.locateDevices
import java.time.Instant
import kotlin.math.exp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** 한 번 들은 세기. [atMs]는 부팅 뒤 지난 시간이다. */
data class Heard(
    /** 보드가 해시한 주소. 그대로 [DeviceReading.deviceKey]가 된다. */
    val id: String,
    val atMs: Long,
    val rssiDbm: Int,
    val channel: Int? = null,
)

/** 신호를 재는 장치. [BoardWatch]가 ESP32로 재고, 시험에서는 가짜로 바꾼다. */
interface SignalMeter {
    val problem: Flow<MeterProblem?>
    val listening: StateFlow<Listening>

    /** 걷는 동안 이어서 듣는 것. 받는 동안에는 [listening]이 바뀌지 않는다. */
    val heard: Flow<List<Heard>>

    /** USB 사용을 거절했을 때 다시 묻는다. */
    fun askPermission()

    /** [SurveyState.SECONDS]초 동안 잰다. 보드가 끊겨 제대로 못 들었으면 [ZoneMeasurement.unmeasured]에 모든 신호가 들어 있다. */
    suspend fun measure(zoneId: String): ZoneMeasurement

    /** 기기가 스스로 알린 이름. 아직 못 들었거나 숨겼으면 null. */
    fun nameOf(id: String): String?

    /** 이 기기 하나만 듣는다. null이면 모두 듣는다. */
    fun follow(id: String?)

    /** 이 대역의 기기를 모두 듣는다. 대역이 바뀌면 보드가 다시 켜지느라 몇 초 걸린다. */
    fun listenTo(band: BoardBand)

    /** 점검할 때처럼 핫스팟을 하나도 빼지 않고 모두 듣는다. */
    fun listenToAllHotspots()

    /** 지금 꽂은 보드로 이 가운데 하나라도 들은 적이 있는지. */
    fun hasHeard(ids: Set<String>): Boolean
}

/**
 * 한 자리에서 들은 것을 기기별로 묶는다. 한 번만 들린 것도 쓴다. 전체를 들으면 1.5m를 걷는 동안 대개 한두 번뿐이라,
 * 세 번 넘게 들려야 한다고 하면 가상으로 걸었을 때 약한 기기의 셋 가운데 하나를 못 찾았다.
 * [interrupted]면 보드가 끊겨 안 들린 것과 못 들은 것을 가릴 수 없다. */
internal fun zoneOf(zoneId: String, startedAt: Instant, durationMs: Long, heard: List<Heard>, listening: Listening, nameOf: (String) -> String?, interrupted: Boolean = false) =
    ZoneMeasurement(
        zoneId, startedAt, durationMs, wifiScanCount = 0,
        unmeasured = if (interrupted) SignalKind.entries.toSet() else SignalKind.entries.toSet() - listening.band.kind,
        // 추적하기로 바꾼 직후에는 다른 기기의 값이 조금 섞여 올 수 있다.
        devices = heard.filter { listening.focus == null || it.id == listening.focus }.groupBy { it.id }.map { (id, all) ->
            val levels = all.map { it.rssiDbm }.sorted()
            DeviceReading(id, listening.band.kind, nameOf(id), levels.median(), levels.last(), levels.size, emptyList(), all.last().channel)
        }.sortedByDescending { it.medianRssiDbm },
        focusKey = listening.focus,
    )

private fun List<Int>.median() = (this[(size - 1) / 2] + this[size / 2]) / 2.0

/**
 * 안 들린 지점을 "약하다"는 근거로 쓸 수 없는 때를 가린다.
 *
 * 보드는 채널을 돌며 듣고, 약한 기기는 들렸다 안 들렸다 한다. 그 기기가 들린 지점에서의 빈도로 볼 때
 * 여기서도 거의 틀림없이([MISS_CHANCE] 넘게 놓치지 않고) 들렸어야 할 만큼 오래 들었을 때만 근거로 쓴다.
 *
 * 가상으로 걸어 비교했다(실제 교실의 정확도가 아니다). 늘 근거로 쓰면 드물게 들리는 기기에서 80% 원 안에 든 비율이 62~78%로 떨어지고,
 * 전혀 쓰지 않으면 약한 기기의 90% 오차가 2.9m에서 3.2m로 커진다. 이렇게 하면 어느 경우에나 85% 이상이었다.
 */
private fun Collection<ZoneMeasurement>.couldMiss(): (ZoneMeasurement, String) -> Boolean {
    // 하나만 추적하면 훨씬 자주 들리므로 모두 들은 지점과 섞어 세지 않는다.
    val rates = groupBy { it.focusKey != null }.mapValues { (_, zones) ->
        zones.flatMap { zone -> zone.devices.map { it.deviceKey to (it.sampleCount to zone.durationMs) } }
            .groupBy({ it.first }, { it.second }).mapValues { (_, all) -> all.sumOf { it.first } / all.sumOf { it.second }.coerceAtLeast(1).toDouble() }
    }
    return { zone, key -> exp(-(rates.getValue(zone.focusKey != null)[key] ?: 0.0) * zone.durationMs) > MISS_CHANCE }
}

/** 기기 하나마다 계산이 길어서 세게 들린 것만 구한다. */
private const val MOST_DEVICES = 12

/** 걷는 동안에는 1초마다 다시 구하므로 더 줄인다. 다 걸으면 [MOST_DEVICES]대를 모두 구한다. */
internal const val MOST_WHILE_WALKING = 4

/** 교실 밖일 확률이 이보다 크면 구조도에 놓지 않는다. */
private const val OUTSIDE = .5

/** 구조도에 그리는 원. 기기가 이 안에 있을 추정 확률이다. 95% 범위는 여러 곳을 재도 교실의 절반쯤을 덮어 볼 곳을 좁혀 주지 못한다. */
const val CIRCLE_CHANCE = .8

/**
 * 지점마다 잰 신호로 기기의 위치를 구한다. 세게 들린 순서다. [measured]의 열쇠는 [stops]의 번호다.
 * 시험 전에 점검한 [before]가 있으면 그 뒤에 새로 나타난 기기를 앞에 둔다. 약해도 열두 개에서 밀려나지 않는다.
 * 기기가 많으면 오래 걸리므로 화면 스레드에서 부르지 않는다.
 */
fun ClassroomLayout.findDevices(stops: List<GridPoint>, measured: Map<Int, ZoneMeasurement>, at: Long, before: Baseline? = null, most: Int = MOST_DEVICES): List<FoundDevice> {
    val strongest = measured.values.flatMap { it.devices }.groupBy { it.deviceKey }
        .filterValues { it.size >= SurveyState.MIN_STOPS }
        .mapValues { (key, heard) -> heard.maxOf { it.maxRssiDbm }.let { it to before?.arrivalOf(key, heard.first().kind, it) } }
        .entries.sortedWith(compareBy<Map.Entry<String, Pair<Int, Arrival?>>> { it.value.second != Arrival.NEW }.thenByDescending { it.value.first })
        .take(most).associate { it.key to it.value }
    if (strongest.isEmpty()) return emptyList()

    val room = withScale()
    fun meters(p: GridPoint) = room.metersOf(p).let { (x, y) -> PositionM(x, y) }
    val zones = measured.map { (i, zone) -> zone.copy(zoneId = "$i", devices = zone.devices.filter { it.deviceKey in strongest }) }
    val positions = stops.mapIndexed { i, stop -> "$i" to meters(stop) }.toMap()
    val desks = room.desks.filter { it.found }.map { d -> meters(GridPoint(d.col.toFloat(), d.row.toFloat())).let { DeskSpot("${d.row},${d.col}", it.x, it.y) } }
    return locateDevices(zones, positions, desks, measured.values.couldMiss()).map { device ->
        val wide = device.run { MeterArea(position.x, position.y, uncertainty.majorAxis, uncertainty.minorAxis, uncertainty.angleDeg) }
        val across = device.circles.first { it.chance == CIRCLE_CHANCE }.radius * 2
        // 이름은 95% 범위로 정한다. 좁은 원으로 정하면 아직 모르는데도 "B3 부근"처럼 한 자리를 대게 된다.
        val named = if (device.outsideChance > OUTSIDE) null else room.placeOf(wide)
        val drawn = room.placeOf(wide.copy(major = across, minor = across, angleDeg = 0.0))
        FoundDevice(
            key = device.deviceKey,
            bluetooth = device.kind == SignalKind.BLE,
            name = device.name,
            strongestDbm = strongest.getValue(device.deviceKey).first,
            place = named?.let { drawn?.copy(label = it.label, measuredAt = at) } ?: Place(UNKNOWN_PLACE),
            outsideChance = device.outsideChance,
            arrival = strongest.getValue(device.deviceKey).second,
            channel = measured.values.firstNotNullOfOrNull { zone -> zone.devices.find { it.deviceKey == device.deviceKey }?.channel },
        )
    }.sortedBy { it.arrival != Arrival.NEW }
}

/** 책상 사이 거리를 재지 않았으면 보통 교실의 간격으로 본다. 구조도 위의 상대 위치만 필요하므로 이걸로 충분하다. */
private fun ClassroomLayout.withScale(): ClassroomLayout {
    if (scale != null) return this
    val (x, y) = metersOf(GridPoint(cols - 1f, rows - 1f))
    return copy(scale = RoomScale(0f, 0f, x.toFloat(), y.toFloat()))
}
