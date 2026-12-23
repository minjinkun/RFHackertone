package com.nyangi.proctor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.TrackingState
import com.nyangi.proctor.core.seats
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.ModelStatus
import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.SessionMode
import com.nyangi.proctor.place.UNKNOWN_PLACE

@Composable
fun MonitorScreen(
    layout: ClassroomLayout?,
    monitor: MonitorState,
    onEvent: (String) -> Unit,
    onReview: (String, ReviewAction) -> Unit,
    onConnection: () -> Unit,
    onRoom: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val events = monitor.snapshot.activeEvents.byUrgency()
    val lead = events.firstOrNull()?.takeIf { it.reviewStatus == ReviewStatus.UNREVIEWED }
    Column(modifier.fillMaxSize()) {
        Header(layout, monitor, onConnection)
        ConnectionBand(monitor)
        if (layout == null) {
            Column(Modifier.weight(1f).padding(EdgePadding), Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                Text("책상 구조도가 없습니다", style = MaterialTheme.typography.titleLarge)
                Hint("구조도를 만들면 어느 자리를 볼지 여기에 표시합니다. 없어도 아래에서 이벤트는 볼 수 있습니다.")
                SideButton("구조도 만들기", onRoom)
            }
        } else {
            SeatMap(
                layout,
                monitor.spots(),
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                // 자리를 모르는 신호뿐이면 좌석이 평소처럼 보이지 않게 색을 뺀다.
                live = monitor.connection != Connection.LOST &&
                    (lead == null || monitor.places.values.any { it.seatIds.isNotEmpty() } || !lead.isPlaceUnknown(monitor.places[lead.eventId])),
                zoomable = true,
                onSpot = onEvent,
            )
        }
        if (lead != null) {
            val group = monitor.together(lead)
            LeadEvent(lead, monitor, group.size, { onEvent(lead.eventId) }) {
                group.forEach { onReview(it.eventId, ReviewAction.ACKNOWLEDGE) }
            }
        }
        if (events.isEmpty()) Quiet(monitor, onConnection) else EventRows(events - setOfNotNull(lead), monitor, onEvent)
    }
}

@Composable
private fun Header(layout: ClassroomLayout?, monitor: MonitorState, onConnection: () -> Unit) {
    Column(Modifier.padding(top = 10.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = EdgePadding),
            Arrangement.spacedBy(10.dp),
            Alignment.CenterVertically,
        ) {
            Text(
                monitor.snapshot.session.displayName.ifBlank { "감독" },
                Modifier.weight(1f, fill = false).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            monitor.sourceTag()?.let { Tag(it) }
            if (layout != null) Hint("${layout.seats().size}석")
        }
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = "연결 설정", onClick = onConnection).heightIn(min = 48.dp).padding(start = EdgePadding, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val (server, serverOk) = monitor.serverWord()
            val model = monitor.snapshot.model.status
            val sum = monitor.snapshot.summary
            // 아직 받은 것이 없으면 모델과 센서는 꺼진 것이 아니라 모르는 것이다.
            val parts = if (monitor.lastReceivedAt == null) listOf(server to serverOk) else listOf(
                server to serverOk,
                model.word to (model == ModelStatus.READY),
                "센서 ${sum.onlineSensorCount}/${sum.totalSensorCount}" to (sum.onlineSensorCount == sum.totalSensorCount),
            )
            Text(
                buildAnnotatedString {
                    parts.forEachIndexed { i, (word, ok) ->
                        if (i > 0) append(" · ")
                        if (ok) append(word) else withStyle(SpanStyle(Ink, fontWeight = FontWeight.Bold)) { append(word) }
                    }
                },
                Modifier.weight(1f),
                color = Print,
                style = MaterialTheme.typography.bodyMedium,
            )
            Icon(Icons.Next, null, Modifier.size(20.dp), tint = Print)
        }
    }
}

@Composable
fun ConnectionBand(monitor: MonitorState) {
    val received = monitor.lastReceivedAt?.let { "마지막 수신 ${clockTime(it)} (${ago(monitor.now, it)})" }
    when (monitor.connection) {
        Connection.LOST -> if (received == null) {
            Band("서버에 연결하지 못했습니다", monitor.error)
        } else {
            Band("서버와 끊겼습니다. 지금 상태가 아닙니다", listOfNotNull(received, monitor.error).joinToString("\n"))
        }
        Connection.CONNECTING -> Band("서버에 연결하는 중입니다", received ?: "아직 받은 데이터가 없습니다")
        Connection.LIVE -> monitor.error?.let { Band(it, null) }
    }
}

@Composable
private fun LeadEvent(event: RfEvent, monitor: MonitorState, together: Int, onOpen: () -> Unit, onSeen: () -> Unit) {
    val place = monitor.places[event.eventId]
    val live = monitor.connection != Connection.LOST
    val alarm = live && event.state == RfState.ALERT
    val fill = when {
        alarm -> Red
        live && event.state == RfState.WATCH -> Tint
        else -> Paper
    }
    val text = if (alarm) Paper else Ink
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val edge = if (live && event.state == RfState.WATCH) Red else Ink
    Column(
        Modifier.fillMaxWidth()
            .then(if (alarm) Modifier else Modifier.border(2.dp, edge, shape))
            .clip(shape)
            .background(fill)
            .clickable(onClickLabel = "자세히 보기", onClick = onOpen)
            .padding(start = EdgePadding, end = EdgePadding, top = 18.dp, bottom = 16.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Sentence(
                    event.headline(place),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    text,
                    MaterialTheme.typography.headlineMedium,
                )
                Hint(positionLine(event, place, monitor), Modifier.padding(top = 4.dp), text)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(lengthOf(event.durationSeconds.toLong()), color = text, style = MaterialTheme.typography.displaySmall, maxLines = 1)
                Hint(if (live) "계속되는 중" else "끊기기 전까지", color = text)
            }
        }
        val unknown = event.isPlaceUnknown(place)
        if (unknown) SensorHolds(event, monitor, text, if (alarm) Paper.copy(alpha = 0.5f) else Line)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StateLabel(event.state, text)
            val source = when {
                together > 1 -> "같은 곳에서 신호 ${together}건"
                unknown -> bandWord(event.bandName)
                else -> "${bandWord(event.bandName)}, 센서 ${event.sensorIds.size}개"
            }
            Hint(source, Modifier.weight(1f), text)
            SideButton(if (together > 1) "${together}건 확인함" else "확인함", onSeen, color = text)
        }
    }
}

/** 위치를 얼마나 믿을 수 있는지 한 줄로. */
fun positionLine(event: RfEvent, place: Place?, monitor: MonitorState): String {
    if (place == null || (place.seatIds.isEmpty() && place.center == null && place.measuredAt == null)) return when {
        event.status == EventStatus.RESOLVED -> "어느 자리였는지는 모릅니다"
        place?.tracking == TrackingState.INITIALIZING -> "어느 자리인지 찾는 중입니다"
        else -> "어느 자리인지는 아직 모릅니다"
    }
    val time = monitor.placeTime(place)
    if (!monitor.isCurrent(place)) {
        return "마지막으로 확인한 위치입니다" + time?.let { ", ${clockTime(it)}" }.orEmpty()
    }
    return listOfNotNull(
        place.tracking?.word,
        place.quality?.let { "위치 품질 ${scoreWord(it.toDouble())}" },
    ).ifEmpty { listOf(if (place.center == null) "칠한 좌석 가운데 하나일 수 있습니다" else "추정 위치입니다") }.joinToString(", ")
}

@Composable
private fun EventRows(events: List<RfEvent>, monitor: MonitorState, onEvent: (String) -> Unit) {
    if (events.isEmpty()) return
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 168.dp)) {
        itemsIndexed(events, key = { _, e -> e.eventId }) { i, e -> EventRow(i, e, monitor.places[e.eventId], { onEvent(e.eventId) }) }
    }
}

/** 이벤트 한 줄. 왼쪽 타원은 서버가 준 단계, 오른쪽 글자는 감독관이 한 표시다. */
@Composable
fun EventRow(index: Int, event: RfEvent, place: Place?, onClick: () -> Unit, detail: String? = null) {
    StripeRow(index, Modifier.clickable(onClickLabel = "자세히 보기", onClick = onClick)) {
        Mark(event.state.fill)
        Column(Modifier.weight(1f)) {
            Text(event.title(place), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val last = if (event.isPlaceUnknown(place)) UNKNOWN_PLACE else bandWord(event.bandName)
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
        color = if (status == ReviewStatus.UNREVIEWED) Print else Ink,
        style = MaterialTheme.typography.labelMedium,
    )
}

@Composable
private fun Quiet(monitor: MonitorState, onConnection: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(Tint).padding(horizontal = EdgePadding, vertical = 18.dp)) {
        val (title, detail) = when {
            monitor.lastReceivedAt == null -> "아직 받은 신호가 없습니다" to "서버에 연결되면 여기에 표시합니다"
            monitor.connection == Connection.LOST -> "끊기기 전까지 이벤트가 없었습니다" to "다시 연결되면 이어서 표시합니다"
            monitor.snapshot.session.mode == SessionMode.BASELINE -> "평소 신호를 재고 있습니다" to "시험이 시작되면 이 신호와 비교합니다"
            else -> "평소와 다른 신호가 없습니다" to
                (monitor.lastReceivedAt?.let { "마지막 수신 ${clockTime(it)}" } ?: "아직 받은 데이터가 없습니다")
        }
        Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleLarge)
        Hint(detail)
        if (monitor.lastReceivedAt == null) SideButton("서버 주소와 예시", onConnection, Modifier.fillMaxWidth().padding(top = 12.dp))
    }
}
