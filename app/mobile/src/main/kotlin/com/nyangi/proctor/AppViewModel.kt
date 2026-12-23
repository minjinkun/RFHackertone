package com.nyangi.proctor

import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.LocationResult
import com.nyangi.proctor.core.LocationSource
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.core.HeardDevice
import com.nyangi.proctor.core.Pin
import com.nyangi.proctor.core.RoomCheck
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.RoomSharing
import com.nyangi.proctor.core.SavedRoom
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.core.WalkPhase
import com.nyangi.proctor.core.WalkState
import com.nyangi.proctor.core.confirmed
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.mergedWith
import com.nyangi.proctor.core.named
import com.nyangi.proctor.core.resized
import com.nyangi.proctor.data.BoardWatch
import com.nyangi.proctor.data.suggestedBoardCue
import com.nyangi.proctor.data.CheckMemory
import com.nyangi.proctor.data.ExampleSource
import com.nyangi.proctor.data.Feed
import com.nyangi.proctor.data.ModelInfo
import com.nyangi.proctor.data.ModelStatus
import com.nyangi.proctor.data.MonitorSource
import com.nyangi.proctor.data.Problem
import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.RoomListener
import com.nyangi.proctor.data.RoomShare
import com.nyangi.proctor.data.SCHEMA_VERSION
import com.nyangi.proctor.data.ServerSource
import com.nyangi.proctor.data.loginToServer
import com.nyangi.proctor.data.logoutFromServer
import com.nyangi.proctor.data.SessionInfo
import com.nyangi.proctor.data.SignalMeter
import com.nyangi.proctor.data.Snapshot
import com.nyangi.proctor.data.Summary
import com.nyangi.proctor.data.SystemInfo
import com.nyangi.proctor.data.SystemStatus
import com.nyangi.proctor.data.exampleScale
import com.nyangi.proctor.data.Heard
import com.nyangi.proctor.data.StepSource
import com.nyangi.proctor.data.WalkRecord
import com.nyangi.proctor.data.findDevices
import com.nyangi.proctor.data.locate
import com.nyangi.proctor.data.toJson
import com.nyangi.proctor.data.serverUrl
import com.nyangi.proctor.place.resolvePlaces
import com.nyangi.proctor.place.withPins
import com.nyangi.proctor.route.Step
import com.nyangi.proctor.route.WalkPath
import com.nyangi.proctor.route.walkStops
import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl

/** 지나갈 곳에 이만큼(m) 다가가면 지난 것으로 본다. */
private const val NEAR_M = .7

class AppViewModel(
    private val saved: SharedPreferences,
    val camera: PhotoCamera,
    private val recognizer: DeskRecognizer,
    private val readExample: (String) -> String,
    /** 휴대폰 하나로 위치를 찾는 방식이 정해지면 여기에 넣는다. */
    private val phoneLocation: LocationSource? = null,
    private val meter: SignalMeter? = null,
    /** 화면에 보여 줄 ESP32 감시. 보통 [meter]와 같은 것이다. */
    val board: BoardWatch? = null,
    private val stepping: StepSource? = null,
    /** 걸으면서 잰 기록을 이름과 함께 남긴다. */
    private val keepWalk: (String, String) -> Unit = { _, _ -> },
    /** 앱에 처음부터 들어 있는 강의실. */
    private val known: List<SavedRoom> = emptyList(),
    /** 앱에 넣어 둔 서버 주소. 있으면 주소를 묻지 않고 바로 연결한다. */
    private val builtInServer: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** 시험 전에 들리는 신호를 모두 듣는 장치. 없으면 점검을 내놓지 않는다. */
    private val listener: RoomListener? = null,
    /** 시험 전에 점검한 것. [meter]와 [listener]가 같은 비밀값을 써야 기기를 알아본다. */
    private val checks: CheckMemory = CheckMemory(saved, clock),
) : ViewModel(), AppActions {

    private val _setup = MutableStateFlow(
        SetupState(
            layout = saved.getString(LAYOUT, null)?.let(::decodeLayout),
            room = saved.read<RoomName>(ROOM),
            rooms = run {
                val deleted = deletedRooms()
                saved.read<List<SavedRoom>>(ROOMS).orEmpty().mergedWith(known.filterNot { it.isDeletedBy(deleted) })
            },
            serverAddress = saved.getString(SERVER, null) ?: builtInServer.orEmpty(),
            authUser = saved.getString(AUTH_USER, null),
        ),
    )
    val setup: StateFlow<SetupState> = _setup.asStateFlow()

    private val source = MutableStateFlow<MonitorSource?>(null)

    /** 이벤트마다 직접 재어 붙인 자리. 예시를 보는 동안 붙인 것은 저장하지 않는다. */
    private val pins = MutableStateFlow(emptyList<Pin>())
    private var receiving: Job? = null
    private var taking: Job? = null
    private var finding: Job? = null
    private var loggingIn: Job? = null
    private var share: RoomShare? = null
    private var syncing: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    val monitor: StateFlow<MonitorState?> = source.flatMapLatest { source ->
        if (source == null) return@flatMapLatest flowOf(null)
        val layout = setup.map { it.layout }.distinctUntilChanged()
        combine(source.feed, layout, pins, everySecond) { feed, room, pins, _ ->
            feed.toState(room, clock()).run { copy(places = places.withPins(pins, room, snapshot)) }
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        // 시험 중에 앱이 꺼졌다 켜져도 같은 서버로 돌아간다.
        saved.getString(SERVER, null)?.let(::useServer) ?: builtInServer?.let(::connect)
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
        // 다른 교실에서 들리던 신호와는 비교할 수 없다.
        if (_setup.value.room?.sameAs(name) != true) clearCheck()
        finding?.cancel()
        taking?.cancel()
        // 사진을 남겨 두면 줄과 칸을 바꿀 때 앞 교실의 사진으로 다시 찾게 된다.
        val photos = _setup.value.photos
        _setup.update { it.copy(photos = emptyList()) }
        viewModelScope.launch(Dispatchers.IO) { photos.forEach { File(it.path).delete() } }

        keep { now ->
            val known = now.rooms.named(name)
            now.copy(
                room = known?.name ?: name.trimmed(),
                layout = known?.layout,
                rooms = listOfNotNull(known) + now.rooms.filterNot { it === known },
                error = null,
            )
        }
    }

    override fun saveRoom(name: RoomName) {
        val layout = _setup.value.layout?.confirmed()
        if (layout == null || !name.isComplete) return
        keep { now ->
            // 다른 휴대폰의 시계가 빨라도 방금 저장한 것이 더 새것이어야 한다.
            val at = maxOf(clock(), (now.rooms.named(name)?.savedAt ?: 0) + 1)
            val room = SavedRoom(name.trimmed(), layout, at)
            now.copy(room = room.name, layout = layout, rooms = listOf(room) + now.rooms.filterNot { it.name.sameAs(name) }, error = null)
        }
        syncRooms(saving = name)
    }

    override fun deleteRoom(name: RoomName) {
        val known = _setup.value.rooms.named(name) ?: return
        keep { now -> now.copy(rooms = now.rooms - known) }
        // 서버에는 지우는 기능이 없어서, 다음에 받아 올 때 되살아나지 않게 적어 둔다. 그 뒤에 새로 저장된 것은 다시 받는다.
        val deleted = saved.read<List<DeletedRoom>>(DELETED).orEmpty().filterNot { it.name.sameAs(name) }
        saved.edit { putString(DELETED, Json.encodeToString(deleted + DeletedRoom(known.name, maxOf(clock(), known.savedAt)))) }
    }

    override fun refreshRooms() = syncRooms(saving = null)

    private fun syncRooms(saving: RoomName?) {
        val server = share ?: return
        syncing?.cancel()
        syncing = viewModelScope.launch {
            _setup.update { it.copy(sharing = RoomSharing.WORKING) }
            try {
                val shared = server.all()
                keep { now ->
                    val mine = now.rooms.map { room ->
                        val other = shared.filter { it.name.sameAs(room.name) }.maxOfOrNull(SavedRoom::savedAt) ?: 0
                        if (room.name.sameAs(saving) && other >= room.savedAt) room.copy(savedAt = other + 1) else room
                    }
                    val deleted = deletedRooms()
                    val rooms = mine.mergedWith(shared.filterNot { it.isDeletedBy(deleted) })
                    // 고치던 구조도는 건드리지 않는다. 고친 것이 없으면 다른 감독관이 바꾼 것으로 보여 준다.
                    now.copy(rooms = rooms, layout = if (now.unsaved) now.layout else rooms.named(now.room)?.layout ?: now.layout)
                }
                for (room in _setup.value.rooms) {
                    if (shared.none { it.name.sameAs(room.name) && it.savedAt >= room.savedAt }) server.put(room)
                }
                _setup.update { it.copy(sharing = RoomSharing.ON) }
            } catch (e: IOException) {
                _setup.update { it.copy(sharing = RoomSharing.FAILED) }
            }
        }
    }

    private fun deletedRooms(): List<DeletedRoom> = saved.read<List<DeletedRoom>>(DELETED).orEmpty()

    /** 이 휴대폰에서 지운 뒤로 새로 저장된 적이 없는 강의실. */
    private fun SavedRoom.isDeletedBy(deleted: List<DeletedRoom>) =
        deleted.any { it.name.sameAs(name) && savedAt <= it.at }

    private fun keep(change: (SetupState) -> SetupState) {
        val now = _setup.updateAndGet(change)
        saved.edit {
            putString(ROOM, now.room?.let(Json::encodeToString))
            putString(LAYOUT, now.layout?.let(Json::encodeToString))
            putString(ROOMS, Json.encodeToString(now.rooms))
        }
    }

    private fun save(layout: ClassroomLayout) {
        _setup.update { it.copy(layout = layout, error = null) }
        saved.edit { putString(LAYOUT, Json.encodeToString(layout)) }
    }

    private fun fail(message: String) = _setup.update { it.copy(error = message) }

    private val _survey = MutableStateFlow<SurveyState?>(null)
    val survey: StateFlow<SurveyState?> = _survey.asStateFlow()

    /** 지점 번호마다 잰 값. */
    private val zones = HashMap<Int, ZoneMeasurement>()
    private var surveying: Job? = null
    private var scanning: Job? = null
    private var measuring: Job? = null
    private var walkPath: WalkPath? = null

    override fun startSurvey(stops: List<GridPoint>) {
        endSurvey()
        val layout = _setup.value.layout ?: return
        if (meter == null || stops.size < SurveyState.MIN_STOPS) return
        _survey.value = SurveyState(stops)
        scanning = viewModelScope.launch { meter.problem.collect { p -> _survey.update { it?.copy(problem = p) } } }
        // 지점의 번호와 좌표는 이 구조도의 것이다. 구조도가 바뀌면 이어서 잴 수 없다.
        surveying = viewModelScope.launch {
            _setup.first { it.layout != layout }
            endSurvey()
        }
    }

    override fun recheckSurvey() {
        meter?.askPermission()
    }

    /** 권한이 있으면 점검할 신호를 듣기 시작한다. */
    private fun listen(listener: RoomListener): Set<ScanProblem> {
        val problems = listener.problems()
        val last = listening
        if (ScanProblem.PERMISSION !in problems && last?.isActive != true) listening = viewModelScope.launch {
            last?.join()
            listener.run()
        }
        return problems
    }

    override fun measureStop(stop: Int) {
        val now = _survey.value ?: return
        val meter = meter ?: return
        if (stop !in now.stops.indices || now.measuring != null || now.problem != null) return
        val layout = _setup.value.layout ?: return
        _survey.update { it?.copy(measuring = stop, startedAt = clock(), error = null) }
        measuring = viewModelScope.launch {
            val zone = meter.measure("$stop")
            if (zone.unmeasured.containsAll(SignalKind.entries)) {
                val message = "핫스팟 신호가 자주 끊겨 재지 못했습니다. 보드와 핫스팟을 확인하고 다시 재 주세요."
                _survey.update { it?.copy(measuring = null, startedAt = null, error = message) }
                return@launch
            }
            zones[stop] = zone
            val soFar = zones.toMap()
            val before = if (canCheck) checks.baseline() else null
            val devices = withContext(Dispatchers.Default) { layout.findDevices(now.stops, soFar, clock(), before) }
            _survey.update { it?.copy(measured = soFar.keys, measuring = null, startedAt = null, devices = devices) }
        }
    }

    override fun prepareWalk(backOpen: Boolean) {
        val layout = _setup.value.layout ?: return
        val stops = layout.walkStops(backOpen) ?: return
        if (stepping?.available != true) return _survey.update { it?.copy(error = "이 휴대폰에는 걸음을 셀 센서가 없습니다. 번호마다 멈춰서 재 주세요.") }
        val path = WalkPath(layout, stops)
        if (path.points.size < 2) return _survey.update { it?.copy(error = "이 구조도에서는 걸을 길을 만들 수 없습니다. 통로를 확인해 주세요.") }
        startSurvey(stops)
        walkPath = path
        _survey.update { it?.copy(walk = WalkState(path.points, path.meters, backOpen)) }
    }

    override fun startWalk() {
        val now = _survey.value ?: return
        val (meter, stepping, path) = Triple(meter ?: return, stepping ?: return, walkPath ?: return)
        if (now.walk?.phase != WalkPhase.READY || now.problem != null) return
        val layout = _setup.value.layout ?: return
        val steps = mutableListOf<Step>()
        val heard = mutableListOf<Heard>()
        val startMs = SystemClock.elapsedRealtime()
        val name = "walk-${clock()}"
        _survey.update { it?.copy(walk = it.walk?.copy(phase = WalkPhase.WALKING, position = path.points.first()), measured = setOf(0), error = null) }

        suspend fun work(finished: Boolean) {
            val record = WalkRecord(startMs, steps.toList(), heard.toList())
            val result = withContext(Dispatchers.Default) {
                layout.locate(path, record, finished, clock(), meter::reading).also { keepWalk(name, record.toJson(layout, path, it)) }
            }
            val walked = result.track.meters.lastOrNull() ?: 0.0
            _survey.update { s ->
                s?.copy(
                    devices = result.devices, error = result.error,
                    measured = if (finished) s.stops.indices.toSet() else path.stopMeters.indices.filter { path.stopMeters[it] <= walked + NEAR_M }.toSet(),
                    walk = s.walk?.copy(
                        phase = if (finished) WalkPhase.DONE else s.walk.phase,
                        position = path.pointAt(walked), walkedM = walked, steps = record.steps.size, spots = result.spots,
                    ),
                )
            }
        }
        measuring = viewModelScope.launch {
            val listening = listOf(
                launch { stepping.steps.collect { steps += it } },
                launch { meter.heard.collect { heard += it } },
            )
            val following = launch {
                while (true) {
                    delay(1_000)
                    work(finished = false)
                }
            }
            _survey.first { it?.walk?.phase != WalkPhase.WALKING }
            following.cancelAndJoin()
            // 마지막 걸음과 신호는 조금 늦게 온다.
            delay(300)
            listening.forEach { it.cancel() }
            work(finished = true)
        }
    }

    override fun finishWalk() = _survey.update { s -> if (s?.walk?.phase == WalkPhase.WALKING) s.copy(walk = s.walk.copy(phase = WalkPhase.WORKING)) else s }

    override fun endSurvey() {
        measuring?.cancel()
        scanning?.cancel()
        zones.clear()
        _survey.value = null
        surveying?.cancel()
    }

    val canCheck = listener != null
    private var listening: Job? = null
    private var checking: Job? = null
    private val _check = MutableStateFlow(remembered())
    val check: StateFlow<RoomCheck> = _check.asStateFlow()

    private fun remembered() = checks.baseline()?.let { RoomCheck(it.spots, it.at, it.keys.size, unmeasured = SignalKind.entries.toSet() - it.kinds) } ?: RoomCheck()

    override fun openCheck() {
        val problems = listen(listener ?: return)
        // 화면을 열어 둔 채 시간이 지나 지워진 것은 화면에서도 지운다.
        _check.update { (if (checks.baseline() == null) RoomCheck() else it).copy(problems = problems, measuring = it.measuring, startedAt = it.startedAt) }
    }

    override fun measureCheck() {
        if (_check.value.measuring) return
        openCheck()
        val listener = listener?.takeIf { listening?.isActive == true } ?: return
        _check.update { it.copy(measuring = true, startedAt = clock(), error = null) }
        checking = viewModelScope.launch {
            val zone = listener.measure("check")
            if (zone.unmeasured.containsAll(SignalKind.entries)) {
                val message = "신호를 재지 못했습니다. 블루투스와 Wi-Fi를 켜고 다시 재 주세요."
                _check.update { it.copy(measuring = false, startedAt = null, error = message, problems = listener.problems()) }
                return@launch
            }
            val now = checks.add(zone)
            _check.update { old ->
                val earlier = if (now.spots > 1) old.devices else emptyList()
                val heard = zone.devices.map { HeardDevice(it.deviceKey, it.kind == SignalKind.BLE, it.name, it.maxRssiDbm) }
                val devices = (earlier + heard).groupBy { it.key }.values
                    .map { same -> same.maxBy { it.strongestDbm }.copy(name = same.firstNotNullOfOrNull { it.name }) }
                remembered().copy(devices = devices.sortedByDescending { it.strongestDbm }, problems = old.problems)
            }
        }
    }

    override fun closeCheck() {
        checking?.cancel()
        listening?.cancel()
        _check.update { it.copy(measuring = false, startedAt = null, error = null) }
    }

    override fun clearCheck() {
        checking?.cancel()
        checks.clear()
        _check.update { RoomCheck(problems = it.problems) }
    }

    override fun pinDevice(eventId: String, key: String) {
        val layout = _setup.value.layout ?: return
        val place = _survey.value?.devices?.find { it.key == key }?.place?.takeIf { it.center != null } ?: return
        val offset = source.value?.feed?.value?.clockOffset ?: 0
        val pin = Pin(eventId, place.copy(measuredAt = place.measuredAt?.plus(offset), pinned = true), layout, clock() + offset)
        changePins { pins -> (pins.filter { it.eventId != eventId } + pin).takeLast(MAX_PINS) }
    }

    override fun unpin(eventId: String) = changePins { pins -> pins.filter { it.eventId != eventId } }

    private fun changePins(change: (List<Pin>) -> List<Pin>) {
        val now = pins.updateAndGet(change)
        if (source.value?.feed?.value?.mode == SourceMode.SERVER) saved.edit { putString(PINS, Json.encodeToString(now)) }
    }

    override fun useExample() {
        pins.value = emptyList()
        saved.edit { remove(SERVER) }
        shareWith(null)
        receive(ExampleSource(readExample, clock))
    }

    override fun useServer(address: String) {
        if (connect(address)) saved.edit { putString(SERVER, address) }
    }

    override fun login(address: String, username: String, password: String) {
        val cleanAddr = address.trim()
        val url = serverUrl(cleanAddr)
        if (url == null) {
            _setup.update { it.copy(authBusy = false, authError = "서버 주소를 확인해 주세요. 예: 192.168.0.10:8000") }
            return
        }
        val cleanUser = username.trim()
        if (cleanUser.isEmpty() || password.isEmpty()) {
            _setup.update { it.copy(authBusy = false, authError = "아이디와 비밀번호를 입력해 주세요.") }
            return
        }
        loggingIn?.cancel()
        loggingIn = viewModelScope.launch {
            _setup.update { it.copy(authBusy = true, authError = null, serverAddress = cleanAddr) }
            try {
                val session = loginToServer(url, cleanUser, password)
                saved.edit {
                    putString(SERVER, cleanAddr)
                    putString(AUTH_TOKEN, session.token)
                    putString(AUTH_USER, session.username)
                }
                _setup.update {
                    it.copy(
                        serverAddress = cleanAddr,
                        authUser = session.username,
                        authBusy = false,
                        authError = null,
                    )
                }
                connect(cleanAddr, session.token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                _setup.update {
                    it.copy(
                        authBusy = false,
                        authError = e.message ?: "서버에 연결할 수 없습니다. 주소와 와이파이를 확인해 주세요.",
                    )
                }
            }
        }
    }

    override fun logout() {
        loggingIn?.cancel()
        val oldToken = saved.getString(AUTH_TOKEN, null)
        val currentAddr = saved.getString(SERVER, null) ?: builtInServer
        saved.edit {
            remove(AUTH_TOKEN)
            remove(AUTH_USER)
        }
        _setup.update { it.copy(authUser = null, authError = null, authBusy = false) }
        val url = currentAddr?.let(::serverUrl)
        if (url != null && !oldToken.isNullOrBlank()) {
            viewModelScope.launch { logoutFromServer(url, oldToken) }
        }
        if (currentAddr != null && source.value?.feed?.value?.mode == SourceMode.SERVER) {
            connect(currentAddr, token = null)
        }
    }

    /** 주소를 저장하지 않고 연결만 한다. 넣어 둔 주소를 저장하면 앱을 새 주소로 바꿔 깔아도 옛 주소로 간다. */
    private fun connect(address: String, token: String? = saved.getString(AUTH_TOKEN, null)): Boolean {
        val url = serverUrl(address)
        pins.value = saved.read<List<Pin>>(PINS).orEmpty()
        shareWith(url)
        if (url != null) _setup.update { it.copy(serverAddress = address) }
        receive(
            if (url == null) NoSource("서버 주소를 확인해 주세요. 예: 192.168.0.10:8000", clock())
            else ServerSource(url, clock = clock, token = token),
        )
        return url != null
    }

    override fun review(eventId: String, action: ReviewAction) {
        viewModelScope.launch { source.value?.review(eventId, action) }
    }

    private fun shareWith(url: HttpUrl?) {
        syncing?.cancel()
        share = url?.let(::RoomShare)
        _setup.update { it.copy(sharing = if (url == null) RoomSharing.OFF else RoomSharing.WORKING) }
    }

    private fun receive(next: MonitorSource) {
        receiving?.cancel()
        source.value = next
        receiving = viewModelScope.launch(Dispatchers.Default) {
            // 끊긴 동안 저장한 교실도 있으니 연결될 때마다 맞춘다.
            launch(Dispatchers.Main.immediate) {
                next.feed.map { it.connection == Connection.LIVE }.distinctUntilChanged().collect { live ->
                    if (live) refreshRooms() else if (_setup.value.sharing == RoomSharing.ON) _setup.update { it.copy(sharing = RoomSharing.FAILED) }
                }
            }
            // 서버(HackRF)에서 활성 이벤트의 대역/채널 힌트가 오면 USB ESP32 대역을 자동으로 맞춘다.
            board?.let { panel ->
                launch(Dispatchers.Main.immediate) {
                    next.feed.map { feed ->
                        if (feed.mode == SourceMode.SERVER) feed.snapshot?.activeEvents.orEmpty().suggestedBoardCue() else null
                    }.distinctUntilChanged().collect(panel::followCue)
                }
            }
            phoneLocation?.let { phone -> launch { phone.results.collect(next::locate) } }
            next.run()
        }
    }

    private companion object {
        const val LAYOUT = "layout"
        const val ROOM = "room"
        const val ROOMS = "rooms"
        const val DELETED = "deleted"
        const val SERVER = "server"
        const val AUTH_TOKEN = "auth_token"
        const val AUTH_USER = "auth_user"
        const val PINS = "pins"
        const val MAX_PHOTOS = 6
        const val MAX_PINS = 50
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
    session = SessionInfo.NONE,
    model = ModelInfo(ModelStatus.OFFLINE, version = null, lastInferenceAt = null),
    summary = Summary(0, 0, 0),
    sensors = emptyList(),
    scoreHistory = emptyList(),
    activeEvents = emptyList(),
    recentEvents = emptyList(),
)

@Serializable
private data class DeletedRoom(val name: RoomName, val at: Long)

/** 앱이 바뀌어 읽을 수 없게 된 값은 없는 것으로 본다. */
private inline fun <reified T> SharedPreferences.read(key: String): T? =
    getString(key, null)?.let { runCatching { Json.decodeFromString<T>(it) }.getOrNull() }
