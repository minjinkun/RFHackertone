package com.nyangi.hotspot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.scan.ScanProblem

class Actions(
    val start: (Setup) -> Unit = {},
    val fix: (ScanProblem) -> Unit = {},
    val pause: () -> Unit = {},
    val resume: () -> Unit = {},
    val finishStage: () -> Unit = {},
    val startHotspot: () -> Unit = {},
    val extend: () -> Unit = {},
    val setTarget: (String, Boolean) -> Unit = { _, _ -> },
    val share: (String) -> Unit = {},
    val save: (String) -> Unit = {},
    val leave: () -> Unit = {},
)

private val Colors = lightColorScheme(primary = Color(0xFF1F5F8B), secondaryContainer = Color(0xFFD6E8F5))

@Composable
fun CollectorScreen(view: SessionView?, saved: List<String>, problems: Set<ScanProblem>, message: String?, actions: Actions) {
    MaterialTheme(Colors) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("핫스팟 학습 데이터 수집", style = MaterialTheme.typography.headlineSmall)
                problems.forEach { Problem(it) { actions.fix(it) } }
                if (view == null) Ready(saved, problems, actions) else Measuring(view, actions)
                message?.let { Text(it) }
            }
        }
    }
}

@Composable
private fun Problem(problem: ScanProblem, fix: () -> Unit) {
    val (text, button) = when (problem) {
        ScanProblem.PERMISSION -> "정확한 위치 권한이 없어 Wi-Fi를 검색할 수 없습니다." to "권한 허용"
        ScanProblem.LOCATION_OFF -> "위치가 꺼져 있어 검색 결과가 오지 않습니다." to "위치 켜기"
        ScanProblem.WIFI_THROTTLED -> "검색이 2분에 4번으로 제한돼 있습니다. 개발자 옵션에서 'Wi-Fi 검색 제한'을 끄세요." to "설정 열기"
        else -> "Wi-Fi가 꺼져 있습니다." to "Wi-Fi 켜기"
    }
    Warning(text) { TextButton(fix) { Text(button) } }
}

@Composable
private fun Warning(text: String, action: @Composable () -> Unit = {}) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            action()
        }
    }
}

@Composable
private fun Ready(saved: List<String>, problems: Set<ScanProblem>, actions: Actions) {
    var normal by rememberSaveable { mutableIntStateOf(10) }
    var hotspot by rememberSaveable { mutableIntStateOf(1) }
    var zone by rememberSaveable { mutableStateOf("watch") }
    var note by rememberSaveable { mutableStateOf("") }
    Section("1. 정상 측정 시간") { Minutes(listOf(5, 10), normal) { normal = it } }
    Section("2. 핫스팟 측정 시간") { Minutes(listOf(1, 3, 5), hotspot) { hotspot = it } }
    OutlinedTextField(zone, { zone = it.take(40) }, Modifier.fillMaxWidth(), label = { Text("측정 지점 이름") }, singleLine = true)
    OutlinedTextField(
        note, { note = it.take(200) }, Modifier.fillMaxWidth(), label = { Text("측정 환경 메모") },
        supportingText = { Text("예: 폰은 교탁 위, 핫스팟은 3m 앞. 사람 이름은 쓰지 마세요.") },
    )
    Text("시험용 핫스팟을 끄고 폰을 고정한 뒤 시작하세요. 끝날 때까지 폰을 움직이지 마세요.")
    Button(
        { actions.start(Setup(zone.trim(), note.trim(), normal, hotspot)) }, Modifier.fillMaxWidth(),
        enabled = zone.isNotBlank() && (problems - ScanProblem.WIFI_THROTTLED).isEmpty(),
    ) { Text("정상 측정 시작") }
    if (saved.isNotEmpty()) Section("지난 세션") {
        saved.forEach { id ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(id, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton({ actions.share(id) }) { Text("공유") }
                TextButton({ actions.save(id) }) { Text("파일로 저장") }
            }
        }
    }
}

@Composable
private fun Minutes(options: List<Int>, chosen: Int, choose: (Int) -> Unit) = Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    options.forEach { FilterChip(it == chosen, { choose(it) }, { Text("${it}분") }) }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    content()
}

@Composable
private fun Measuring(v: SessionView, actions: Actions) {
    val window = LocalView.current
    DisposableEffect(v.measuring) {
        window.keepScreenOn = v.measuring
        onDispose { window.keepScreenOn = false }
    }
    Text(
        when {
            v.paused -> if (v.stage == Stage.NORMAL) "정상 측정 멈춤" else "핫스팟 측정 멈춤"
            v.finishing -> "마지막 검색 결과를 기다리는 중"
            v.stage == Stage.NORMAL -> "1단계. 정상 환경 측정 중 (핫스팟 끔)"
            v.stage == Stage.WAITING -> "2단계. 핫스팟을 켜 주세요"
            v.stage == Stage.HOTSPOT -> "3단계. 핫스팟 측정 중 (핫스팟 켬)"
            else -> "4단계. 측정 끝"
        },
        style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary,
    )
    v.scanError?.let { Warning("검색이 멈췄습니다: $it. 10초마다 다시 시도합니다.") }
    v.fileError?.let { Warning("파일을 저장하지 못했습니다: $it") }
    if (v.stage == Stage.NORMAL || v.stage == Stage.HOTSPOT) {
        val total = v.elapsedMs + v.remainingMs
        LinearProgressIndicator({ if (total == 0L) 0f else v.elapsedMs.toFloat() / total }, Modifier.fillMaxWidth())
        Text("경과 ${v.elapsedMs.clock()} · 남은 시간 ${v.remainingMs.clock()} · ${if (total == 0L) 0 else v.elapsedMs * 100 / total}%")
    }
    if (v.stage == Stage.WAITING) Text("시험용 핫스팟을 켜고 아래 목록에 나타나면 고른 뒤 시작하세요. 폰은 그대로 두세요. 지금 들리는 신호는 저장하지 않습니다.")
    if (v.shortOfNormal) {
        Warning("정상 데이터가 부족합니다. 유효 윈도우 ${v.normalWindows}개 / 최소 ${MIN_NORMAL_WINDOWS}개") {
            if (v.stage == Stage.WAITING) TextButton(actions.extend) { Text("1분 연장") }
        }
        if (v.stage == Stage.WAITING) Text("연장하려면 핫스팟을 먼저 끄세요.", style = MaterialTheme.typography.bodySmall)
    }

    Buttons(v, actions)
    Stats(v)
    var chosen by rememberSaveable(v.sessionId) { mutableStateOf<String?>(null) }
    val shown = v.devices.firstOrNull { it.key == chosen } ?: v.devices.firstOrNull()
    if (shown != null) Graph(shown, v.now)
    Devices(v, shown?.key, { chosen = it }, actions.setTarget)
}

@Composable
private fun Buttons(v: SessionView, actions: Actions) = Column {
    val wide = Modifier.fillMaxWidth()
    when {
        v.paused -> {
            Button(actions.resume, wide) { Text("이어서 측정") }
            OutlinedButton(actions.finishStage, wide) { Text(if (v.stage == Stage.NORMAL) "정상 측정 여기서 끝내기" else "핫스팟 측정 여기서 끝내기") }
        }
        v.stage == Stage.WAITING -> Button(actions.startHotspot, wide) { Text("핫스팟 측정 시작") }
        v.measuring -> Button(actions.pause, wide) { Text("측정 중단") }
    }
    if (!(v.stage == Stage.WAITING && v.shortOfNormal)) OutlinedButton(actions.extend, wide) {
        Text(if (v.stage == Stage.NORMAL || v.stage == Stage.WAITING) "정상 측정 1분 연장" else "핫스팟 측정 1분 연장")
    }
    if (!v.measuring) {
        if (v.stage == Stage.DONE && !v.hasTarget) Warning("시험용 핫스팟을 고르지 않아 ANOMALY 라벨이 없습니다. 아래 목록에서 고르세요.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ actions.share(v.sessionId) }, Modifier.weight(1f)) { Text("결과 공유") }
            OutlinedButton({ actions.save(v.sessionId) }, Modifier.weight(1f)) { Text("파일로 저장") }
        }
        if (v.stage == Stage.DONE) OutlinedButton({ actions.start(v.setup) }, wide) { Text("같은 조건으로 다시 측정 (핫스팟을 먼저 끄세요)") }
        TextButton(actions.leave, wide) { Text("새 세션 시작") }
    }
}

@Composable
private fun Stats(v: SessionView) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Line("수집 품질", when (v.quality) {
            Quality.NONE -> "아직 모름"
            Quality.GOOD -> "좋음"
            Quality.SLOW -> "검색이 느림 (일부 윈도우 부족)"
            Quality.BAD -> "나쁨 (최근 유효 윈도우 없음)"
        })
        val started = v.stage != Stage.NORMAL && v.stage != Stage.WAITING
        Line("유효 윈도우", "정상 ${v.normalWindows}개" + if (started) " · 핫스팟 ${v.hotspotWindows}개" else "")
        Line("유효 스캔 / 측정 실패", "${v.scans}회 / ${v.failures}회")
        Line("관측 AP / 신규 AP", "${v.devices.size}개 / ${if (v.stage == Stage.NORMAL) "-" else "${v.devices.count { it.isNew }}개"}")
        Line("저장한 데이터", "원본 ${v.rawCount}개 · 특징 ${v.rowCount}개")
    }
}

@Composable
private fun Line(name: String, value: String) = Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
    Text(name, style = MaterialTheme.typography.bodyMedium)
    Text(value, style = MaterialTheme.typography.bodyMedium)
}

private const val GRAPH_MS = 120_000L

@Composable
private fun Graph(d: DeviceView, now: Long) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("${d.title} 신호 세기 (최근 2분)", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val line = MaterialTheme.colorScheme.primary
        val guide = MaterialTheme.colorScheme.outlineVariant
        Canvas(Modifier.fillMaxWidth().height(110.dp).semantics { contentDescription = "신호 세기 그래프" }) {
            fun y(dbm: Int) = size.height * ((-20 - dbm) / 80f).coerceIn(0f, 1f)
            for (level in listOf(-20, -40, -60, -80, -100)) drawLine(guide, Offset(0f, y(level)), Offset(size.width, y(level)))
            val points = d.recent.filter { now - it.first <= GRAPH_MS }.map { (at, dbm) -> Offset(size.width * (1 - (now - at) / GRAPH_MS.toFloat()), y(dbm)) }
            points.zipWithNext { a, b -> drawLine(line, a, b, 2.dp.toPx()) }
            points.forEach { drawCircle(line, 3.dp.toPx(), it) }
        }
        Text("위 -20dBm, 아래 -100dBm", style = MaterialTheme.typography.bodySmall)
        val row = d.row
        Text("최근 10초: 평균 ${row?.mean.dbm()} · 최대 ${row?.max.dbm()} · 변화 ${row?.delta?.let { "%+.1fdB".format(it) } ?: "-"}")
    }
}

@Composable
private fun Devices(v: SessionView, shown: String?, show: (String) -> Unit, setTarget: (String, Boolean) -> Unit) {
    if (v.devices.isEmpty()) return
    val choosing = v.stage != Stage.NORMAL
    Section(if (choosing) "시험용 핫스팟 선택" else "들리는 AP") {
        Text(
            if (choosing) "새로 나타난 것 중 직접 켠 핫스팟에만 표시하세요. 이름은 화면에만 나오고 저장하지 않습니다." else "누르면 위 그래프에 나옵니다.",
            style = MaterialTheme.typography.bodySmall,
        )
        v.devices.take(60).forEach { d ->
            Row(
                Modifier.fillMaxWidth().selectable(d.key == shown) { show(d.key) }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (choosing && d.isNew) Checkbox(d.isTarget, { setTarget(d.key, it) }, Modifier.semantics { contentDescription = "${d.title} 시험용 핫스팟" })
                Column(Modifier.weight(1f)) {
                    Text(d.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${d.frequencyMhz}MHz · ${d.key.take(6)}" + if (choosing) (if (d.isNew) " · 새로 나타남" else " · 정상 때부터 있음") else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(d.lastRssi.dbm())
            }
        }
    }
}

private val DeviceView.title get() = name ?: "이름을 숨긴 AP"
private fun Number?.dbm() = this?.let { if (it is Int) "${it}dBm" else "%.1fdBm".format(it.toDouble()) } ?: "-"
private fun Long.clock() = (this / 1000).let { "%d:%02d".format(it / 60, it % 60) }
