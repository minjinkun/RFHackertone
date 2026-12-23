package com.nyangi.proctor.ui

import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.FoundDevice
import com.nyangi.proctor.core.DeskScan
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.RoomCheck
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.named
import com.nyangi.proctor.core.resized
import com.nyangi.proctor.data.BoardPanel
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import kotlinx.coroutines.delay

private enum class Tab(val word: String, val icon: ImageVector) {
    MONITOR("감독", Icons.Seats),
    SENSORS("센서", Icons.Sensor),
    RECORDS("기록", Icons.Records),
    ROOM("교실", Icons.Room),
}

/** 탭 위에 덮이는 화면. 이벤트 상세는 이벤트 ID를 그대로 쓴다. */
private const val CAMERA = "camera"
private const val LIVE_SCAN = "live-scan"
private const val SCALE = "scale"
private const val CONNECTION = "connection"
private const val ROOMS = "rooms"
private const val NEW_ROOM = "new-room"
private const val SAVE_ROOM = "save-room"
private const val SURVEY = "survey"
private const val CHECK = "check"
private const val BOARD = "board"
private const val BOARD_FROM_SURVEY = "board-from-survey"

/** 다른 교실을 고르면 사라지는 것이 있는지. 저장하지 않은 구조도와, 아직 구조도로 만들지 않은 사진이다. */
private val SetupState.losesWork get() = unsaved || layout == null && photos.isNotEmpty()

/** 앱 전체 화면. 이 함수의 인자는 MainActivity와 약속한 것이다. */
@Composable
fun NyangiApp(
    setup: SetupState,
    monitor: MonitorState?,
    actions: AppActions,
    survey: SurveyState? = null,
    /** 잴 장치가 없으면 null이다. */
    check: RoomCheck? = null,
    /** 실시간으로 책상을 찾는 것을 새로 만든다. 없으면 사진으로만 찾는다. */
    newScan: (() -> DeskScan)? = null,
    /** USB로 꽂은 ESP32의 신호 감시. [boardPlugged]는 보드를 꽂아 앱이 불릴 때마다 커진다. */
    board: BoardPanel? = null,
    boardPlugged: Int = 0,
    cameraPreview: @Composable (Modifier) -> Unit,
) = NyangiTheme {
    var tab by rememberSaveable { mutableStateOf(if (setup.layout == null) Tab.ROOM else Tab.MONITOR) }
    // 앱을 켜면 강의실부터 고른다. 지금 교실은 한 번 눌러 그대로 이어 간다. 고른 것이 없으면 교실 탭이 곧 그 화면이다.
    var page by rememberSaveable { mutableStateOf(if (setup.rooms.isNotEmpty() && (setup.layout != null || setup.room != null)) ROOMS else null) }
    var newIn by remember { mutableStateOf<RoomName?>(null) }
    // 재는 화면에서 연 이벤트는 뒤로 가면 재는 화면으로 돌아간다.
    var under by rememberSaveable { mutableStateOf<String?>(null) }
    val close = { page = null; under = null }
    val closeEvent = { page = under; under = null }
    val flashed = rememberSaveable { mutableStateOf<String?>(null) }
    // 사진이 있으면 줄 수를 바꿀 때 책상을 다시 찾아 구조도를 통째로 바꾼다. 손으로 고친 뒤에는 고친 것을 지킨다.
    val edited = rememberSaveable { mutableStateOf(false) }
    // 저장할지 묻는 동안 하려던 일. 저장하는 쪽을 고르면 저장한 다음에 이어서 한다.
    var leaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    var afterSave by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun leave(then: () -> Unit) { if (setup.losesWork) leaving = then else then() }
    fun choose(name: RoomName) {
        // 저장한 구조도는 이미 확인한 것이므로 손으로 고친 것처럼 지킨다.
        val known = setup.rooms.named(name) != null
        edited.value = known
        actions.chooseRoom(name)
        // 구조도가 있으면 바로 감독으로, 없으면 책상 인식으로 간다.
        tab = if (known) Tab.MONITOR else Tab.ROOM
    }
    fun save(name: RoomName) {
        actions.saveRoom(name)
        edited.value = true
    }
    // 이미 잰 것이 있으면 다른 경고를 찾으러 가기 전에 묻는다.
    var replacing by remember { mutableStateOf<RfEvent?>(null) }
    // 잴 곳을 고르는 동안에는 아직 재는 상태가 없다.
    var planning by remember { mutableStateOf(false) }
    fun go(event: RfEvent) { planning = true; actions.searchFor(event); under = null; page = SURVEY }
    fun search(event: RfEvent) {
        if (survey == null || survey.measured.isEmpty() && !survey.busy && survey.search?.eventId != event.eventId) return go(event)
        if (survey.busy || survey.search?.eventId == event.eventId) { under = null; page = SURVEY } else replacing = event
    }
    val closeCheck = { actions.closeCheck(); tab = Tab.MONITOR; close() }
    val back = {
        if (page == CHECK) actions.closeCheck()
        page = when (page) { NEW_ROOM -> ROOMS; BOARD_FROM_SURVEY -> SURVEY; else -> under }
        under = null
        afterSave = null
    }
    val rooms: @Composable ((() -> Unit)?, Modifier) -> Unit = { onBack, modifier ->
        // 다른 감독관이 그사이 저장한 교실도 보이게 목록을 열 때마다 받아 온다.
        LaunchedEffect(Unit) { actions.refreshRooms() }
        RoomListScreen(
            setup,
            now = remember { System.currentTimeMillis() },
            onChoose = { name -> if (setup.layout != null && name.sameAs(setup.room)) { tab = Tab.MONITOR; close() } else leave { choose(name); close() } },
            onNew = { school, building -> leave { newIn = if (school != null) RoomName(school, building.orEmpty(), "") else null; page = NEW_ROOM } },
            onSaveAs = { page = SAVE_ROOM },
            onDelete = actions::deleteRoom,
            onBack = onBack,
            modifier = modifier,
            monitor = monitor,
            onMonitor = { tab = Tab.MONITOR; close() },
        )
    }
    // 하던 일이 있으면 화면을 빼앗지 않는다.
    LaunchedEffect(boardPlugged) { if (boardPlugged > 0 && (page == null || page == ROOMS)) page = BOARD }
    BackHandler(page == null && tab != Tab.MONITOR && setup.layout != null) { tab = Tab.MONITOR }
    BackHandler(page != null, back)
    LightBarIcons()
    Orientation(if (page == CAMERA || page == LIVE_SCAN) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)

    Surface(Modifier.fillMaxSize()) {
        val inside = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        val whole = inside.windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Bottom))
        val layout = setup.layout
        when (val open = page) {
            null -> Column {
                Tabs(tab, setup, monitor, actions, survey, check, flashed, edited, rooms, ::save, ::search, { page = it }, { tab = it }, inside.weight(1f),
                    onScan = newScan?.let { { if (setup.unsaved) leave { page = LIVE_SCAN } else page = LIVE_SCAN } },
                )
                if (board != null && (board.plugged || tab == Tab.SENSORS)) BoardBar(board) { page = BOARD }
                HorizontalDivider(color = Rule)
                TabBar(tab, monitor?.toCheck.orEmpty().size, monitor?.missed.orEmpty().size) { tab = it }
            }
            LIVE_SCAN -> ScanScreen(
                setup.room?.short,
                remember { checkNotNull(newScan).invoke() },
                onDone = { found ->
                    // 새 스캔에 이전 사진의 줄·칸이나 미터 좌표를 적용하지 않는다.
                    edited.value = true
                    actions.editLayout(found)
                    tab = Tab.ROOM
                    close()
                },
                onPhotos = { page = CAMERA },
                onClose = close,
            )
            CAMERA -> CameraScreen(
                setup,
                onTake = actions::takePhoto,
                onRemove = actions::removePhoto,
                onFind = { edited.value = false; actions.findDesks() },
                onDone = { tab = Tab.ROOM; close() },
                onClose = close,
                cameraPreview = cameraPreview,
            )
            SCALE -> if (layout == null) LaunchedEffect(Unit) { close() } else {
                ScaleScreen(layout, { actions.editLayout(layout.copy(scale = it)); close() }, close, whole)
            }
            CONNECTION -> {
                var waitingLogin by remember { mutableStateOf(false) }
                LaunchedEffect(waitingLogin, setup.authBusy, setup.authError, setup.authUser) {
                    if (waitingLogin && !setup.authBusy && setup.authError == null && setup.authUser != null) {
                        waitingLogin = false
                        tab = Tab.MONITOR
                        close()
                    } else if (waitingLogin && !setup.authBusy && setup.authError != null) {
                        waitingLogin = false
                    }
                }
                ConnectionScreen(
                    monitor,
                    onServer = { actions.useServer(it); tab = Tab.MONITOR; close() },
                    onExample = { actions.useExample(); tab = Tab.MONITOR; close() },
                    onBack = close,
                    modifier = whole,
                    setup = setup,
                    onLogin = { addr, user, pw ->
                        waitingLogin = true
                        actions.login(addr, user, pw)
                    },
                    onLogout = actions::logout,
                )
            }
            // 앱이 꺼졌다 켜지면 재던 값은 남지 않으므로 감독 화면으로 돌아간다.
            SURVEY -> if (survey == null || layout == null) Column(whole) {
                if (planning) {
                    TopBar("기기 위치 찾기", close)
                    Hint("잴 곳을 고르는 중입니다", Modifier.padding(horizontal = EdgePadding, vertical = 12.dp))
                }
                LaunchedEffect(Unit) { delay(if (planning) 15_000 else 1_000); planning = false; close() }
            } else {
                LaunchedEffect(Unit) { planning = false }
                Column(whole) {
                    val end = { actions.endSurvey(); close() }
                    // 붙인 결과를 바로 보고, 잘못 붙였으면 그 자리에서 뗀다.
                    val pin = { eventId: String, device: FoundDevice -> actions.pinDevice(eventId, device.key); under = SURVEY; page = eventId }
                    SurveyScreen(layout, survey, monitor, actions::measureStop, pin, actions::askForBoard, end, close, Modifier.weight(1f), onSearch = ::go)
                    if (board != null) BoardBar(board) { page = BOARD_FROM_SURVEY }
                }
            }
            CHECK -> if (check == null) LaunchedEffect(Unit) { close() } else CheckScreen(check, monitor, actions::openCheck, actions::askForBoard, actions::measureCheck, actions::clearCheck, closeCheck, whole)
            BOARD, BOARD_FROM_SURVEY -> if (board == null) LaunchedEffect(Unit) { close() } else BoardScreen(board, back, whole)
            ROOMS -> rooms(back, whole)
            NEW_ROOM -> RoomNameScreen(setup, saving = false, remember { System.currentTimeMillis() }, { choose(it); close() }, back, whole, newIn)
            SAVE_ROOM -> RoomNameScreen(setup, saving = true, remember { System.currentTimeMillis() }, { name ->
                save(name)
                val next = afterSave
                afterSave = null
                close()
                next?.invoke()
            }, back, whole)
            else -> {
                val event = monitor?.snapshot?.run { activeEvents + recentEvents }?.firstOrNull { it.eventId == open }
                if (event == null) LaunchedEffect(open) { closeEvent() } else {
                    EventScreen(layout, monitor, event, { actions.review(event.eventId, it) }, { actions.unpin(event.eventId) }, survey, { search(event) }, closeEvent, whole)
                }
            }
        }
    }
    replacing?.let { event ->
        Ask("재던 것을 지우고 새로 찾을까요?", "앞에서 재어 찾은 기기의 위치가 사라집니다. 이벤트에 붙인 자리는 그대로 남습니다.", { replacing = null }) {
            MainButton("지우고 새로 찾기", { replacing = null; go(event) }, Modifier.fillMaxWidth())
        }
    }
    leaving?.let { go -> AskToLeave(setup, { leaving = null }, { leaving = null; go() }) {
        leaving = null
        val name = setup.room
        if (name != null) { save(name); go() } else { afterSave = go; page = SAVE_ROOM }
    } }
}

/** 다른 교실로 가면 지금 것이 사라질 때 묻는다. */
@Composable
private fun AskToLeave(setup: SetupState, onCancel: () -> Unit, onDrop: () -> Unit, onSave: () -> Unit) {
    val layout = setup.layout ?: return Ask(
        "찍은 사진을 지울까요?",
        "사진 ${setup.photos.size}장으로 아직 구조도를 만들지 않았습니다. 다른 교실로 가면 사진이 사라집니다.",
        onCancel,
    ) { MainButton("사진 지우고 계속", onDrop, Modifier.fillMaxWidth()) }
    val saved = setup.rooms.named(setup.room)
    val what = when {
        saved != null -> "${saved.name.short}에서 바뀐 것: ${layout.changesFrom(saved.layout).joinToString(", ")}."
        setup.room != null -> "${setup.room?.short}, ${layout.summary()}."
        else -> "이름 없는 강의실, ${layout.summary()}."
    }
    Ask("지금 구조도를 저장할까요?", "$what 저장하지 않으면 사라집니다.", onCancel) {
        MainButton(if (setup.room == null) "이름 정하고 저장" else "저장하고 계속", onSave, Modifier.fillMaxWidth())
        SideButton("저장하지 않고 계속", onDrop, Modifier.fillMaxWidth())
    }
}

@Composable
private fun Tabs(
    tab: Tab,
    setup: SetupState,
    monitor: MonitorState?,
    actions: AppActions,
    survey: SurveyState?,
    check: RoomCheck?,
    flashed: MutableState<String?>,
    edited: MutableState<Boolean>,
    rooms: @Composable ((() -> Unit)?, Modifier) -> Unit,
    onSave: (RoomName) -> Unit,
    onSearch: (RfEvent) -> Unit,
    onOpen: (String) -> Unit,
    onTab: (Tab) -> Unit,
    modifier: Modifier,
    onScan: (() -> Unit)?,
) {
    val layout = setup.layout
    val edit = { next: ClassroomLayout -> edited.value = true; actions.editLayout(next) }
    when {
        tab == Tab.ROOM && layout == null && setup.room == null -> rooms(null, modifier)
        tab == Tab.ROOM && layout == null -> RoomStartScreen(setup, { onOpen(ROOMS) }, { onOpen(CAMERA) }, { r, c -> edit(gridLayout(r, c)) }, modifier, onScan)
        tab == Tab.ROOM && layout != null -> RoomEditScreen(
            layout,
            setup,
            onRooms = { onOpen(ROOMS) },
            onSave = { setup.room?.let(onSave) ?: onOpen(SAVE_ROOM) },
            onCounts = { r, c -> if (edited.value) edit(layout.resized(r, c)) else actions.setCounts(r, c) },
            onEdit = edit,
            onCamera = { onOpen(CAMERA) },
            onScan = onScan,
            onScale = { onOpen(SCALE) },
            onDone = {
                // 처음 만든 구조도는 고른 이름으로 저장하고 넘어간다. 이름을 다시 묻지 않는다.
                setup.room?.takeIf { setup.rooms.named(it) == null }?.let(onSave)
                onTab(Tab.MONITOR)
            },
            modifier = modifier,
        )
        // 어디서 신호를 받을지 아직 고르지 않았다.
        monitor == null -> ConnectionScreen(
            null,
            actions::useServer,
            actions::useExample,
            onBack = null,
            modifier = modifier,
            setup = setup,
            onRooms = { onOpen(ROOMS) },
            onLogin = actions::login,
            onLogout = actions::logout,
        )
        tab == Tab.SENSORS -> SensorScreen(monitor, modifier)
        tab == Tab.RECORDS -> RecordScreen(monitor, onOpen, modifier)
        else -> MonitorScreen(layout, setup.room, monitor, onOpen, actions::review, { onOpen(CONNECTION) }, { onTab(Tab.ROOM) }, { onTab(Tab.RECORDS) }, check, { onOpen(CHECK) }, survey, { stops ->
            if (stops != null) actions.startSurvey(stops)
            onOpen(SURVEY)
        }, onSearch, flashed, modifier)
    }
}

@Composable
private fun TabBar(selected: Tab, waiting: Int, missed: Int, onSelect: (Tab) -> Unit) = NavigationBar(containerColor = Night, tonalElevation = 0.dp) {
    for (t in Tab.entries) {
        NavigationBarItem(
            selected = t == selected,
            onClick = { onSelect(t) },
            // 다른 탭을 보는 동안 생긴 이벤트를 놓치지 않게 한다.
            icon = {
                // 지금 확인할 것은 감독에 분홍으로, 놓친 것은 기록에 회색으로 붙인다.
                val (count, word) = when (t) {
                    Tab.MONITOR -> waiting to checkWord(waiting)
                    Tab.RECORDS -> missed to missedWord(missed)
                    else -> 0 to ""
                }
                if (t != selected && count > 0) {
                    BadgedBox({
                        val now = t == Tab.MONITOR
                        Badge(Modifier.offset(6.dp, (-2).dp).semantics { contentDescription = word }, if (now) Now else Frame, if (now) NowInk else Bright) { Text("$count", style = MaterialTheme.typography.labelMedium) }
                    }) { Icon(t.icon, null) }
                } else {
                    Icon(t.icon, null)
                }
            },
            label = { Text(t.word, style = MaterialTheme.typography.labelMedium) },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = Bright,
                selectedTextColor = Bright,
                indicatorColor = Edge,
                unselectedIconColor = Dim,
                unselectedTextColor = Dim,
            ),
        )
    }
}

/** 걸어 다니며 한 손으로 보는 앱이라 세로로 고정한다. 교실 사진만 가로다. */
@Composable
private fun Orientation(wanted: Int) {
    val activity = LocalActivity.current ?: return
    LaunchedEffect(activity, wanted) { activity.requestedOrientation = wanted }
}

/** 앱은 늘 어두운 화면이라, 휴대폰이 밝은 테마여도 위아래 막대의 시계와 아이콘을 희게 둔다. */
@Composable
private fun LightBarIcons() {
    val window = LocalActivity.current?.window ?: return
    LaunchedEffect(window) {
        WindowCompat.getInsetsController(window, window.decorView).run {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }
}
