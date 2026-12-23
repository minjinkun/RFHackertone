package com.nyangi.proctor

import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.LocationResult
import com.nyangi.proctor.core.LocationSource
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.SavedRoom
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.named
import com.nyangi.proctor.core.resized
import com.nyangi.proctor.data.ExampleSource
import com.nyangi.proctor.data.Feed
import com.nyangi.proctor.data.ModelInfo
import com.nyangi.proctor.data.ModelStatus
import com.nyangi.proctor.data.MonitorSource
import com.nyangi.proctor.data.Problem
import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.SCHEMA_VERSION
import com.nyangi.proctor.data.ServerSource
import com.nyangi.proctor.data.SessionInfo
import com.nyangi.proctor.data.SessionMode
import com.nyangi.proctor.data.SessionStatus
import com.nyangi.proctor.data.Snapshot
import com.nyangi.proctor.data.Summary
import com.nyangi.proctor.data.SystemInfo
import com.nyangi.proctor.data.SystemStatus
import com.nyangi.proctor.data.exampleScale
import com.nyangi.proctor.data.serverUrl
import com.nyangi.proctor.place.resolvePlaces
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

class AppViewModel(
    private val saved: SharedPreferences,
    val camera: PhotoCamera,
    private val recognizer: DeskRecognizer,
    private val readExample: (String) -> String,
    /** 휴대폰 하나로 위치를 찾는 방식이 정해지면 여기에 넣는다. */
    private val phoneLocation: LocationSource? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel(), AppActions {

    private val _setup = MutableStateFlow(
        SetupState(
            layout = saved.getString(LAYOUT, null)?.let(::decodeLayout),
            room = saved.read<RoomName>(ROOM),
            rooms = saved.read<List<SavedRoom>>(ROOMS).orEmpty(),
        ),
    )
    val setup: StateFlow<SetupState> = _setup.asStateFlow()

    private val source = MutableStateFlow<MonitorSource?>(null)
    private var receiving: Job? = null
    private var taking: Job? = null
    private var finding: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    val monitor: StateFlow<MonitorState?> = source.flatMapLatest { source ->
        if (source == null) return@flatMapLatest flowOf(null)
        val layout = setup.map { it.layout }.distinctUntilChanged()
        combine(source.feed, layout, everySecond) { feed, room, _ -> feed.toState(room, clock()) }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        // 시험 중에 앱이 꺼졌다 켜져도 같은 서버로 돌아간다.
        saved.getString(SERVER, null)?.let(::useServer)
    }

    override fun takePhoto() {
        if (taking?.isActive == true || _setup.value.photos.size >= MAX_PHOTOS) return
        taking = viewModelScope.launch {
            try {
                val photo = camera.take()
                _setup.update { it.copy(photos = it.photos + photo, error = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("사진을 찍지 못했습니다. 카메라 권한을 확인해 주세요.")
            }
        }
    }

    override fun removePhoto(index: Int) {
        val photo = _setup.value.photos.getOrNull(index) ?: return
        _setup.update { it.copy(photos = it.photos - photo) }
        viewModelScope.launch(Dispatchers.IO) { File(photo.path).delete() }
    }

    override fun findDesks() = recognize(null, null)

    override fun setCounts(rows: Int, cols: Int) {
        val r = rows.coerceIn(1, MAX_COUNT)
        val c = cols.coerceIn(1, MAX_COUNT)
        // 연달아 눌러도 숫자가 밀리지 않게 먼저 칸 수부터 바꾼다.
        save(_setup.value.layout?.resized(r, c) ?: gridLayout(r, c))
        if (_setup.value.photos.isNotEmpty()) recognize(r, c)
    }

    override fun editLayout(layout: ClassroomLayout) {
        finding?.cancel()
        save(layout)
    }

    private fun recognize(rows: Int?, cols: Int?) {
        val photos = _setup.value.photos
        if (photos.isEmpty()) return
        finding?.cancel()
        finding = viewModelScope.launch {
            _setup.update { it.copy(working = true, error = null) }
            try {
                val found = recognizer.recognize(photos, rows, cols)
                save(found.copy(scale = _setup.value.layout?.scale))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("사진에서 책상을 찾지 못했습니다. 줄과 칸 수를 직접 정해 주세요.")
            }
        }.also { job ->
            job.invokeOnCompletion { if (finding === job || finding?.isActive != true) _setup.update { s -> s.copy(working = false) } }
        }
    }

    override fun chooseRoom(name: RoomName) {
        if (!name.isComplete) return
        finding?.cancel()
        taking?.cancel()
        // 사진을 남겨 두면 줄과 칸을 바꿀 때 앞 교실의 사진으로 다시 찾게 된다.
        val photos = _setup.value.photos
        _setup.update { it.copy(photos = emptyList()) }
        viewModelScope.launch(Dispatchers.IO) { photos.forEach { File(it.path).delete() } }

        val known = _setup.value.rooms.named(name)
        if (known != null) return keep(known.name, known.layout, listOf(known) + (_setup.value.rooms - known))
        keep(name.trimmed(), null, _setup.value.rooms)
    }

    override fun saveRoom(name: RoomName) {
        val layout = _setup.value.layout
        if (layout == null || !name.isComplete) return
        val room = SavedRoom(name.trimmed(), layout, clock())
        keep(room.name, layout, listOf(room) + _setup.value.rooms.filterNot { it.name.sameAs(name) })
    }

    override fun deleteRoom(name: RoomName) =
        keep(_setup.value.room, _setup.value.layout, _setup.value.rooms.filterNot { it.name.sameAs(name) })

    private fun keep(room: RoomName?, layout: ClassroomLayout?, rooms: List<SavedRoom>) {
        _setup.update { it.copy(room = room, layout = layout, rooms = rooms, error = null) }
        saved.edit {
            putString(ROOM, room?.let(Json::encodeToString))
            putString(LAYOUT, layout?.let(Json::encodeToString))
            putString(ROOMS, Json.encodeToString(rooms))
        }
    }

    private fun save(layout: ClassroomLayout) {
        _setup.update { it.copy(layout = layout, error = null) }
        saved.edit { putString(LAYOUT, Json.encodeToString(layout)) }
    }

    private fun fail(message: String) = _setup.update { it.copy(error = message) }

    override fun useExample() {
        saved.edit { remove(SERVER) }
        receive(ExampleSource(readExample, clock))
    }

    override fun useServer(address: String) {
        val url = serverUrl(address) ?: return receive(NoSource("서버 주소를 확인해 주세요. 예: 192.168.0.10:8000", clock()))
        saved.edit { putString(SERVER, address) }
        receive(ServerSource(url, clock = clock))
    }

    override fun review(eventId: String, action: ReviewAction) {
        viewModelScope.launch { source.value?.review(eventId, action) }
    }

    private fun receive(next: MonitorSource) {
        receiving?.cancel()
        source.value = next
        receiving = viewModelScope.launch(Dispatchers.Default) {
            phoneLocation?.let { phone -> launch { phone.results.collect(next::locate) } }
            next.run()
        }
    }

    private companion object {
        const val LAYOUT = "layout"
        const val ROOM = "room"
        const val ROOMS = "rooms"
        const val SERVER = "server"
        const val MAX_PHOTOS = 6
        const val MAX_COUNT = 20
    }
}

/** 받을 곳이 없는 상태. 잘못된 주소를 넣었을 때 이유를 화면에 남긴다. */
private class NoSource(message: String, at: Long) : MonitorSource {
    override val feed = MutableStateFlow(Feed(SourceMode.SERVER, Connection.LOST, problem = Problem(message, at)))
    override suspend fun run() = awaitCancellation()
    override suspend fun review(eventId: String, action: ReviewAction) = Unit
    override fun locate(result: LocationResult) = Unit
}

private fun decodeLayout(text: String): ClassroomLayout? = try {
    Json.decodeFromString<ClassroomLayout>(text)
} catch (e: IllegalArgumentException) {
    null // 앱을 고치면서 저장 형식이 바뀐 경우다. 구조도를 새로 만들면 된다.
}

private val everySecond = flow {
    while (true) {
        emit(Unit)
        delay(1_000)
    }
}

private val noLayout = ClassroomLayout(0, 0, emptyList())

/** 연결 오류가 아닌 오류를 보여 주는 시간(ms). */
private const val ERROR_MS = 8_000

/** now는 휴대폰 시계의 현재 시각이다. */
fun Feed.toState(layout: ClassroomLayout?, now: Long): MonitorState {
    val shown = snapshot ?: nothingYet(now)
    val room = layout ?: noLayout
    val scaled = if (mode == SourceMode.EXAMPLE && room.scale == null && room.cols > 0) room.copy(scale = exampleScale(room.cols)) else room
    val offset = clockOffset ?: 0
    return MonitorState(
        snapshot = shown,
        places = resolvePlaces(scaled, shown, tracks, now),
        connection = connection,
        mode = mode,
        lastReceivedAt = lastReceivedAt?.plus(offset),
        now = now + offset,
        error = problem?.takeIf { connection == Connection.LOST || now - it.at < ERROR_MS }?.message,
    )
}

private fun nothingYet(now: Long) = Snapshot(
    schemaVersion = SCHEMA_VERSION,
    generatedAt = Instant.ofEpochMilli(now),
    system = SystemInfo(SystemStatus.OFFLINE, RfState.NORMAL, Instant.ofEpochMilli(now)),
    session = SessionInfo("", "", SessionMode.LIVE, SessionStatus.PREPARING, startedAt = null),
    model = ModelInfo(ModelStatus.OFFLINE, version = null, lastInferenceAt = null),
    summary = Summary(0, 0, 0),
    sensors = emptyList(),
    scoreHistory = emptyList(),
    activeEvents = emptyList(),
    recentEvents = emptyList(),
)

/** 앱이 바뀌어 읽을 수 없게 된 값은 없는 것으로 본다. */
private inline fun <reified T> SharedPreferences.read(key: String): T? =
    getString(key, null)?.let { runCatching { Json.decodeFromString<T>(it) }.getOrNull() }
