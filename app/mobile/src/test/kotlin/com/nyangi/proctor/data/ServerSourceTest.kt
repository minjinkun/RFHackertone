package com.nyangi.proctor.data

import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.TrackingState
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerSourceTest {
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    /** 경로별 응답. 부를 때마다 몇 번째인지(0부터) 넘긴다. */
    private val routes = HashMap<String, (Int) -> MockResponse>()

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val count = requests.count { it.url.encodedPath == path }
                requests += request
                return routes[path]?.invoke(count) ?: status(404)
            }
        }
        start()
    }

    @After
    fun stop() = server.close()

    private fun status(code: Int) = MockResponse.Builder().code(code).build()
    private fun json(text: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(text).build()

    private fun events(data: List<String>) = data.joinToString("") { "event: x\ndata: ${it.replace(Regex("\\s*\\R\\s*"), " ")}\n\n" }

    /** 내용을 보내고 바로 끊는 스트림. */
    private fun stream(vararg data: String) = sse(events(data.asList())).build()

    /** 내용을 보낸 뒤 신호만 보내며 열려 있는 스트림. */
    private fun openStream(vararg data: String): MockResponse {
        val first = events(data.asList()) + ": keep-alive\n\n"
        val size = first.encodeToByteArray().size
        return sse(first + ": keep-alive\n\n".repeat(size * 30 / 14)).throttleBody(size.toLong(), 1, TimeUnit.SECONDS).build()
    }

    private fun sse(body: String) = MockResponse.Builder().addHeader("Content-Type", "text/event-stream; charset=utf-8").body(body)

    private fun test(block: suspend (ServerSource) -> Unit) = runBlocking {
        val source = ServerSource(server.url("/"))
        val job = launch(Dispatchers.Default) { source.run() }
        withTimeout(20_000) { block(source) }
        job.cancel()
    }

    private suspend fun ServerSource.until(condition: (Feed) -> Boolean) = feed.first(condition)

    private val dashboard = "/api/v1/dashboard/stream"
    private val snapshot = "/api/v1/dashboard/snapshot"
    private val location = "/api/v1/location/stream"
    private val eventId = "evt-20261223-0042"

    @Test
    fun `주소를 짧게 적어도 알아듣는다`() {
        assertEquals("http://192.168.0.10:8000/", serverUrl(" 192.168.0.10 ").toString())
        assertEquals("http://192.168.0.10:9000/", serverUrl("192.168.0.10:9000").toString())
        assertEquals("http://localhost:8000/", serverUrl("http://localhost:8000/api/v1").toString())
        assertEquals("https://rf.example.com/", serverUrl("https://rf.example.com").toString())
        assertNull(serverUrl("시험실 서버!"))
        assertNull(serverUrl(""))
    }

    @Test
    fun `스트림을 연 다음 스냅샷을 받고 실시간 변경과 위치를 반영한다`() = test { source ->
        routes[dashboard] = { openStream(example("stream.score-update.json"), example("stream.event-upsert.json")) }
        routes[snapshot] = { json(example("snapshot.live.json")) }
        routes[location] = { openStream(example("location.estimate.json")) }

        val feed = source.until { it.snapshot?.activeEvents?.singleOrNull()?.state == RfState.ALERT && it.tracks.isNotEmpty() }
        assertEquals(Connection.LIVE, feed.connection)
        assertEquals(TrackingState.TRACKING, feed.tracks.getValue(eventId).latest.tracking)
        val order = requests.map { it.url.encodedPath }.filter { it != location }
        assertEquals(listOf(dashboard, snapshot), order.take(2))
    }

    @Test
    fun `서버가 스트림을 끊으면 스냅샷부터 다시 받는다`() = test { source ->
        routes[dashboard] = { stream() }
        routes[snapshot] = { count ->
            val text = example("snapshot.live.json")
            json(if (count == 0) text else text.replace("exam-20261223-a", "exam-20261223-b").replace("A 시험실", "B 시험실"))
        }
        val feed = source.until { it.snapshot?.session?.displayName == "B 시험실" }
        assertEquals(Connection.LIVE, feed.connection)
    }

    @Test
    fun `실시간 전송이 없는 서버면 스냅샷과 위치를 주기적으로 받는다`() = test { source ->
        routes[snapshot] = { count ->
            json(example("snapshot.live.json").replace("13:20:15.120Z", "13:20:${16 + count}.000Z"))
        }
        routes["/api/v1/events/$eventId/location"] = { json(example("location.estimate.json")) }
        val feed = source.until { it.tracks.isNotEmpty() && requests.count { r -> r.url.encodedPath == snapshot } >= 2 }
        assertEquals(Connection.LIVE, feed.connection)
    }

    @Test
    fun `서버가 꺼지면 마지막 상태와 수신 시각을 남기고 끊김을 알린다`() = test { source ->
        routes[dashboard] = { count -> if (count == 0) stream(example("stream.event-upsert.json")) else status(503) }
        routes[snapshot] = { json(example("snapshot.live.json")) }
        val feed = source.until { it.connection == Connection.LOST }
        assertEquals(RfState.ALERT, feed.snapshot!!.activeEvents.single().state)
        assertNotNull(feed.lastReceivedAt)
        assertEquals("서버 오류입니다(503).", feed.problem!!.message)
    }

    @Test
    fun `모르는 규격 버전은 오류로 알리고 받은 상태를 지킨다`() = test { source ->
        routes[dashboard] = { stream(example("stream.event-upsert.json").replaceFirst("\"1.0\"", "\"2.0\"")) }
        routes[snapshot] = { json(example("snapshot.live.json")) }
        val feed = source.until { it.problem != null }
        assertEquals("지원하지 않는 규격 버전입니다: 2.0", feed.problem!!.message)
        assertEquals(RfState.WATCH, feed.snapshot!!.activeEvents.single().state)
    }

    @Test
    fun `확인 결과를 규격대로 보내고, 실패하면 같은 키로 한 번 더 보낸다`() = test { source ->
        val path = "/api/v1/events/$eventId/review"
        routes[dashboard] = { openStream() }
        routes[snapshot] = { json(example("snapshot.live.json")) }
        routes[path] = { count -> if (count == 0) status(503) else json(example("review.response.json")) }
        source.until { it.snapshot != null }
        source.review(eventId, ReviewAction.ACKNOWLEDGE)

        val sent = requests.filter { it.url.encodedPath == path }
        assertEquals(listOf("POST", "POST"), sent.map { it.method })
        assertEquals(1, sent.map { it.headers["Idempotency-Key"] }.toSet().size)
        assertEquals("""{"schema_version":"1.0","action":"ACKNOWLEDGE","note":null}""", sent[1].body!!.utf8())
        assertEquals(ReviewStatus.ACKNOWLEDGED, source.feed.value.snapshot!!.activeEvents.single().reviewStatus)
    }

    @Test
    fun `확인을 못 보내면 이유를 알린다`() = test { source ->
        routes[dashboard] = { openStream() }
        routes[snapshot] = { json(example("snapshot.live.json")) }
        source.until { it.snapshot != null }
        source.review(eventId, ReviewAction.DISMISS) // 이 경로는 404를 돌려준다.
        assertTrue(source.until { it.problem != null }.problem!!.message.startsWith("다른 곳에서 먼저 바뀐"))
        assertEquals(ReviewStatus.UNREVIEWED, source.feed.value.snapshot!!.activeEvents.single().reviewStatus)
    }

    @Test
    fun `아이디와 비밀번호로 로그인해 토큰을 받고 틀리면 이유를 알린다`() = runBlocking {
        routes["/api/v1/auth/login"] = { count ->
            if (count == 0) json("""{"token":"issued-tok-1","username":"admin","role":"ADMIN","issued_at":"2026-12-23T21:00:00Z"}""")
            else status(401)
        }
        val session = loginToServer(server.url("/"), "admin", "1234")
        assertEquals("issued-tok-1", session.token)
        assertEquals("admin", session.username)
        assertEquals("ADMIN", session.role)
        assertEquals("""{"username":"admin","password":"1234"}""", requests.first().body!!.utf8())

        val error = runCatching { loginToServer(server.url("/"), "admin", "wrong") }.exceptionOrNull()
        assertNotNull(error)
        assertEquals("아이디 또는 비밀번호가 맞지 않습니다.", error!!.message)
    }

    @Test
    fun `토큰이 있으면 서버 요청에 Bearer 헤더를 붙인다`() = runBlocking {
        val reviewPath = "/api/v1/events/$eventId/review"
        routes[dashboard] = { openStream() }
        routes[snapshot] = { json(example("snapshot.live.json")) }
        routes[reviewPath] = { json(example("review.response.json")) }

        val source = ServerSource(server.url("/"), token = "issued-tok-42")
        val job = launch(Dispatchers.Default) { source.run() }
        withTimeout(20_000) {
            source.until { it.snapshot != null }
            source.review(eventId, ReviewAction.ACKNOWLEDGE)
        }
        job.cancel()

        val snapReq = requests.first { it.url.encodedPath == snapshot }
        val revReq = requests.first { it.url.encodedPath == reviewPath }
        assertEquals("Bearer issued-tok-42", snapReq.headers["Authorization"])
        assertEquals("Bearer issued-tok-42", revReq.headers["Authorization"])
    }
}
