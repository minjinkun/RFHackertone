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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.data.CIRCLE_CHANCE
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
    onUnpin: () -> Unit,
    survey: SurveyState?,
    /** 이 경고의 신호를 찾으러 간다. */
    onSearch: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val place = monitor.places[event.eventId]
    val active = event.status == EventStatus.ACTIVE
    var removing by rememberSaveable { mutableStateOf(false) }
    // 짧은 화면에서는 줄 사이를 좁혀 칠한 좌석이 아래로 덜 밀리게 한다.
    val phone = LocalConfiguration.current
    val mapHeight = layout?.mapHeight(phone.screenWidthDp.dp - 24.dp, if (layout.rows <= 4) 260.dp else if (phone.screenHeightDp < 700) 290.dp else 390.dp) ?: 0.dp
    Column(modifier.fillMaxSize()) {
        TopBar(if (active) "진행 중인 이벤트" else "끝난 이벤트", onBack) { monitor.sourceTag()?.let { Tag(it) } }
        ConnectionBand(monitor)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val now = active && event.reviewStatus == ReviewStatus.UNREVIEWED && monitor.connection != Connection.LOST
            ReadoutRow(event.readout(place), event.headline(place), event.durationSeconds.toLong(), now)
            Row(Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                StateLabel(event.state)
                Hint(clockTime(event.startedAt) + (event.endedAt?.let { " ~ ${clockTime(it)}" } ?: "부터"))
            }
            HorizontalDivider(Modifier.padding(horizontal = EdgePadding), color = Rule)
            Sentence(event.story(), Modifier.padding(horizontal = EdgePadding, vertical = 12.dp))
            if (active && event.isPlaceUnknown(place)) SearchEntry(event, survey, layout != null && layout.desks.any { it.found }, onSearch, Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 8.dp))
            // 구조도를 보기 전에 읽게 하고, 잘못 붙였으면 바로 뗄 수 있게 한다.
            if (place?.pinned == true) PinnedNote(positionLine(event, place, monitor)) { removing = true }

            if (layout != null && place != null && (place.seatIds.isNotEmpty() || place.center != null)) {
                SeatMap(
                    layout,
                    monitor.spots(listOf(event)),
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth().height(mapHeight),
                    live = monitor.connection != Connection.LOST,
                )
            }
            // 지금 위치라면 바로 아래의 설명과 표로 충분하다.
            if (place?.pinned != true && (place?.center == null || !monitor.isCurrent(place))) Hint(positionLine(event, place, monitor), Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp))
            if (layout != null && place?.center != null) {
                Hint(
                    when {
                        place.pinned -> "빈 동그라미는 재서 찾은 기기의 자리이고, 점선 원 안에 있을 가능성은 약 ${(CIRCLE_CHANCE * 100).toInt()}%입니다"
                        monitor.isCurrent(place) -> "십자는 추정 위치, 동그란 선은 95% 범위, 흰 선은 지나온 길입니다"
                        else -> "빈 동그라미는 마지막 추정 위치, 점선은 그때의 95% 범위입니다"
                    },
                    Modifier.padding(start = EdgePadding, end = EdgePadding, top = if (place.pinned || monitor.isCurrent(place)) 8.dp else 0.dp),
                )
            }

            SectionTitle("감지한 센서")
            for (id in event.sensorIds) Catcher(id, event, monitor, active, now)

            // 견줄 평소 값이 없는 근거는 표에 넣지 않고 아래에 값만 적는다.
            val (compared, single) = event.evidence.partition { it.baseline != null }
            if (compared.isNotEmpty()) EvidenceTable(event, compared, monitor, if (active) "지금" else "당시")

            SectionTitle("신호")
            val facts = listOf("대역" to event.signalWord(), "이상 점수 (0~1)" to scoreWord(event.anomalyScore)) +
                single.map { e -> e.split(event.sensorIds).let { (id, label) -> listOfNotNull(id?.let(monitor::sensorName), label).joinToString(" ") } to e.word(e.current) } +
                // 추적과 품질은 서버가 찾은 위치에만 있다.
                if (place != null && !event.isPlaceUnknown(place) && !place.pinned) {
                    listOf("위치 추적" to (place.tracking?.word ?: NO_VALUE), "위치 품질 (0~1)" to scoreWord(place.quality?.toDouble()))
                } else {
                    emptyList()
                }
            for ((name, value) in facts) FactRow(name, value)
            Hint("이상 점수는 평소와 얼마나 다른지를 나타냅니다. 부정행위일 확률이 아닙니다.", Modifier.padding(horizontal = EdgePadding, vertical = 12.dp))
        }
        ReviewBar(event.reviewStatus, onReview)
    }
    if (removing) Ask("붙인 자리를 뗄까요?", "그 뒤로는 서버가 알려 주는 위치를 보여 줍니다. 다시 붙이려면 재는 화면에서 기기를 골라야 합니다.", { removing = false }) {
        MainButton("자리 떼기", { removing = false; onUnpin() }, Modifier.fillMaxWidth())
    }
}

/** 감독관이 재서 고른 자리라는 것, 그래서 모르는 것이 무엇인지. */
@Composable
private fun PinnedNote(title: String, onRemove: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(start = EdgePadding, end = 8.dp, bottom = 4.dp),
    Arrangement.spacedBy(8.dp),
    Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Sentence(title, style = MaterialTheme.typography.titleMedium)
        Hint("이 신호를 낸 기기로 확인된 것은 아닙니다. 이 휴대폰에서만 보입니다")
    }
    TextButton(onRemove, Modifier.heightIn(min = 48.dp)) { Text("자리 떼기", style = MaterialTheme.typography.labelLarge) }
}

/** 이벤트를 잡은 센서 하나. 진행 중이면 최근 1분과 얼마나 오래 잡고 있는지를 함께 보여 준다. */
@Composable
private fun Catcher(id: String, event: RfEvent, monitor: MonitorState, active: Boolean, now: Boolean) {
    val points = monitor.points(id, event.bandName)
    Column(
        Modifier.fillMaxWidth().ruled().padding(horizontal = EdgePadding, vertical = 12.dp),
        Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(monitor.sensorName(id), style = MaterialTheme.typography.titleMedium)
                monitor.snapshot.sensors.firstOrNull { it.sensorId == id }?.location?.let { Hint(it) }
            }
            if (active) Text(heldWord(points, event.heldFrom), style = MaterialTheme.typography.titleLarge)
        }
        if (active && hasRecent(points, monitor.barsEnd)) ScoreBars(points, monitor.barsEnd, Modifier.fillMaxWidth().height(36.dp), if (now) Hot else Dim, event.heldFrom)
    }
}

@Composable
private fun EvidenceTable(event: RfEvent, evidence: List<Evidence>, monitor: MonitorState, current: String) {
    SectionTitle("평소와 비교")
    Row(Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 4.dp)) {
        Spacer(Modifier.weight(1.5f))
        for (name in listOf(current, "평소")) Text(name, Modifier.weight(1f), color = Dim, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End)
    }
    for (e in evidence) {
        val (id, label) = e.split(event.sensorIds)
        LineRow {
            Column(Modifier.weight(1.5f)) {
                Sentence(label)
                if (id != null) Hint(monitor.sensorName(id))
            }
            Text(e.word(e.current), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.End)
            Text(e.word(e.baseline), Modifier.weight(1f), color = Dim, textAlign = TextAlign.End)
        }
    }
}

/** 감독관이 한 표시. 서버의 단계와는 다른 자리에 둔다. */
@Composable
private fun ReviewBar(status: ReviewStatus, onReview: (ReviewAction) -> Unit) {
    Column(Modifier.fillMaxWidth().background(Cell).padding(horizontal = EdgePadding, vertical = 10.dp)) {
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
            Choice("확인함", status == ReviewStatus.ACKNOWLEDGED, Modifier.weight(1f)) { onReview(ReviewAction.ACKNOWLEDGE) }
            Choice("조치 불필요", status == ReviewStatus.DISMISSED, Modifier.weight(1f)) { onReview(ReviewAction.DISMISS) }
        }
    }
}

@Composable
private fun Choice(name: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.clip(ControlShape)
            .background(if (on) Bright else Color.Transparent)
            .border(1.5.dp, if (on) Bright else Frame, ControlShape)
            .selectable(on, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 12.dp),
        Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        Alignment.CenterVertically,
    ) {
        if (on) Icon(Icons.Done, null, tint = Night)
        Text(name, color = if (on) Night else Bright, style = MaterialTheme.typography.labelLarge)
    }
}
