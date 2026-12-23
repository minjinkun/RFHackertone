package com.nyangi.proctor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
            Sentence(event.explanation, Modifier.padding(horizontal = EdgePadding, vertical = 8.dp))

            if (layout != null && place != null && (place.seatIds.isNotEmpty() || place.center != null)) {
                SeatMap(
                    layout,
                    monitor.spots(listOf(event)),
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth().height(if (layout.rows > 4) 390.dp else 260.dp),
                    live = monitor.connection != Connection.LOST,
                )
            }
            Hint(positionLine(event, place, monitor), Modifier.padding(horizontal = EdgePadding, vertical = 8.dp))

            if (event.evidence.isNotEmpty()) EvidenceTable(event, if (active) "지금" else "당시")

            SectionTitle("감지한 센서")
            event.sensorIds.forEachIndexed { i, id ->
                val sensor = monitor.snapshot.sensors.firstOrNull { it.sensorId == id }
                FactRow(i, sensor?.displayName ?: id, sensor?.location ?: "위치 $NO_VALUE")
            }
            FactRow(event.sensorIds.size, "대역", bandWord(event.bandName))
            FactRow(event.sensorIds.size + 1, "이상 점수 (0~1)", scoreWord(event.anomalyScore))
            if (place != null) {
                FactRow(event.sensorIds.size + 2, "위치 추적", place.tracking?.word ?: NO_VALUE)
                FactRow(event.sensorIds.size + 3, "위치 품질 (0~1)", scoreWord(place.quality?.toDouble()))
            }
            Hint("이상 점수는 평소와 얼마나 다른지를 나타냅니다. 부정행위일 확률이 아닙니다.", Modifier.padding(horizontal = EdgePadding, vertical = 12.dp))
        }
        ReviewBar(event.reviewStatus, onReview)
    }
}

@Composable
private fun EvidenceTable(event: RfEvent, current: String) {
    SectionTitle("평소와 비교")
    Row(Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 4.dp)) {
        Hint("", Modifier.weight(1.6f))
        for (name in listOf(current, "평소")) Text(name, Modifier.weight(1f), color = Print, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End)
    }
    event.evidence.forEachIndexed { i, e ->
        StripeRow(i) {
            Text(e.label, Modifier.weight(1.6f))
            Text(e.word(e.current), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.End)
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
