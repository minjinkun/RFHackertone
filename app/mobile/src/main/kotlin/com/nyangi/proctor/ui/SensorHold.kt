package com.nyangi.proctor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.ScorePoint

private const val WINDOW_SECONDS = 60
private const val MAX_LANES = 4

/** 막대 여러 줄을 하나로 합친다. 1초마다 가장 높은 값을 남긴다. */
fun List<ScorePoint>.merged() = filter { it.anomalyScore != null }
    .groupBy { it.timestamp.epochSecond }.values
    .map { same -> same.maxWith(compareBy(ScorePoint::state, ScorePoint::anomalyScore)) }
    .sortedBy { it.timestamp }

fun MonitorState.points(sensorId: String, band: String) =
    snapshot.scoreHistory.filter { it.sensorId == sensorId && it.bandName == band }

/** 끊긴 뒤에는 마지막으로 받은 때가 막대의 오른쪽 끝이다. */
val MonitorState.barsEnd get() = if (connection == Connection.LOST) lastReceivedAt ?: now else now

/** 센서가 잡고 있다고 볼 단계. 이벤트의 지속시간과 어긋나지 않게 이벤트가 생기는 단계(주의)부터 센다. */
val RfEvent.heldFrom get() = minOf(state, RfState.WATCH)

/** 이 센서가 [from] 이상의 신호를 끊기지 않고 얼마나 잡고 있는지. */
fun heldWord(points: List<ScorePoint>, from: RfState): String {
    val sorted = points.filter { it.anomalyScore != null }.sortedBy { it.timestamp }
    if (sorted.isEmpty()) return "기록 없음"
    val run = sorted.takeLastWhile { it.state >= from }
    if (run.isEmpty()) return "지금은 ${sorted.last().state.word}"
    val seconds = run.last().timestamp.epochSecond - run.first().timestamp.epochSecond
    // 남아 있는 기록이 처음부터 이어졌으면 그 전부터 잡고 있었을 수 있다.
    return lengthOf(seconds) + if (run.size == sorted.size && sorted.size > 1) " 넘게" else ""
}

/** 이벤트를 잡은 센서마다 이름, 잡고 있는 시간, 최근 1분의 막대. 자리를 모를 때 구조도 대신 크게 보여 준다. */
@Composable
fun SensorLanes(event: RfEvent, monitor: MonitorState, modifier: Modifier = Modifier) {
    val color = if (monitor.connection == Connection.LOST) Dim else Hot
    val ids = event.sensorIds.take(MAX_LANES)
    BoxWithConstraints(modifier.padding(horizontal = EdgePadding)) {
        // 한 줄이 이보다 낮으면 막대가 납작해지므로 이름과 시간 사이에 막대를 둔다.
        val flat = maxHeight / ids.size.coerceAtLeast(1) < 78.dp
        Column(verticalArrangement = Arrangement.spacedBy(if (flat) 10.dp else 14.dp)) {
            for (id in ids) {
                val points = monitor.points(id, event.bandName)
                val lane = Modifier.weight(1f, fill = false)
                if (flat) {
                    Row(lane.fillMaxWidth().heightIn(max = 48.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                        LaneName(monitor.sensorName(id), Modifier.widthIn(max = 104.dp))
                        ScoreBars(points, monitor.barsEnd, Modifier.weight(1f).fillMaxHeight(), color, event.heldFrom)
                        Text(heldWord(points, event.heldFrom), style = MaterialTheme.typography.titleLarge, maxLines = 1)
                    }
                } else {
                    Column(lane.heightIn(max = 168.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
                            LaneName(monitor.sensorName(id), Modifier.weight(1f).alignByBaseline())
                            Text(heldWord(points, event.heldFrom), Modifier.alignByBaseline(), style = MaterialTheme.typography.headlineMedium, maxLines = 1)
                        }
                        ScoreBars(points, monitor.barsEnd, Modifier.weight(1f).fillMaxWidth(), color, event.heldFrom)
                    }
                }
            }
            val more = event.sensorIds.size - MAX_LANES
            if (more > 0) Hint("센서 ${more}개 더 있습니다")
        }
    }
}

@Composable
private fun LaneName(name: String, modifier: Modifier) =
    Text(name, modifier, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)

fun MonitorState.sensorName(id: String) = snapshot.sensors.firstOrNull { it.sensorId == id }?.displayName ?: id

/** 1초에 막대 하나씩, 최근 1분. [from] 단계부터 진하게 그리고, 값이 없는 때는 비워 둔다. */
@Composable
fun ScoreBars(
    points: List<ScorePoint>,
    end: Long,
    modifier: Modifier = Modifier,
    /** 평소와 다른 때의 색. 끊긴 뒤에는 지금이 아니므로 흐린 색을 쓴다. */
    unusual: Color = Hot,
    from: RfState = RfState.OBSERVE,
) {
    val recent = points.mapNotNull { p ->
        val back = ((end - p.timestamp.toEpochMilli()) / 1000).toInt()
        val score = p.anomalyScore
        if (score == null || back !in 0 until WINDOW_SECONDS) null else Triple(WINDOW_SECONDS - 1 - back, score, p.state)
    }
    val spoken = if (recent.isEmpty()) "최근 1분 기록 없음" else "최근 1분 가운데 ${recent.count { it.third >= from }}초가 평소와 달랐습니다"
    Canvas(modifier.clearAndSetSemantics { contentDescription = spoken }) {
        val step = size.width / WINDOW_SECONDS
        val bar = step * 0.6f
        for ((slot, score, state) in recent) {
            val h = (size.height * score.toFloat().coerceIn(0f, 1f)).coerceAtLeast(2.dp.toPx())
            drawRect(if (state >= from) unusual else Low, Offset(slot * step, size.height - h), Size(bar, h))
        }
    }
}

fun hasRecent(points: List<ScorePoint>, end: Long) =
    points.any { it.anomalyScore != null && (end - it.timestamp.toEpochMilli()) / 1000 in 0 until WINDOW_SECONDS }
