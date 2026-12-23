package com.nyangi.proctor.ui

import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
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
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.resized
import com.nyangi.proctor.data.ReviewStatus

private enum class Tab(val word: String, val icon: ImageVector) {
    MONITOR("감독", Icons.Seats),
    SENSORS("센서", Icons.Sensor),
    RECORDS("기록", Icons.Records),
    ROOM("교실", Icons.Room),
}

/** 탭 위에 덮이는 화면. 이벤트 상세는 이벤트 ID를 그대로 쓴다. */
private const val CAMERA = "camera"
private const val SCALE = "scale"
private const val CONNECTION = "connection"

/** 앱 전체 화면. 이 함수의 인자는 MainActivity와 약속한 것이다. */
@Composable
fun NyangiApp(
    setup: SetupState,
    monitor: MonitorState?,
    actions: AppActions,
    cameraPreview: @Composable (Modifier) -> Unit,
) = NyangiTheme {
    var tab by rememberSaveable { mutableStateOf(if (setup.layout == null) Tab.ROOM else Tab.MONITOR) }
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    val close = { page = null }
    val flashed = rememberSaveable { mutableStateOf<String?>(null) }
    // 사진이 있으면 줄 수를 바꿀 때 책상을 다시 찾아 구조도를 통째로 바꾼다. 손으로 고친 뒤에는 고친 것을 지킨다.
    val edited = rememberSaveable { mutableStateOf(false) }
    BackHandler(page == null && tab != Tab.MONITOR && setup.layout != null) { tab = Tab.MONITOR }
    BackHandler(page != null, close)
    LightBarIcons()
    Orientation(if (page == CAMERA) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)

    Surface(Modifier.fillMaxSize()) {
        val inside = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        val whole = inside.windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Bottom))
        val layout = setup.layout
        when (val open = page) {
            null -> Column {
                Tabs(tab, setup, monitor, actions, flashed, edited, { page = it }, { tab = it }, inside.weight(1f))
                HorizontalDivider(color = Rule)
                val waiting = monitor?.snapshot?.activeEvents.orEmpty().count { it.reviewStatus == ReviewStatus.UNREVIEWED }
                TabBar(tab, waiting) { tab = it }
            }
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
            CONNECTION -> ConnectionScreen(
                monitor,
                onServer = { actions.useServer(it); tab = Tab.MONITOR; close() },
                onExample = { actions.useExample(); tab = Tab.MONITOR; close() },
                onBack = close,
                modifier = whole,
            )
            else -> {
                val event = monitor?.snapshot?.run { activeEvents + recentEvents }?.firstOrNull { it.eventId == open }
                if (event == null) LaunchedEffect(open) { close() } else {
                    EventScreen(layout, monitor, event, { actions.review(event.eventId, it) }, close, whole)
                }
            }
        }
    }
}

@Composable
private fun Tabs(
    tab: Tab,
    setup: SetupState,
    monitor: MonitorState?,
    actions: AppActions,
    flashed: MutableState<String?>,
    edited: MutableState<Boolean>,
    onOpen: (String) -> Unit,
    onTab: (Tab) -> Unit,
    modifier: Modifier,
) {
    val layout = setup.layout
    val edit = { next: ClassroomLayout -> edited.value = true; actions.editLayout(next) }
    when {
        tab == Tab.ROOM && layout == null -> RoomStartScreen(setup, { onOpen(CAMERA) }, { r, c -> edit(gridLayout(r, c)) }, modifier)
        tab == Tab.ROOM && layout != null -> RoomEditScreen(
            layout,
            setup,
            onCounts = { r, c -> if (edited.value) edit(layout.resized(r, c)) else actions.setCounts(r, c) },
            onEdit = edit,
            onCamera = { onOpen(CAMERA) },
            onScale = { onOpen(SCALE) },
            onDone = { onTab(Tab.MONITOR) },
            modifier = modifier,
        )
        // 어디서 신호를 받을지 아직 고르지 않았다.
        monitor == null -> ConnectionScreen(null, actions::useServer, actions::useExample, onBack = null, modifier = modifier)
        tab == Tab.SENSORS -> SensorScreen(monitor, modifier)
        tab == Tab.RECORDS -> RecordScreen(monitor, onOpen, modifier)
        else -> MonitorScreen(layout, monitor, onOpen, actions::review, { onOpen(CONNECTION) }, { onTab(Tab.ROOM) }, flashed, modifier)
    }
}

@Composable
private fun TabBar(selected: Tab, waiting: Int, onSelect: (Tab) -> Unit) = NavigationBar(containerColor = Night, tonalElevation = 0.dp) {
    for (t in Tab.entries) {
        NavigationBarItem(
            selected = t == selected,
            onClick = { onSelect(t) },
            // 다른 탭을 보는 동안 생긴 이벤트를 놓치지 않게 한다.
            icon = {
                if (t == Tab.MONITOR && t != selected && waiting > 0) {
                    BadgedBox({
                        Badge(Modifier.semantics { contentDescription = "확인 전 이벤트 ${waiting}건" }, Now, NowInk) { Text("$waiting", style = MaterialTheme.typography.labelMedium) }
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
