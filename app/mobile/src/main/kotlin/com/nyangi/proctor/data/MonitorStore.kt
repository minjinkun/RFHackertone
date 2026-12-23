package com.nyangi.proctor.data

import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.LocationResult
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.core.TrackingState
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 이벤트 하나의 위치 기록. */
data class Track(
    val latest: LocationResult,
    /** 위치를 실제로 구한 마지막 결과. 놓친 뒤에도 "마지막 확인 위치"로 남는다. */
    val lastGood: LocationResult? = null,
    /** [lastGood]을 받은 시각(휴대폰 시계). */
    val goodAt: Long = 0,
    /** [lastGood] 이전에 지나온 결과. 오래된 것부터. */
    val passed: List<LocationResult> = emptyList(),
)

/** 서버(또는 예시 재생)에서 받은 것을 규격대로 합친 상태. */
data class Feed(
    val mode: SourceMode,
    val connection: Connection = Connection.CONNECTING,
    val snapshot: Snapshot? = null,
    val tracks: Map<String?, Track> = emptyMap(),
    /** 마지막으로 받은 시각(휴대폰 시계). */
    val lastReceivedAt: Long? = null,
    /** 서버 시계가 휴대폰 시계보다 앞선 정도(ms). 두 시계가 어긋나도 "3초 전"이 맞게 나오도록 쓴다. */
    val clockOffset: Long? = null,
    val problem: Problem? = null,
)

data class Problem(val message: String, val at: Long)

/** 실시간 메시지의 내용. */
sealed interface Change {
    data class System(val update: SystemUpdate) : Change
    data class SensorState(val update: SensorUpdate) : Change
    data class Score(val point: ScorePoint) : Change
    data class Event(val event: RfEvent) : Change
    data class Failure(val error: StreamError) : Change
    data object Heartbeat : Change
}

fun StreamMessage.change(): Change = when (type) {
    "system_status" -> Change.System(payloadAs())
    "sensor_status" -> Change.SensorState(payloadAs())
    "score_update" -> Change.Score(payloadAs())
    "event_upsert", "event_closed" -> Change.Event(payloadAs())
    "heartbeat" -> Change.Heartbeat
    "error" -> Change.Failure(payloadAs())
    else -> throw ContractException("모르는 메시지 종류입니다: $type")
}

/**
 * docs/CONTRACTS.md의 처리 규칙을 모은 것. 같은 메시지는 한 번만 적용하고, 순서가 바뀌면 시각이 최신인 값을 남긴다.
 * receivedAt과 at은 휴대폰 시계의 epoch ms다.
 */
class MonitorStore(mode: SourceMode) {
    private val _feed = MutableStateFlow(Feed(mode))
    val feed: StateFlow<Feed> = _feed.asStateFlow()

    private val seen = LinkedHashSet<String>()
    private val reviews = HashMap<String, ReviewResponse>()

    @Synchronized
    fun live() {
        _feed.value = _feed.value.copy(connection = Connection.LIVE, problem = null)
    }

    @Synchronized
    fun lost(message: String, at: Long) {
        _feed.value = _feed.value.copy(connection = Connection.LOST, problem = Problem(message, at))
    }

    /** 연결과 무관한 오류. 지금까지 받은 상태는 그대로 둔다. */
    @Synchronized
    fun fail(message: String, at: Long) {
        _feed.value = _feed.value.copy(problem = Problem(message, at))
    }

    @Synchronized
    fun apply(snapshot: Snapshot, receivedAt: Long) {
        val feed = heard(snapshot.generatedAt, receivedAt)
        val old = feed.snapshot
        val outdated = old != null && old.session.sessionId == snapshot.session.sessionId && snapshot.generatedAt < old.generatedAt
        fun List<RfEvent>.reviewed() = map { it.withReview(snapshot.generatedAt) }
        _feed.value = if (outdated) feed else feed.copy(
            snapshot = snapshot.copy(activeEvents = snapshot.activeEvents.reviewed(), recentEvents = snapshot.recentEvents.reviewed()),
        )
    }

    @Synchronized
    fun apply(messageId: String, emittedAt: Instant, change: Change, receivedAt: Long) {
        val feed = heard(emittedAt, receivedAt)
        val snapshot = feed.snapshot
        // 스냅샷보다 먼저 만들어진 메시지의 내용은 스냅샷에 이미 들어 있다.
        if (snapshot == null || emittedAt < snapshot.generatedAt || !firstTime(messageId)) {
            _feed.value = feed
            return
        }
        val current = if (change is Change.Event) Change.Event(change.event.withReview(emittedAt)) else change
        _feed.value = feed.copy(snapshot = snapshot.with(current))
    }

    @Synchronized
    fun apply(result: LocationResult, receivedAt: Long) {
        val feed = _feed.value
        val old = feed.tracks[result.eventId]
        if (old != null && result.measuredAt <= old.latest.measuredAt) return
        val found = result.tracking != TrackingState.LOST && (result.area != null || result.seatIds.isNotEmpty())
        val track = when {
            found -> Track(result, result, receivedAt, (old?.passed.orEmpty() + listOfNotNull(old?.lastGood)).takeLast(MAX_TRAIL))
            old != null -> old.copy(latest = result)
            else -> Track(result)
        }
        _feed.value = feed.copy(tracks = feed.tracks + (result.eventId to track))
    }

    /** 감독관 확인 결과. 이벤트의 state와 status는 건드리지 않는다. */
    @Synchronized
    fun apply(review: ReviewResponse) {
        reviews[review.eventId] = review
        fun List<RfEvent>.mark() = map { if (it.eventId == review.eventId) it.copy(reviewStatus = review.reviewStatus) else it }
        val feed = _feed.value
        _feed.value = feed.copy(
            snapshot = feed.snapshot?.let { it.copy(activeEvents = it.activeEvents.mark(), recentEvents = it.recentEvents.mark()) },
            problem = null,
        )
    }

    /** 가장 빨리 도착한 메시지를 기준으로 시계 차이를 잰다. 늦게 온 것에는 전송 지연이 섞여 있다. */
    private fun heard(serverTime: Instant, receivedAt: Long): Feed {
        val feed = _feed.value
        val offset = serverTime.toEpochMilli() - receivedAt
        return feed.copy(lastReceivedAt = receivedAt, clockOffset = maxOf(feed.clockOffset ?: offset, offset))
    }

    private fun firstTime(messageId: String): Boolean {
        if (!seen.add(messageId)) return false
        if (seen.size > MAX_SEEN) seen.remove(seen.first())
        return true
    }

    /** 확인을 누르기 전에 서버가 만든 데이터가 늦게 와도 확인 상태가 되돌아가지 않게 한다. */
    private fun RfEvent.withReview(madeAt: Instant): RfEvent {
        val review = reviews[eventId] ?: return this
        val at = review.reviewedAt ?: return this
        return if (madeAt < at) copy(reviewStatus = review.reviewStatus) else this
    }

    private companion object {
        const val MAX_SEEN = 4000
        const val MAX_TRAIL = 20
    }
}

private const val MAX_POINTS = 300
private const val MAX_RECENT = 100

private fun Snapshot.with(change: Change): Snapshot = when (change) {
    is Change.System -> change.update.let { u ->
        if (u.lastUpdateAt < system.lastUpdateAt) {
            this
        } else {
            copy(system = SystemInfo(u.status, u.overallState, u.lastUpdateAt), model = model.copy(status = u.modelStatus))
        }
    }
    is Change.SensorState -> change.update.let { u ->
        copy(
            sensors = sensors.map { s ->
                val older = u.lastSeenAt != null && s.lastSeenAt != null && u.lastSeenAt < s.lastSeenAt
                if (s.sensorId != u.sensorId || older) s else s.copy(status = u.status, lastSeenAt = u.lastSeenAt ?: s.lastSeenAt)
            },
        ).recount()
    }
    is Change.Score -> with(change.point)
    is Change.Event -> with(change.event)
    is Change.Failure, Change.Heartbeat -> this
}

private fun Snapshot.with(p: ScorePoint): Snapshot {
    val (same, others) = scoreHistory.partition { it.sensorId == p.sensorId && it.bandName == p.bandName }
    val points = (same.filter { it.timestamp != p.timestamp } + p).sortedBy { it.timestamp }.takeLast(MAX_POINTS)
    val latest = BandStatus(p.bandName, p.anomalyScore, p.state, p.timestamp)
    return copy(
        scoreHistory = others + points,
        sensors = sensors.map { s ->
            if (s.sensorId != p.sensorId) return@map s
            val band = s.bands.find { it.bandName == p.bandName }
            when {
                band == null -> s.copy(bands = s.bands + latest)
                band.updatedAt != null && p.timestamp < band.updatedAt -> s
                else -> s.copy(bands = s.bands.map { if (it === band) latest else it })
            }
        },
    )
}

private fun Snapshot.with(e: RfEvent): Snapshot {
    val known = (activeEvents + recentEvents).find { it.eventId == e.eventId }
    val older = known != null && e.updatedAt < known.updatedAt
    val reopened = known?.status == EventStatus.RESOLVED && e.status == EventStatus.ACTIVE && e.updatedAt == known.updatedAt
    if (older || reopened) return this
    val active = activeEvents.filter { it.eventId != e.eventId }
    val recent = recentEvents.filter { it.eventId != e.eventId }
    return if (e.status == EventStatus.ACTIVE) {
        copy(activeEvents = (active + e).sortedByDescending { it.startedAt }, recentEvents = recent)
    } else {
        copy(activeEvents = active, recentEvents = (recent + e).sortedByDescending { it.endedAt ?: it.updatedAt }.take(MAX_RECENT))
    }.recount()
}

/** 요약 숫자를 목록에 맞춘다. */
private fun Snapshot.recount() = copy(
    summary = Summary(sensors.count { it.status == SensorStatus.ONLINE }, sensors.size, activeEvents.size),
)
