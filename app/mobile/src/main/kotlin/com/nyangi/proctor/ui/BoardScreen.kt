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
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.Arrival
import com.nyangi.proctor.core.SurveyState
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
private const val SWITCHING = "대역을 바꾸는 중"
private val DISTANCES = listOf(1, 2, 3, 5, 8)

/** USB로 꽂은 ESP32가 듣는 신호. 기준보다 센 기기가 있으면 지금 확인할 일이라 분홍이다. */
@Composable
fun BoardScreen(panel: BoardPanel, onBack: () -> Unit, modifier: Modifier = Modifier) = Column(modifier.fillMaxSize()) {
    TopBar("신호 감시", onBack)
    // 보드의 값은 초당 수십 번 바뀐다. 그 값을 읽는 것은 따로 떼어 나머지를 다시 그리지 않게 한다.
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        Now(panel)
        History(panel)
        panel.cue?.let { CueNotice(it, panel.target, !panel.busy, panel::listenTo) }
        Bands(panel.target.band, !panel.busy, panel::listenTo)
        if (panel.target.focus != null) Followed(panel) else {
            Register(panel)
            Near(panel)
        }
        Threshold(panel.target, panel::alertFrom)
        if (panel.target.focus != null) Distances(panel)
    }
}

@Composable
private fun Now(panel: BoardPanel) {
    val state = panel.state
    val now = state.now
    val alarm = now?.alarm == true
    Column(Modifier.fillMaxWidth().background(if (alarm) Warm else Night).padding(horizontal = EdgePadding, vertical = 12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Big(now?.rssiDbm?.toString() ?: "--", 88.dp, if (alarm) Now else Bright, Modifier.alignBy(LastBaseline))
            Column(Modifier.alignBy(LastBaseline)) {
                Big("dBm", 24.dp)
                if (now != null) Big(if (alarm) "가까움" else "감시 중", 28.dp)
            }
        }
        val switching = panel.switching
        if (now == null) Sentence(if (switching) SWITCHING else state.title(panel.target.focus != null), style = MaterialTheme.typography.titleLarge)
        Hint(if (alarm) "기준보다 셉니다. 시험에 썼다는 뜻은 아닙니다" else if (now == null && switching) "보드가 다시 켜지느라 몇 초 걸립니다" else state.help(panel.target.focus != null))
    }
    if (state == BoardState.NeedsPermission) MainButton("USB 사용 허용", panel::askPermission, Modifier.fillMaxWidth().padding(horizontal = EdgePadding))
}

@Composable
private fun History(panel: BoardPanel) {
    Graph(panel.history, panel.target.alertDbm, Modifier.fillMaxWidth().height(150.dp).padding(horizontal = EdgePadding, vertical = 8.dp))
    Hint("최근 20초. 점선은 경보 기준", Modifier.padding(horizontal = EdgePadding))
}

/** 다른 화면을 보는 동안에도 보드의 값과 경보를 알리는 줄. 누르면 감시 화면이 열린다. */
@Composable
fun BoardBar(panel: BoardPanel, onOpen: () -> Unit) {
    val now = panel.state.now
    val alarm = now?.alarm == true
    val following = panel.target.focus != null
    val thing = if (following) "추적하는 기기" else if (panel.target.band == BoardBand.BLE) "블루투스 신호" else "2.4GHz 신호"
    val cueSuffix = panel.cue?.let { c -> c.channel?.let { " · ${it}번 채널" } ?: " · 자동 전환" }.orEmpty()
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = "신호 감시 열기", onClick = onOpen).background(if (alarm) Warm else Cell)
            .heightIn(min = 48.dp).padding(start = EdgePadding, end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            (if (now == null) "신호 감시: ${if (panel.switching) SWITCHING else panel.state.title(following)}" else if (alarm) "${thing}가 가까이 있음" else if (following) "기기 하나만 추적 중" else "$thing 감시 중") + cueSuffix,
            Modifier.weight(1f),
            color = if (alarm) Now else Bright,
            style = MaterialTheme.typography.titleMedium,
        )
        if (now != null) Text("${now.rssiDbm} dBm", color = if (alarm) Now else Bright, style = MaterialTheme.typography.titleMedium)
        Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
    }
}

/** 서버(HackRF)가 보낸 추천 대역·채널 안내. */
@Composable
private fun CueNotice(cue: BoardCue, target: BoardTarget, enabled: Boolean, onBand: (BoardBand) -> Unit) {
    val matched = target.band == cue.band
    Row(
        Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 6.dp).background(Cell).padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(cue.label, color = Bright, style = MaterialTheme.typography.titleMedium)
            Hint(if (matched && target.cueChannel > 0) "보드가 ${target.cueChannel}번 채널만 듣고 있습니다. 위치를 재는 동안에는 모든 채널을 듣습니다" else if (matched) "보드가 이 대역을 듣고 있습니다" else "보드는 다른 대역을 듣는 중입니다")
        }
        if (!matched) SideButton("맞추기", { onBand(cue.band) }, enabled = enabled)
    }
}

/** 보드가 들을 대역. 바꾸면 보드가 다시 켜지느라 몇 초 걸린다. */
@Composable
private fun Bands(band: BoardBand, enabled: Boolean, onBand: (BoardBand) -> Unit) {
    SectionTitle("감지할 대역")
    if (!enabled) Hint("재거나 등록하는 동안에는 바꿀 수 없습니다", Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 4.dp))
    for (one in BoardBand.entries) {
        val on = one == band
        LineRow(Modifier.selectable(on, enabled, Role.RadioButton) { if (!on) onBand(one) }.background(if (on) Cell else Night)) {
            RadioDot(on)
            Column(Modifier.weight(1f)) {
                Text(if (one == BoardBand.BLE) "블루투스 (BLE)" else "2.4GHz Wi-Fi · 핫스팟", style = MaterialTheme.typography.titleMedium)
                Hint(if (one == BoardBand.BLE) "주소가 저절로 바뀌는 기기가 많습니다. 신호를 내지 않는 이어폰은 잡히지 않습니다" else "이름과 상관없이 등록하지 않은 신호를 모두 듣습니다. 5GHz로 켠 핫스팟은 잡히지 않습니다")
            }
        }
    }
}

/** 하나를 골라 추적할 수 있는 기기. 교실에서는 백 대가 넘게 들려서 볼 만한 것만 있다. */
@Composable
private fun Near(panel: BoardPanel) {
    val ble = panel.target.band == BoardBand.BLE
    SectionTitle("하나만 추적하기")
    Hint(
        if (panel.near.isEmpty()) "들리는 기기가 있으면 여기에 나옵니다" else if (ble) "고르면 다른 기기는 듣지 않습니다" else "고르면 그 핫스팟만 훨씬 자주 듣습니다. 다른 기기는 듣지 않습니다",
        Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 4.dp),
    )
    for (one in panel.near) key(one.id) {
        LineRow(Modifier.clickable(!panel.busy, onClickLabel = "하나만 추적하기", role = Role.Button) { panel.follow(one.id) }) {
            Column(Modifier.weight(1f)) {
                Text(deviceTitle(one.name, ble), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Hint(listOfNotNull(one.arrival?.takeIf { !ble }?.word, signalLine(ble, one.channel, one.rssiDbm)).joinToString(", "), color = if (one.arrival == Arrival.NEW) Bright else Dim)
            }
            Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
        }
    }
}

@Composable
private fun Followed(panel: BoardPanel) {
    SectionTitle("하나만 추적하는 중")
    LineRow(Modifier.background(Cell)) {
        Column(Modifier.weight(1f)) {
            Text(deviceTitle(panel.focusName, panel.target.band == BoardBand.BLE), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Hint("다른 기기가 가까이 있어도 울리지 않습니다")
        }
        SideButton("모두 듣기", { panel.follow(null) }, enabled = !panel.busy)
    }
}

/** 찾는 것은 등록하지 않은 신호다. 원래 있던 공유기를 먼저 등록해야 새로 켜진 것이 드러난다. */
@Composable
private fun Register(panel: BoardPanel) {
    val ble = panel.target.band == BoardBand.BLE
    val count = panel.registered
    SectionTitle(if (count > 0) "등록해서 뺀 기기 ${count}대" else if (ble) "원래 있던 기기 등록" else "주변 공유기 등록")
    Hint(
        when {
            panel.registering -> "10초 동안 들리는 것을 모두 등록합니다. 찾을 기기는 꺼 두세요"
            ble -> "이 휴대폰도 블루투스 신호를 냅니다. 찾을 기기를 끄고 누르세요. 주소가 바뀌는 기기는 15분쯤 뒤 다시 잡힐 수 있습니다"
            count > 0 -> "등록한 것은 경보와 위치 찾기에서 뺍니다. 다른 자리에서 한 번 더 누르면 더해집니다"
            else -> "시험 전에 찾을 기기를 끄고 누르세요. 등록하지 않으면 학교 와이파이에도 경보가 울립니다"
        },
        Modifier.padding(horizontal = EdgePadding),
        if (panel.registering) Bright else Dim,
    )
    Row(Modifier.padding(horizontal = EdgePadding, vertical = 10.dp), Arrangement.spacedBy(10.dp)) {
        val listening = panel.state is BoardState.Hearing || panel.state is BoardState.Searching
        val word = if (panel.registering) "듣는 중" else if (count > 0) "더 등록하기" else "지금 들리는 것 등록"
        if (count > 0) SideButton(word, { panel.skipNearby(true) }, Modifier.weight(2f), !panel.busy && listening)
        else MainButton(word, { panel.skipNearby(true) }, Modifier.weight(2f), !panel.busy && listening)
        SideButton("모두 지우기", { panel.skipNearby(false) }, Modifier.weight(1f), !panel.busy && listening)
    }
}

@Composable
private fun Threshold(target: BoardTarget, onAlert: (Int) -> Unit) {
    var level by remember(target.alertDbm) { mutableFloatStateOf(target.alertDbm.toFloat()) }
    SectionTitle("경보 기준 ${level.roundToInt()} dBm")
    Column(Modifier.padding(horizontal = EdgePadding)) {
        Slider(
            level,
            { level = it },
            Modifier.semantics { contentDescription = "경보 기준" },
            valueRange = WEAK..STRONG,
            onValueChangeFinished = { onAlert(level.roundToInt()) },
        )
        Hint("왼쪽으로 옮기면 더 멀리서도 울립니다")
    }
}

/** 추적하는 기기를 거리마다 재고, 고른 거리의 세기를 경보 기준으로 쓴다. */
@Composable
private fun Distances(panel: BoardPanel) {
    val measuring = panel.measuring
    val heard by remember(panel) { derivedStateOf { panel.state.now != null } }
    SectionTitle("거리별로 재기")
    Hint(
        panel.message ?: if (measuring != null) "${measuring}m 재는 중. ${SurveyState.SECONDS}초 동안 그대로 서 있으세요" else "추적하는 기기에서 그만큼 떨어져 서서 재기를 누르세요",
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
            SideButton(if (found == null) "재기" else "다시", { panel.measure(meters) }, enabled = heard && !panel.busy)
            if (found != null) MainButton(if (on) "경보 기준" else "여기부터 경보", { panel.alertFrom(found.median) }, enabled = !on)
        }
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

private fun BoardState.title(following: Boolean) = when (this) {
    BoardState.Unplugged -> "보드를 꽂아 주세요"
    BoardState.WrongPort -> "다른 단자에 꽂혔습니다"
    BoardState.NeedsPermission -> "USB 사용을 허용해 주세요"
    BoardState.Silent -> "보드의 응답을 기다리는 중"
    BoardState.Outdated -> "보드의 펌웨어가 예전 것입니다"
    is BoardState.Failed -> "보드와 연결하지 못했습니다"
    is BoardState.Searching -> if (following) "추적하는 기기를 찾는 중" else if (leftOut > 0) "등록한 것 말고는 아직 없습니다" else "아직 들리는 기기가 없습니다"
    is BoardState.Hearing -> if (now == null) "신호가 끊겼습니다" else "감시 중"
}

private fun BoardState.help(following: Boolean) = when (this) {
    BoardState.Unplugged -> "데이터가 되는 USB-C 케이블로 ESP32를 휴대폰에 꽂으세요"
    BoardState.WrongPort -> "보드에서 USB라고 적힌 단자를 쓰세요"
    BoardState.NeedsPermission -> "허용해야 보드의 값을 읽을 수 있습니다"
    BoardState.Silent -> "계속 이러면 보드에 최신 hotspot_alarm 펌웨어를 넣어 주세요"
    BoardState.Outdated -> "최신 hotspot_alarm 펌웨어를 넣어야 주변 기기를 모두 들을 수 있습니다"
    is BoardState.Failed -> "$reason. 다시 연결하는 중입니다"
    is BoardState.Searching -> "들리지 않아도 기기가 없다는 뜻은 아닙니다"
    is BoardState.Hearing -> {
        val who = deviceTitle(name, band == BoardBand.BLE)
        val late = "지연 %.1f초".format((heardMsAgo + lateMs) / 1000.0)
        if (following) listOfNotNull(who, channel.takeIf { it > 0 }?.let { "${it}번 채널" }, late).joinToString(", ")
        else "가장 센 기기: $who, 들리는 기기 ${devices ?: 1}대"
    }
}
