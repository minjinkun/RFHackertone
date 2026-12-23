package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.SearchBand
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.place.searchBand
import com.nyangi.proctor.scan.BoardBand
import kotlinx.coroutines.delay

// 신호를 재는 화면들이 함께 쓰는 것. 재는 장비를 바꾸면 이 파일의 말만 고친다.

fun standStill(seconds: Int) = "이 자리에 가만히 서 있어 주세요. ${seconds}초 걸립니다"

/** 재기 시작한 뒤 지난 시간(초). 재지 않을 때는 0이다. */
@Composable
fun elapsedSeconds(measuring: Boolean, startedAt: Long?, clock: () -> Long): Long {
    var now by remember { mutableLongStateOf(clock()) }
    LaunchedEffect(measuring, startedAt) {
        while (measuring) {
            now = clock()
            delay(250)
        }
    }
    return if (measuring && startedAt != null) ((now - startedAt) / 1000).coerceAtLeast(0) else 0
}

/** 큰 글자 아래의 선. 재는 동안에는 차오른다. 굵기가 달라져도 아래의 구조도가 밀리지 않게 높이는 같다. */
@Composable
fun MeasureLine(measuring: Boolean, elapsed: Long, seconds: Int) = Box(Modifier.fillMaxWidth().height(4.dp)) {
    if (measuring) LinearProgressIndicator({ elapsed / seconds.toFloat() }, Modifier.fillMaxWidth(), color = Bright, trackColor = Cell, gapSize = 0.dp, drawStopIndicator = {})
    else HorizontalDivider(Modifier.padding(horizontal = EdgePadding), color = Rule)
}

/** 풀어야 할 문제 하나. 보드를 꽂거나 신호가 들리면 저절로 넘어간다. */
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

/** 재기 전에 풀 것이 있을 때의 큰 글자. */
internal fun MeterProblem.readout() = when (this) {
    MeterProblem.PERMISSION -> Readout("권한", request = "필요")
    MeterProblem.OUTDATED -> Readout("보드", request = "펌웨어 바꾸기")
    MeterProblem.NOTHING_HEARD, MeterProblem.FOCUS_LOST -> Readout("신호", request = "안 들림")
    MeterProblem.SILENT -> Readout("보드", request = "기다리는 중")
    MeterProblem.SWITCHING -> Readout("보드", request = "대역 바꾸는 중")
    MeterProblem.UNPLUGGED, MeterProblem.WRONG_PORT -> Readout("보드", request = "필요")
}

internal val MeterProblem.title
    get() = when (this) {
        MeterProblem.UNPLUGGED -> "ESP32를 꽂아 주세요"
        MeterProblem.WRONG_PORT -> "보드의 다른 단자에 꽂혔습니다"
        MeterProblem.PERMISSION -> "USB 사용을 허용해 주세요"
        MeterProblem.SILENT -> "보드의 응답을 기다리는 중입니다"
        MeterProblem.SWITCHING -> "듣는 대역을 바꾸는 중입니다"
        MeterProblem.OUTDATED -> "보드의 펌웨어가 예전 것입니다"
        MeterProblem.NOTHING_HEARD -> "아직 들리는 기기가 없습니다"
        MeterProblem.FOCUS_LOST -> "추적하는 기기가 들리지 않습니다"
    }

private val MeterProblem.help
    get() = when (this) {
        MeterProblem.UNPLUGGED -> "휴대폰과 데이터가 되는 USB-C 케이블로 잇습니다"
        MeterProblem.WRONG_PORT -> "USB라고 적힌 단자에 꽂아 주세요"
        MeterProblem.PERMISSION -> "허용해야 보드가 잰 값을 읽을 수 있습니다"
        MeterProblem.SILENT -> "막 꽂았으면 몇 초 걸립니다. 계속 이러면 보드에 hotspot_alarm 펌웨어를 넣었는지 확인해 주세요"
        MeterProblem.SWITCHING -> "보드가 다시 켜지느라 몇 초 걸립니다. 준비되면 저절로 넘어갑니다"
        MeterProblem.OUTDATED -> "기기 하나만 듣던 펌웨어입니다. 최신 hotspot_alarm을 넣어야 주변 기기를 모두 들을 수 있습니다"
        MeterProblem.NOTHING_HEARD -> "들리지 않아도 기기가 없다는 뜻은 아닙니다. 들리면 저절로 넘어갑니다"
        MeterProblem.FOCUS_LOST -> "그 기기에 가까이 가거나 모두 듣기로 바꿔 주세요"
    }

/** 안 들려도 없다고 할 수 없는 까닭. 재기 전에 알아야 한다. */
internal val BoardBand.limit
    get() = when (this) {
        BoardBand.HOTSPOT -> "5GHz로 켠 핫스팟은 들리지 않습니다. 안 들려도 없다는 뜻은 아닙니다"
        // 서버는 이어폰이 소리를 보내는 일반 블루투스도 블루투스라고 알린다. 보드는 BLE 광고만 듣는다.
        BoardBand.BLE -> "연결된 채 광고를 끈 이어폰은 이 장비로 찾을 수 없습니다. 안 들려도 없다는 뜻은 아닙니다"
    }

internal val BoardBand.goal get() = if (this == BoardBand.BLE) "블루투스 신호를 찾습니다" else "등록하지 않은 2.4GHz 신호를 찾습니다"

/** 무엇을 왜 듣는지. 감독관이 손으로 바꿨으면 경고에 맞췄다고 하지 않는다. */
internal fun SurveyState.reason() = when {
    search == null -> null
    search.band.board == listening.band -> "경고의 대역에 맞췄습니다"
    search.band.board == null -> "경고가 어떤 신호인지 몰라 듣던 대역 그대로입니다"
    else -> "경고의 대역과 다릅니다"
}

/** 경고의 신호를 찾으러 가는 길. 보드로 들을 수 없는 신호면 재러 가게 하지 않는다. */
@Composable
internal fun SearchEntry(event: RfEvent, survey: SurveyState?, canWalk: Boolean, onSearch: () -> Unit, modifier: Modifier) {
    val band = event.searchBand
    if (!band.canHear) Column(modifier) {
        Sentence("직접 둘러보세요", style = MaterialTheme.typography.titleMedium)
        Hint("${if (band == SearchBand.LTE) "LTE" else "5GHz Wi-Fi"}는 이 장비로 위치를 찾을 수 없습니다")
    } else if (canWalk) MainButton(if (survey != null && (survey.busy || survey.search?.eventId == event.eventId)) "재던 화면으로" else "위치 찾기", onSearch, modifier.fillMaxWidth().heightIn(min = 58.dp))
}
