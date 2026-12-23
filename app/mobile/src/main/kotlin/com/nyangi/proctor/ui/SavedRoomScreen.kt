package com.nyangi.proctor.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.SavedRoom
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.named

/** 학교를 찾기 전에 보여 주는 최근 강의실의 수. */
private const val RECENT = 3

/** 서버가 받는 이름의 길이. RoomName.trimmed()와 같다. */
private const val MAX_NAME = 100

/**
 * 강의실을 고른다. 학교를 찾아 고르고, 건물을 누르면 그 학교의 건물이 펼쳐지고, 그 안에서 강의실을 고른다.
 * 강의실이 없으면 호실만 적어 추가한다. 최근에 쓴 강의실은 학교를 찾지 않고 한 번에 고른다.
 */
@Composable
fun RoomListScreen(
    setup: SetupState,
    now: Long,
    onChoose: (RoomName) -> Unit,
    /** 목록에 없는 강의실. 고른 학교와 건물을 넘긴다. */
    onNew: (String, String) -> Unit,
    onSaveAs: () -> Unit,
    onDelete: (RoomName) -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** 이 목록이 감독 화면을 덮고 있는 동안에도 볼 이벤트가 있으면 알린다. 누르면 강의실은 그대로 두고 감독으로 간다. */
    monitor: MonitorState? = null,
    onMonitor: () -> Unit = {},
) {
    val rooms = setup.rooms
    var deleting by rememberSaveable { mutableStateOf(false) }
    var asked by remember { mutableStateOf<SavedRoom?>(null) }
    var school by rememberSaveable { mutableStateOf<String?>(null) }
    var building by rememberSaveable { mutableStateOf<String?>(null) }
    // 건물 목록을 펼쳤는지.
    var listing by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current

    fun pickSchool(name: String?) { school = name; building = null; listing = false; query = ""; deleting = false; focus.clearFocus() }
    fun pickBuilding(name: String?) { building = name; listing = false; query = ""; deleting = false; focus.clearFocus() }
    // 한 번에 한 단계씩 되돌아간다.
    val stepBack = {
        when {
            listing -> { listing = false; query = "" }
            building != null -> pickBuilding(null)
            else -> pickSchool(null)
        }
    }
    BackHandler(school != null) { stepBack() }

    val here = school
    val inside = building
    val searching = here == null || listing
    val campuses = rememberCampuses()
    val used = remember(rooms) { rooms.map { it.name.school }.distinctNames() }
    val names = remember(rooms, here) { if (here == null) (used + campuses.map { it.name }).distinctNames() else campuses.buildingsOf(here, rooms) }
    // 학교는 수백 곳이라 치기 전에는 강의실을 저장한 곳만 보인다.
    val found = if (here == null && query.isBlank()) used else names.matching(query)
    // 방을 늘어놓는 두 곳. 학교를 찾기 전에는 최근 것, 건물까지 고르면 그 건물의 것이다.
    val shown = when {
        here == null -> rooms.take(RECENT).takeIf { query.isBlank() }.orEmpty()
        listing || inside == null -> emptyList()
        else -> rooms.filter { sameName(it.name.school, here) && sameName(it.name.building, inside) }
    }
    // 있다고 알려졌지만 아직 찍지 않은 곳. 누르면 바로 촬영한다.
    val unmapped = if (here == null || inside == null || listing || deleting) emptyList() else campuses.roomsWithoutMap(here, inside, rooms)

    Column(modifier.fillMaxSize().imePadding()) {
        TopBar("강의실 고르기", if (here != null) stepBack else onBack) {
            if (shown.isNotEmpty()) TextButton({ deleting = !deleting }, Modifier.heightIn(min = 48.dp)) {
                Text(if (deleting) "완료" else "지우기", style = MaterialTheme.typography.labelLarge)
            }
        }
        val waiting = monitor?.toCheck.orEmpty().size
        val missed = monitor?.missed.orEmpty().size
        if (waiting > 0) {
            Notice(checkWord(waiting), now = monitor?.connection != Connection.LOST, onMonitor, tag = monitor?.sourceTag())
        } else if (missed > 0) {
            Notice(missedWord(missed), now = false, onMonitor, tag = monitor?.sourceTag())
        }
        if (waiting + missed > 0) Spacer(Modifier.height(12.dp))

        Column(Modifier.padding(horizontal = EdgePadding), Arrangement.spacedBy(10.dp)) {
            val pick = { name: String -> if (here == null) pickSchool(name) else pickBuilding(name) }
            if (here != null) Chosen("학교", here, "바꾸기") { pickSchool(null) }
            if (searching) {
                Search(if (here == null) "학교" else "건물", query, { query = it }) { found.singleOrNull()?.let(pick) }
            } else {
                Chosen("건물", inside ?: "건물을 고르세요", if (inside == null) "고르기" else "바꾸기") { listing = true }
            }
        }

        LazyColumn(Modifier.weight(1f).padding(top = 8.dp)) {
            if (searching) {
                items(found) { name ->
                    val count = rooms.count { room -> if (here == null) sameName(room.name.school, name) else sameName(room.name.school, here) && sameName(room.name.building, name) }
                    NameRow(name, if (count > 0) "강의실 ${count}곳" else null) { if (here == null) pickSchool(name) else pickBuilding(name) }
                }
                if (names.lacks(query)) item {
                    val name = query.trim()
                    NameRow("$name 추가", if (here == null) "목록에 없는 학교입니다" else "목록에 없는 건물입니다") { if (here == null) pickSchool(name) else pickBuilding(name) }
                }
                if (here != null && names.isEmpty() && query.isBlank()) item { Hint("건물 이름을 적어 추가하세요", Modifier.padding(horizontal = EdgePadding, vertical = 8.dp)) }
            }
            if (shown.isNotEmpty()) item { SectionTitle(if (here == null) "최근에 쓴 강의실" else "강의실", top = if (here == null) 28.dp else 12.dp) }
            if (shown.isNotEmpty() || inside != null && !listing) setup.sharing.listed?.let { item { Hint(it, Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 8.dp)) } }
            items(shown) { saved ->
                val far = if (here == null) saved.name.school else null
                RoomRow(
                    saved,
                    if (here == null) saved.name.short else saved.name.room,
                    listOfNotNull(far, saved.layout.summary(), savedWord(saved.savedAt, now)).joinToString(", "),
                    current = setup.layout != null && saved.name.sameAs(setup.room),
                    deleting,
                    { onChoose(saved.name) },
                    { asked = saved },
                )
            }
            if (here != null && inside != null) {
                if (unmapped.isNotEmpty()) item { SectionTitle("구조도가 없는 강의실", top = if (shown.isEmpty()) 12.dp else 28.dp) }
                items(unmapped) { room -> NameRow(room, null) { onChoose(RoomName(here, inside, room)) } }
                if (!listing && shown.isEmpty() && unmapped.isEmpty()) item {
                    Sentence("아직 저장한 강의실이 없습니다", Modifier.padding(horizontal = EdgePadding, vertical = 12.dp), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        val adding = here != null && inside != null && !listing
        val saving = setup.layout != null && (adding || here == null && query.isBlank())
        if (!deleting && (adding || saving)) Row(Modifier.padding(start = EdgePadding, end = EdgePadding, top = 10.dp, bottom = 12.dp), Arrangement.spacedBy(10.dp)) {
            // 같은 건물에는 배치가 같은 강의실이 많아서, 지금 구조도를 그대로 다른 이름으로도 저장할 수 있게 한다.
            if (saving) SideButton("다른 이름으로 저장", onSaveAs, Modifier.weight(1f))
            if (here != null && inside != null && !listing) MainButton("강의실 추가", { onNew(here, inside) }, Modifier.weight(1f))
        }
    }

    asked?.let { saved ->
        val kept = if (setup.layout != null && saved.name.sameAs(setup.room)) " 지금 화면에 있는 구조도는 남습니다." else ""
        Ask("${saved.name.short} 구조도를 지울까요?", "이 휴대폰에 저장한 구조도(${saved.layout.summary()})가 사라집니다. ${setup.sharing.afterDelete}$kept", { asked = null }) {
            MainButton("구조도 지우기", { onDelete(saved.name); asked = null }, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun RoomRow(saved: SavedRoom, title: String, detail: String, current: Boolean, deleting: Boolean, onClick: () -> Unit, onDelete: () -> Unit) =
    LineRow(if (deleting) Modifier else Modifier.clickable(onClickLabel = "이 교실 열기", onClick = onClick)) {
        LayoutThumb(saved.layout, Modifier.size(60.dp, 46.dp))
        Column(Modifier.weight(1f)) {
            Sentence(title, style = MaterialTheme.typography.titleMedium)
            Hint(detail)
        }
        if (deleting) {
            TextButton(onDelete, Modifier.heightIn(min = 48.dp).semantics { contentDescription = "$title 지우기" }) {
                Text("지우기", style = MaterialTheme.typography.labelLarge)
            }
        } else if (current) {
            Tag("지금 강의실")
        }
    }

/** 이름보다 모양으로 알아보게 하는 작은 구조도. */
@Composable
fun LayoutThumb(layout: ClassroomLayout, modifier: Modifier = Modifier) = Canvas(modifier) {
    val g = MapGeometry(layout, size, size.height * 0.1f, size.width)
    val round = CornerRadius(1.dp.toPx())
    for (desk in layout.desks) if (desk.found) g.desk(desk.row, desk.col).let { drawRoundRect(Low, it.topLeft, it.size, round) }
    drawLine(Dim, g.podium.topLeft, g.podium.topRight, 1.5.dp.toPx())
}

/** 고른 학교나 건물. 누르면 다시 고른다. */
@Composable
private fun Chosen(label: String, value: String, action: String, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(ControlShape).border(1.5.dp, Frame, ControlShape).clickable(role = Role.Button, onClick = onClick).heightIn(min = 58.dp).padding(horizontal = 16.dp, vertical = 8.dp),
    Arrangement.spacedBy(14.dp),
    Alignment.CenterVertically,
) {
    Hint(label)
    Sentence(value, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
    Text(action, style = MaterialTheme.typography.labelLarge)
}

/** 이름을 쳐서 아래의 목록을 좁힌다. */
@Composable
private fun Search(label: String, query: String, onChange: (String) -> Unit, onGo: () -> Unit) = OutlinedTextField(
    query,
    { onChange(it.take(MAX_NAME)) },
    Modifier.fillMaxWidth(),
    label = { Text("$label 이름 검색") },
    trailingIcon = if (query.isEmpty()) null else ({ IconButton({ onChange("") }) { Icon(Icons.Close, "지우고 다시 쓰기") } }),
    singleLine = true,
    shape = ControlShape,
    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
    keyboardActions = KeyboardActions(onSearch = { onGo() }),
)

/** 고를 학교나 건물 한 줄. */
@Composable
private fun NameRow(name: String, detail: String?, onClick: () -> Unit) = LineRow(Modifier.clickable(role = Role.Button, onClick = onClick)) {
    Column(Modifier.weight(1f)) {
        Sentence(name, style = MaterialTheme.typography.titleMedium)
        if (detail != null) Hint(detail)
    }
    Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
}

/** 여러 이름 가운데 하나. 이름이 길면 줄을 바꾼다. */
@Composable
private fun Picks(names: List<String>, selected: String?, onSelect: (String) -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (name in names) Pick(name, selected != null && sameName(name, selected)) { onSelect(name) }
    }

/**
 * 교실 이름을 받는다. [saving]이면 지금 구조도를 저장할 이름이고, 아니면 새로 만들 교실의 이름이다.
 * 학교와 건물은 직전 교실의 것으로 채워 두므로 보통은 강의실만 쓴다.
 */
@Composable
fun RoomNameScreen(
    setup: SetupState,
    saving: Boolean,
    now: Long,
    onDone: (RoomName) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** 목록에서 고른 학교와 건물. 있으면 호실만 묻는다. */
    inside: RoomName? = null,
) {
    val last = inside ?: setup.room ?: setup.rooms.firstOrNull()?.name
    var school by rememberSaveable { mutableStateOf(last?.school.orEmpty()) }
    var building by rememberSaveable { mutableStateOf(last?.building.orEmpty()) }
    var room by rememberSaveable { mutableStateOf("") }
    val name = RoomName(school, building, room)
    val known = if (name.isComplete) setup.rooms.named(name) else null
    val done = { if (name.isComplete) onDone(known?.name ?: name) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val roomOnly = !saving && inside != null

    val schools = setup.rooms.map { it.name.school }.distinctNames()
    fun buildingsOf(school: String) = setup.rooms.filter { sameName(it.name.school, school) }.map { it.name.building }.distinctNames()

    Column(modifier.fillMaxSize().imePadding()) {
        TopBar(if (saving) "강의실 이름 정하기" else "강의실 추가", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = EdgePadding), Arrangement.spacedBy(10.dp)) {
            if (roomOnly) Sentence("$school $building", style = MaterialTheme.typography.titleMedium)
            Hint(if (saving) "다음 시험에서 이 이름으로 불러옵니다. ${setup.sharing.whereSaved}" else "호실을 적으면 책상을 찾는 촬영으로 넘어갑니다")
            if (!roomOnly) {
            NameField("학교", school, { school = it }, if (last == null) Modifier.focusRequester(focus) else Modifier)
            Others(schools, school) {
                school = it
                val inside = buildingsOf(it)
                if (inside.none { b -> sameName(b, building) }) building = inside.singleOrNull().orEmpty()
            }
            NameField("건물", building, { building = it })
            Others(buildingsOf(school), building) { building = it }
            }
            NameField("호실", room, { room = it }, if (last != null) Modifier.focusRequester(focus) else Modifier, onGo = done)
        }
        // 키보드가 올라와도 가려지지 않게 버튼 바로 위에 둔다.
        if (known != null) Known(known, setup.layout.takeIf { saving }, now)
        val word = when {
            known != null && !saving -> "저장된 구조도 불러오기"
            known != null && known.layout != setup.layout -> "바꿔 저장하기"
            saving -> "저장"
            else -> "촬영하기"
        }
        MainButton(word, done, Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 12.dp), name.isComplete)
    }
}

@Composable
private fun NameField(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, onGo: (() -> Unit)? = null) = OutlinedTextField(
    value,
    { onChange(it.take(MAX_NAME)) },
    modifier.fillMaxWidth(),
    label = { Text(label) },
    singleLine = true,
    keyboardOptions = KeyboardOptions(imeAction = if (onGo == null) ImeAction.Next else ImeAction.Done),
    keyboardActions = KeyboardActions(onDone = { onGo?.invoke() }),
)

/** 저장한 적이 있는 다른 이름. 누르면 칸이 채워진다. */
@Composable
private fun Others(names: List<String>, value: String, onSelect: (String) -> Unit) {
    val others = names.filterNot { sameName(it, value) }
    if (others.isNotEmpty()) Picks(others, null, onSelect)
}

/** 입력한 이름으로 이미 저장한 구조도. [replacement]가 있으면 그것으로 바뀌므로 둘을 나란히 보여 준다. */
@Composable
private fun Known(saved: SavedRoom, replacement: ClassroomLayout?, now: Long) =
    Column(Modifier.padding(start = EdgePadding, end = EdgePadding, top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(10.dp)) {
        val changes = replacement?.changesFrom(saved.layout)
        Text(
            if (changes == null) "저장된 구조도가 있습니다" else if (changes.isEmpty()) "이미 같은 구조도로 저장돼 있습니다" else "이 이름으로 저장한 구조도가 바뀝니다",
            style = MaterialTheme.typography.titleMedium,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LayoutThumb(saved.layout, Modifier.size(96.dp, 72.dp))
            if (changes.isNullOrEmpty()) {
                Hint("${saved.layout.summary()}, ${savedWord(saved.savedAt, now)}", Modifier.weight(1f))
            } else {
                Icon(Icons.Next, "바뀐 뒤", Modifier.size(20.dp), tint = Dim)
                LayoutThumb(replacement, Modifier.size(96.dp, 72.dp))
                Hint(changes.joinToString("\n"), Modifier.weight(1f), Bright)
            }
        }
    }
