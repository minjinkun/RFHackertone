package com.nyangi.proctor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.data.BOARD_HISTORY
import com.nyangi.proctor.data.BoardCue
import com.nyangi.proctor.data.BoardPanel
import com.nyangi.proctor.data.Strength
import com.nyangi.proctor.data.now
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.BoardState
import com.nyangi.proctor.scan.BoardTarget
import kotlin.math.roundToInt

private const val WEAK = -90f
private const val STRONG = -10f
private val DISTANCES = listOf(1, 2, 3, 5, 8)

/** USB로 꽂은 ESP32가 재는 핫스팟 하나의 세기. 기준보다 세면 지금 확인할 일이라 분홍이다. */
@Composable
fun BoardScreen(panel: BoardPanel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val now = panel.state.now
    val alarm = now?.alarm == true
    Column(modifier.fillMaxSize()) {
        TopBar("신호 감시", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(Modifier.fillMaxWidth().background(if (alarm) Warm else Night).padding(horizontal = EdgePadding, vertical = 12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Big(now?.rssiDbm?.toString() ?: "--", 88.dp, if (alarm) Now else Bright, Modifier.alignBy(LastBaseline))
                    Column(Modifier.alignBy(LastBaseline)) {
                        Big("dBm", 24.dp)
                        if (now != null) Big(if (alarm) "가까움" else "감시 중", 28.dp)
                    }
                }
                if (now == null) Sentence(panel.state.title(), style = MaterialTheme.typography.titleLarge)
                Hint(if (alarm) "기준보다 셉니다. 시험에 썼다는 뜻은 아닙니다" else panel.state.help())
            }
            if (panel.state == BoardState.NeedsPermission) MainButton("USB 사용 허용", panel::askPermission, Modifier.fillMaxWidth().padding(horizontal = EdgePadding))
            Graph(panel.history, panel.target.alertDbm, Modifier.fillMaxWidth().height(150.dp).padding(horizontal = EdgePadding, vertical = 8.dp))
            Hint("최근 20초. 점선은 경보 기준", Modifier.padding(horizontal = EdgePadding))
            panel.cue?.let { CueNotice(it, panel.target.band, panel::listenTo) }
            Bands(panel.target.band, panel::listenTo)
            Threshold(panel.target, panel::aim)
            Skips(panel.target.band, panel::skipNearby)
            Distances(panel, canMeasure = now != null)
            if (panel.target.band == BoardBand.HOTSPOT) HotspotName(panel.target, panel::aim)
        }
    }
}

/** 다른 화면을 보는 동안에도 보드의 값과 경보를 알리는 줄. 누르면 감시 화면이 열린다. */
@Composable
fun BoardBar(panel: BoardPanel, onOpen: () -> Unit) {
    val now = panel.state.now
    val alarm = now?.alarm == true
    val cueSuffix = panel.cue?.let { c -> c.channel?.let { " · ${it}번 채널" } ?: " · 자동 전환" }.orEmpty()
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = "신호 감시 열기", onClick = onOpen).background(if (alarm) Warm else Cell)
            .heightIn(min = 48.dp).padding(start = EdgePadding, end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            (if (now == null) "신호 감시: ${panel.state.title()}" else if (alarm) "${panel.target.band.thing}이 가까이 있음" else "${panel.target.band.thing} 감시 중") + cueSuffix,
            Modifier.weight(1f),
            color = if (alarm) Now else Bright,
            style = MaterialTheme.typography.titleMedium,
        )
        if (now != null) Text("${now.rssiDbm} dBm", color = if (alarm) Now else Bright, style = MaterialTheme.typography.titleMedium)
        Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
    }
}

private val BoardBand.thing get() = if (this == BoardBand.BLE) "블루투스 신호" else "핫스팟"

/** 서버(HackRF)가 보낸 추천 대역·채널 안내. */
@Composable
private fun CueNotice(cue: BoardCue, current: BoardBand, onBand: (BoardBand) -> Unit) {
    val matched = current == cue.band
    Row(
        Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 6.dp).background(Cell).padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(cue.label, color = Bright, style = MaterialTheme.typography.titleMedium)
            Hint(if (matched) "HackRF 신호에 맞춰 ESP32 대역을 자동으로 바꿨습니다" else "수동으로 다른 대역을 보는 중입니다")
        }
        if (!matched) SideButton("맞추기", { onBand(cue.band) })
    }
}

/** 보드가 들을 대역. 바꾸면 보드가 다시 켜지느라 몇 초 걸린다. */
@Composable
private fun Bands(band: BoardBand, onBand: (BoardBand) -> Unit) {
    SectionTitle("감지할 대역")
    for (one in BoardBand.entries) {
        val on = one == band
        LineRow(Modifier.selectable(on, role = Role.RadioButton) { if (!on) onBand(one) }.background(if (on) Cell else Night)) {
            RadioDot(on)
            Column(Modifier.weight(1f)) {
                Text(if (one == BoardBand.BLE) "블루투스 (BLE)" else "2.4GHz Wi-Fi · 핫스팟", style = MaterialTheme.typography.titleMedium)
                Hint(if (one == BoardBand.BLE) "가장 가까운 기기 하나의 세기. 신호를 내지 않는 이어폰은 잡히지 않습니다" else "교내 공유기를 뺀 뒤 이름 없이 모든 미등록 신호를 추적합니다")
            }
        }
    }
}

@Composable
private fun Skips(band: BoardBand, onSkip: (Boolean) -> Unit) {
    SectionTitle(if (band == BoardBand.BLE) "원래 있던 기기 빼기" else "원래 있던 공유기·기기 빼기")
    Hint(
        if (band == BoardBand.BLE) {
            "이 휴대폰도 블루투스 신호를 냅니다. 찾을 기기를 멀리 둔 채 누르세요. 주소가 바뀌는 기기는 15분쯤 뒤 다시 잡힐 수 있습니다"
        } else {
            "시험 전에 교내 Wi-Fi 등 원래 있던 공유기를 한 번 빼 두면, 새로 켜진 미등록 핫스팟·송신 기기에 가까워질 때만 경보가 울립니다"
        },
        Modifier.padding(horizontal = EdgePadding),
    )
    Row(Modifier.padding(horizontal = EdgePadding, vertical = 10.dp), Arrangement.spacedBy(10.dp)) {
        MainButton("지금 들리는 기기 빼기", { onSkip(true) }, Modifier.weight(2f))
        SideButton("되돌리기", { onSkip(false) }, Modifier.weight(1f))
    }
}

@Composable
private fun Threshold(target: BoardTarget, onTarget: (BoardTarget) -> Unit) {
    var level by remember(target.alertDbm) { mutableFloatStateOf(target.alertDbm.toFloat()) }
    SectionTitle("경보 기준 ${level.roundToInt()} dBm")
    Column(Modifier.padding(horizontal = EdgePadding)) {
        Slider(
            level,
            { level = it },
            Modifier.semantics { contentDescription = "경보 기준" },
            valueRange = WEAK..STRONG,
            onValueChangeFinished = { onTarget(target.copy(alertDbm = level.roundToInt())) },
        )
        Hint("왼쪽으로 옮기면 더 멀리서도 울립니다")
    }
}

/** 거리마다 10초씩 재고, 고른 거리의 세기를 경보 기준으로 쓴다. */
@Composable
private fun Distances(panel: BoardPanel, canMeasure: Boolean) {
    val measuring = panel.measuring
    SectionTitle("거리별로 재기")
    Hint(
        panel.message ?: if (measuring != null) "${measuring}m 재는 중. 10초 동안 그대로 서 있으세요" else "${if (panel.target.band == BoardBand.BLE) "기기" else "핫스팟"}에서 그만큼 떨어져 서서 재기를 누르세요",
        Modifier.padding(horizontal = EdgePadding),
        if (panel.message != null || measuring != null) Bright else Dim,
    )
    for (meters in DISTANCES) {
        val found: Strength? = panel.strengths[meters]
        val on = found != null && found.median == panel.target.alertDbm
        LineRow {
            Text("${meters}m", Modifier.width(32.dp), style = MaterialTheme.typography.titleMedium)
            Column(Modifier.weight(1f)) {
                Text(found?.let { "${it.median} dBm" } ?: "아직 안 잼", color = if (found == null) Dim else Bright)
                if (found != null) Hint("${found.low}~${found.high}")
            }
            SideButton(if (found == null) "재기" else "다시", { panel.measure(meters) }, enabled = canMeasure && measuring == null)
            if (found != null) MainButton(if (on) "경보 기준" else "여기부터 경보", { panel.aim(panel.target.copy(alertDbm = found.median)) }, enabled = !on)
        }
    }
}

@Composable
private fun HotspotName(target: BoardTarget, onTarget: (BoardTarget) -> Unit) {
    var name by rememberSaveable(target.ssid) { mutableStateOf(target.ssid) }
    val changed = runCatching { target.copy(ssid = name.trim()) }.getOrNull()
    SectionTitle("특정 핫스팟 이름 필터 (선택)")
    Hint("비워 두면 이름과 상관없이 모든 미등록 2.4GHz 신호를 추적합니다", Modifier.padding(horizontal = EdgePadding))
    Row(Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp, bottom = 24.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        OutlinedTextField(name, { name = it }, Modifier.weight(1f).semantics { contentDescription = "감시할 핫스팟 이름" }, singleLine = true, isError = changed == null)
        MainButton("적용", { changed?.let(onTarget) }, enabled = changed != null && changed != target)
    }
}

@Composable
private fun Graph(history: List<Int?>, alertDbm: Int, modifier: Modifier) = Canvas(modifier) {
    fun y(dbm: Int) = size.height * ((STRONG - dbm) / (STRONG - WEAK)).coerceIn(0f, 1f)
    for (dbm in listOf(-30, -50, -70)) drawLine(Rule, Offset(0f, y(dbm)), Offset(size.width, y(dbm)), 1.dp.toPx())
    drawLine(Dim, Offset(0f, y(alertDbm)), Offset(size.width, y(alertDbm)), 2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(16f, 12f)))
    val path = Path()
    var drawing = false
    history.forEachIndexed { i, dbm ->
        if (dbm != null) {
            val x = size.width * (i + BOARD_HISTORY - history.size) / (BOARD_HISTORY - 1)
            if (drawing) path.lineTo(x, y(dbm)) else path.moveTo(x, y(dbm))
        }
        drawing = dbm != null
    }
    drawPath(path, Bright, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

private fun BoardState.title() = when (this) {
    BoardState.Unplugged -> "보드를 꽂아 주세요"
    BoardState.WrongPort -> "다른 단자에 꽂혔습니다"
    BoardState.NeedsPermission -> "USB 사용을 허용해 주세요"
    BoardState.Silent -> "보드의 응답을 기다리는 중"
    is BoardState.Failed -> "보드와 연결하지 못했습니다"
    is BoardState.Searching -> if (band == BoardBand.BLE) "블루투스 신호가 없습니다" else "핫스팟을 찾는 중"
    is BoardState.Hearing -> if (now == null) "신호가 끊겼습니다" else "감시 중"
}

private fun BoardState.help() = when (this) {
    BoardState.Unplugged -> "데이터가 되는 USB-C 케이블로 ESP32를 휴대폰에 꽂으세요"
    BoardState.WrongPort -> "보드에서 USB라고 적힌 단자를 쓰세요"
    BoardState.NeedsPermission -> "허용해야 보드의 값을 읽을 수 있습니다"
    BoardState.Silent -> "대역을 바꾸면 몇 초 걸립니다. 계속 이러면 보드에 최신 hotspot_alarm 펌웨어를 넣어 주세요"
    is BoardState.Failed -> "$reason. 다시 연결하는 중입니다"
    is BoardState.Searching -> if (band == BoardBand.BLE) "들리지 않아도 이어폰이 없다는 뜻은 아닙니다" else if (ssid.isNullOrBlank()) "미등록 2.4GHz 신호를 찾는 중입니다" else "$ssid 핫스팟이 켜져 있고 2.4GHz인지 확인하세요"
    is BoardState.Hearing -> if (band == BoardBand.BLE) {
        "가장 센 기기: ${name ?: "이름 없음"}, 들리는 기기 ${devices ?: 0}대"
    } else if (ssid.isNullOrBlank()) {
        val label = name?.let { "$it · " }.orEmpty()
        "${label}미등록 신호 채널 $channel, 들리는 기기 ${devices ?: 0}대, 지연 %.1f초".format((heardMsAgo + lateMs) / 1000.0).trim()
    } else {
        "$ssid 채널 $channel, 지연 %.1f초".format((heardMsAgo + lateMs) / 1000.0).trim()
    }
}
