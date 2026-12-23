package com.nyangi.proctor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.data.BandStatus
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.ScorePoint
import com.nyangi.proctor.data.Sensor
import com.nyangi.proctor.data.SensorStatus

private const val WINDOW_SECONDS = 60

@Composable
fun SensorScreen(monitor: MonitorState, modifier: Modifier = Modifier) {
    val sensors = monitor.snapshot.sensors
    Column(modifier.fillMaxSize()) {
        TopBar("센서") { monitor.sourceTag()?.let { Tag(it) } }
        ConnectionBand(monitor)
        if (sensors.isEmpty()) {
            Hint(
                if (monitor.lastReceivedAt == null) "서버에서 아직 받은 것이 없습니다." else "서버에 등록된 센서가 없습니다. 센서를 켜면 여기에 나옵니다.",
                Modifier.padding(EdgePadding),
            )
        }
        LazyColumn {
            itemsIndexed(sensors, key = { _, s -> s.sensorId }) { i, s -> SensorBlock(i, s, monitor) }
            if (sensors.isNotEmpty()) item {
                Hint(
                    "점수는 0~1이고 평소와 얼마나 다른지를 나타냅니다. 막대는 최근 1분이며, 검정 막대는 서버가 평소와 다르다고 본 때입니다.",
                    Modifier.padding(EdgePadding),
                )
            }
        }
    }
}

@Composable
private fun SensorBlock(index: Int, sensor: Sensor, monitor: MonitorState) {
    val online = sensor.status == SensorStatus.ONLINE && monitor.connection != Connection.LOST
    Column(
        Modifier.fillMaxWidth().background(if (index % 2 == 0) Tint else Paper).padding(horizontal = EdgePadding, vertical = 16.dp),
        Arrangement.spacedBy(14.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(sensor.displayName, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                Hint(sensor.location ?: "위치 $NO_VALUE")
            }
            Column(horizontalAlignment = Alignment.End) {
                val word = if (monitor.connection == Connection.LOST) "끊기기 전 ${sensor.status.word}" else sensor.status.word
                if (online) Text(word, style = MaterialTheme.typography.labelLarge) else Tag(word)
                Hint(sensor.lastSeenAt?.let { "${clockTime(it)} (${ago(monitor.now, it.toEpochMilli())})" } ?: "수신 시각 $NO_VALUE")
            }
        }
        for (band in sensor.bands) {
            BandRow(band, monitor.snapshot.scoreHistory.filter { it.sensorId == sensor.sensorId && it.bandName == band.bandName }, monitor, online)
        }
    }
}

@Composable
private fun BandRow(band: BandStatus, points: List<ScorePoint>, monitor: MonitorState, online: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Text(bandWord(band.bandName), Modifier.weight(1f))
            if (band.anomalyScore != null && online) StateLabel(band.state)
            Text(
                scoreWord(band.anomalyScore),
                color = if (online && band.anomalyScore != null) Ink else Print,
                style = MaterialTheme.typography.titleLarge,
            )
        }
        val end = if (monitor.connection == Connection.LOST) monitor.lastReceivedAt ?: monitor.now else monitor.now
        ScoreBars(points, end)
    }
}

/** 영상 아래쪽의 타이밍 마크처럼 1초에 막대 하나씩. 값이 없는 때는 비워 둔다. */
@Composable
private fun ScoreBars(points: List<ScorePoint>, end: Long) {
    val recent = points.mapNotNull { p ->
        val back = ((end - p.timestamp.toEpochMilli()) / 1000).toInt()
        val score = p.anomalyScore
        if (score == null || back !in 0 until WINDOW_SECONDS) null else Triple(WINDOW_SECONDS - 1 - back, score, p.state)
    }
    if (recent.isEmpty()) return Hint("최근 1분 기록이 없습니다")
    val unusual = recent.count { it.third != RfState.NORMAL }
    val spoken = "최근 1분 가운데 ${unusual}초가 평소와 달랐습니다"
    Canvas(Modifier.fillMaxWidth().height(40.dp).clearAndSetSemantics { contentDescription = spoken }) {
        val step = size.width / WINDOW_SECONDS
        val bar = step * 0.6f
        for ((slot, score, state) in recent) {
            val h = (size.height * score.toFloat().coerceIn(0f, 1f)).coerceAtLeast(2.dp.toPx())
            drawRect(if (state == RfState.NORMAL) Line else Ink, Offset(slot * step, size.height - h), Size(bar, h))
        }
    }
}
