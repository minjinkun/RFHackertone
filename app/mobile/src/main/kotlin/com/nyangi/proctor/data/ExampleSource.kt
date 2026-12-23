package com.nyangi.proctor.data

import com.nyangi.proctor.core.LocationResult
import com.nyangi.proctor.core.RoomScale
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.core.TrackingState
import com.nyangi.proctor.data.RfState.ALERT
import com.nyangi.proctor.data.RfState.NORMAL
import com.nyangi.proctor.data.RfState.OBSERVE
import com.nyangi.proctor.data.RfState.WATCH
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay

/** 팀 예시의 센서 좌표(8m × 6m)에 책상이 고르게 놓였다고 본 위치. 구조도에 잰 값이 없을 때 예시에만 쓴다. */
fun exampleScale(cols: Int) = RoomScale(firstX = 4f / cols, firstY = 1.5f, lastX = 8f - 4f / cols, lastY = 4.5f)

/**
 * 서버 없이 팀 예시(contracts/examples)를 지금 시각에 맞춰 재생한다. 실제 측정값이 아니다.
 *
 * 조용한 교실에서 시작해 경고까지 올라가고, 감독관이 확인을 누르면 잠시 뒤 신호가 사라져 기록으로 넘어간다.
 * 이벤트와 위치는 예시 파일의 값이고, 파일 사이의 빈 시간은 아래 [FRONT], [BACK], [APPROACH]로 채운다.
 */
class ExampleSource(
    read: (String) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) : MonitorSource {
    private val store = MonitorStore(SourceMode.EXAMPLE)
    override val feed = store.feed

    private val base = parseContract<Snapshot>(read("snapshot.live.json"))
    private val weak = base.activeEvents.single()
    private val strong = parseContract<StreamMessage>(read("stream.event-upsert.json")).payloadAs<RfEvent>()
    private val closed = parseContract<StreamMessage>(read("stream.event-closed.json")).payloadAs<RfEvent>()
    private val fixed = parseContract<LocationEstimate>(read("location.estimate.json"))
    private val missing = parseContract<LocationEstimate>(read("location.unavailable.json"))

    /** 이벤트가 시작되는 시각. 아래의 초(s)는 모두 이때부터 센다. */
    private var startAt = 0L
    private var sent = 0

    @Volatile private var second = -QUIET

    /** 신호가 사라지는 초. */
    @Volatile private var goneAt = LONGEST
    @Volatile private var review = ReviewStatus.UNREVIEWED

    override suspend fun run() {
        startAt = clock() + QUIET * 1000
        store.apply(calm(), clock())
        store.live()
        while (true) {
            tick(second)
            delay(startAt + (second + 1) * 1000 - clock())
            second++
        }
    }

    override fun locate(result: LocationResult) = store.apply(result, clock())

    override suspend fun review(eventId: String, action: ReviewAction) {
        review = when (action) {
            ReviewAction.ACKNOWLEDGE -> ReviewStatus.ACKNOWLEDGED
            ReviewAction.DISMISS -> ReviewStatus.DISMISSED
            ReviewAction.RESET -> ReviewStatus.UNREVIEWED
        }
        if (second < goneAt) goneAt = if (action == ReviewAction.RESET) LONGEST else minOf(second + AFTER_REVIEW, LONGEST)
        val at = Instant.ofEpochMilli(clock()).takeIf { action != ReviewAction.RESET }
        store.apply(ReviewResponse(SCHEMA_VERSION, eventId, review, at, reviewedBy = null, note = null))
    }

    private fun tick(s: Int) {
        val at = at(s)
        val event = event(s)
        base.sensors.forEachIndexed { i, sensor ->
            send(at, Change.SensorState(SensorUpdate(sensor.sensorId, SensorStatus.ONLINE, at, errorMessage = null)))
            send(at, Change.Score(point(i, s)))
        }
        if (event != null) send(at, Change.Event(event))
        val overall = event?.takeIf { it.status == EventStatus.ACTIVE }?.state ?: NORMAL
        send(at, Change.System(SystemUpdate(SystemStatus.RUNNING, overall, ModelStatus.READY, at)))
        location(s)?.let { store.apply(it.copy(timestamp = at).toResult(), clock()) }
    }

    private fun send(at: Instant, change: Change) = store.apply("example-${sent++}", at, change, clock())

    private fun at(s: Int) = Instant.ofEpochMilli(startAt + s * 1000L)

    /** s초에 보낼 이벤트. 시작 전과 끝난 뒤에는 null. */
    private fun event(s: Int): RfEvent? {
        val endsAt = goneAt + FADE
        val shown = when {
            s < 0 || s > endsAt -> return null
            s == endsAt -> closed
            s >= STRONG_FROM -> strong
            else -> weak.copy(state = point(0, s).state)
        }
        return shown.copy(
            reviewStatus = review,
            startedAt = at(0),
            updatedAt = at(s),
            endedAt = at(s).takeIf { shown.status == EventStatus.RESOLVED },
            durationSeconds = s.toDouble(),
            explanation = shown.explanation.replace(Regex("\\d+초"), "${s}초"),
        )
    }

    private fun location(s: Int): LocationEstimate? = when {
        s == goneAt -> missing
        s !in LOCATED_FROM until goneAt -> null
        s < STRONG_FROM -> APPROACH[s - LOCATED_FROM].let { (x, y, major) ->
            fixed.copy(
                status = EstimateStatus.DEGRADED,
                trackingState = TrackingState.INITIALIZING,
                position = Position(x, y),
                uncertainty = fixed.uncertainty?.copy(majorAxisM = major, minorAxisM = major * .6),
                quality = 1.6 / major,
            )
        }
        // 가만히 있는 휴대폰도 신호 세기가 흔들려 위치가 조금씩 움직인다.
        else -> fixed.copy(position = fixed.position?.let { Position(it.xM + .15 * sin(s * 1.7), it.yM + .12 * cos(s * 1.1)) })
    }

    private fun point(sensor: Int, s: Int): ScorePoint {
        val curve = if (sensor == 0) FRONT else BACK
        val quiet = .1 + .05 * sin(s * .9 + sensor * 2)
        val (score, state) = when {
            s < 0 || s >= goneAt + FADE -> quiet to NORMAL
            s >= goneAt -> closed.anomalyScore to OBSERVE
            else -> curve.getOrElse(s) { curve.last().first - .02 * abs(sin(s * 1.3)) to curve.last().second }
        }
        return ScorePoint(base.sensors[sensor].sensorId, weak.bandName, at(s), if (state == NORMAL) quiet else score, state)
    }

    /** 이벤트가 생기기 전의 교실. */
    private fun calm(): Snapshot {
        val now = at(-QUIET)
        val history = (-QUIET - 60 until -QUIET).flatMap { s -> base.sensors.indices.map { point(it, s) } }
        return base.copy(
            generatedAt = now,
            system = base.system.copy(overallState = NORMAL, lastUpdateAt = now),
            session = base.session.copy(
                mode = SessionMode.REPLAY,
                startedAt = base.session.startedAt?.let { now - Duration.between(it, base.generatedAt) },
            ),
            model = base.model.copy(lastInferenceAt = now),
            summary = base.summary.copy(activeEventCount = 0),
            sensors = base.sensors.mapIndexed { i, sensor ->
                val last = history.last { it.sensorId == sensor.sensorId }
                sensor.copy(lastSeenAt = now, bands = listOf(BandStatus(last.bandName, last.anomalyScore, last.state, last.timestamp)))
            },
            scoreHistory = history,
            activeEvents = emptyList(),
        )
    }

    private companion object {
        /** 이벤트 전에 조용한 시간(초). */
        const val QUIET = 6

        /** 팀 예시의 시각을 이벤트 시작(13:20:08)부터 센 값이다. ALERT와 첫 위치는 12초. */
        const val STRONG_FROM = 12
        const val LOCATED_FROM = 9

        /** 아무도 확인하지 않아도 이만큼 지나면 신호가 사라진다. */
        const val LONGEST = 120
        const val AFTER_REVIEW = 6

        /** 신호가 사라진 뒤 이벤트가 끝날 때까지. */
        const val FADE = 6

        /** 앞쪽 센서의 점수. 5~8초는 예시 파일의 값이다. */
        val FRONT = listOf(.62, .66, .71, .75, .78, .812).map { it to OBSERVE } +
            listOf(.941, .987, .994, .995, .995, .996).map { it to WATCH } + (.998 to ALERT)

        /** 뒤쪽 센서의 점수. 7초는 예시 파일의 값이다. */
        val BACK = List(5) { 0.0 to NORMAL } + listOf(.66, .70, .721, .76).map { it to OBSERVE } +
            listOf(.86, .90, .93).map { it to WATCH } + (.96 to ALERT)

        /** 위치를 잡아 가는 동안의 x, y, 95% 범위의 긴 축(m). 12초부터는 예시 파일의 값이다. */
        val APPROACH = listOf(Triple(3.1, 2.1, 4.6), Triple(3.5, 2.3, 3.8), Triple(3.9, 2.6, 3.1))
    }
}
