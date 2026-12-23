package com.nyangi.proctor.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.RoomCheck
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.core.TrackingState
import com.nyangi.proctor.core.seats
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.ModelStatus
import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.SessionMode
import com.nyangi.proctor.data.SessionStatus
import com.nyangi.proctor.place.UNKNOWN_PLACE
import com.nyangi.proctor.place.searchBand
import com.nyangi.proctor.route.MeasurePlan
import com.nyangi.proctor.route.planMeasurement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
fun MonitorScreen(
    layout: ClassroomLayout?,
    room: RoomName?,
    monitor: MonitorState,
    onEvent: (String) -> Unit,
    onReview: (String, ReviewAction) -> Unit,
    onConnection: () -> Unit,
    onRoom: () -> Unit,
    onRecords: () -> Unit,
    /** 잴 장치가 없으면 null이고, 점검으로 가는 길도 없다. */
    check: RoomCheck?,
    onCheck: () -> Unit,
    /** 재던 것이 있으면 남아 있다. */
    survey: SurveyState?,
    /** 지점을 넘기면 처음부터 재고, null이면 재던 것을 이어서 연다. */
    onSurvey: (List<GridPoint>?) -> Unit,
    /** 이 경고의 신호를 찾으러 간다. */
    onSearch: (RfEvent) -> Unit,
    /** 마지막으로 번쩍인 이벤트. 다른 화면에 다녀와도 같은 이벤트로 다시 번쩍이지 않게 밖에서 기억한다. */
    flashed: MutableState<String?>,
    modifier: Modifier = Modifier,
) {
    val events = monitor.snapshot.activeEvents.byUrgency()
    val lead = events.firstOrNull()?.takeIf { it.reviewStatus == ReviewStatus.UNREVIEWED }
    val live = monitor.connection != Connection.LOST
    var measuring by rememberSaveable { mutableStateOf(false) }
    // 재서 찾는 기기는 지금 뜬 이벤트와 다른 신호일 수 있어서, 이벤트의 자리 대신 교실 전체를 기준으로 고른다.
    // 큰 교실은 고르는 데 오래 걸려서 화면이 멈칫하지 않게 따로 계산하고, 구조도가 바뀌면 이전 경로부터 지운다.
    val choice by produceState<Choice?>(null, layout, measuring) {
        value = null
        if (measuring && layout != null) value = withContext(Dispatchers.Default) { Choice(layout.planMeasurement(atLeast = SurveyState.PLANNED_STOPS)) }
    }
    val measure = choice?.plan
    val alerted = lead?.eventId.takeIf { live }
    val pulse = rememberAlertPulse(alerted, flashed)
    BoxWithConstraints(modifier.fillMaxSize()) {
        val short = maxHeight < 700.dp
        val unknown = lead != null && lead.isPlaceUnknown(monitor.places[lead.eventId])
        // 자리를 모르는 신호뿐이면 구조도에 표시할 것이 없어 센서 막대가 그 자리를 쓴다.
        val placeless = unknown && monitor.spots().none { it.place.seatIds.isNotEmpty() }
        val group = lead?.let { monitor.together(it) }.orEmpty()
        val missed = monitor.missed
        // 하나면 바로 그 이벤트를, 여럿이면 놓친 것부터 늘어놓은 기록을 연다.
        val openMissed = { missed.singleOrNull()?.let { onEvent(it.eventId) } ?: onRecords() }
        val others = events - setOfNotNull(lead)
        // 구조도는 늘 같은 자리에 같은 크기로 둔다. 경고가 뜨는 순간 B3이 옮겨 가면 익힌 자리가 소용없다.
        // 자리를 모르는 신호는 센서 막대가 먼저이므로 구조도가 남는 자리를 쓴다.
        val fixed = layout != null && (!unknown || measuring)
        val scale = LocalDensity.current.fontScale
        val lines = linesUnder(maxWidth)
        // 다른 이벤트의 한 줄 반. 더 있다는 것이 보여야 한다. 끊긴 뒤에는 새로 늘지 않으므로 있는 만큼만 비운다.
        val below = if (!live && others.isEmpty()) 48.dp * scale else if (short) 56.dp else if (scale > 1.15f) 84.dp * scale else 120.dp * scale
        // 확인할 이벤트가 있을 때 나오는 것들. 없을 때도 이만큼은 비워 두어야 높이가 같다.
        val around = 52.dp + topHeight(maxWidth, lines) + 13.dp + (if (short) 0.dp else 28.dp * scale) + 48.dp + 82.dp + below +
            if (live && monitor.error == null) 0.dp else 82.dp * scale
        val mapSize = if (!fixed) Modifier else Modifier.height(layout.mapHeight(maxWidth - 24.dp, maxHeight - around))
        Column {
            Header(monitor, onConnection)
            ConnectionBand(monitor)
            Flash(pulse::value) {
                if (lead != null) LeadReadout(lead, monitor, group.size, lines) { onEvent(lead.eventId) } else RestReadout(events, monitor, lines)
            }
            HorizontalDivider(Modifier.padding(horizontal = EdgePadding), color = Rule)
            // 자리를 모를 때가 직접 재러 갈 때다. 경로를 보는 동안에는 막대 대신 구조도를 보여 준다.
            if (unknown && !measuring) {
                val lanes = if (placeless && lead.sensorIds.size > 1) Modifier.weight(1f) else Modifier.height((lead.sensorIds.size * 76).coerceIn(110, 228).dp)
                SensorLanes(lead, monitor, lanes.padding(top = 14.dp))
            }
            when {
                layout == null -> NoLayout(onRoom, Modifier.weight(1f))
                !placeless || lead.sensorIds.size == 1 || measuring -> {
                    // 위의 시험실 이름은 서버가 보낸 것이고, 이것은 이 휴대폰에 저장한 구조도의 이름이다.
                    // 짧은 화면에서는 구조도가 먼저다.
                    if (!short) Hint("${room?.short ?: "이름 없는"} 구조도, ${layout.seats().size}석", Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp))
                    SeatMap(
                        layout,
                        monitor.spots(),
                        (if (fixed) Modifier else Modifier.weight(1f)).fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp).then(mapSize),
                        live = live && monitor.lastReceivedAt != null && !placeless,
                        zoomable = true,
                        walk = measure?.let { Walk(it.stops, it.route) },
                        pulse = pulse::value,
                        alerted = alerted,
                        onSpot = onEvent,
                    )
                }
            }
            val canWalk = layout != null && layout.desks.any { it.found }
            // 보드로 들을 수 없는 신호를 재러 가게 하지 않는다.
            val worthWalking = canWalk && (survey != null || !unknown || lead.searchBand.canHear)
            // 재러 가기로 했으면 그 일만 남긴다. 숨기면 확인함이 다시 나온다.
            if (measuring) {
                MeasureText(choice, Modifier.padding(horizontal = EdgePadding))
                Row(Modifier.padding(horizontal = EdgePadding, vertical = 12.dp), Arrangement.spacedBy(10.dp)) {
                    MainButton("재기 시작", { measure?.let { measuring = false; onSurvey(it.stops) } }, Modifier.weight(2f).heightIn(min = 58.dp), measure != null)
                    SideButton("숨기기", { measuring = false }, Modifier.weight(1f).heightIn(min = 58.dp))
                }
            } else Row(
                Modifier.padding(start = EdgePadding, end = if (worthWalking) 8.dp else EdgePadding),
                Arrangement.spacedBy(8.dp),
                Alignment.CenterVertically,
            ) {
                // 센서 막대가 이미 위에 있거나 받은 것이 없으면 비운다.
                if (unknown || monitor.lastReceivedAt == null) {
                    Spacer(Modifier.weight(1f))
                } else {
                    RecentBars(lead, monitor, Modifier.weight(1f).height(if (short) 28.dp else 40.dp))
                }
                if (worthWalking) TextButton({ if (survey != null) onSurvey(null) else measuring = true }, Modifier.heightIn(min = 48.dp)) {
                    Text(if (survey != null) "재기 ${survey.measured.size}/${survey.stops.size}" else "측정 경로", style = MaterialTheme.typography.labelLarge)
                }
            }

            // 걸으면서 잘못 누를 수 있으므로 방금 한 표시는 이 화면에서 바로 되돌린다.
            var marked by remember { mutableStateOf(emptyList<String>()) }
            LaunchedEffect(marked) { if (marked.isNotEmpty()) { delay(UNDO_MS); marked = emptyList() } }
            // 닫히는 동안에도 개수가 0으로 바뀌어 보이지 않게 한다.
            var count by remember { mutableStateOf(0) }
            if (marked.isNotEmpty()) count = marked.size
            AnimatedVisibility(
                marked.isNotEmpty(),
                enter = expandVertically(tween(QUICK_MS), Alignment.Top) + fadeIn(tween(QUICK_MS)),
                exit = shrinkVertically(tween(QUICK_MS), Alignment.Top) + fadeOut(tween(QUICK_MS / 2)),
            ) {
                Undo(count) {
                    marked.forEach { onReview(it, ReviewAction.RESET) }
                    marked = emptyList()
                }
            }
            // 자리를 모르는 경고는 찾으러 가는 것이 먼저다. 확인함은 다녀온 뒤에 누른다.
            if (unknown && !measuring) SearchEntry(lead, survey, canWalk, { onSearch(lead) }, Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp))
            if (lead != null && !measuring) {
                Row(Modifier.padding(horizontal = EdgePadding, vertical = 12.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    MainButton(
                        if (group.size > 1) "${group.size}건 확인함" else "확인함",
                        {
                            val ids = group.map { it.eventId }
                            ids.forEach { onReview(it, ReviewAction.ACKNOWLEDGE) }
                            marked = ids
                        },
                        Modifier.weight(2f).heightIn(min = 58.dp),
                        now = live,
                    )
                    SideButton("자세히", { onEvent(lead.eventId) }, Modifier.weight(1f).heightIn(min = 58.dp))
                }
            }
            // 구조도 아래에서만 늘고 준다.
            if (others.isNotEmpty()) EventRows(others, monitor, if (fixed) Modifier.weight(1f) else Modifier.heightIn(max = if (short) 92.dp else 168.dp), onEvent)
            else if (fixed) Spacer(Modifier.weight(1f))
            // 지금 확인할 이벤트가 있으면 그 일만 남긴다.
            if (check != null && lead == null && !measuring) CheckEntry(check, monitor, onCheck)
            if (monitor.lastReceivedAt == null) SideButton("연결 설정", onConnection, Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 12.dp))
            // 진행 중인 다른 이벤트가 있거나 짧은 화면에 확인할 것이 있으면 빼고, 기록 탭에 붙은 수로 알린다.
            if (missed.isNotEmpty() && !measuring && others.isEmpty() && !(short && lead != null)) Notice(missedWord(missed.size), now = false, openMissed)
        }
    }
}

private const val UNDO_MS = 6_000L

@Composable
private fun NoLayout(onRoom: () -> Unit, modifier: Modifier) =
    Column(modifier.padding(EdgePadding), Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
        Text("책상 구조도가 없습니다", style = MaterialTheme.typography.titleLarge)
        Hint("구조도를 만들면 어느 자리를 볼지 여기에 표시합니다. 없어도 이벤트는 볼 수 있습니다.")
        SideButton("구조도 만들기", onRoom)
    }

/** 소리와 진동이 없으므로, 새 이벤트가 맨 위로 오면 이 구역이 빨강으로 한 번 물들었다가 사라진다. */
@Composable
private fun Flash(glow: () -> Float, content: @Composable () -> Unit) =
    Box(Modifier.fillMaxWidth().drawBehind { glow().let { if (it > 0f) drawRect(Alarm, alpha = it) } }) { content() }

/** 지금 확인할 이벤트. 어디를, 얼마나. */
@Composable
private fun LeadReadout(event: RfEvent, monitor: MonitorState, together: Int, lines: Int, onOpen: () -> Unit) {
    val place = monitor.places[event.eventId]
    val live = monitor.connection != Connection.LOST
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = "자세히 보기", onClick = onOpen).padding(top = 6.dp, bottom = 12.dp)) {
        ReadoutRow(event.readout(place), event.headline(place), event.durationSeconds.toLong(), now = live)
        val source = if (together > 1) "같은 곳에서 신호 ${together}건" else event.signalWord()
        // 지금 위치면 큰 글자와 구조도가 이미 말한다. 모르거나 지난 것일 때만 쓴다.
        val where = positionLine(event, place, monitor).takeIf { place == null || event.isPlaceUnknown(place) || !monitor.isCurrent(place) }
        StateLine(event.state, listOfNotNull(event.state.word, source, where).joinToString(", "), lines)
    }
}

@Composable
private fun StateLine(state: RfState?, text: String, lines: Int) =
    Row(Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp).heightIn(min = linesHeight(lines)), Arrangement.spacedBy(10.dp)) {
        if (state != null) Level(state, Modifier.padding(top = 2.dp))
        Hint(text)
    }

/** 지금 확인할 것이 없을 때. */
@Composable
private fun RestReadout(events: List<RfEvent>, monitor: MonitorState, lines: Int) {
    val received = monitor.lastReceivedAt
    val (readout, detail) = when {
        // 왜 받지 못했는지는 위의 띠가 말한다.
        received == null -> Readout("대기 중") to ""
        events.isNotEmpty() -> Readout("${events.size}건", "진행 중", "모두 확인함") to "신호가 사라지면 기록으로 옮깁니다"
        monitor.connection == Connection.LOST -> Readout("끊김") to "끊길 때 진행 중이던 이벤트는 없었습니다"
        // 감지하고 있지 않을 때 "평소"라고 하면 이상이 없는 것으로 읽힌다.
        monitor.snapshot.session.status == SessionStatus.PREPARING -> Readout("시작 전") to "시험이 시작되면 신호를 살핍니다"
        monitor.snapshot.session.status == SessionStatus.FINISHED -> Readout("종료") to "시험이 끝나 신호를 살피지 않습니다"
        monitor.snapshot.model.status == ModelStatus.WARMING -> Readout("준비 중") to "모델이 준비되면 신호를 살핍니다"
        monitor.snapshot.model.status != ModelStatus.READY -> Readout("멈춤") to "모델이 꺼졌습니다. 서버를 확인해 주세요"
        monitor.snapshot.session.mode == SessionMode.BASELINE -> Readout("재는 중") to "시험이 시작되면 견줄 평소 신호를 재고 있습니다"
        // 놓친 신호가 있을 수 있어 "없다"고 하지 않는다.
        else -> Readout("평소") to (if (monitor.missed.isEmpty()) "" else "지금은 ") + "평소와 다른 신호를 찾지 못했습니다"
    }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 12.dp)) {
        ReadoutRow(readout, listOf(readout.big, readout.side, readout.request).filter(String::isNotEmpty).joinToString(" "), seconds = null, now = false)
        StateLine(null, detail, lines)
    }
}

/** 잴 곳을 고른 결과. 구조도에 걸을 길이 모자라면 [plan]이 없다. */
private class Choice(val plan: MeasurePlan?)

/** 걸어 다니며 어디서 몇 초씩 잴지. 자세한 자리는 구조도의 번호로 보여 준다. */
@Composable
private fun MeasureText(choice: Choice?, modifier: Modifier) = Column(modifier) {
    val plan = choice?.plan
    if (plan == null) {
        Hint(if (choice == null) "잴 곳을 고르는 중입니다" else "이 구조도에서는 잴 곳을 고를 수 없습니다. 통로를 확인해 주세요")
        return@Column
    }
    Text("번호 순서로 ${plan.stops.size}곳, 한 곳에 ${SurveyState.SECONDS}초", style = MaterialTheme.typography.titleMedium)
    // 경로 계산이 어림한 멈추는 시간 대신 실제로 재는 시간을 쓴다.
    val seconds = plan.totalSeconds + plan.stops.size * (SurveyState.SECONDS - plan.dwellSeconds)
    Hint("모두 ${lengthOf(seconds.toLong())} 넘게 걸립니다. 교실 전체 기준")
}

/** 최근 1분의 막대 한 줄. 이벤트가 있으면 그것을 잡은 센서들의, 없으면 모든 센서의 가장 높은 값이다. */
@Composable
private fun RecentBars(lead: RfEvent?, monitor: MonitorState, modifier: Modifier) {
    val points = if (lead == null) monitor.snapshot.scoreHistory else lead.sensorIds.flatMap { monitor.points(it, lead.bandName) }
    if (!hasRecent(points, monitor.barsEnd)) return Hint("최근 1분 기록이 없습니다", modifier)
    val color = if (lead != null && monitor.connection != Connection.LOST) Hot else Dim
    ScoreBars(points.merged(), monitor.barsEnd, modifier, color, lead?.heldFrom ?: RfState.OBSERVE)
}

@Composable
private fun Undo(count: Int, onUndo: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp).background(Cell).padding(start = EdgePadding, end = 8.dp).heightIn(min = 52.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(if (count > 1) "${count}건을 확인함으로 표시했습니다" else "확인함으로 표시했습니다", Modifier.weight(1f))
        TextButton(onUndo, Modifier.heightIn(min = 48.dp)) { Text("되돌리기", style = MaterialTheme.typography.labelLarge) }
    }
}

/** 시험실 이름과 서버, 센서, 모델의 상태. 좁거나 글자가 크면 두 줄이 된다. */
@Composable
private fun Header(monitor: MonitorState, onConnection: () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().clickable(onClickLabel = "연결 설정", onClick = onConnection).heightIn(min = 52.dp).padding(start = EdgePadding, end = 12.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.padding(end = 10.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
            Text(
                monitor.snapshot.session.displayName.ifBlank { "감독" },
                Modifier.widthIn(max = 190.dp).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            monitor.sourceTag()?.let { Tag(it) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(monitor.statusText(), Modifier.weight(1f, fill = false), color = Dim, style = MaterialTheme.typography.bodyMedium)
            Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
        }
    }
}

/** 정상이면 한마디만 하고, 아니면 문제인 것만 밝고 굵게 쓴다. */
private fun MonitorState.statusText() = buildAnnotatedString {
    val (server, serverOk) = serverWord()
    val model = snapshot.model.status
    val sum = snapshot.summary
    val parts = buildList {
        if (!serverOk || beforeExam) add(server to serverOk)
        // 아직 받은 것이 없으면 모델과 센서는 꺼진 것이 아니라 모르는 것이다.
        if (lastReceivedAt != null) {
            if (sum.totalSensorCount == 0) add("센서 없음" to false)
            else if (sum.onlineSensorCount != sum.totalSensorCount) add("센서 ${sum.onlineSensorCount}/${sum.totalSensorCount}" to false)
            if (model != ModelStatus.READY) add(model.word to false)
        }
        if (isEmpty()) add("모두 연결됨" to true)
    }
    parts.forEachIndexed { i, (word, ok) ->
        if (i > 0) append(", ")
        if (ok) append(word) else withStyle(SpanStyle(Bright, fontWeight = FontWeight.Bold)) { append(word) }
    }
}

@Composable
fun ConnectionBand(monitor: MonitorState) {
    val received = monitor.lastReceivedAt?.let { "마지막 수신 ${clockTime(it)} (${ago(monitor.now, it)})" }
    when (monitor.connection) {
        Connection.LOST -> if (received == null) {
            // 오류 문구의 첫 문장은 제목과 같은 말이다.
            Band("서버에 연결하지 못했습니다", monitor.error?.removePrefix("서버에 연결할 수 없습니다. "))
        } else {
            Band("서버와 끊겼습니다. 지금 상태가 아닙니다", listOfNotNull(received, monitor.error).joinToString("\n"))
        }
        Connection.CONNECTING -> Band("서버에 연결하는 중입니다", received)
        Connection.LIVE -> monitor.error?.let { Band(it, null) }
    }
}

/** 위치를 얼마나 믿을 수 있는지 한 줄로. 추적과 품질은 자세한 화면의 표에만 쓴다. */
fun positionLine(event: RfEvent, place: Place?, monitor: MonitorState): String {
    if (place?.pinned == true) {
        val at = place.measuredAt ?: return "직접 잰 자리"
        return if (event.status == EventStatus.ACTIVE) "${ago(monitor.now, at)}에 직접 잰 자리" else "${clockTime(at)}에 직접 잰 자리"
    }
    if (place == null || (place.seatIds.isEmpty() && place.center == null && place.measuredAt == null)) return when {
        event.status == EventStatus.RESOLVED -> "자리는 모릅니다"
        place?.tracking == TrackingState.INITIALIZING -> "자리를 찾는 중입니다"
        else -> "자리는 아직 모릅니다"
    }
    val time = monitor.placeTime(place)
    if (!monitor.isCurrent(place)) {
        return time?.let { "${clockTime(it)}에 확인한 위치" } ?: "지난 위치"
    }
    return if (place.center == null) "칠한 좌석 가운데 하나일 수 있습니다" else "추정 위치입니다"
}

@Composable
private fun EventRows(events: List<RfEvent>, monitor: MonitorState, modifier: Modifier, onEvent: (String) -> Unit) {
    LazyColumn(modifier.fillMaxWidth()) {
        items(events, key = { it.eventId }) { e -> EventRow(e, monitor.places[e.eventId], { onEvent(e.eventId) }) }
    }
}

/** 이벤트 한 줄. 왼쪽 막대는 서버가 준 단계, 오른쪽 글자는 감독관이 한 표시다. */
@Composable
fun EventRow(event: RfEvent, place: Place?, onClick: () -> Unit, detail: String? = null) {
    LineRow(Modifier.clickable(onClickLabel = "자세히 보기", onClick = onClick)) {
        Level(event.state)
        Column(Modifier.weight(1f)) {
            Text(event.title(place), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val last = if (event.isPlaceUnknown(place)) UNKNOWN_PLACE else bandWord(event.bandName) + if (place?.pinned == true) ", 직접 잰 자리" else ""
            Hint("${event.state.word}, ${detail ?: "${lengthOf(event.durationSeconds.toLong())}째"}, $last")
        }
        ReviewWord(event.reviewStatus)
    }
}

@Composable
fun ReviewWord(status: ReviewStatus) = Row(verticalAlignment = Alignment.CenterVertically) {
    if (status != ReviewStatus.UNREVIEWED) Icon(Icons.Done, null, Modifier.size(18.dp))
    Text(
        status.word,
        Modifier.padding(start = 4.dp),
        color = if (status == ReviewStatus.UNREVIEWED) Dim else Bright,
        style = MaterialTheme.typography.labelMedium,
    )
}
