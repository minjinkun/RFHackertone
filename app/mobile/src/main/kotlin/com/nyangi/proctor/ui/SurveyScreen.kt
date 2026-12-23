package com.nyangi.proctor.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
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
import com.nyangi.proctor.route.RouteRequest
import com.nyangi.proctor.route.planRoute
import com.nyangi.proctor.route.podiumPoint
import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.scanPermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 풀지 않으면 잴 수 없는 문제. Wi-Fi 검색 제한은 느려질 뿐이라 뺀다. */
val SurveyState.blocking get() = problems - ScanProblem.WIFI_THROTTLED

/** [stop]은 지금 재거나 다음에 잴 지점이다. */
fun SurveyState.readout(stop: Int?): Readout = when {
    ScanProblem.PERMISSION in blocking -> Readout("권한", request = "필요")
    blocking.isNotEmpty() -> Readout("설정", request = "필요")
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
 * 휴대폰을 들고 지점을 돌며 주변 기기의 위치를 찾는다. 걷는 동안 힐끗 보므로 지금 할 일 하나만 크게 쓴다.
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
) {
    var picked by rememberSaveable { mutableStateOf<Int?>(null) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var ending by rememberSaveable { mutableStateOf(false) }
    var pinning by rememberSaveable { mutableStateOf(false) }
    val waiting = monitor?.toCheck.orEmpty().size
    val stop = survey.measuring ?: picked ?: survey.next
    val device = survey.devices.firstOrNull { it.key == chosen } ?: survey.devices.firstOrNull()
    val blocked = survey.blocking.isNotEmpty()
    val pinnable = monitor?.pinnable.orEmpty()
    // 붙일 이벤트가 있고 고른 기기의 자리를 알 때만 버튼이 나온다. 이벤트가 하나면 묻지 않고 붙인다.
    val pin = if (device == null || device.isOutside || device.place.center == null || pinnable.isEmpty()) null else {
        { pinnable.singleOrNull()?.let { onPin(it.eventId, device) } ?: run { pinning = true } }
    }
    val elapsed = elapsedSeconds(survey, clock)
    val route by produceState(emptyList<GridPoint>(), layout, survey.stops) {
        value = withContext(Dispatchers.Default) { planRoute(RouteRequest(layout, 0, layout.podiumPoint, survey.stops)).points }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val short = maxHeight < 700.dp
        Column {
            TopBar("주변 기기 재기", onBack) {
                TextButton({ if (survey.measured.isEmpty()) onEnd() else ending = true }, Modifier.heightIn(min = 48.dp)) {
                    Text("끝내기", style = MaterialTheme.typography.labelLarge)
                }
            }
            if (waiting > 0) Notice(checkWord(waiting), now = monitor?.connection != Connection.LOST, onBack, tag = monitor?.sourceTag())
            Column(Modifier.padding(top = 6.dp, bottom = 12.dp)) {
                val readout = survey.readout(stop)
                ReadoutRow(readout, listOf(readout.big, readout.side, readout.request).filter(String::isNotEmpty).joinToString(" "), elapsed.takeIf { survey.measuring != null }, now = false)
                Hint(guide(survey, stop, elapsed), Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp), if (survey.error != null) Bright else Dim)
            }
            if (survey.measuring != null) {
                LinearProgressIndicator({ elapsed / SurveyState.LEAST_SECONDS.toFloat() }, Modifier.fillMaxWidth(), color = Bright, trackColor = Cell, gapSize = 0.dp, drawStopIndicator = {})
            } else {
                HorizontalDivider(Modifier.padding(horizontal = EdgePadding), color = Rule)
            }
            if (blocked) {
                Problems(survey.blocking, onRecheck, Modifier.weight(1f))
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
                        if (picked != null) SideButton("취소", { picked = null }, side) else if (pin != null) SideButton("자리 붙이기", pin, side)
                    }
                }
            }
        }
    }

    if (pinning && monitor != null && device != null && pinnable.isNotEmpty()) {
        PickEvent(device, monitor, pinnable, { pinning = false }) { pinning = false; onPin(it.eventId, device) }
    }
    if (ending) Ask("측정을 끝낼까요?", "${survey.measured.size}곳에서 잰 값과 찾은 기기 위치가 사라집니다. 뒤로 가면 남겨 두고 나중에 이어서 잴 수 있습니다.", { ending = false }) {
        MainButton("끝내고 지우기", { ending = false; onEnd() }, Modifier.fillMaxWidth())
    }
}

/** 잰 자리를 붙일 이벤트를 고른다. 진행 중인 것이 먼저다. */
@Composable
private fun PickEvent(device: FoundDevice, monitor: MonitorState, events: List<RfEvent>, onCancel: () -> Unit, onPick: (RfEvent) -> Unit) = Ask(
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
    ScanProblem.PERMISSION in survey.blocking -> "주변 신호를 재려면 휴대폰의 허락이 있어야 합니다"
    survey.blocking.isNotEmpty() -> "아래의 것을 켜면 바로 잴 수 있습니다"
    survey.measuring != null && elapsed < SurveyState.LEAST_SECONDS -> "이 자리에 가만히 서 있어 주세요. ${SurveyState.LEAST_SECONDS}초 넘게 걸립니다"
    survey.measuring != null -> "Wi-Fi 결과를 기다립니다. 길면 ${SurveyState.MOST_SECONDS}초까지 걸립니다"
    survey.error != null -> survey.error
    stop == null -> "구조도의 지점을 누르면 다시 잴 수 있습니다"
    survey.measured.isEmpty() && ScanProblem.WIFI_THROTTLED in survey.problems ->
        "구조도에서 희게 칠한 번호에 서서 재기를 누르세요. Wi-Fi 검색이 제한돼 있어 오래 걸릴 수 있습니다. 개발자 옵션에서 끌 수 있습니다"
    else -> "구조도에서 희게 칠한 번호에 서서 재기를 누르세요"
}

/** 구조도에 그릴 위치. 확인할 이벤트가 아니므로 분홍과 빨강을 쓰지 않는다. */
private fun FoundDevice.spot() = Spot(key, RfState.NORMAL, place, current = true, reviewed = true, note = null, found = true)

/** 찾은 기기. 고른 것을 구조도에 그린다. */
@Composable
private fun Found(survey: SurveyState, selected: FoundDevice?, short: Boolean, onSelect: (FoundDevice) -> Unit) {
    val left = SurveyState.MIN_STOPS - survey.measured.size
    if (left > 0) return Hint("${SurveyState.MIN_STOPS}곳을 재면 기기의 위치가 나옵니다" + if (survey.measured.isEmpty()) "" else ". ${left}곳 남았습니다", Modifier.padding(horizontal = EdgePadding))
    if (survey.devices.isEmpty()) return Column(Modifier.padding(horizontal = EdgePadding)) {
        Sentence("위치를 구할 만큼 들린 기기가 없습니다", style = MaterialTheme.typography.titleMedium)
        Hint("공유기에 접속만 한 기기나 LTE 기기는 원래 들리지 않습니다")
    }
    // 감독 화면의 분홍 범위는 서버가 준 95%다. 이 원은 기준이 달라서 숫자를 함께 쓴다.
    val circle = selected != null && !selected.isOutside && selected.place.outline.isNotEmpty()
    Hint(
        listOfNotNull(
            "흰 원 안에 있을 가능성 약 ${(CIRCLE_CHANCE * 100).toInt()}%.".takeIf { circle },
            "신호가 잡혔을 뿐, 시험에 썼다는 뜻은 아닙니다.",
            "남은 지점을 더 재면 범위가 좁아집니다".takeIf { survey.next != null && !short },
        ).joinToString(" "),
        Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 6.dp),
    )
    // 짧은 화면에서는 어디로 갈지 보이는 것이 먼저라 고른 것 하나와 다음 줄이 살짝 보이게만 둔다.
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = if (short) 84.dp else 190.dp)) {
        items(survey.devices, key = { it.key }) { DeviceRow(it, it == selected) { onSelect(it) } }
    }
}

@Composable
private fun DeviceRow(device: FoundDevice, on: Boolean, onClick: () -> Unit) =
    LineRow(Modifier.selectable(on, role = Role.RadioButton, onClick = onClick).background(if (on) Cell else Night)) {
        Canvas(Modifier.size(18.dp)) {
            drawCircle(if (on) Bright else Frame, size.width / 2 - 1.dp.toPx(), style = Stroke(2.dp.toPx()))
            if (on) drawCircle(Bright, size.width / 4)
        }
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

/** 풀어야 할 문제와 푸는 버튼. 설정에 다녀오면 저절로 다시 확인한다. */
@Composable
private fun Problems(problems: Set<ScanProblem>, onRecheck: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    var denied by rememberSaveable { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answer ->
        denied = answer.values.any { !it }
        onRecheck()
    }
    LifecycleResumeEffect(Unit) {
        onRecheck()
        onPauseOrDispose {}
    }
    Column(modifier) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            for (problem in ScanProblem.entries) if (problem in problems) LineRow {
                Column(Modifier.weight(1f)) {
                    Sentence(problem.title, style = MaterialTheme.typography.titleMedium)
                    Hint(problem.help)
                }
                problem.settings?.let { screen -> SideButton("설정 열기", { context.open(Intent(screen)) }) }
            }
        }
        val permission = ScanProblem.PERMISSION in problems
        // 두 번 거절하면 휴대폰이 더 묻지 않으므로 설정에서 켜는 길을 준다.
        if (permission && denied) Hint("허용하지 않은 권한이 있습니다. 설정의 권한에서 근처 기기와 위치를 허용하고, 위치는 '정확한 위치 사용'까지 켜 주세요", Modifier.padding(horizontal = EdgePadding), Bright)
        MainButton(
            if (!permission) "다시 확인" else if (denied) "설정에서 허용하기" else "권한 허용하기",
            {
                if (!permission) onRecheck()
                else if (denied) context.open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                else ask.launch(scanPermissions)
            },
            Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 12.dp),
        )
    }
}

/** 제조사가 화면을 뺐으면 열리지 않을 수 있다. 그때도 설명은 남아 있다. */
private fun Context.open(intent: Intent) {
    runCatching { startActivity(intent) }
}

private val ScanProblem.title
    get() = when (this) {
        ScanProblem.PERMISSION -> "근처 기기와 위치 권한"
        ScanProblem.BLUETOOTH_OFF -> "블루투스가 꺼져 있습니다"
        ScanProblem.WIFI_OFF -> "Wi-Fi가 꺼져 있습니다"
        ScanProblem.LOCATION_OFF -> "위치가 꺼져 있습니다"
        ScanProblem.WIFI_THROTTLED -> "Wi-Fi 검색이 제한돼 있습니다"
    }

private val ScanProblem.help
    get() = when (this) {
        ScanProblem.PERMISSION -> "안드로이드는 주변 신호를 찾는 앱에 위치 권한을 요구합니다. '정확한 위치'로 허용해 주세요"
        ScanProblem.BLUETOOTH_OFF -> "설정에서 블루투스를 켜 주세요"
        ScanProblem.WIFI_OFF -> "설정에서 Wi-Fi를 켜 주세요. 연결하지 않아도 됩니다"
        ScanProblem.LOCATION_OFF -> "꺼져 있으면 휴대폰이 결과를 주지 않습니다. 설정에서 켜 주세요"
        ScanProblem.WIFI_THROTTLED -> "개발자 옵션에서 Wi-Fi 검색 제한을 끄면 빨라집니다"
    }

private val ScanProblem.settings
    get() = when (this) {
        ScanProblem.BLUETOOTH_OFF -> Settings.ACTION_BLUETOOTH_SETTINGS
        ScanProblem.WIFI_OFF -> Settings.ACTION_WIFI_SETTINGS
        ScanProblem.LOCATION_OFF -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
        ScanProblem.PERMISSION, ScanProblem.WIFI_THROTTLED -> null
    }
