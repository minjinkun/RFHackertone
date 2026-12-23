package com.nyangi.proctor.core

import com.nyangi.proctor.data.BandStatus
import com.nyangi.proctor.data.Evidence
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.ModelInfo
import com.nyangi.proctor.data.ModelStatus
import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.SCHEMA_VERSION
import com.nyangi.proctor.data.ScorePoint
import com.nyangi.proctor.data.Sensor
import com.nyangi.proctor.data.SensorStatus
import com.nyangi.proctor.data.SessionInfo
import com.nyangi.proctor.data.SessionMode
import com.nyangi.proctor.data.SessionStatus
import com.nyangi.proctor.data.Snapshot
import com.nyangi.proctor.data.Summary
import com.nyangi.proctor.data.SystemInfo
import com.nyangi.proctor.data.SystemStatus
import com.nyangi.proctor.place.outlineOf
import com.nyangi.proctor.place.toGrid
import java.time.Instant
import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.SignalKind
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.serialization.json.JsonPrimitive

/** 미리보기와 화면 시험에 쓰는 예시. 실제 측정값이 아니다. */
object Samples {
    /** 12석. 시연 영상과 같은 3줄 × 4칸. */
    val small = gridLayout(rows = 3, cols = 4).copy(scale = RoomScale(1f, 1.5f, 7f, 4.5f))

    /** 48석, 통로 두 개. */
    val large = gridLayout(rows = 6, cols = 8).copy(aisles = setOf(1, 5), scale = RoomScale(1f, 1.5f, 9f, 8f))

    /** 세 명씩 앉는 긴 책상. */
    val longDesks = gridLayout(rows = 5, cols = 3, seats = 3).copy(aisles = setOf(0, 1))

    /** 자동 인식이 세 칸을 못 찾은 구조도. */
    val withGaps = large.copy(
        desks = large.desks.map { it.copy(found = it.row to it.col !in setOf(4 to 6, 5 to 1, 5 to 7)) },
    )

    val now: Long = Instant.parse("2026-12-23T11:20:20Z").toEpochMilli()

    private fun ago(seconds: Long): Instant = Instant.ofEpochMilli(now - seconds * 1000)

    private val names = listOf("앞쪽 왼편" to "교실 앞쪽 왼쪽", "앞쪽 오른편" to "교실 앞쪽 오른쪽", "뒤쪽 가운데" to "교실 뒤쪽")

    private fun stateAt(rising: Boolean, seconds: Int) = when {
        !rising || seconds > 14 -> RfState.NORMAL
        seconds > 9 -> RfState.OBSERVE
        seconds > 4 -> RfState.WATCH
        else -> RfState.ALERT
    }

    private fun scoreAt(sensor: Int, rising: Boolean, seconds: Int) =
        if (rising && seconds <= 14) 0.99 - 0.05 * abs(sin(seconds * 1.3 + sensor)) else 0.12 + 0.06 * sin(seconds * 0.7 + sensor)

    private fun sensors(rising: Set<Int>, broken: Map<Int, SensorStatus> = emptyMap()) = names.mapIndexed { i, (name, where) ->
        val status = broken[i] ?: SensorStatus.ONLINE
        val seen = if (status == SensorStatus.ONLINE) 0L else 48L
        Sensor(
            "sensor-0${i + 1}", name, where, status, ago(seen),
            listOf(
                BandStatus("wifi-2g", if (seen == 0L) scoreAt(i, i in rising, 0) else null, stateAt(i in rising && seen == 0L, 0), ago(seen)),
                BandStatus("ble", if (seen == 0L) scoreAt(i + 3, false, 0) else null, RfState.NORMAL, ago(seen)),
            ),
        )
    }

    private fun history(rising: Set<Int>) = names.indices.flatMap { i ->
        (60 downTo 0).map { s ->
            ScorePoint("sensor-0${i + 1}", "wifi-2g", ago(s.toLong()), scoreAt(i, i in rising, s), stateAt(i in rising, s))
        }
    }

    private fun event(
        id: Int,
        state: RfState,
        started: Long,
        sensors: List<Int>,
        hint: String?,
        explanation: String,
        band: String = "wifi-2g",
        review: ReviewStatus = ReviewStatus.UNREVIEWED,
        ended: Long? = null,
    ) = RfEvent(
        eventId = "evt-20261223-00$id",
        status = if (ended == null) EventStatus.ACTIVE else EventStatus.RESOLVED,
        state = state,
        reviewStatus = review,
        startedAt = ago(started),
        updatedAt = ago(ended ?: 0),
        endedAt = ended?.let(::ago),
        durationSeconds = (started - (ended ?: 0)).toDouble(),
        anomalyScore = 0.98,
        bandName = band,
        sensorIds = sensors.map { "sensor-0$it" },
        locationHint = hint,
        reasonCodes = listOf("OCCUPANCY_INCREASE", "PERSISTENT_SIGNAL"),
        explanation = explanation,
        evidence = listOf(
            Evidence("대역 점유율", JsonPrimitive(0.31), JsonPrimitive(0.04), "ratio"),
            Evidence("동시 감지 센서", JsonPrimitive(sensors.size), JsonPrimitive(0), "count"),
        ),
    )

    private val closed = listOf(
        event(41, RfState.WATCH, 640, listOf(3), "교실 뒤쪽", "관측 신호가 정상 범위로 돌아와 이벤트가 종료됨", review = ReviewStatus.DISMISSED, ended = 598),
        event(40, RfState.ALERT, 1510, listOf(1, 2), "교실 앞쪽", "관측 신호가 정상 범위로 돌아와 이벤트가 종료됨", band = "ble", review = ReviewStatus.ACKNOWLEDGED, ended = 1385),
        event(39, RfState.OBSERVE, 2210, listOf(2), null, "짧은 신호가 사라져 이벤트가 종료됨", ended = 2192),
    )

    private fun state(
        active: List<RfEvent>,
        places: Map<String, Place>,
        rising: Set<Int> = emptySet(),
        broken: Map<Int, SensorStatus> = emptyMap(),
        connection: Connection = Connection.LIVE,
        lastReceived: Long = 1,
        mode: SourceMode = SourceMode.EXAMPLE,
    ) = MonitorState(
        snapshot = Snapshot(
            schemaVersion = SCHEMA_VERSION,
            generatedAt = ago(0),
            system = SystemInfo(SystemStatus.RUNNING, active.maxOfOrNull { it.state } ?: RfState.NORMAL, ago(0)),
            session = SessionInfo("exam-20261223-a", "A 시험실", SessionMode.REPLAY, SessionStatus.RUNNING, ago(2420)),
            model = ModelInfo(ModelStatus.READY, "rf-iforest-0.1.0", ago(0)),
            summary = Summary(names.size - broken.size, names.size, active.size),
            sensors = sensors(rising, broken),
            scoreHistory = history(rising),
            activeEvents = active,
            recentEvents = closed,
        ),
        places = places,
        connection = connection,
        mode = mode,
        lastReceivedAt = now - lastReceived * 1000,
        now = now,
    )

    private val main = event(42, RfState.ALERT, 12, listOf(1, 2, 3), "교실 중앙 앞쪽", "세 센서에서 높은 대역 점유가 12초 동안 함께 관측됨")
    private val area = MeterArea(x = 4.2, y = 2.7, major = 2.4, minor = 1.3, angleDeg = 18.0)
    private val located = Place(
        label = "B3 부근",
        seatIds = listOf("B3", "B2"),
        center = small.toGrid(area.x, area.y),
        outline = small.outlineOf(area),
        trail = listOf(3.1 to 2.1, 3.5 to 2.3, 3.9 to 2.6).mapNotNull { (x, y) -> small.toGrid(x, y) },
        tracking = TrackingState.TRACKING,
        quality = 0.78f,
        measuredAt = now - 1000,
    )

    /** 이벤트 없음. */
    val quiet = state(emptyList(), emptyMap())

    /** 위치 점과 95% 범위까지 있는 경고. */
    val alert = state(listOf(main), mapOf(main.eventId to located), rising = setOf(0, 1, 2))

    /** 좌표 없이 "교실 앞쪽"만 아는 상태. */
    val zoneOnly = event(43, RfState.WATCH, 7, listOf(1), "교실 앞쪽", "평소보다 대역 점유율이 높고 7초 동안 지속됨").let { e ->
        state(listOf(e), mapOf(e.eventId to Place("교실 앞쪽", listOf("A1", "A2", "A3", "A4"))), rising = setOf(0))
    }

    /** 추적을 놓쳐 마지막 위치만 남은 상태. */
    val trackingLost = state(
        listOf(main),
        mapOf(main.eventId to located.copy(tracking = TrackingState.LOST, quality = null, measuredAt = now - 23_000, stale = true)),
        rising = setOf(0),
    )

    /** 이벤트 여러 개. 위치를 모르는 것과 이미 확인한 것이 섞여 있고 센서 하나가 끊겼다. */
    val busy = run {
        val unknown = event(44, RfState.OBSERVE, 4, listOf(1, 2), null, "짧은 신호가 두 번 관측됨", band = "ble")
        val seen = event(38, RfState.WATCH, 95, listOf(2), "A4, A3, B4", "평소보다 대역 점유율이 높고 95초 동안 지속됨", review = ReviewStatus.ACKNOWLEDGED)
        state(
            listOf(main, seen, unknown),
            mapOf(
                main.eventId to located,
                seen.eventId to Place("A4 부근", listOf("A4", "A3", "B4"), measuredAt = now - 5000),
                unknown.eventId to Place("위치 모름"),
            ),
            rising = setOf(0, 1),
            broken = mapOf(2 to SensorStatus.STALE),
        )
    }

    /** 서버와 끊긴 지 38초 지난 상태. */
    val disconnected = alert.copy(connection = Connection.LOST, mode = SourceMode.SERVER, lastReceivedAt = now - 38_000)

    /** 저장해 둔 교실 목록. 학교와 건물이 여럿이고 이름이 긴 것도 있다. */
    val rooms = listOf(
        SavedRoom(RoomName("예시대학교", "공학관", "301호"), large, now - 86_400_000L),
        SavedRoom(RoomName("예시대학교", "공학관", "세미나실 2"), small, now - 5 * 86_400_000L),
        SavedRoom(RoomName("예시대학교", "학생회관 별관 국제교육센터", "대강의실 B101"), longDesks, now - 40 * 86_400_000L),
        SavedRoom(RoomName("예시고등학교", "본관", "2학년 3반"), withGaps, now - 90 * 86_400_000L),
    )

    private val stops = listOf(GridPoint(5.5f, 0f), GridPoint(5.5f, 2f), GridPoint(7.75f, 5f), GridPoint(1.5f, 5f), GridPoint(1.5f, 3f), GridPoint(-.75f, 0f))

    /** 48석 교실에서 세 곳을 재고 네 번째로 가는 중. */
    val survey = SurveyState(
        stops, measured = setOf(0, 1, 2),
        devices = listOf(
            FoundDevice("a", bluetooth = false, "예시 핫스팟", -48, located.copy(tracking = null, quality = null, trail = emptyList()), .04),
            FoundDevice("b", bluetooth = true, null, -61, Place("D6 부근", listOf("D6", "D5"), GridPoint(4.8f, 3f)), .11),
            FoundDevice("c", bluetooth = true, "이름이 아주 긴 무선 이어폰 Pro 3세대", -83, Place("교실 뒤쪽 오른쪽", center = GridPoint(7.6f, 5.6f)), .62),
        ),
    )

    /** 휴대폰으로 재어 자리를 붙인 경고. 서버는 위치를 모른다. 1분 50초 전에 쟀다. */
    val pinned = busy.run {
        val event = snapshot.activeEvents.last()
        copy(places = places + (event.eventId to located.copy(tracking = null, quality = null, trail = emptyList(), measuredAt = now - 110_000, pinned = true)))
    }

    /** 지금은 조용하지만 못 본 사이 끝난 이벤트가 있다. [quiet]에도 약한 것이 하나 있다. */
    val missed = quiet.run { copy(snapshot = snapshot.copy(recentEvents = snapshot.recentEvents.map { it.copy(reviewStatus = ReviewStatus.UNREVIEWED) })) }

    /** 놓친 것까지 모두 확인해 정말 할 일이 없는 상태. */
    val allChecked = quiet.run { copy(snapshot = snapshot.copy(recentEvents = snapshot.recentEvents.map { it.copy(reviewStatus = ReviewStatus.ACKNOWLEDGED) })) }


    private val heard = listOf(
        HeardDevice("w1", bluetooth = false, "예시 학교 와이파이", -46),
        HeardDevice("w2", bluetooth = false, "예시 핫스팟", -52),
        HeardDevice("b1", bluetooth = true, "이름이 아주 긴 무선 이어폰 Pro 3세대", -63),
        HeardDevice("w3", bluetooth = false, null, -71),
        HeardDevice("b2", bluetooth = true, null, -84),
    )

    /** 앞에서 한 번 재고 가운데에서 재는 중. */
    val checkMeasuring = RoomCheck(1, now - 40_000, heard.size, heard, measuring = true, startedAt = now - 4_000)

    /** 세 곳에서 점검을 마쳤다. */
    val checkDone = RoomCheck(3, now - 60_000, heard.size, heard)

    /** 점검한 뒤 앱을 다시 켰다. 수만 남고 이름은 없다. Wi-Fi는 재지 못했다. */
    val checkRemembered = RoomCheck(3, now - 50 * 60_000L, 134, unmeasured = setOf(SignalKind.WIFI_AP))

    val checkBlocked = RoomCheck(problems = setOf(ScanProblem.PERMISSION))

    /** 점검한 뒤에 잰 것. 새로 나타난 핫스팟이 더 세게 들리는 기기보다 앞이다. */
    val surveyAfterCheck = survey.copy(devices = survey.devices.let { (a, b, c) ->
        listOf(a.copy(strongestDbm = -58, arrival = Arrival.NEW), b.copy(bluetooth = false, name = "예시 학교 와이파이", strongestDbm = -46, arrival = Arrival.BEFORE), c.copy(arrival = Arrival.UNKNOWN))
    })

    val surveyMeasuring = survey.copy(measuring = 3, startedAt = now - 4_000)
    val surveyBlocked = SurveyState(stops, problems = setOf(ScanProblem.PERMISSION, ScanProblem.WIFI_THROTTLED))

    /** 누르면 아무 일도 하지 않는 동작. */
    object NoActions : AppActions {
        override fun takePhoto() = Unit
        override fun removePhoto(index: Int) = Unit
        override fun findDesks() = Unit
        override fun setCounts(rows: Int, cols: Int) = Unit
        override fun editLayout(layout: ClassroomLayout) = Unit
        override fun chooseRoom(name: RoomName) = Unit
        override fun saveRoom(name: RoomName) = Unit
        override fun deleteRoom(name: RoomName) = Unit
        override fun refreshRooms() = Unit
        override fun startSurvey(stops: List<GridPoint>) = Unit
        override fun measureStop(stop: Int) = Unit
        override fun recheckSurvey() = Unit
        override fun endSurvey() = Unit
        override fun openCheck() = Unit
        override fun measureCheck() = Unit
        override fun closeCheck() = Unit
        override fun clearCheck() = Unit
        override fun pinDevice(eventId: String, key: String) = Unit
        override fun unpin(eventId: String) = Unit
        override fun review(eventId: String, action: ReviewAction) = Unit
        override fun useExample() = Unit
        override fun useServer(address: String) = Unit
    }
}
