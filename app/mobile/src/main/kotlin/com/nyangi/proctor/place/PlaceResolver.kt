package com.nyangi.proctor.place

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.MeterArea
import com.nyangi.proctor.core.Pin
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.Seat
import com.nyangi.proctor.core.seats
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.Snapshot
import com.nyangi.proctor.data.Track
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

const val UNKNOWN_PLACE = "위치 모름"

/** 이보다 많은 좌석이 걸리면 좌석 이름을 대지 않고 구역으로 말한다. */
private const val MAX_NAMED_SEATS = 6

/** 책상 가운데가 95% 범위 밖이어도 이만큼(m) 안이면 책상이 범위에 걸친 것으로 본다. */
private const val DESK_HALF = 0.3

/** 범위에 걸친 좌석이 없을 때, 이만큼(m) 안에 있는 가장 가까운 좌석을 댄다. */
private const val NEAR_SEAT = 1.0

/** 새 위치가 이 시간(ms) 동안 안 오면 마지막 위치를 지금 위치로 보이지 않는다. */
private const val FRESH_MS = 10_000

/** 이벤트가 시작되기 이만큼(ms) 전보다 먼저 잰 위치는 그 이벤트의 것이 아니다. */
private const val BEFORE_START_MS = 10_000

/**
 * 이벤트마다 구조도 어디를 표시할지 정한다. 있는 정보를 위에서부터 쓴다.
 * 위치 찾기 결과, 서버의 location_hint, 감지한 센서가 하나일 때 그 센서의 위치, 모름.
 */
fun resolvePlaces(layout: ClassroomLayout, snapshot: Snapshot, tracks: Map<String?, Track>, now: Long): Map<String, Place> {
    val onlyActive = snapshot.activeEvents.singleOrNull()?.eventId
    return (snapshot.activeEvents + snapshot.recentEvents).associate { event ->
        val track = (tracks[event.eventId] ?: tracks[null].takeIf { event.eventId == onlyActive })
            ?.takeIf { it.latest.measuredAt >= event.startedAt.toEpochMilli() - BEFORE_START_MS }
        val place = track?.let { layout.located(it, event, now) } ?: layout.described(event, snapshot)
        event.eventId to place.copy(tracking = track?.latest?.tracking)
    }
}

/**
 * 감독관이 직접 재어 붙인 자리를 서버가 준 위치보다 먼저 쓴다. [layout]이 잴 때와 다르면 좌석이 어긋나므로 쓰지 않는다.
 * 재생하는 서버는 이벤트 ID를 다시 쓰므로, 이벤트가 시작되기 전에 붙인 것은 지난 재생의 것으로 보고 버린다.
 */
fun Map<String, Place>.withPins(pins: List<Pin>, layout: ClassroomLayout?, snapshot: Snapshot): Map<String, Place> {
    if (pins.isEmpty()) return this
    val startedAt = (snapshot.activeEvents + snapshot.recentEvents).associate { it.eventId to it.startedAt.toEpochMilli() }
    return this + pins.filter { pin -> pin.layout == layout && startedAt[pin.eventId]?.let { pin.pinnedAt >= it - BEFORE_START_MS } == true }
        .associate { it.eventId to it.place }
}

/** 위치 찾기 결과로 정한 자리. 구조도에 옮길 수 없으면 null. */
private fun ClassroomLayout.located(track: Track, event: RfEvent, now: Long): Place? {
    val good = track.lastGood ?: return null
    val stale = track.latest !== good || event.status == EventStatus.RESOLVED || now - track.goodAt > FRESH_MS
    val where = if (good.area != null) placeOf(good.area) else knownSeats(good.seatIds).takeIf { it.isNotEmpty() }?.let { Place(near(it), it) }
    return where?.copy(
        trail = track.passed.mapNotNull { it.area }.mapNotNull { toGrid(it.x, it.y) },
        quality = good.quality?.toFloat().takeUnless { stale },
        measuredAt = good.measuredAt,
        stale = stale,
    )
}

/** 미터 좌표의 범위를 구조도의 자리로 바꾼다. 구조도에 scale이 없으면 null. */
fun ClassroomLayout.placeOf(area: MeterArea): Place? {
    val center = toGrid(area.x, area.y) ?: return null
    if (center.x < -1.5f || center.x > cols + .5f || center.y < -2f || center.y > rows + .5f) return Place("좌석 구역 밖")
    val seatIds = seatsIn(area)
    return Place(
        label = if (seatIds.size in 1..MAX_NAMED_SEATS) near(seatIds) else zoneName(center),
        seatIds = seatIds,
        center = center,
        outline = if (area.major > 0) outlineOf(area) else emptyList(),
    )
}

/** 앞이 글자면 좌석 이름이 아니다. "ch6"은 H6이 아니라 6번 채널이다. */
private val SEAT = Regex("(?<![A-Za-z])[A-Za-z]\\d{1,2}(?!\\d)")
private val CHANNEL = Regex("\\bch\\s*(\\d{1,3})", RegexOption.IGNORE_CASE)
private val HOPPING = Regex("FHSS", RegexOption.IGNORE_CASE)
private val BAND = Regex("\\d\\s*[GM]Hz", RegexOption.IGNORE_CASE)

/**
 * 서버가 알려 준 자리. 한곳에 고정한 HackRF는 자리를 모르므로 모델이 이 칸에 "2.4GHz ch6 (83%)"나 "2.4GHz 광대역 FHSS"처럼
 * 신호의 채널을 적어 보낸다. 그것은 자리가 아니다.
 */
val RfEvent.placeHint
    get() = locationHint?.takeIf { text -> SEAT.containsMatchIn(text) || listOf(CHANNEL, HOPPING, BAND).none { it.containsMatchIn(text) } }

/** 모델이 짚은 채널. 한두 채널 어긋날 수 있다. */
val RfEvent.channel get() = locationHint?.let(CHANNEL::find)?.groupValues?.get(1)?.toInt()

/** 채널을 계속 옮겨 다니는 신호. 연결된 블루투스 기기가 이렇다. */
val RfEvent.isHopping get() = locationHint?.let(HOPPING::containsMatchIn) == true

/** 좌표 없이 글로만 온 위치. 좌석으로 바꿀 수 없는 말이면 글만 보여 준다. */
private fun ClassroomLayout.described(event: RfEvent, snapshot: Snapshot): Place {
    val sensor = event.sensorIds.singleOrNull()?.let { id -> snapshot.sensors.find { it.sensorId == id } }
    val text = (if (event.locationHint != null) event.placeHint else sensor?.location) ?: return Place(UNKNOWN_PLACE)
    return placeFromText(text) ?: Place(text)
}

/** "A4, A3, B4" 같은 좌석 이름이나 "교실 중앙 앞쪽" 같은 구역 이름을 좌석으로 바꾼다. 모르는 말이면 null. */
fun ClassroomLayout.placeFromText(text: String): Place? {
    val named = knownSeats(SEAT.findAll(text).map { it.value.uppercase() }.toList())
    if (named.isNotEmpty()) return Place(near(named), named)
    val zone = zoneSeats(text)
    return if (zone.isEmpty()) null else Place(text, zone)
}

private fun near(seatIds: List<String>) = "${seatIds.first()} 부근"

private fun ClassroomLayout.knownSeats(ids: List<String>): List<String> {
    val known = seats().mapTo(HashSet()) { it.id }
    return ids.filter { it in known }.distinct()
}

private fun ClassroomLayout.zoneSeats(text: String): List<String> {
    fun has(vararg words: String) = words.any { it in text }
    val center = has("중앙", "가운데", "중간")
    val front = has("앞")
    val back = has("뒤", "뒷")
    val left = has("왼", "좌측")
    val right = has("오른", "우측")
    if (!(center || front || back || left || right)) return emptyList()

    // 0은 앞(왼쪽), 1은 뒤(오른쪽). "중앙 앞쪽"은 앞줄의 가운데 칸, "왼쪽 중앙"은 왼쪽 칸의 가운데 줄이다.
    fun fits(at: Float, low: Boolean, high: Boolean) = when {
        low && !high -> at <= .4f
        high && !low -> at >= .6f
        center -> abs(at - .5f) <= .25f
        else -> true
    }
    return seats().filter { fits((it.desk.row + .5f) / rows, front, back) && fits((it.desk.col + .5f) / cols, left, right) }.map { it.id }
}

/** 95% 범위에 걸친 좌석. 가운데에서 가까운 순서. */
private fun ClassroomLayout.seatsIn(area: MeterArea): List<String> {
    val angle = Math.toRadians(area.angleDeg)
    val distances = seats().mapNotNull { seat ->
        val (x, y) = toMeters(seat.point()) ?: return@mapNotNull null
        val dx = x - area.x
        val dy = y - area.y
        val along = (dx * cos(angle) + dy * sin(angle)) / (area.major / 2 + DESK_HALF)
        val across = (-dx * sin(angle) + dy * cos(angle)) / (area.minor / 2 + DESK_HALF)
        Triple(seat.id, hypot(dx, dy), along * along + across * across <= 1)
    }.sortedBy { it.second }
    return distances.filter { it.third }.ifEmpty { distances.take(1).filter { it.second <= NEAR_SEAT } }.map { it.first }
}

/** 좌석의 가운데. 책상 하나가 칸 폭의 80%를 차지한다고 본다. */
private fun Seat.point() = GridPoint(desk.col + ((indexInDesk + .5f) / desk.seats - .5f) * .8f, desk.row.toFloat())

private fun ClassroomLayout.zoneName(p: GridPoint): String {
    val row = (p.y + .5f) / rows
    val col = (p.x + .5f) / cols
    val depth = if (row <= .4f) "앞쪽" else if (row >= .6f) "뒤쪽" else null
    val side = if (col <= .4f) "왼쪽" else if (col >= .6f) "오른쪽" else null
    return "교실 " + listOfNotNull(depth, side).ifEmpty { listOf("가운데") }.joinToString(" ")
}
