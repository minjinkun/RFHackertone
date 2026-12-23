package com.nyangi.proctor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.Arrival
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.FoundDevice
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.data.CIRCLE_CHANCE
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.place.UNKNOWN_PLACE
import com.nyangi.proctor.place.searchBand
import com.nyangi.proctor.route.RouteRequest
import com.nyangi.proctor.route.planRoute
import com.nyangi.proctor.route.podiumPoint
import com.nyangi.proctor.scan.BoardBand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** [stop]은 지금 재거나 다음에 잴 지점이다. */
fun SurveyState.readout(stop: Int?): Readout = when {
    problem != null -> problem.readout()
    measuring != null -> Readout("${measuring + 1}번", "재는 중", "멈춰 있기")
    stop == null -> Readout("${stops.size}곳", "모두", "쟀습니다")
    stop in measured -> Readout("${stop + 1}번", "지점으로", "다시 가기")
    else -> Readout("${stop + 1}번", "지점으로", "이동")
}

/** 교실 밖일 확률이 더 크면 위치를 믿지 않는다. */
val FoundDevice.isOutside get() = outsideChance > 0.5

/** 자리를 이벤트에 붙일 수 있는지. */
internal val FoundDevice.canPin get() = !isOutside && place.center != null

val FoundDevice.kind get() = if (bluetooth) "블루투스" else "Wi-Fi"
val FoundDevice.title get() = deviceTitle(name, bluetooth)

/** 기기가 알린 이름. 숨긴 기기는 어떤 신호인지만 쓴다. */
fun deviceTitle(name: String?, bluetooth: Boolean) = name?.takeIf(String::isNotBlank) ?: "이름 없는 ${if (bluetooth) "블루투스" else "Wi-Fi"} 기기"

/** 이름이 같거나 없는 기기를 가릴 수 있게 채널도 쓴다. */
fun signalLine(bluetooth: Boolean, channel: Int?, dbm: Int) = "${if (bluetooth) "블루투스" else channel?.let { "${it}번 채널" } ?: "Wi-Fi"}, $dbm dBm"

/** 시험 전 점검에 비추어 본 말. */
val Arrival.word
    get() = when (this) {
        Arrival.NEW -> "점검 뒤 새로 나타남"
        Arrival.BEFORE -> "점검 때도 있었음"
        Arrival.UNKNOWN -> "점검 때 있었는지 모름"
    }

/** 고른 기기를 두고 넘겨짚지 않게 하는 말. 원래 있던 기기도 안전하다고 하지 않는다. */
private val FoundDevice?.caution
    get() = when (this?.arrival) {
        null -> "신호가 잡혔을 뿐, 시험에 썼다는 뜻은 아닙니다."
        Arrival.NEW -> "점검 뒤에 나타났을 뿐, 시험에 썼다는 뜻은 아닙니다."
        Arrival.BEFORE -> "점검 때 이미 켜 둔 학생 기기일 수 있지만, 시험에 썼다는 뜻은 아닙니다."
        Arrival.UNKNOWN -> "새로 나타난 기기인지 알 수 없고, 시험에 썼다는 뜻도 아닙니다."
    }

/** 감독 화면의 분홍 범위는 서버가 준 95%다. 재서 그린 원은 기준이 달라서 숫자를 함께 쓴다. */
internal val FoundDevice?.note
    get() = listOfNotNull(
        "흰 원 안에 있을 가능성 약 ${(CIRCLE_CHANCE * 100).toInt()}%.".takeIf { this != null && !isOutside && place.outline.isNotEmpty() },
        caution,
    ).joinToString(" ")

val FoundDevice.whereWord get() = if (isOutside) "교실 밖일 수 있음" else place.label

/**
 * ESP32를 꽂은 휴대폰을 들고 지점을 돌며 주변 기기의 위치를 찾는다. 걷는 동안 힐끗 보므로 지금 할 일 하나만 크게 쓴다.
 *
 * [monitor]의 지금 확인할 이벤트는 이 화면을 보는 동안에도 놓치지 않게 알린다. [onPin]에는 이벤트 ID와 고른 기기를 넘긴다.
 */
@Composable
fun SurveyScreen(
    layout: ClassroomLayout,
    survey: SurveyState,
    monitor: MonitorState?,
    onMeasure: (Int) -> Unit,
    onPin: (String, FoundDevice) -> Unit,
    onRecheck: () -> Unit,
    onEnd: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    clock: () -> Long = System::currentTimeMillis,
    /** 이 경고에 맞춰 다시 시작한다. */
    onSearch: (RfEvent) -> Unit = {},
) {
    var picked by rememberSaveable { mutableStateOf<Int?>(null) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var ending by rememberSaveable { mutableStateOf(false) }
    var pinning by rememberSaveable { mutableStateOf(false) }
    val waiting = monitor?.toCheck.orEmpty().size
    val stop = survey.measuring ?: picked ?: survey.next
    val device = survey.devices.firstOrNull { it.key == chosen } ?: survey.devices.firstOrNull()
    val pinnable = monitor?.pinnable.orEmpty()
    // 붙일 이벤트가 있고 고른 기기의 자리를 알 때만 버튼이 나온다. 이벤트가 하나면 묻지 않고 붙인다.
    val pin = if (device == null || !device.canPin || pinnable.isEmpty()) null else {
        { pinnable.singleOrNull()?.let { onPin(it.eventId, device) } ?: run { pinning = true } }
    }
    val elapsed = elapsedSeconds(survey.measuring != null, survey.startedAt, clock)
    val route by produceState(emptyList<GridPoint>(), layout, survey.stops) {
        value = withContext(Dispatchers.Default) { planRoute(RouteRequest(layout, 0, layout.podiumPoint, survey.stops)).points }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val short = maxHeight < 700.dp
        val scale = LocalDensity.current.fontScale
        val lines = linesUnder(maxWidth)
        // 걷는 동안 번호를 찾아 보므로, 기기 목록과 알림 줄이 나와도 구조도는 움직이지 않는다.
        val around = 56.dp + topHeight(maxWidth, lines) + 16.dp + 82.dp + 48.dp * scale + (if (short || scale > 1.15f) 124.dp else 196.dp) * scale
        val mapHeight = layout.mapHeight(maxWidth - 24.dp, maxHeight - around)
        val notice = @Composable { if (waiting > 0) Notice(checkWord(waiting), now = monitor?.connection != Connection.LOST, onBack, tag = monitor?.sourceTag()) }
        Column {
            TopBar("기기 위치 찾기", onBack) {
                TextButton({ if (survey.measured.isEmpty()) onEnd() else ending = true }, Modifier.heightIn(min = 48.dp)) {
                    Text("끝내기", style = MaterialTheme.typography.labelLarge)
                }
            }
            Column(Modifier.padding(top = 6.dp, bottom = 12.dp)) {
                val readout = survey.readout(stop)
                ReadoutRow(readout, listOf(readout.big, readout.side, readout.request).filter(String::isNotEmpty).joinToString(" "), elapsed.takeIf { survey.measuring != null }, now = false)
                Hint(guide(survey, stop, elapsed), Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp).heightIn(min = linesHeight(lines)), if (survey.error != null) Bright else Dim)
            }
            MeasureLine(survey.measuring != null, elapsed, SurveyState.SECONDS)
            survey.problem?.let {
                notice()
                if (survey.measured.isEmpty()) Goal(survey, monitor, onSearch)
                Problem(it, onRecheck, Modifier.weight(1f))
                return@Column
            }
            SeatMap(
                layout,
                listOfNotNull(device?.takeIf { !it.isOutside }?.spot()),
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp).height(mapHeight),
                zoomable = true,
                walk = Walk(survey.stops, route, survey.measured, stop, surveying = true),
                others = survey.devices.filter { it != device && !it.isOutside }.mapNotNull { it.place.center },
                onStop = { if (survey.measuring == null) picked = it.takeIf { i -> i != survey.next } },
            )
            notice()
            Column(Modifier.weight(1f).padding(top = if (waiting > 0) 8.dp else 0.dp)) { Found(survey, monitor, device, onSearch) { chosen = it.key } }
            Row(Modifier.padding(horizontal = EdgePadding, vertical = 12.dp), Arrangement.spacedBy(10.dp)) {
                val wide = Modifier.weight(2f).heightIn(min = 58.dp)
                val side = Modifier.weight(1.4f).heightIn(min = 58.dp)
                when {
                    survey.measuring != null -> MainButton("재는 중", {}, wide, enabled = false)
                    // 다 쟀으면 자리를 붙이는 것이 다음 할 일이다.
                    stop == null && pin != null -> {
                        MainButton("이벤트에 자리 붙이기", pin, wide)
                        SideButton("감독 화면으로", onBack, side)
                    }
                    stop == null -> MainButton("감독 화면으로", onBack, wide)
                    else -> {
                        MainButton(if (stop in survey.measured) "여기서 다시 재기" else "여기서 재기", { picked = null; onMeasure(stop) }, wide)
                        if (picked != null) SideButton("취소", { picked = null }, side)
                        else if (pin != null) SideButton("자리 붙이기", pin, side)
                    }
                }
            }
        }
    }

    if (pinning && monitor != null && device != null && pinnable.isNotEmpty()) {
        PickEvent(device, monitor, pinnable, { pinning = false }) { pinning = false; onPin(it.eventId, device) }
    }
    if (ending) Ask("재기를 끝낼까요?", "${survey.measured.size}곳에서 잰 값과 찾은 기기 위치가 사라집니다. 뒤로 가면 남겨 두고 나중에 이어서 잴 수 있습니다.", { ending = false }) {
        MainButton("끝내고 지우기", { ending = false; onEnd() }, Modifier.fillMaxWidth())
    }
}

/** 잰 자리를 붙일 이벤트를 고른다. 진행 중인 것이 먼저다. */
@Composable
internal fun PickEvent(device: FoundDevice, monitor: MonitorState, events: List<RfEvent>, onCancel: () -> Unit, onPick: (RfEvent) -> Unit) = Ask(
    "어느 이벤트의 자리인가요?",
    "고른 기기는 ${device.place.label}에 있는 것으로 보입니다. 붙여도 그 신호를 낸 기기로 확인된 것은 아닙니다.",
    onCancel,
) {
    val (active, ended) = events.partition { it.status == EventStatus.ACTIVE }
    Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
        for (event in active.byUrgency() + ended.sortedByDescending { it.endedAt ?: it.updatedAt }) {
            val place = monitor.places[event.eventId]
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = "이 이벤트에 붙이기", role = Role.Button) { onPick(event) }.heightIn(min = 60.dp).padding(vertical = 8.dp),
                Arrangement.spacedBy(14.dp),
                Alignment.CenterVertically,
            ) {
                Level(event.state)
                Column(Modifier.weight(1f)) {
                    Text(event.title(place), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val time = if (event.status == EventStatus.ACTIVE) "${lengthOf(event.durationSeconds.toLong())}째" else "${ago(monitor.now, (event.endedAt ?: event.updatedAt).toEpochMilli())}에 끝남"
                    val last = if (event.isPlaceUnknown(place)) UNKNOWN_PLACE else bandWord(event.bandName)
                    Hint("${event.state.word}, $time, $last" + if (place?.pinned == true) ". 붙인 자리를 바꿉니다" else "")
                }
                Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
            }
        }
    }
}

private fun guide(survey: SurveyState, stop: Int?, elapsed: Long): String = when {
    survey.problem != null -> "풀리면 바로 잴 수 있습니다"
    survey.measuring != null && elapsed < SurveyState.SECONDS -> standStill(SurveyState.SECONDS)
    survey.measuring != null -> "위치를 계산하는 중입니다"
    survey.error != null -> survey.error
    stop == null -> listOfNotNull(survey.count, "지점을 누르면 다시 잽니다").joinToString(". ")
    survey.measured.isEmpty() -> "구조도에서 희게 칠한 번호에 서서 재기를 누르세요"
    // 두 번째부터는 큰 글자로 충분하다.
    else -> survey.count.orEmpty()
}

/** 고른 것 말고는 구조도에 점으로만 나오므로 모두 몇 대인지 알린다. */
private val SurveyState.count
    get() = devices.size.takeIf { it > 0 }?.let { "기기 ${it}대 찾음, 교실 안 ${devices.count { d -> !d.isOutside }}대" }

/** 구조도에 그릴 위치. 확인할 이벤트가 아니므로 분홍과 빨강을 쓰지 않는다. */
internal fun FoundDevice.spot() = Spot(key, RfState.NORMAL, place, current = true, reviewed = true, note = null, found = true)

/** 찾은 기기. 고른 것을 구조도에 그린다. */
@Composable
private fun Found(survey: SurveyState, monitor: MonitorState?, selected: FoundDevice?, onSearch: (RfEvent) -> Unit, onSelect: (FoundDevice) -> Unit) {
    val left = SurveyState.MIN_STOPS - survey.measured.size
    if (left > 0) return Column {
        Hint("${left}곳${if (survey.measured.isEmpty()) "을" else " 더"} 재면 기기의 위치가 나옵니다", Modifier.padding(horizontal = EdgePadding))
        if (survey.measured.isEmpty()) Goal(survey, monitor, onSearch)
    }
    FoundList(survey.devices, selected, selected.note, onSelect)
}

/** 재기 전에 무엇을 왜 듣는지, 무엇은 못 듣는지 알린다. */
@Composable
private fun Goal(survey: SurveyState, monitor: MonitorState?, onSearch: (RfEvent) -> Unit) = LineRow {
    val listening = survey.listening
    // 서버는 경고 중에도 추정을 바꾼다. 핫스팟으로 알고 왔는데 그사이 블루투스라고 하면 재기 전에 바꿀 수 있게 한다.
    val other = monitor?.toCheck.orEmpty().byUrgency().firstOrNull()
        ?.takeIf { it.eventId != survey.search?.eventId && it.isPlaceUnknown(monitor?.places?.get(it.eventId)) && it.searchBand.board.let { band -> band != null && band != listening.band } }
    Column(Modifier.weight(1f)) {
        val title = if (listening.focus != null) deviceTitle(listening.name, listening.band == BoardBand.BLE) else listening.band.goal
        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (other != null) Hint("지금 확인할 경고는 ${other.signalWord()}입니다", color = Bright)
        else Hint(listOfNotNull(if (listening.focus != null) "신호 감시에서 이 기기만 듣게 했습니다" else survey.reason(), listening.band.limit).joinToString(". "))
    }
    if (other != null) SideButton("경고에 맞추기", { onSearch(other) })
}

@Composable
internal fun FoundList(devices: List<FoundDevice>, selected: FoundDevice?, note: String, onSelect: (FoundDevice) -> Unit) {
    if (devices.isEmpty()) return Column(Modifier.padding(horizontal = EdgePadding)) {
        Sentence("위치를 구할 만큼 들린 기기가 없습니다", style = MaterialTheme.typography.titleMedium)
        Hint("같은 기기가 ${SurveyState.MIN_STOPS}곳 넘게 들려야 합니다. 기기가 없다는 뜻은 아닙니다")
    }
    Hint(note, Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 6.dp))
    LazyColumn(Modifier.fillMaxWidth()) {
        items(devices, key = { it.key }) { DeviceRow(it, it == selected) { onSelect(it) } }
    }
}

@Composable
internal fun RadioDot(on: Boolean) = Canvas(Modifier.size(18.dp)) {
    drawCircle(if (on) Bright else Frame, size.width / 2 - 1.dp.toPx(), style = Stroke(2.dp.toPx()))
    if (on) drawCircle(Bright, size.width / 4)
}

@Composable
internal fun DeviceRow(device: FoundDevice, on: Boolean, onClick: () -> Unit) =
    LineRow(Modifier.selectable(on, role = Role.RadioButton, onClick = onClick).background(if (on) Cell else Night)) {
        RadioDot(on)
        Column(Modifier.weight(1f)) {
            Text(device.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // 점검했으면 신호 세기보다 그때도 있었는지가 먼저다. 새로 나타난 것만 밝게 쓴다.
            val arrival = device.arrival
            if (arrival == null) Hint(signalLine(device.bluetooth, device.channel, device.strongestDbm))
            else Hint("${arrival.word}, ${device.kind}", color = if (arrival == Arrival.NEW) Bright else Dim)
        }
        Sentence(
            device.whereWord,
            Modifier.widthIn(max = 132.dp),
            if (device.isOutside) Dim else Bright,
            MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.End),
        )
    }
