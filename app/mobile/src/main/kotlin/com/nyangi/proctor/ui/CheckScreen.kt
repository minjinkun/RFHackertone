package com.nyangi.proctor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.HeardDevice
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.RoomCheck
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.data.SessionStatus
import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.SignalKind
import kotlinx.coroutines.delay

/** 잴 곳의 이름. 교탁에서 시작해 뒤로 걸어가며 잰다. */
fun checkSpot(index: Int) = when (index) {
    0 -> "앞"
    RoomCheck.GOOD_SPOTS - 1 -> "뒤"
    else -> "가운데"
}

/** 시간이 지난 뒤 다시 재면 앞의 것이 지워지므로 이어서 재게 하지 않는다. 재는 데 걸리는 시간만큼 일찍 끊는다. */
fun RoomCheck.canAdd(now: Long) = at != null && now - at in 0..RoomCheck.ADD_WITHIN_MS - SurveyState.MOST_SECONDS * 1000

/** 다음에 잴 곳. 다 쟀거나 이어서 잴 수 없으면 null. */
fun RoomCheck.next(now: Long): Int? = when {
    !done -> 0
    canAdd(now) -> spots.takeIf { it < RoomCheck.GOOD_SPOTS }
    else -> null
}

/** [next]는 지금 재거나 다음에 잴 곳이다. */
fun RoomCheck.readout(next: Int?): Readout = problems.readout() ?: when {
    measuring -> Readout(next?.let { "교실 ${checkSpot(it)}" } ?: "한 번 더", request = "재는 중")
    next == null -> Readout("${count}개", "신호", "기억함")
    else -> Readout("교실 ${checkSpot(next)}", request = if (next == 0) "먼저 재기" else if (next == RoomCheck.GOOD_SPOTS - 1) "마지막으로 재기" else "이어서 재기")
}

/** 언제 어떻게 점검했는지. */
fun RoomCheck.summary() = at?.let { "${clockTime(it)}에 ${spots}곳에서 점검했습니다" } ?: "아직 하지 않았습니다"

/** 이름이 같은 신호를 묶은 것. */
data class HeardName(val name: String, val count: Int, val strongestDbm: Int)

/** 점검에서 들은 것을 학생 핫스팟을 고르기 쉽게 나눈 것. */
data class HeardNames(
    /** 한두 대만 쓰는 이름과 휴대폰으로 보이는 이름. */
    val few: List<HeardName>,
    val bluetooth: List<HeardName>,
    /** 여러 대가 함께 쓰는 이름. 대개 학교 공유기다. */
    val many: List<HeardName>,
    val namelessWifi: Int,
    val namelessBluetooth: Int,
)

/** 공유기 한 대가 2.4GHz와 5GHz로 두 번 들릴 수 있어 둘까지는 한 대로 본다. */
private const val FEW = 2
private val phoneName = Regex("iPhone|iPad|Android|Galaxy|아이폰|갤럭시|핫스팟", RegexOption.IGNORE_CASE)

fun List<HeardDevice>.byName(): HeardNames {
    fun List<HeardDevice>.named() = filter { !it.name.isNullOrBlank() }.groupBy { it.name!!.trim() }
        .map { (name, same) -> HeardName(name, same.size, same.maxOf { it.strongestDbm }) }
        .sortedByDescending { it.strongestDbm }
    val (bluetooth, wifi) = partition { it.bluetooth }
    val (few, many) = wifi.named().partition { it.count <= FEW || phoneName in it.name }
    return HeardNames(few, bluetooth.named(), many.sortedByDescending { it.count }, wifi.count { it.name.isNullOrBlank() }, bluetooth.count { it.name.isNullOrBlank() })
}

/**
 * 시험이 시작되기 전에 교실에서 들리는 신호를 기억해 둔다. 서서 걸어 다니며 쓰므로 지금 할 일 하나만 크게 쓴다.
 *
 * [onOpen]은 화면을 열거나 설정에 다녀올 때마다 부른다.
 */
@Composable
fun CheckScreen(
    check: RoomCheck,
    monitor: MonitorState?,
    onOpen: () -> Unit,
    onMeasure: () -> Unit,
    onClear: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    clock: () -> Long = System::currentTimeMillis,
) {
    LifecycleResumeEffect(Unit) {
        onOpen()
        onPauseOrDispose {}
    }
    var clearing by rememberSaveable { mutableStateOf(false) }
    // 화면을 켜 둔 채 이어서 잴 수 있는 시간이 지나면 버튼도 바뀌어야 한다.
    var now by remember { mutableLongStateOf(clock()) }
    LaunchedEffect(check) {
        while (true) {
            now = clock()
            delay(5_000)
        }
    }
    val running = monitor?.examRunning == true
    val next = check.next(check.startedAt?.takeIf { check.measuring } ?: now)
    val again = next == null && check.unmeasured.isNotEmpty() && check.canAdd(now)
    // 모자란 채로 이어서 잴 수 없게 됐다. 시험 전이면 다시 점검하는 것이 할 일이다.
    val lacking = next == null && !again && !running && (check.unmeasured.isNotEmpty() || check.spots < RoomCheck.GOOD_SPOTS)
    val elapsed = elapsedSeconds(check.measuring, check.startedAt, clock)
    val blocked = check.problems.blocking.isNotEmpty()
    val waiting = monitor?.toCheck.orEmpty().size

    Column(modifier.fillMaxSize()) {
        TopBar("시험 전 점검", onClose)
        if (waiting > 0) Notice(checkWord(waiting), now = monitor?.connection != Connection.LOST, onClose, tag = monitor?.sourceTag())
        Column(Modifier.padding(top = 6.dp, bottom = 12.dp)) {
            val readout = check.readout(next)
            ReadoutRow(readout, listOf(readout.big, readout.side, readout.request).filter(String::isNotEmpty).joinToString(" "), elapsed.takeIf { check.measuring }, now = false)
            Hint(check.guide(next, elapsed), Modifier.padding(start = EdgePadding, end = EdgePadding, top = 8.dp), if (check.error != null) Bright else Dim)
        }
        MeasureLine(check.measuring, elapsed)
        if (blocked) {
            if (check.done) Hint("앞서 점검한 신호 ${check.count}개는 그대로 기억하고 있습니다", Modifier.padding(start = EdgePadding, end = EdgePadding, top = 12.dp))
            Problems(check.problems.blocking, onOpen, Modifier.weight(1f))
            return@Column
        }
        if (check.measuring || next != null) Steps(if (next == null) RoomCheck.GOOD_SPOTS else next, Modifier.padding(horizontal = EdgePadding, vertical = 14.dp))
        // 재기 전에 읽어야 하는 말이라 버튼과 목록보다 위에 둔다.
        if (running && (next != null || again) && !check.measuring) Told("시험이 시작된 뒤입니다", "지금 켜진 기기는 모두 원래 있던 것으로 기억합니다. 나중에 재도 새로 나타난 기기로 나오지 않습니다")
        if (check.done && check.unmeasured.isNotEmpty()) Told(
            "${check.unmeasured.joinToString("와 ") { it.word }}는 재지 못했습니다",
            "신호가 없는 것이 아니라 모르는 것입니다" + if (SignalKind.WIFI_AP in check.unmeasured) ". 이대로면 새로 나타난 핫스팟을 가려내지 못합니다" else "",
        )
        when {
            !check.done -> if (!check.measuring) Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(EdgePadding), Arrangement.spacedBy(4.dp)) {
                Sentence("학생 휴대폰을 끄게 한 뒤에 재세요", style = MaterialTheme.typography.titleMedium)
                Hint("켜 둔 핫스팟도 원래 있던 것으로 기억하기 때문입니다")
            } else Spacer(Modifier.weight(1f))
            check.devices.isEmpty() -> Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(EdgePadding), Arrangement.spacedBy(4.dp)) {
                Sentence(if (check.count == 0) "기억할 만큼 들린 신호가 없습니다" else "이름은 저장하지 않아 개수만 남았습니다", style = MaterialTheme.typography.titleMedium)
                Hint("시험 중에 주변 기기를 재면 이때와 견주어 새로 나타난 기기를 먼저 보여 줍니다. ${RoomCheck.KEEP_MS / 3_600_000}시간이 지나면 지워집니다")
            }
            else -> Heard(check.devices, Modifier.weight(1f))
        }
        Row(Modifier.padding(horizontal = EdgePadding, vertical = 12.dp).height(IntrinsicSize.Min), Arrangement.spacedBy(10.dp)) {
            val wide = Modifier.weight(2f).fillMaxHeight().heightIn(min = 58.dp)
            when {
                check.measuring -> MainButton("재는 중", {}, wide, enabled = false)
                next != null -> MainButton("여기서 재기", onMeasure, wide)
                again -> MainButton("한 번 더 재기", onMeasure, wide)
                lacking -> MainButton("처음부터 다시", { clearing = true }, wide)
                else -> MainButton("감독 화면으로", onClose, wide)
            }
            val side = Modifier.weight(1.5f).fillMaxHeight().heightIn(min = 58.dp)
            if (lacking) SideButton("감독 화면으로", onClose, side)
            else if (check.done && !check.measuring) SideButton("처음부터 다시", { clearing = true }, side)
        }
    }
    if (clearing) Ask(
        "처음부터 다시 점검할까요?",
        "기억한 신호 ${check.count}개를 지웁니다. " + if (running) "시험이 시작된 뒤라, 다시 재면 지금 켜진 기기까지 원래 있던 것으로 기억합니다." else "학생 휴대폰을 끄게 한 뒤 교실 앞부터 다시 재세요.",
        { clearing = false },
    ) { MainButton("지우고 처음부터", { clearing = false; onClear() }, Modifier.fillMaxWidth()) }
}

private val SignalKind.word get() = if (this == SignalKind.BLE) "블루투스" else "Wi-Fi"

private fun RoomCheck.guide(next: Int?, elapsed: Long): String = when {
    problems.blocking.isNotEmpty() -> problems.guide()
    measuring -> waitGuide(elapsed)
    error != null -> error
    next == null -> summary() + if (spots < RoomCheck.GOOD_SPOTS) ". ${RoomCheck.GOOD_SPOTS}곳을 모두 재야 원래 있던 신호를 덜 놓칩니다" else ""
    next > 0 -> "교실 ${checkSpot(next)}에 서서 재기를 누르세요. 지금까지 신호 ${count}개를 기억했습니다"
    ScanProblem.WIFI_THROTTLED in problems -> "교탁 앞에 서서 재기를 누르세요. $SLOW_WIFI"
    else -> "교탁 앞에 서서 재기를 누르세요. 교실에 원래 있는 신호를 기억해 둡니다"
}

/** 재기 전이나 결과를 믿기 전에 알아야 할 것. */
@Composable
private fun Told(title: String, detail: String) = Column(Modifier.fillMaxWidth().background(Cell).padding(horizontal = EdgePadding, vertical = 12.dp)) {
    Sentence(title, style = MaterialTheme.typography.titleMedium)
    Hint(detail)
}

/** 어디까지 쟀는지. 구조도의 측정 지점과 같은 모양이다. */
@Composable
private fun Steps(done: Int, modifier: Modifier) = Row(modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
    for (i in 0 until RoomCheck.GOOD_SPOTS) {
        if (i > 0) HorizontalDivider(Modifier.weight(1f), 2.dp, if (i <= done) Frame else Rule)
        val state = if (i < done) "쟀음" else if (i == done) "잴 차례" else "남음"
        Row(Modifier.clearAndSetSemantics { contentDescription = "${checkSpot(i)} $state" }, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            val fill = if (i < done) Frame else if (i == done) Bright else Night
            Box(Modifier.size(26.dp).background(fill, CircleShape).border(2.dp, if (i > done) Dim else fill, CircleShape), Alignment.Center) {
                if (i < done) Icon(Icons.Done, null, Modifier.size(18.dp), tint = Bright)
                else Text("${i + 1}", color = if (i == done) Night else Bright, style = MaterialTheme.typography.labelMedium)
            }
            Text(checkSpot(i), color = if (i == done) Bright else Dim, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** 들린 것. 교실에서는 백 개가 넘으므로 하나씩 늘어놓지 않고, 학생 핫스팟일 수 있는 이름부터 묶어서 보여 준다. */
@Composable
private fun Heard(devices: List<HeardDevice>, modifier: Modifier) = Column(modifier) {
    val heard = remember(devices) { devices.byName() }
    val named = heard.few.size + heard.bluetooth.size + heard.many.size
    Column(Modifier.padding(start = EdgePadding, end = EdgePadding, top = 12.dp, bottom = 4.dp)) {
        Sentence(if (named == 0) "이름을 알린 기기가 없습니다" else "학생 것으로 보이는 이름이 있으면 끄게 하세요", style = MaterialTheme.typography.titleMedium)
        Hint(if (named == 0) "학생 핫스팟이 켜져 있어도 여기서는 알 수 없습니다. 학생 휴대폰을 껐는지 직접 확인하세요" else "끈 뒤 처음부터 다시 점검합니다. 그대로 두면 원래 있던 것으로 기억합니다")
    }
    LazyColumn {
        names("Wi-Fi 이름", "한두 대만 쓰는 이름입니다. 핫스팟은 보통 여기에 나옵니다", heard.few)
        names("블루투스 이름", "이어폰이나 시계일 수 있습니다", heard.bluetooth)
        names("여러 대가 쓰는 Wi-Fi 이름", "학교 공유기는 보통 여러 대가 같은 이름을 씁니다", heard.many)
        val nameless = heard.namelessWifi + heard.namelessBluetooth
        if (nameless > 0) item {
            SectionTitle("이름 없는 신호 ${nameless}개", top = 20.dp)
            val kinds = listOfNotNull("Wi-Fi ${heard.namelessWifi}개".takeIf { heard.namelessWifi > 0 }, "블루투스 ${heard.namelessBluetooth}개".takeIf { heard.namelessBluetooth > 0 })
            Hint("${kinds.joinToString(", ")}. 누구 것인지는 알 수 없지만 모두 기억했습니다", Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 16.dp))
        }
    }
}

private fun LazyListScope.names(title: String, about: String, list: List<HeardName>) {
    if (list.isEmpty()) return
    item {
        SectionTitle("$title ${list.size}개", top = 20.dp)
        Hint(about, Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 4.dp))
    }
    items(list) { heard ->
        LineRow {
            Text(heard.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Hint((if (heard.count > 1) "${heard.count}대, " else "") + "${heard.strongestDbm} dBm")
        }
    }
}

/** 감독 화면에서 점검으로 가는 길. 시작 전이고 아직 하지 않았으면 그 화면의 첫 번째 동작이다. */
@Composable
fun CheckEntry(check: RoomCheck, monitor: MonitorState, onCheck: () -> Unit) {
    val status = monitor.snapshot.session.status
    if (!check.done && !monitor.examRunning && status != SessionStatus.FINISHED && monitor.lastReceivedAt != null) return Column(Modifier.padding(horizontal = EdgePadding, vertical = 12.dp), Arrangement.spacedBy(10.dp)) {
        Hint("교실에 원래 있는 신호를 기억해 두면, 시험 중에 새로 나타난 기기를 먼저 보여 줍니다")
        MainButton("시험 전 점검", onCheck, Modifier.fillMaxWidth().heightIn(min = 58.dp))
    }
    HorizontalDivider(Modifier.padding(horizontal = EdgePadding), color = Rule)
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = "점검 열기", onClick = onCheck).heightIn(min = 56.dp).padding(start = EdgePadding, end = 12.dp, top = 8.dp, bottom = 8.dp),
        Arrangement.spacedBy(10.dp),
        Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("시험 전 점검", style = MaterialTheme.typography.labelLarge)
            Hint(check.at?.let { "${clockTime(it)}에 점검, 신호 ${check.count}개 기억함" } ?: if (monitor.examRunning) "하지 않았습니다. 지금도 할 수 있습니다" else "하지 않았습니다")
        }
        Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
    }
}
