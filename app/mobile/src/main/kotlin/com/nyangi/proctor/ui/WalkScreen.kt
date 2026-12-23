package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.FoundDevice
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.core.WalkPhase
import com.nyangi.proctor.core.WalkState
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.place.searchBand
import com.nyangi.proctor.scan.BoardBand
import kotlin.math.roundToInt

private fun WalkState.readout(next: Int?, last: Int, problem: MeterProblem?) = when (phase) {
    WalkPhase.READY -> problem?.readout() ?: Readout("1번", "에 서서", "시작")
    WalkPhase.WALKING -> if (next == null || next == last) Readout("${last + 1}번", "에 닿으면", "측정 종료") else Readout("${next + 1}번", "쪽으로", "걷기")
    WalkPhase.WORKING -> Readout("계산", request = "하는 중")
    WalkPhase.DONE -> Readout("다", "걸었습니다")
}

/** 정해진 길을 멈추지 않고 걸으며 들리는 기기의 위치를 찾는다. 걷는 동안 누르는 것은 시작과 종료뿐이다. */
@Composable
fun WalkScreen(
    layout: ClassroomLayout,
    survey: SurveyState,
    walk: WalkState,
    monitor: MonitorState?,
    onStart: () -> Unit,
    onFinish: () -> Unit,
    onBackOpen: (Boolean) -> Unit,
    onPin: (String, FoundDevice) -> Unit,
    onRecheck: () -> Unit,
    onEnd: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** 이 기기 하나만 들으며 다시 걷는다. null이면 모두 듣는다. */
    onWalkFor: (String?) -> Unit = {},
    /** 이 경고에 맞춰 다시 준비한다. */
    onSearch: (RfEvent) -> Unit = {},
) = BoxWithConstraints(modifier.fillMaxSize()) {
    val ready = walk.phase == WalkPhase.READY
    val walking = walk.phase == WalkPhase.WALKING
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val device = survey.devices.firstOrNull { it.key == chosen } ?: survey.devices.firstOrNull()
    val waiting = monitor?.toCheck.orEmpty().size
    val pinnable = monitor?.pinnable.orEmpty()
    var pinning by rememberSaveable { mutableStateOf(false) }
    // 걷는 동안의 위치는 임시라서 다 걸은 뒤에만 이벤트에 붙인다.
    val pin = if (walk.phase != WalkPhase.DONE || device == null || !device.canPin || pinnable.isEmpty()) null else {
        { pinnable.singleOrNull()?.let { onPin(it.eventId, device) } ?: run { pinning = true } }
    }
    val following = survey.listening.focus != null
    // 걷기 시작하고 끝낼 때, 목록이 나올 때도 구조도는 같은 자리에 둔다. 안내는 길면 두 줄이 된다.
    val scale = LocalDensity.current.fontScale
    val around = 56.dp + topHeight(maxWidth, 2) + 13.dp + 82.dp + 48.dp * scale + (if (maxHeight < 700.dp || scale > 1.15f) 150.dp else 196.dp) * scale
    val mapHeight = layout.mapHeight(maxWidth - 24.dp, maxHeight - around)

    Column {
        TopBar("걸으면서 재기", onBack) {
            TextButton(onEnd, Modifier.heightIn(min = 48.dp)) { Text("끝내기", style = MaterialTheme.typography.labelLarge) }
        }
        Column(Modifier.padding(top = 6.dp, bottom = 12.dp)) {
            val readout = walk.readout(survey.next, survey.stops.lastIndex, survey.problem)
            ReadoutRow(readout, listOf(readout.big, readout.side, readout.request).filter(String::isNotEmpty).joinToString(" "), null, now = false)
            val guide = when {
                survey.error != null -> survey.error
                // 걷는 중에 잠깐 끊긴 것은 길을 잃게 하지 않고 한 줄로만 알린다.
                walking && survey.problem != null -> "${survey.problem.title}. 보드가 빠지지 않았는지 봐 주세요"
                ready && survey.problem != null -> "준비되면 바로 걸을 수 있습니다"
                ready -> "보드를 몸 앞에 들고 번호 순서대로 천천히 걷습니다. 모두 ${walk.meters.roundToInt()}m쯤입니다"
                walking -> "휴대폰을 걷는 쪽으로 향한 채 걸어 주세요. ${walk.steps}걸음, ${walk.walkedM.roundToInt()}m쯤 걸었습니다"
                walk.phase == WalkPhase.WORKING -> "걸은 길 전체로 위치를 다시 구합니다"
                survey.devices.isEmpty() -> "${walk.spots}개 구간에서 신호를 들었습니다"
                survey.listening.band == BoardBand.BLE -> "기기 ${survey.devices.size}대의 위치를 어림했습니다. 광고를 끈 이어폰은 여기에 없습니다"
                // 짧은 화면에서는 목록이 한두 줄만 보이므로 몇 대인지 알린다.
                else -> "기기 ${survey.devices.size}대의 위치를 어림했습니다. ${walk.spots}개 구간에서 들었습니다"
            }
            Hint(guide, Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp).heightIn(min = linesHeight(2)), if (survey.error != null || walking && survey.problem != null) Bright else Dim)
        }
        HorizontalDivider(Modifier.padding(horizontal = EdgePadding), color = Rule)
        val notice = @Composable { if (waiting > 0) Notice(checkWord(waiting), now = monitor?.connection != Connection.LOST, onBack, tag = monitor?.sourceTag()) }
        if (survey.problem != null && ready) {
            notice()
            Goal(survey, monitor, onWalkFor, onSearch)
            Problem(survey.problem, onRecheck, Modifier.weight(1f))
            return@Column
        }
        SeatMap(
            layout,
            listOfNotNull(device?.takeIf { !it.isOutside }?.spot()),
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp).height(mapHeight),
            zoomable = true,
            walk = Walk(survey.stops, walk.route, survey.measured, survey.next, surveying = true, here = walk.position.takeIf { walking }),
        )
        notice()
        Column(Modifier.weight(1f).padding(top = if (waiting > 0) 8.dp else 0.dp)) {
            when {
                ready -> Goal(survey, monitor, onWalkFor, onSearch)
                walk.phase == WalkPhase.DONE && survey.error != null -> Unit
                device == null && walk.phase != WalkPhase.DONE -> Hint(if (walking) "조금 더 걸으면 임시 위치가 나옵니다" else "", Modifier.padding(horizontal = EdgePadding))
                else -> FoundList(survey.devices, device, if (walking) "아직 임시 위치입니다. 끝까지 걸으면 다시 구합니다" else device.note) { chosen = it.key }
            }
        }
        Row(Modifier.padding(horizontal = EdgePadding, vertical = 12.dp), Arrangement.spacedBy(10.dp)) {
            val wide = Modifier.weight(2f).heightIn(min = 58.dp)
            val side = Modifier.weight(1.4f).heightIn(min = 58.dp)
            when (walk.phase) {
                WalkPhase.READY -> {
                    MainButton("측정 시작", onStart, wide)
                    SideButton(if (walk.backOpen) "뒤가 막힘" else "뒤가 뚫림", { onBackOpen(!walk.backOpen) }, side)
                }
                WalkPhase.WALKING -> MainButton("측정 종료", onFinish, wide)
                WalkPhase.WORKING -> MainButton("계산하는 중", {}, wide, enabled = false)
                WalkPhase.DONE -> {
                    if (pin != null) MainButton("이벤트에 자리 붙이기", pin, wide) else MainButton("감독 화면으로", onBack, wide)
                    // 블루투스는 하나만 추적해도 더 자주 들리지 않는다.
                    if (!following && device != null && !device.bluetooth) SideButton("이 기기만 다시 걷기", { onWalkFor(device.key) }, side)
                    else SideButton("다시 걷기", { onBackOpen(walk.backOpen) }, side)
                }
            }
        }
    }
    if (pinning && monitor != null && device != null && pinnable.isNotEmpty()) {
        PickEvent(device, monitor, pinnable, { pinning = false }) { pinning = false; onPin(it.eventId, device) }
    }
}

/** 걷기 전에 무엇을 왜 듣는지, 무엇은 못 듣는지 알린다. */
@Composable
private fun Goal(survey: SurveyState, monitor: MonitorState?, onWalkFor: (String?) -> Unit, onSearch: (RfEvent) -> Unit) = LineRow {
    val listening = survey.listening
    // 서버는 경고 중에도 추정을 바꾼다. 핫스팟으로 알고 왔는데 그사이 블루투스라고 하면 걷기 전에 바꿀 수 있게 한다.
    val other = monitor?.toCheck.orEmpty().byUrgency().firstOrNull()
        ?.takeIf { it.eventId != survey.search?.eventId && it.isPlaceUnknown(monitor?.places?.get(it.eventId)) && it.searchBand.board.let { band -> band != null && band != listening.band } }
    Column(Modifier.weight(1f)) {
        val title = if (listening.focus != null) deviceTitle(listening.name, listening.band == BoardBand.BLE) else listening.band.goal
        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (other != null) Hint("지금 확인할 경고는 ${other.signalWord()}입니다", color = Bright)
        else Hint(listOfNotNull(if (listening.focus != null) "하나만 훨씬 자주 듣습니다" else survey.reason(), listening.band.limit).joinToString(". "))
    }
    if (other != null) SideButton("경고에 맞추기", { onSearch(other) })
    else if (listening.focus != null) SideButton("모두 듣기", { onWalkFor(null) })
}
