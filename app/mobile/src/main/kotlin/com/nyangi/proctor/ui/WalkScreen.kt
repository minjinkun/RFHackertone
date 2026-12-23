package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.FoundDevice
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.core.WalkPhase
import com.nyangi.proctor.core.WalkState
import kotlin.math.roundToInt

private fun WalkState.readout(next: Int?, last: Int, blocked: Boolean) = when (phase) {
    WalkPhase.READY -> if (blocked) Readout("보드", request = "확인 필요") else Readout("1번", "에 서서", "시작")
    WalkPhase.WALKING -> if (next == null || next == last) Readout("${last + 1}번", "에 닿으면", "측정 종료") else Readout("${next + 1}번", "쪽으로", "걷기")
    WalkPhase.WORKING -> Readout("계산", request = "하는 중")
    WalkPhase.DONE -> Readout("다", "걸었습니다")
}

/** 정해진 길을 멈추지 않고 걸으며 핫스팟의 위치를 찾는다. 누르는 것은 시작과 종료뿐이다. */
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
) = Column(modifier.fillMaxSize()) {
    val ready = walk.phase == WalkPhase.READY
    val walking = walk.phase == WalkPhase.WALKING
    val device = survey.devices.firstOrNull()
    val waiting = monitor?.toCheck.orEmpty().size
    val pinnable = monitor?.pinnable.orEmpty()
    var pinning by rememberSaveable { mutableStateOf(false) }
    // 걷는 동안의 위치는 임시라서 다 걸은 뒤에만 이벤트에 붙인다.
    val pin = if (walk.phase != WalkPhase.DONE || device == null || !device.canPin || pinnable.isEmpty()) null else {
        { pinnable.singleOrNull()?.let { onPin(it.eventId, device) } ?: run { pinning = true } }
    }
    TopBar("걸으면서 재기", onBack) {
        TextButton(onEnd, Modifier.heightIn(min = 48.dp)) { Text("끝내기", style = MaterialTheme.typography.labelLarge) }
    }
    if (waiting > 0) Notice(checkWord(waiting), now = monitor?.connection != Connection.LOST, onBack, tag = monitor?.sourceTag())
    Column(Modifier.padding(top = 6.dp, bottom = 12.dp)) {
        val readout = walk.readout(survey.next, survey.stops.lastIndex, survey.problem != null)
        ReadoutRow(readout, listOf(readout.big, readout.side, readout.request).filter(String::isNotEmpty).joinToString(" "), null, now = false)
        val guide = when {
            survey.error != null -> survey.error
            // 걷는 중에 잠깐 끊긴 것은 길을 잃게 하지 않고 한 줄로만 알린다.
            walking && survey.problem != null -> "지금 핫스팟이 들리지 않습니다. 보드가 빠지지 않았는지 봐 주세요"
            ready -> "보드를 몸 앞에 들고 번호 순서대로 천천히 걷습니다. 모두 ${walk.meters.roundToInt()}m쯤입니다"
            walking -> "휴대폰을 걷는 쪽으로 향한 채 걸어 주세요. ${walk.steps}걸음, ${walk.walkedM.roundToInt()}m쯤 걸었습니다"
            walk.phase == WalkPhase.WORKING -> "걸은 길 전체로 위치를 다시 구합니다"
            else -> "${walk.spots}개 구간에서 들은 신호로 구했습니다"
        }
        Hint(guide, Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp), if (survey.error != null || walking && survey.problem != null) Bright else Dim)
    }
    HorizontalDivider(Modifier.padding(horizontal = EdgePadding), color = Rule)
    if (survey.problem != null && ready) {
        Problem(survey.problem, onRecheck, Modifier.weight(1f))
        return@Column
    }
    SeatMap(
        layout,
        listOfNotNull(device?.takeIf { !it.isOutside }?.spot()),
        Modifier.weight(1f).fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
        zoomable = true,
        walk = Walk(survey.stops, walk.route, survey.measured, survey.next, surveying = true, here = walk.position.takeIf { walking }),
    )
    if (device != null) {
        Hint(if (walking) "아직 임시 위치입니다. 끝까지 걸으면 다시 구합니다" else device.note, Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 6.dp))
        DeviceRow(device, true) {}
    } else if (walking) {
        Hint("조금 더 걸으면 임시 위치가 나옵니다", Modifier.padding(horizontal = EdgePadding))
    }
    Row(Modifier.padding(horizontal = EdgePadding, vertical = 12.dp), Arrangement.spacedBy(10.dp)) {
        val wide = Modifier.weight(2f).heightIn(min = 58.dp)
        val side = Modifier.weight(1f).heightIn(min = 58.dp)
        when (walk.phase) {
            WalkPhase.READY -> {
                MainButton("측정 시작", onStart, wide)
                SideButton(if (walk.backOpen) "뒤가 막힘" else "뒤가 뚫림", { onBackOpen(!walk.backOpen) }, side)
            }
            WalkPhase.WALKING -> MainButton("측정 종료", onFinish, wide)
            WalkPhase.WORKING -> MainButton("계산하는 중", {}, wide, enabled = false)
            WalkPhase.DONE -> {
                if (pin != null) MainButton("이벤트에 자리 붙이기", pin, wide) else MainButton("감독 화면으로", onBack, wide)
                SideButton("다시 걷기", { onBackOpen(walk.backOpen) }, side)
            }
        }
    }
    if (pinning && monitor != null && device != null && pinnable.isNotEmpty()) {
        PickEvent(device, monitor, pinnable, { pinning = false }) { pinning = false; onPin(it.eventId, device) }
    }
}
