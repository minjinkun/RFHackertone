package com.nyangi.proctor.data

import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.core.TrackingState
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

fun example(name: String): String = MonitorStoreTest::class.java.getResource("/$name")!!.readText()

class MonitorStoreTest {
    private val store = MonitorStore(SourceMode.SERVER)
    private val snapshot get() = store.feed.value.snapshot!!
    private val received = 1_000_000L

    @Before
    fun start() = store.apply(parseContract<Snapshot>(example("snapshot.live.json")), received)

    private fun message(name: String) = parseContract<StreamMessage>(example(name))

    private fun receive(message: StreamMessage, id: String = message.messageId) =
        store.apply(id, message.emittedAt, message.change(), received)

    private fun event(name: String) = message(name).payloadAs<RfEvent>()

    private fun at(text: String) = Instant.parse("2026-12-23T13:20:${text}Z")

    @Test
    fun `팀 예시를 순서대로 넣으면 경고로 커졌다가 기록으로 옮겨진다`() {
        receive(message("stream.score-update.json"))
        assertEquals(0.994, snapshot.sensors[0].bands.single().anomalyScore!!, 1e-9)
        assertEquals(4, snapshot.scoreHistory.size)

        receive(message("stream.event-upsert.json"))
        assertEquals(RfState.ALERT, snapshot.activeEvents.single().state)

        receive(message("stream.event-closed.json"))
        assertTrue(snapshot.activeEvents.isEmpty())
        assertEquals(EventStatus.RESOLVED, snapshot.recentEvents.single().status)
        assertEquals(0, snapshot.summary.activeEventCount)
    }

    @Test
    fun `같은 메시지는 한 번만 적용한다`() {
        val first = message("stream.score-update.json")
        receive(first)
        val changed = first.copy(payload = message("stream.score-update.json").payload + ("anomaly_score" to contractJson.parseToJsonElement("0.1")))
        receive(changed)
        assertEquals(0.994, snapshot.sensors[0].bands.single().anomalyScore!!, 1e-9)
    }

    @Test
    fun `순서가 바뀌어 늦게 온 옛 값은 최신 값을 덮지 않는다`() {
        receive(message("stream.event-closed.json"))
        receive(message("stream.event-upsert.json"))
        assertTrue("끝난 이벤트가 다시 살아나면 안 된다", snapshot.activeEvents.isEmpty())

        val late = ScorePoint("sensor-01", "wifi-2g", at("14.500"), 0.2, RfState.NORMAL)
        store.apply("late", at("36.000"), Change.Score(late), received)
        assertEquals(0.987, snapshot.sensors[0].bands.single().anomalyScore!!, 1e-9)
        assertTrue("늦은 점수도 그래프에는 들어간다", late in snapshot.scoreHistory)
        assertEquals(snapshot.scoreHistory.map { it.timestamp }.sorted(), snapshot.scoreHistory.map { it.timestamp })
    }

    @Test
    fun `스냅샷보다 먼저 만들어진 메시지는 무시한다`() {
        store.apply("old", at("10.000"), Change.System(SystemUpdate(SystemStatus.OFFLINE, RfState.NORMAL, ModelStatus.ERROR, at("59.000"))), received)
        assertEquals(SystemStatus.RUNNING, snapshot.system.status)
    }

    @Test
    fun `확인 결과는 이벤트 상태를 바꾸지 않고, 먼저 만들어진 메시지가 늦게 와도 남는다`() {
        store.apply(parseContract<ReviewResponse>(example("review.response.json"))) // 13:20:22에 확인함
        assertEquals(ReviewStatus.ACKNOWLEDGED, snapshot.activeEvents.single().reviewStatus)
        assertEquals(EventStatus.ACTIVE, snapshot.activeEvents.single().status)

        receive(message("stream.event-upsert.json")) // 13:20:20에 만든 "확인 전" 메시지
        assertEquals(RfState.ALERT, snapshot.activeEvents.single().state)
        assertEquals(ReviewStatus.ACKNOWLEDGED, snapshot.activeEvents.single().reviewStatus)
    }

    @Test
    fun `다른 화면에서 되돌린 확인은 따라간다`() {
        receive(message("stream.event-upsert.json"))
        store.apply(parseContract<ReviewResponse>(example("review.response.json")))
        // 팀 서버는 확인 상태가 바뀌어도 updated_at을 그대로 두고 새 메시지를 보낸다.
        store.apply("reset", at("25.000"), Change.Event(event("stream.event-upsert.json")), received)
        assertEquals(ReviewStatus.UNREVIEWED, snapshot.activeEvents.single().reviewStatus)
    }

    @Test
    fun `위치를 놓치면 마지막 위치를 남기고 놓쳤다고 알린다`() {
        val fixed = parseContract<LocationEstimate>(example("location.estimate.json")).toResult()
        val missing = parseContract<LocationEstimate>(example("location.unavailable.json")).toResult()
        store.apply(fixed.copy(measuredAt = fixed.measuredAt - 2000, area = fixed.area!!.copy(x = 3.0)), received)
        store.apply(fixed, received)
        store.apply(fixed, received) // 다시 연결하면 서버가 같은 결과를 또 보낸다.
        store.apply(missing, received)
        store.apply(fixed, received) // 늦게 온 옛 결과

        val track = store.feed.value.tracks.getValue(fixed.eventId)
        assertEquals(TrackingState.LOST, track.latest.tracking)
        assertEquals(fixed, track.lastGood)
        assertEquals(listOf(3.0), track.passed.map { it.area!!.x })
    }

    @Test
    fun `끊기면 상태는 남고 다시 연결되면 오류가 사라진다`() {
        store.lost("서버에 연결할 수 없습니다.", received)
        assertEquals(Connection.LOST, store.feed.value.connection)
        assertEquals(1, snapshot.activeEvents.size)
        assertNotNull(store.feed.value.problem)
        store.live()
        assertEquals(null, store.feed.value.problem)
    }

    private operator fun kotlinx.serialization.json.JsonObject.plus(entry: Pair<String, kotlinx.serialization.json.JsonElement>) =
        kotlinx.serialization.json.JsonObject(toMap() + entry)
}
