package com.nyangi.proctor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.Evidence
import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent

@Composable
fun EventScreen(
    layout: ClassroomLayout?,
    monitor: MonitorState,
    event: RfEvent,
    onReview: (ReviewAction) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val place = monitor.places[event.eventId]
    val active = event.status == EventStatus.ACTIVE
    Column(modifier.fillMaxSize()) {
        TopBar(if (active) "진행 중인 이벤트" else "끝난 이벤트", onBack) { monitor.sourceTag()?.let { Tag(it) } }
        ConnectionBand(monitor)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Row(
                Modifier.padding(horizontal = EdgePadding, vertical = 8.dp),
                Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), Arrangement.spacedBy(6.dp)) {
                    Sentence(event.headline(place), style = MaterialTheme.typography.headlineMedium)
                    StateLabel(event.state)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(lengthOf(event.durationSeconds.toLong()), style = MaterialTheme.typography.displaySmall, maxLines = 1)
                    Hint(clockTime(event.startedAt) + (event.endedAt?.let { " ~ ${clockTime(it)}" } ?: "부터"))
                }
            }
            Sentence(event.story(), Modifier.padding(horizontal = EdgePadding, vertical = 8.dp))

            if (layout != null && place != null && (place.seatIds.isNotEmpty() || place.center != null)) {
                SeatMap(
                    layout,
                    monitor.spots(listOf(event)),
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth().height(if (layout.rows > 4) 390.dp else 260.dp),
                    live = monitor.connection != Connection.LOST,
                )
            }
            Hint(positionLine(event, place, monitor), Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp))
            if (layout != null && place?.center != null) {
                Hint(
                    if (monitor.isCurrent(place)) "고양이는 추정 위치, 빨간 선은 95% 범위, 점은 지나온 길입니다" else "속이 빈 고양이는 마지막 추정 위치, 점선은 그때의 95% 범위입니다",
                    Modifier.padding(horizontal = EdgePadding),
                )
            }

            SectionTitle("감지한 센서")
            event.sensorIds.forEachIndexed { i, id -> Catcher(i, id, event, monitor, active) }

            // 견줄 평소 값이 없는 근거는 표에 넣지 않고 아래에 값만 적는다.
            val (compared, single) = event.evidence.partition { it.baseline != null }
            if (compared.isNotEmpty()) EvidenceTable(event, compared, monitor, if (active) "지금" else "당시")

            SectionTitle("신호")
            val facts = listOf("대역" to bandWord(event.bandName), "이상 점수 (0~1)" to scoreWord(event.anomalyScore)) +
                single.map { e -> e.split(event.sensorIds).let { (id, label) -> listOfNotNull(id?.let(monitor::sensorName), label).joinToString(" ") } to e.word(e.current) } +
                if (place != null && !event.isPlaceUnknown(place)) {
                    listOf("위치 추적" to (place.tracking?.word ?: NO_VALUE), "위치 품질 (0~1)" to scoreWord(place.quality?.toDouble()))
                } else {
                    emptyList()
                }
            facts.forEachIndexed { i, (name, value) -> FactRow(i, name, value) }
            Hint("이상 점수는 평소와 얼마나 다른지를 나타냅니다. 부정행위일 확률이 아닙니다.", Modifier.padding(horizontal = EdgePadding, vertical = 12.dp))
        }
        ReviewBar(event.reviewStatus, onReview)
    }
}

/** 이벤트를 잡은 센서 하나. 진행 중이면 최근 1분과 얼마나 오래 잡고 있는지를 함께 보여 준다. */
@Composable
private fun Catcher(index: Int, id: String, event: RfEvent, monitor: MonitorState, active: Boolean) {
    val points = monitor.points(id, event.bandName)
    Column(
        Modifier.fillMaxWidth().background(if (index % 2 == 0) Tint else Paper).padding(horizontal = EdgePadding, vertical = 12.dp),
        Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(monitor.sensorName(id), style = MaterialTheme.typography.titleMedium)
                monitor.snapshot.sensors.firstOrNull { it.sensorId == id }?.location?.let { Hint(it) }
            }
            if (active) Text(heldWord(points, event.heldFrom), style = MaterialTheme.typography.titleLarge)
        }
        if (active && hasRecent(points, monitor.barsEnd)) ScoreBars(points, monitor.barsEnd, Modifier.fillMaxWidth().height(32.dp), from = event.heldFrom)
    }
}

@Composable
private fun EvidenceTable(event: RfEvent, evidence: List<Evidence>, monitor: MonitorState, current: String) {
    SectionTitle("평소와 비교")
    Row(Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 4.dp)) {
        Spacer(Modifier.weight(1.5f))
        for (name in listOf(current, "평소")) Text(name, Modifier.weight(1f), color = Print, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End)
    }
    evidence.forEachIndexed { i, e ->
        val (id, label) = e.split(event.sensorIds)
        StripeRow(i) {
            Column(Modifier.weight(1.5f)) {
                Sentence(label)
                if (id != null) Hint(monitor.sensorName(id))
            }
            Text(e.word(e.current), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.End)
            Text(e.word(e.baseline), Modifier.weight(1f), color = Print, textAlign = TextAlign.End)
        }
    }
}

/** 답안지에 마킹하듯 타원을 칠해 고른다. */
@Composable
private fun ReviewBar(status: ReviewStatus, onReview: (ReviewAction) -> Unit) {
    Column(Modifier.fillMaxWidth().background(Paper).padding(horizontal = EdgePadding, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(
                if (status == ReviewStatus.UNREVIEWED) "가서 본 뒤 표시해 주세요" else "감독관 표시",
                style = MaterialTheme.typography.titleMedium,
            )
            if (status != ReviewStatus.UNREVIEWED) TextButton({ onReview(ReviewAction.RESET) }, Modifier.heightIn(min = 48.dp)) {
                Text("되돌리기", style = MaterialTheme.typography.labelLarge)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Bubble("확인함", status == ReviewStatus.ACKNOWLEDGED, Modifier.weight(1f)) { onReview(ReviewAction.ACKNOWLEDGE) }
            Bubble("조치 불필요", status == ReviewStatus.DISMISSED, Modifier.weight(1f)) { onReview(ReviewAction.DISMISS) }
        }
    }
}

@Composable
private fun Bubble(name: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier.clip(shape)
            .border(if (on) 2.5.dp else 1.5.dp, Ink, shape)
            .selectable(on, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 12.dp),
        Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        Alignment.CenterVertically,
    ) {
        Mark(if (on) 1f else 0f)
        Text(name, style = MaterialTheme.typography.labelLarge)
    }
}
