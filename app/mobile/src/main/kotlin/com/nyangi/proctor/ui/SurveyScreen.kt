package com.nyangi.proctor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.FoundDevice
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.route.RouteRequest
import com.nyangi.proctor.route.planRoute
import com.nyangi.proctor.route.podiumPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** [stop]은 지금 재거나 다음에 잴 지점이다. */
fun SurveyState.readout(stop: Int?): Readout = when {
    problem == MeterProblem.PERMISSION -> Readout("권한", request = "필요")
    problem == MeterProblem.NO_HOTSPOT -> Readout("신호", request = "없음")
    problem == MeterProblem.WRONG_BAND -> Readout("대역", request = "바꾸기")
    problem != null -> Readout("보드", request = "필요")
    measuring != null -> Readout("${measuring + 1}번", "재는 중", "멈춰 있기")
    stop == null -> Readout("${stops.size}곳", "모두", "쟀습니다")
    stop in measured -> Readout("${stop + 1}번", "지점으로", "다시 가기")
    else -> Readout("${stop + 1}번", "지점으로", "이동")
}

/** 교실 밖일 확률이 더 크면 위치를 믿지 않는다. */
val FoundDevice.isOutside get() = outsideChance > 0.5

val FoundDevice.kind get() = if (bluetooth) "블루투스" else "Wi-Fi"
val FoundDevice.title get() = name?.takeIf(String::isNotBlank) ?: "이름 없는 $kind 기기"
val FoundDevice.whereWord get() = if (isOutside) "교실 밖일 수 있음" else place.label

/**
 * ESP32를 꽂은 휴대폰을 들고 지점을 돌며 핫스팟의 위치를 찾는다. 걷는 동안 힐끗 보므로 지금 할 일 하나만 크게 쓴다.
 *
 * [waiting]은 확인 전 이벤트의 수다. 이 화면을 보는 동안에도 놓치지 않게 알린다.
 */
@Composable
fun SurveyScreen(
    layout: ClassroomLayout,
    survey: SurveyState,
    waiting: Int,
    onMeasure: (Int) -> Unit,
    onRecheck: () -> Unit,
    onEnd: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    clock: () -> Long = System::currentTimeMillis,
    onWalk: (() -> Unit)? = null,
) {
    var picked by rememberSaveable { mutableStateOf<Int?>(null) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var ending by rememberSaveable { mutableStateOf(false) }
    val stop = survey.measuring ?: picked ?: survey.next
    val device = survey.devices.firstOrNull { it.key == chosen } ?: survey.devices.firstOrNull()
    val elapsed = elapsedSeconds(survey, clock)
    val route by produceState(emptyList<GridPoint>(), layout, survey.stops) {
        value = withContext(Dispatchers.Default) { planRoute(RouteRequest(layout, 0, layout.podiumPoint, survey.stops)).points }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val short = maxHeight < 700.dp
        Column {
            TopBar("핫스팟 위치 찾기", onBack) {
                TextButton({ if (survey.measured.isEmpty()) onEnd() else ending = true }, Modifier.heightIn(min = 48.dp)) {
                    Text("끝내기", style = MaterialTheme.typography.labelLarge)
                }
            }
            Waiting(waiting, onBack)
            Column(Modifier.padding(top = 6.dp, bottom = 12.dp)) {
                val readout = survey.readout(stop)
                ReadoutRow(readout, listOf(readout.big, readout.side, readout.request).filter(String::isNotEmpty).joinToString(" "), elapsed.takeIf { survey.measuring != null }, now = false)
                Hint(guide(survey, stop, elapsed), Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp), if (survey.error != null) Bright else Dim)
            }
            if (survey.measuring != null) {
                LinearProgressIndicator({ elapsed / SurveyState.SECONDS.toFloat() }, Modifier.fillMaxWidth(), color = Bright, trackColor = Cell, gapSize = 0.dp, drawStopIndicator = {})
            } else {
                HorizontalDivider(Modifier.padding(horizontal = EdgePadding), color = Rule)
            }
            survey.problem?.let {
                Problem(it, onRecheck, Modifier.weight(1f))
                return@Column
            }
            SeatMap(
                layout,
                listOfNotNull(device?.takeIf { !it.isOutside }?.spot()),
                Modifier.weight(1f).fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
                zoomable = true,
                walk = Walk(survey.stops, route, survey.measured, stop, surveying = true),
                onStop = { if (survey.measuring == null) picked = it.takeIf { i -> i != survey.next } },
            )
            Found(survey, device, short) { chosen = it.key }
            Row(Modifier.padding(horizontal = EdgePadding, vertical = 12.dp), Arrangement.spacedBy(10.dp)) {
                val wide = Modifier.weight(2f).heightIn(min = 58.dp)
                when {
                    survey.measuring != null -> MainButton("재는 중", {}, wide, enabled = false)
                    stop == null -> MainButton("감독 화면으로", onBack, wide)
                    else -> {
                        MainButton(if (stop in survey.measured) "여기서 다시 재기" else "여기서 재기", { picked = null; onMeasure(stop) }, wide)
                        if (picked == null && survey.measured.isEmpty() && onWalk != null) SideButton("걸으면서 재기", onWalk, Modifier.weight(1.4f).heightIn(min = 58.dp))
                        if (picked != null) SideButton("취소", { picked = null }, Modifier.weight(1f).heightIn(min = 58.dp))
                    }
                }
            }
        }
    }

    if (ending) Ask("측정을 끝낼까요?", "${survey.measured.size}곳에서 잰 값과 찾은 기기 위치가 사라집니다. 뒤로 가면 남겨 두고 나중에 이어서 잴 수 있습니다.", { ending = false }) {
        MainButton("끝내고 지우기", { ending = false; onEnd() }, Modifier.fillMaxWidth())
    }
}

/** 재는 화면을 보는 동안에도 이벤트를 놓치지 않게 알린다. */
@Composable
internal fun Waiting(waiting: Int, onBack: () -> Unit) {
    if (waiting > 0) Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = "감독 화면으로", onClick = onBack).background(Cell).heightIn(min = 48.dp).padding(start = EdgePadding, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("확인 전 이벤트 ${waiting}건", Modifier.weight(1f), color = Now, style = MaterialTheme.typography.titleMedium)
        Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
    }
}

/** 재기 시작한 뒤 지난 시간(초). 재지 않을 때는 0이다. */
@Composable
private fun elapsedSeconds(survey: SurveyState, clock: () -> Long): Long {
    var now by remember { mutableLongStateOf(clock()) }
    LaunchedEffect(survey.measuring, survey.startedAt) {
        while (survey.measuring != null) {
            now = clock()
            delay(250)
        }
    }
    val from = survey.startedAt ?: return 0
    return if (survey.measuring == null) 0 else ((now - from) / 1000).coerceAtLeast(0)
}

private fun guide(survey: SurveyState, stop: Int?, elapsed: Long): String = when {
    survey.problem != null -> "풀리면 바로 잴 수 있습니다"
    survey.measuring != null && elapsed < SurveyState.SECONDS -> "이 자리에 가만히 서 있어 주세요. ${SurveyState.SECONDS}초 걸립니다"
    survey.measuring != null -> "위치를 계산하는 중입니다"
    survey.error != null -> survey.error
    stop == null -> "구조도의 지점을 누르면 다시 잴 수 있습니다"
    else -> "구조도에서 희게 칠한 번호에 서서 재기를 누르세요"
}

/** 구조도에 그릴 위치. 확인할 이벤트가 아니므로 분홍과 빨강을 쓰지 않는다. */
internal fun FoundDevice.spot() = Spot(key, RfState.NORMAL, place, current = true, reviewed = true, note = null, found = true)

/** 찾은 기기. 고른 것을 구조도에 그린다. */
@Composable
private fun Found(survey: SurveyState, selected: FoundDevice?, short: Boolean, onSelect: (FoundDevice) -> Unit) {
    val left = SurveyState.MIN_STOPS - survey.measured.size
    if (left > 0) return Hint("${SurveyState.MIN_STOPS}곳을 재면 기기의 위치가 나옵니다" + if (survey.measured.isEmpty()) "" else ". ${left}곳 남았습니다", Modifier.padding(horizontal = EdgePadding))
    if (survey.devices.isEmpty()) return Column(Modifier.padding(horizontal = EdgePadding)) {
        Sentence("위치를 구할 만큼 들린 기기가 없습니다", style = MaterialTheme.typography.titleMedium)
        Hint("같은 핫스팟을 ${SurveyState.MIN_STOPS}곳 넘게 재야 합니다")
    }
    Hint(
        "신호가 잡혔을 뿐, 시험에 썼다는 뜻은 아닙니다." + if (survey.next != null && !short) " 남은 지점을 더 재면 범위가 좁아집니다" else "",
        Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 6.dp),
    )
    // 짧은 화면에서는 어디로 갈지 보이는 것이 먼저라 고른 것 하나와 다음 줄이 살짝 보이게만 둔다.
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = if (short) 84.dp else 190.dp)) {
        items(survey.devices, key = { it.key }) { DeviceRow(it, it == selected) { onSelect(it) } }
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
            Hint("${device.kind}, 신호 세기 ${device.strongestDbm} dBm")
        }
        Sentence(
            device.whereWord,
            Modifier.widthIn(max = 132.dp),
            if (device.isOutside) Dim else Bright,
            MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.End),
        )
    }

/** 풀어야 할 문제 하나. 보드를 꽂거나 핫스팟을 켜면 저절로 넘어간다. */
@Composable
internal fun Problem(problem: MeterProblem, onAskPermission: () -> Unit, modifier: Modifier) = Column(modifier) {
    LineRow(Modifier) {
        Column(Modifier.weight(1f)) {
            Sentence(problem.title, style = MaterialTheme.typography.titleMedium)
            Hint(problem.help)
        }
    }
    Spacer(Modifier.weight(1f))
    if (problem == MeterProblem.PERMISSION) MainButton("USB 사용 허용", onAskPermission, Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 12.dp))
}

private val MeterProblem.title
    get() = when (this) {
        MeterProblem.UNPLUGGED -> "ESP32를 꽂아 주세요"
        MeterProblem.WRONG_PORT -> "보드의 다른 단자에 꽂혔습니다"
        MeterProblem.PERMISSION -> "USB 사용을 허용해 주세요"
        MeterProblem.SILENT -> "보드의 응답을 기다리는 중입니다"
        MeterProblem.WRONG_BAND -> "블루투스를 듣고 있습니다"
        MeterProblem.NO_HOTSPOT -> "핫스팟을 찾는 중입니다"
    }

private val MeterProblem.help
    get() = when (this) {
        MeterProblem.UNPLUGGED -> "휴대폰과 데이터가 되는 USB-C 케이블로 잇습니다"
        MeterProblem.WRONG_PORT -> "USB라고 적힌 단자에 꽂아 주세요"
        MeterProblem.PERMISSION -> "허용해야 보드가 잰 값을 읽을 수 있습니다"
        MeterProblem.SILENT -> "계속 이러면 보드에 hotspot_alarm 펌웨어를 넣었는지 확인해 주세요"
        MeterProblem.WRONG_BAND -> "위치는 핫스팟만 찾을 수 있습니다. 아래의 신호 감시에서 2.4GHz 핫스팟을 골라 주세요"
        MeterProblem.NO_HOTSPOT -> "아래의 신호 감시에서 이름을 확인하고, 2.4GHz로 켜져 있는지 봐 주세요"
    }
