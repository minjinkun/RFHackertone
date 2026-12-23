package com.nyangi.proctor.data

import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.TrackingState
import com.nyangi.proctor.toState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExampleSourceTest {
    private val epoch = 1_800_000_000_000

    private fun TestScope.play() = ExampleSource(::example) { epoch + currentTime }.also { source ->
        backgroundScope.launch { source.run() }
        runCurrent()
    }

    /** 이벤트가 시작되고 [seconds]초가 지난 때로 간다. 이벤트는 6초 뒤에 시작한다. */
    private fun TestScope.goTo(seconds: Int) {
        advanceTimeBy((6 + seconds) * 1000 - currentTime)
        runCurrent()
    }

    private fun TestScope.state(source: ExampleSource) = source.feed.value.toState(Samples.small.copy(scale = null), epoch + currentTime)

    @Test
    fun `조용한 교실에서 경고까지 올라가고 확인하면 기록으로 넘어간다`() = runTest {
        val source = play()
        assertEquals(Connection.LIVE, state(source).connection)
        assertTrue(state(source).snapshot.activeEvents.isEmpty())
        assertEquals(RfState.NORMAL, state(source).snapshot.system.overallState)

        goTo(2)
        assertEquals(RfState.OBSERVE, state(source).snapshot.activeEvents.single().state)

        goTo(7)
        val seven = state(source).snapshot.activeEvents.single()
        assertEquals(RfState.WATCH, seven.state)
        assertEquals("평소보다 대역 점유율이 높고 7초 동안 지속됨", seven.explanation) // 예시 파일 그대로
        assertEquals("교실 앞쪽", state(source).places.getValue(seven.eventId).label)

        goTo(12)
        val alert = state(source).snapshot.activeEvents.single()
        assertEquals(RfState.ALERT, alert.state)
        assertEquals(RfState.ALERT, state(source).snapshot.system.overallState)
        val place = state(source).places.getValue(alert.eventId)
        assertEquals("B3 부근", place.label)
        assertEquals(TrackingState.TRACKING, place.tracking)
        assertEquals(3, place.trail.size)

        goTo(20)
        source.review(alert.eventId, ReviewAction.ACKNOWLEDGE)
        assertEquals(ReviewStatus.ACKNOWLEDGED, state(source).snapshot.activeEvents.single().reviewStatus)

        goTo(27)
        assertTrue(state(source).places.getValue(alert.eventId).stale)
        assertEquals(TrackingState.LOST, state(source).places.getValue(alert.eventId).tracking)

        goTo(33)
        assertTrue(state(source).snapshot.activeEvents.isEmpty())
        val done = state(source).snapshot.recentEvents.single()
        assertEquals(ReviewStatus.ACKNOWLEDGED, done.reviewStatus)
        assertEquals(32.0, done.durationSeconds, 0.0)
        assertEquals(RfState.NORMAL, state(source).snapshot.system.overallState)
    }

    @Test
    fun `아무도 확인하지 않으면 2분 뒤 끝나고, 끝난 뒤 되돌려도 다시 살아나지 않는다`() = runTest {
        val source = play()
        goTo(119)
        assertEquals(1, state(source).snapshot.activeEvents.size)
        goTo(127)
        val done = state(source).snapshot.recentEvents.single()
        assertEquals(ReviewStatus.UNREVIEWED, done.reviewStatus)
        source.review(done.eventId, ReviewAction.DISMISS)
        source.review(done.eventId, ReviewAction.RESET)
        goTo(200)
        assertTrue(state(source).snapshot.activeEvents.isEmpty())
        assertEquals(ReviewStatus.UNREVIEWED, state(source).snapshot.recentEvents.single().reviewStatus)
    }

    @Test
    fun `되돌리면 신호가 계속 남는다`() = runTest {
        val source = play()
        goTo(15)
        val id = state(source).snapshot.activeEvents.single().eventId
        source.review(id, ReviewAction.DISMISS)
        goTo(18)
        source.review(id, ReviewAction.RESET)
        goTo(40)
        assertEquals(ReviewStatus.UNREVIEWED, state(source).snapshot.activeEvents.single().reviewStatus)
    }

    @Test
    fun `시각이 지금을 기준으로 나온다`() = runTest {
        val source = play()
        goTo(14)
        val s = state(source)
        assertTrue(s.now - s.lastReceivedAt!! in 0..1000)
        assertTrue(s.now - s.snapshot.sensors[0].lastSeenAt!!.toEpochMilli() in 0..1000)
        assertEquals(14, (s.now - s.snapshot.activeEvents.single().startedAt.toEpochMilli()) / 1000)
        assertEquals(SessionMode.REPLAY, s.snapshot.session.mode)
    }
}
