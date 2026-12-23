package com.nyangi.proctor.ui

import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.RoomSharing
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.core.TrackingState
import com.nyangi.proctor.data.Evidence
import com.nyangi.proctor.data.ModelStatus
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.SensorStatus
import com.nyangi.proctor.data.SessionMode
import com.nyangi.proctor.data.SessionStatus
import com.nyangi.proctor.data.SystemStatus
import com.nyangi.proctor.place.UNKNOWN_PLACE
import com.nyangi.proctor.place.channel
import com.nyangi.proctor.place.isHopping
import com.nyangi.proctor.place.placeHint
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

const val NO_VALUE = "값 없음"

private val insideWord = Regex("(?<=[0-9A-Za-z가-힣)%])(?=[가-힣])|(?<=[가-힣])(?=[0-9A-Za-z(])")

/** 휴대폰은 한글을 아무 글자 사이에서나 줄바꿈한다. 띄어쓰기에서만 바뀌게 낱말 안을 붙인다. */
fun String.wholeWords() = replace(insideWord, "\u2060")

val RfState.word
    get() = when (this) {
        RfState.NORMAL -> "평소"
        RfState.OBSERVE -> "관찰"
        RfState.WATCH -> "주의"
        RfState.ALERT -> "경고"
    }

val ReviewStatus.word
    get() = when (this) {
        ReviewStatus.UNREVIEWED -> "확인 전"
        ReviewStatus.ACKNOWLEDGED -> "확인함"
        ReviewStatus.DISMISSED -> "조치 불필요"
    }

val SensorStatus.word
    get() = when (this) {
        SensorStatus.ONLINE -> "수신 중"
        SensorStatus.STALE -> "수신 늦음"
        SensorStatus.OFFLINE -> "연결 안 됨"
        SensorStatus.ERROR -> "오류"
    }

val TrackingState.word
    get() = when (this) {
        TrackingState.INITIALIZING -> "위치 찾는 중"
        TrackingState.TRACKING -> "추적 중"
        TrackingState.LOST -> "추적 놓침"
    }

val ModelStatus.word
    get() = when (this) {
        ModelStatus.READY -> "모델 정상"
        ModelStatus.WARMING -> "모델 준비 중"
        ModelStatus.ERROR -> "모델 오류"
        ModelStatus.OFFLINE -> "모델 꺼짐"
    }

/** 실제 서버에 이어졌지만 아직 시험이 시작되지 않았다. */
val MonitorState.beforeExam get() = mode == SourceMode.SERVER && snapshot.session.status == SessionStatus.PREPARING

/** 시험을 보는 중. 평소 신호를 재는 동안은 아직 시작 전이다. */
val MonitorState.examRunning get() = snapshot.session.status == SessionStatus.RUNNING && snapshot.session.mode != SessionMode.BASELINE

/** 서버 연결을 한마디로. 두 번째 값은 정상인지 여부다. */
fun MonitorState.serverWord(): Pair<String, Boolean> = when {
    connection == Connection.LOST -> "서버 끊김" to false
    connection == Connection.CONNECTING -> "서버 연결 중" to false
    // 서버가 보내는 상태는 센서와 모델이 도는지다. 시작 전에는 둘 다 없는 것이 보통이라 서버 탓으로 말하지 않는다.
    beforeExam -> "서버 연결됨" to true
    snapshot.system.status == SystemStatus.DEGRADED -> "서버 일부 장애" to false
    snapshot.system.status == SystemStatus.OFFLINE -> "서버 멈춤" to false
    mode == SourceMode.EXAMPLE -> "예시 재생 중" to true
    else -> "서버 연결됨" to true
}

/** 실제 측정이 아닐 때 제목 옆에 붙이는 표시. */
fun MonitorState.sourceTag(): String? = when {
    mode == SourceMode.EXAMPLE -> "예시"
    snapshot.session.mode == SessionMode.REPLAY -> "재생"
    else -> null
}

fun bandWord(name: String) = when (name) {
    "wifi-2g" -> "Wi-Fi 2.4GHz"
    "wifi-5g" -> "Wi-Fi 5GHz"
    "ble" -> "블루투스"
    "lte" -> "LTE"
    else -> name
}

fun RfEvent.placeWord(place: Place?) = place?.label ?: placeHint ?: UNKNOWN_PLACE

fun RfEvent.isPlaceUnknown(place: Place?) = placeWord(place) == UNKNOWN_PLACE

/** 어떤 신호인지. 모델이 채널을 짚었으면 함께 쓴다. 틀릴 수 있으므로 추정이라고 한다. */
fun RfEvent.signalWord() = bandWord(bandName) + (channel?.let { " ${it}번 채널 추정" } ?: if (isHopping && bandName != "ble") " 블루투스 추정" else "")

/** 이벤트를 부르는 이름. 자리를 모르는 이벤트끼리도 구분되게 대역과 센서 수로 부른다. */
fun RfEvent.title(place: Place?) =
    if (!isPlaceUnknown(place)) placeWord(place) else bandWord(bandName) + if (sensorIds.size > 1) ", 센서 ${sensorIds.size}개" else " 신호"

/** 감독관에게 하는 말. 확인했거나 끝난 이벤트에는 확인하라고 하지 않는다. */
fun RfEvent.headline(place: Place?): String {
    val request = request().ifEmpty { return title(place) }
    // 어디인지 모르면 아는 것, 곧 몇 개의 센서가 잡았는지를 말한다. 모른다는 말은 아랫줄에 둔다.
    return when {
        !isPlaceUnknown(place) -> "${placeWord(place)} $request"
        sensorIds.size > 1 -> "센서 ${sensorIds.size}개 감지, $request"
        else -> "신호 감지, $request"
    }
}

/** 서버의 설명에 섞인 계약 용어를 화면에서 쓰는 말로 바꾼다. */
fun RfEvent.story() = RfState.entries.fold(explanation.replace(bandName, bandWord(bandName))) { text, s ->
    text.replace(Regex("\\b${s.name}\\b"), s.word)
}

/** "sensor-01 대역 점유율"처럼 앞에 붙은 센서 ID를 떼어 낸다. */
fun Evidence.split(sensorIds: List<String>): Pair<String?, String> {
    val id = sensorIds.firstOrNull { label.startsWith("$it ") } ?: return null to label
    return id to label.removePrefix("$id ")
}

private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

fun clockTime(at: Instant): String = clock.format(at.atZone(ZoneId.systemDefault()))
fun clockTime(at: Long): String = clockTime(Instant.ofEpochMilli(at))

fun lengthOf(seconds: Long): String = when {
    seconds < 60 -> "${seconds}초"
    seconds < 3600 -> "${seconds / 60}분" + if (seconds % 60 > 0) " ${seconds % 60}초" else ""
    else -> "${seconds / 3600}시간" + if (seconds % 3600 >= 60) " ${seconds % 3600 / 60}분" else ""
}

/** 휴대폰과 서버의 시계가 어긋나 앞선 시각이 와도 0초로 본다. */
fun ago(now: Long, at: Long) = "${lengthOf(((now - at) / 1000).coerceAtLeast(0))} 전"

fun scoreWord(score: Double?) = score?.let { BigDecimal(it).setScale(2, RoundingMode.HALF_UP).toPlainString() } ?: NO_VALUE

fun Evidence.word(value: JsonPrimitive?): String {
    val text = value?.contentOrNull ?: return NO_VALUE
    if (value.isString) return text
    value.booleanOrNull?.let { return if (it) "예" else "아니요" }
    val number = text.toBigDecimalOrNull() ?: return text
    val digits = if (unit == null) 2 else 1
    fun plain(n: BigDecimal) = n.setScale(minOf(n.scale(), digits).coerceAtLeast(0), RoundingMode.HALF_UP)
        .let { if (it.signum() == 0) BigDecimal.ZERO else it.stripTrailingZeros() }.toPlainString()
    return when (unit) {
        "ratio" -> plain(number.movePointRight(2)) + "%"
        "count" -> plain(number) + "개"
        null, "score" -> plain(number)
        else -> "${plain(number)} $unit"
    }
}

/** 확인 전인 것 먼저, 그 안에서는 단계가 높은 것, 최근 것 순서. */
fun List<RfEvent>.byUrgency() = sortedWith(
    compareBy<RfEvent> { it.reviewStatus != ReviewStatus.UNREVIEWED }.thenByDescending { it.state }.thenByDescending { it.startedAt },
)

/** 진행 중이고 아직 확인하지 않은 이벤트. 끝난 것은 [MonitorState.missed]다. 두 수를 섞어 세지 않는다. */
val MonitorState.toCheck get() = snapshot.activeEvents.filter { it.reviewStatus == ReviewStatus.UNREVIEWED }

/** 어느 화면에서나 같은 뜻으로 쓰는 개수. */
fun checkWord(count: Int) = "확인할 이벤트 ${count}건"
fun missedWord(count: Int) = "놓친 이벤트 ${count}건"

/**
 * 같은 곳에서 온 확인 전 이벤트. 기기 하나가 센서와 대역마다 이벤트를 따로 만들 수 있다.
 * 감독관이 붙인 자리는 신호로 확인된 것이 아니므로, 이름이 같아도 묶어서 한꺼번에 확인하게 하지 않는다.
 */
fun MonitorState.together(event: RfEvent): List<RfEvent> {
    val where = event.placeWord(places[event.eventId])
    if (where == UNKNOWN_PLACE || places[event.eventId]?.pinned == true) return listOf(event)
    return toCheck.filter { it.placeWord(places[it.eventId]) == where && places[it.eventId]?.pinned != true }
}

/** 이 위치를 마지막으로 확인한 시각. 서버가 끊겼으면 마지막 수신보다 나중일 수 없다. */
fun MonitorState.placeTime(place: Place): Long? {
    val received = lastReceivedAt.takeIf { connection == Connection.LOST }
    return listOfNotNull(place.measuredAt, received).minOrNull()
}

/** 지금 위치로 그려도 되는지. 직접 재어 붙인 자리는 잰 뒤로 따라가지 않으므로 지금 위치가 아니다. */
fun MonitorState.isCurrent(place: Place) = connection != Connection.LOST && !place.stale && !place.pinned

/** 화면에서 교실을 부르는 이름. 학교는 고를 때만 보인다. */
val RoomName.short get() = "$building $room"

/** 띄어쓰기와 대소문자만 다른 이름은 같은 것으로 본다. 규칙은 [RoomName.sameAs]와 같다. */
fun sameName(a: String, b: String?) = b != null && RoomName(a, "", "").sameAs(RoomName(b, "", ""))

fun List<String>.distinctNames() = fold(emptyList<String>()) { known, name -> if (known.any { sameName(it, name) }) known else known + name }

/** 고른 이름이 목록에 없으면 맨 앞, 곧 가장 최근 것을 고른 것으로 본다. */
fun List<String>.pick(name: String?) = firstOrNull { sameName(it, name) } ?: firstOrNull()

/** 저장하면 어디에 남는지. 서버에 연결했으면 같은 서버를 쓰는 사람도 보게 되므로 숨기지 않는다. */
val RoomSharing.whereSaved
    get() = when (this) {
        RoomSharing.OFF -> "이 휴대폰에만 저장합니다."
        RoomSharing.WORKING, RoomSharing.ON -> "이 휴대폰과 연결한 서버에 저장합니다. 같은 서버를 쓰는 사람도 볼 수 있습니다."
        RoomSharing.FAILED -> "지금은 이 휴대폰에만 저장합니다. 서버에 다시 연결되면 서버에도 저장합니다."
    }

/** 목록이 서버의 교실까지 담고 있는지. 서버를 쓰지 않으면 할 말이 없다. */
val RoomSharing.listed
    get() = when (this) {
        RoomSharing.OFF -> null
        RoomSharing.WORKING -> "서버에 저장된 교실을 받아 오는 중입니다"
        RoomSharing.ON -> "같은 서버를 쓰는 감독관이 저장한 교실도 보입니다"
        RoomSharing.FAILED -> "이 휴대폰에는 저장돼 있습니다. 서버와는 아직 맞추지 못했습니다"
    }

/** 지워도 어디에 남는지. 서버에는 지우는 기능이 없다. */
val RoomSharing.afterDelete
    get() = when (this) {
        RoomSharing.OFF -> "되돌릴 수 없습니다."
        RoomSharing.ON -> "다른 감독관에게는 남아 있습니다."
        // 서버와 맞추지 못한 동안에는 이 교실이 서버에 올라갔는지 모른다.
        RoomSharing.WORKING, RoomSharing.FAILED -> "서버에 이미 올라갔으면 다른 감독관에게는 남아 있습니다."
    }

private val monthDay = DateTimeFormatter.ofPattern("M월 d일")
private val yearMonthDay = DateTimeFormatter.ofPattern("yyyy년 M월 d일")

fun savedWord(at: Long, now: Long): String {
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val word = when {
        !day.isBefore(today) -> "오늘"
        day == today.minusDays(1) -> "어제"
        day.year == today.year -> monthDay.format(day)
        else -> yearMonthDay.format(day)
    }
    return "$word 저장"
}
