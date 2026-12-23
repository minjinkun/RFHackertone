package com.nyangi.proctor.data

import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.TrackingState
import com.nyangi.proctor.toState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 실제 팀 서버와 붙여 보는 시험. 서버를 켜고 주소를 줄 때만 돈다.
 *
 *     python -m rf_backend --demo
 *     RF_SERVER=localhost:8000 gradle :mobile:testDebugUnitTest --tests '*TeamServerTest'
 */
class TeamServerTest {
    private val address = System.getenv("RF_SERVER")

    private suspend fun ServerSource.until(seconds: Int, condition: (MonitorState) -> Boolean): MonitorState =
        withTimeout(seconds * 1000L) { feed.first { condition(it.toState(Samples.small, System.currentTimeMillis())) } }
            .toState(Samples.small, System.currentTimeMillis())

    @Test
    fun `예시 모드의 팀 서버에서 경고, 위치, 확인, 종료까지 이어진다`() = runBlocking {
        assumeTrue("RF_SERVER가 없으면 건너뛴다", address != null)
        val url = serverUrl(address!!)!!
        OkHttpClient().newCall(Request.Builder().url("${url}internal/v1/demo/restart").post("".toRequestBody()).build()).execute().close()

        val source = ServerSource(url)
        val job = launch(Dispatchers.Default) { source.run() }

        val first = source.until(5) { it.connection == Connection.LIVE && it.snapshot.activeEvents.isNotEmpty() }
        val id = first.snapshot.activeEvents.single().eventId
        assertEquals("교실 앞쪽", first.places.getValue(id).label)
        assertTrue(first.now - first.lastReceivedAt!! in 0..2000)

        val alert = source.until(10) { it.snapshot.activeEvents.singleOrNull()?.state == RfState.ALERT && it.places[id]?.center != null }
        assertEquals("B3 부근", alert.places.getValue(id).label)
        assertEquals(TrackingState.TRACKING, alert.places.getValue(id).tracking)

        source.review(id, ReviewAction.ACKNOWLEDGE)
        assertEquals(ReviewStatus.ACKNOWLEDGED, source.feed.value.snapshot!!.activeEvents.single().reviewStatus)

        val lost = source.until(10) { it.places[id]?.tracking == TrackingState.LOST }
        assertTrue(lost.places.getValue(id).stale)
        assertEquals("B3 부근", lost.places.getValue(id).label)
        assertEquals("확인 결과가 서버 메시지에도 남아야 한다", ReviewStatus.ACKNOWLEDGED, lost.snapshot.activeEvents.single().reviewStatus)

        val closed = source.until(20) { it.snapshot.activeEvents.isEmpty() }
        assertEquals(ReviewStatus.ACKNOWLEDGED, closed.snapshot.recentEvents.single().reviewStatus)
        assertEquals(null, closed.error)

        source.review(id, ReviewAction.RESET)
        assertEquals(ReviewStatus.UNREVIEWED, source.feed.value.snapshot!!.recentEvents.single().reviewStatus)
        job.cancel()
    }
}
