package com.nyangi.proctor.data

import com.nyangi.proctor.core.LocationResult
import com.nyangi.proctor.core.SourceMode
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

/** "192.168.0.10"이나 "192.168.0.10:8000"만 적어도 된다. 포트를 안 적으면 팀 서버의 기본값 8000을 쓴다. */
fun serverUrl(address: String): HttpUrl? {
    val text = address.trim()
    val url = (if ("://" in text) text else "http://$text").toHttpUrlOrNull() ?: return null
    val bare = "://" !in text && !Regex(":\\d+").containsMatchIn(text)
    return HttpUrl.Builder().scheme(url.scheme).host(url.host).port(if (bare) DEFAULT_PORT else url.port).build()
}

@Serializable
data class AuthSession(
    val token: String,
    val username: String,
    val role: String = "ADMIN",
)

@Serializable
private data class LoginRequest(
    val username: String,
    val password: String,
)

private val authJson = Json { ignoreUnknownKeys = true }

/** 서버 `/api/v1/auth/login`에 아이디·비밀번호를 보내고 Bearer 토큰을 발급받는다. */
suspend fun loginToServer(
    server: HttpUrl,
    username: String,
    password: String,
    client: OkHttpClient = OkHttpClient(),
): AuthSession = runInterruptible(Dispatchers.IO) {
    val http = client.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()
    val body = authJson.encodeToString(LoginRequest(username.trim(), password))
    val req = Request.Builder()
        .url(server.newBuilder().addPathSegments("api/v1/auth/login").build())
        .post(body.toRequestBody("application/json".toMediaType()))
        .build()
    http.newCall(req).execute().use { response ->
        if (response.code == 401 || response.code == 403) {
            throw IOException("아이디 또는 비밀번호가 맞지 않습니다.")
        }
        if (!response.isSuccessful) {
            throw IOException("서버 로그인 오류입니다(${response.code}).")
        }
        val text = response.body.string()
        try {
            authJson.decodeFromString<AuthSession>(text)
        } catch (e: Exception) {
            throw IOException("서버 로그인 응답을 읽지 못했습니다.", e)
        }
    }
}

/** 서버 `/api/v1/auth/logout`에 토큰 폐기를 알린다. 실패해도 앱은 로컬 토큰을 비운다. */
suspend fun logoutFromServer(
    server: HttpUrl,
    token: String,
    client: OkHttpClient = OkHttpClient(),
) = runInterruptible(Dispatchers.IO) {
    val http = client.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()
    val req = Request.Builder()
        .url(server.newBuilder().addPathSegments("api/v1/auth/logout").build())
        .header("Authorization", "Bearer $token")
        .post("{}".toRequestBody("application/json".toMediaType()))
        .build()
    runCatching { http.newCall(req).execute().close() }
}

/**
 * 팀 서버(backend/)에서 받는다. 대시보드와 위치는 스트림이 따로라서 한쪽이 끊겨도 다른 쪽은 계속 받는다.
 */
class ServerSource(
    private val server: HttpUrl,
    client: OkHttpClient = OkHttpClient(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val token: String? = null,
) : MonitorSource {
    private val store = MonitorStore(SourceMode.SERVER)
    override val feed = store.feed

    private val http = client.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        // 서버는 조용할 때도 5초마다 신호를 보낸다. 이만큼 아무것도 안 오면 끊긴 것이다.
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 스냅샷을 다시 받아도 해결되지 않는 센서를 계속 묻지 않게 한다. */
    private val askedSensors = HashSet<String>()

    override suspend fun run(): Unit = coroutineScope {
        launch { keepConnected({ store.lost(it, clock()) }) { opened -> followDashboard(opened) } }
        // 위치가 끊기면 마지막 위치가 오래된 것으로 표시된다. 대시보드 연결 상태와는 별개다.
        launch { keepConnected({}) { opened -> followLocations(opened) } }
    }

    override fun locate(result: LocationResult) = store.apply(result, clock())

    /** 끊기면 다시 연결한다. 연결된 적이 있으면 바로, 연결이 안 되면 간격을 늘려 가며 시도한다. */
    private suspend fun keepConnected(onLost: (String) -> Unit, follow: suspend (opened: () -> Unit) -> Unit) {
        var failures = 0
        while (true) {
            var openedAt = 0L
            try {
                follow { if (openedAt == 0L) openedAt = clock() }
            } catch (e: IOException) {
                if (openedAt == 0L) onLost(e.reason())
            } catch (e: ContractException) {
                onLost(e.message.orEmpty())
            }
            failures = if (openedAt != 0L && clock() - openedAt > STEADY_MS) 0 else failures + 1
            delay(RETRY_MS[failures.coerceAtMost(RETRY_MS.lastIndex)])
        }
    }

    private suspend fun followDashboard(opened: () -> Unit) {
        try {
            stream("api/v1/dashboard/stream").collect { frame ->
                when (frame) {
                    // 스트림을 먼저 열고 스냅샷을 받아야 그 사이의 변경을 놓치지 않는다.
                    Frame.Open -> {
                        resync()
                        store.live()
                        opened()
                    }
                    is Frame.Data -> receive(frame.text)
                }
            }
        } catch (e: NoStreamException) {
            while (true) {
                resync()
                store.live()
                opened()
                delay(POLL_MS)
            }
        }
    }

    private suspend fun receive(text: String) {
        val change = try {
            val message = parseContract<StreamMessage>(text)
            message.change().also { store.apply(message.messageId, message.emittedAt, it, clock()) }
        } catch (e: ContractException) {
            return store.fail(e.message.orEmpty(), clock())
        }
        if (change is Change.Failure) {
            if (change.error.recoverable) resync() else store.fail(change.error.message, clock())
        }
        val sensorId = (change as? Change.Score)?.point?.sensorId ?: (change as? Change.SensorState)?.update?.sensorId ?: return
        val known = feed.value.snapshot?.sensors.orEmpty().any { it.sensorId == sensorId }
        if (!known && askedSensors.add(sensorId)) resync()
    }

    private suspend fun resync() = store.apply(parseContract<Snapshot>(call(request("api/v1/dashboard/snapshot").build())), clock())

    private suspend fun followLocations(opened: () -> Unit) {
        try {
            stream("api/v1/location/stream").collect { frame ->
                when (frame) {
                    Frame.Open -> opened()
                    is Frame.Data -> receiveLocation(frame.text)
                }
            }
        } catch (e: NoStreamException) {
            while (true) {
                for (event in feed.value.snapshot?.activeEvents.orEmpty()) {
                    try {
                        receiveLocation(call(request("api/v1/events/${event.eventId}/location").build()))
                    } catch (e: HttpException) {
                        if (e.code != 404) throw e // 404는 아직 구한 위치가 없다는 뜻이다.
                    }
                }
                opened()
                delay(POLL_MS)
            }
        }
    }

    private fun receiveLocation(text: String) = try {
        store.apply(parseContract<LocationEstimate>(text).toResult(), clock())
    } catch (e: ContractException) {
        store.fail(e.message.orEmpty(), clock())
    }

    override suspend fun review(eventId: String, action: ReviewAction) {
        val body = contractJson.encodeToString(ReviewRequest(SCHEMA_VERSION, action, note = null))
        val request = request("api/v1/events/$eventId/review")
            // 응답을 못 받아 다시 보내도 서버가 한 번만 처리한다.
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        var wait = REVIEW_WAIT_MS
        repeat(REVIEW_TRIES) { attempt ->
            if (attempt > 0) delay(wait)
            try {
                return store.apply(parseContract<ReviewResponse>(call(request)))
            } catch (e: HttpException) {
                when {
                    e.code == 404 || e.code == 409 -> return refreshAfter("다른 곳에서 먼저 바뀐 이벤트입니다. 최신 상태로 바꿨습니다.")
                    e.code < 500 && e.code != 429 -> return store.fail("서버가 확인 결과를 받지 않았습니다(${e.code}).", clock())
                    else -> wait = e.retryAfterMs ?: wait
                }
            } catch (e: ContractException) {
                return store.fail(e.message.orEmpty(), clock())
            } catch (e: IOException) {
                // 한 번 더 보낸다.
            }
        }
        store.fail("확인 결과를 보내지 못했습니다. 연결을 확인하고 다시 눌러 주세요.", clock())
    }

    private suspend fun refreshAfter(message: String) {
        try {
            resync()
        } catch (e: IOException) {
            // 스트림이 다시 연결될 때 스냅샷을 받는다.
        }
        store.fail(message, clock())
    }

    private fun request(path: String) = Request.Builder()
        .url(server.newBuilder().addPathSegments(path).build())
        .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }

    private suspend fun call(request: Request): String = runInterruptible(Dispatchers.IO) {
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpException(response.code, response.header("Retry-After")?.toLongOrNull())
            response.body.string()
        }
    }

    private sealed interface Frame {
        data object Open : Frame
        data class Data(val text: String) : Frame
    }

    private fun stream(path: String): Flow<Frame> = callbackFlow {
        val listener = object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) {
                trySend(Frame.Open)
            }

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                trySend(Frame.Data(data))
            }

            override fun onClosed(eventSource: EventSource) {
                close()
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                close(
                    when {
                        response == null || t is IOException -> t as? IOException ?: IOException(t)
                        response.isSuccessful || response.code in NO_STREAM_CODES -> NoStreamException()
                        else -> HttpException(response.code, null)
                    },
                )
            }
        }
        val source = EventSources.createFactory(http).newEventSource(request(path).build(), listener)
        awaitClose { source.cancel() }
    }.buffer(Channel.UNLIMITED)

    private fun IOException.reason() = when (this) {
        is HttpException -> "서버 오류입니다($code)."
        else -> "서버에 연결할 수 없습니다. 주소와 와이파이를 확인해 주세요."
    }
}

private class HttpException(val code: Int, retryAfterSeconds: Long?) : IOException("HTTP $code") {
    val retryAfterMs = retryAfterSeconds?.coerceIn(0, 10)?.times(1000)
}

/** 실시간 전송이 없는 서버다. 규격대로 스냅샷을 주기적으로 받는다. */
private class NoStreamException : IOException("no event stream")

private const val DEFAULT_PORT = 8000
private const val POLL_MS = 2_000L
private const val STEADY_MS = 5_000L
private const val REVIEW_TRIES = 2
private const val REVIEW_WAIT_MS = 500L
private val RETRY_MS = longArrayOf(200, 500, 1_000, 2_000, 4_000)
private val NO_STREAM_CODES = setOf(404, 405, 406, 501)
