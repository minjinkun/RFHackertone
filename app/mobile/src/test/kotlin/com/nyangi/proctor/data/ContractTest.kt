package com.nyangi.proctor.data

import com.nyangi.proctor.core.TrackingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** contracts/examples의 파일을 그대로 읽는다. 팀 규격이 바뀌면 여기서 먼저 깨진다. */
class ContractTest {
    private fun example(name: String) = javaClass.getResource("/$name")!!.readText()

    @Test
    fun `예시 snapshot을 읽는다`() {
        val s = parseContract<Snapshot>(example("snapshot.live.json"))
        assertEquals("A 시험실", s.session.displayName)
        assertEquals(RfState.WATCH, s.activeEvents.single().state)
        assertEquals("교실 앞쪽", s.activeEvents.single().locationHint)
    }

    @Test
    fun `예시 실시간 메시지를 읽는다`() {
        val score = parseContract<StreamMessage>(example("stream.score-update.json"))
        assertEquals(0.994, score.payloadAs<ScorePoint>().anomalyScore!!, 1e-9)
        val upsert = parseContract<StreamMessage>(example("stream.event-upsert.json"))
        assertEquals(RfState.ALERT, upsert.payloadAs<RfEvent>().state)
        val closed = parseContract<StreamMessage>(example("stream.event-closed.json"))
        assertEquals(EventStatus.RESOLVED, closed.payloadAs<RfEvent>().status)
    }

    @Test
    fun `예시 위치 결과를 읽는다`() {
        val fixed = parseContract<LocationEstimate>(example("location.estimate.json")).toResult()
        assertEquals(4.2, fixed.area!!.x, 1e-9)
        assertEquals(TrackingState.TRACKING, fixed.tracking)
        val lost = parseContract<LocationEstimate>(example("location.unavailable.json")).toResult()
        assertNull(lost.area)
        assertEquals(TrackingState.LOST, lost.tracking)
    }

    /** 시험을 등록하기 전의 진짜 서버가 보낸 것이다. */
    @Test
    fun `시험이 없는 서버의 snapshot을 읽는다`() {
        val text = """{"schema_version":"1.0","generated_at":"2026-12-23T07:02:29.902Z","system":{"status":"OFFLINE","overall_state":"NORMAL","last_update_at":"2026-12-23T07:02:29.902Z"},"session":null,"model":{"status":"OFFLINE","version":null,"last_inference_at":null},"summary":{"online_sensor_count":0,"total_sensor_count":0,"active_event_count":0},"sensors":[],"score_history":[],"active_events":[],"recent_events":[]}"""
        assertEquals(SessionInfo.NONE, parseContract<Snapshot>(text).session)
    }

    @Test
    fun `모르는 버전과 규격에 없는 필드는 오류다`() {
        val text = example("snapshot.live.json")
        assertThrows(ContractException::class.java) {
            parseContract<Snapshot>(text.replaceFirst("\"schema_version\": \"1.0\"", "\"schema_version\": \"2.0\""))
        }
        assertThrows(ContractException::class.java) {
            parseContract<Snapshot>(text.replaceFirst("{", "{\"extra\": 1,"))
        }
    }
}
