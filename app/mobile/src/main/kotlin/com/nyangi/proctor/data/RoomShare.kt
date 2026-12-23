package com.nyangi.proctor.data

import com.nyangi.proctor.core.SavedRoom
import com.nyangi.proctor.layout.problems
import com.nyangi.proctor.layout.repaired
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 팀 서버에 저장한 교실. 같은 서버에 연결한 감독관끼리 구조도를 나눠 쓴다. 실패하면 IOException을 던진다. */
class RoomShare(server: HttpUrl, client: OkHttpClient = OkHttpClient()) {
    private val url = server.newBuilder().addPathSegments("api/v1/rooms").build()
    private val http = client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()

    /** 같은 네트워크의 누구나 쓸 수 있는 곳이라, 고칠 수 없는 구조도는 뺀다. */
    suspend fun all(): List<SavedRoom> {
        val text = call(Request.Builder().url(url).build())
        val rooms = try {
            json.parseToJsonElement(text) as? JsonArray ?: throw IOException("교실 목록이 아니다")
        } catch (e: SerializationException) {
            throw IOException(e)
        }
        return rooms.mapNotNull { runCatching { json.decodeFromJsonElement<SavedRoom>(it) }.getOrNull() }
            .map { it.copy(layout = it.layout.repaired()) }
            .filter { it.name.isComplete && it.layout.problems().isEmpty() }
    }

    suspend fun put(room: SavedRoom) {
        call(Request.Builder().url(url).put(json.encodeToString(room).toRequestBody("application/json".toMediaType())).build())
    }

    private suspend fun call(request: Request): String = runInterruptible(Dispatchers.IO) {
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.body.string()
        }
    }
}

private val json = Json { ignoreUnknownKeys = true }
