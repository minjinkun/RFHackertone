package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState

/** 화면에서 가장 크게 쓰는 말. [big]은 힐끗 봐도 읽히는 한 낱말이고, [side]와 [request]는 그 옆에 두 줄로 쓴다. */
data class Readout(val big: String, val side: String = "", val request: String = "")

private val seatPlace = Regex("([A-Z]\\d{1,2}) (.+)")

/** 확인하거나 끝나면 요청하는 말이 없다. */
fun RfEvent.request() = when {
    status == EventStatus.RESOLVED || reviewStatus != ReviewStatus.UNREVIEWED -> ""
    state == RfState.ALERT -> "확인 필요"
    state == RfState.WATCH -> "확인 권장"
    else -> "관찰 중"
}

fun RfEvent.readout(place: Place?): Readout {
    // 센서가 하나면 수를 크게 써도 뜻이 없다.
    if (isPlaceUnknown(place)) return if (sensorIds.size > 1) Readout("${sensorIds.size}개", "센서 감지", request()) else Readout("신호", "감지", request())
    val where = placeWord(place)
    val seat = seatPlace.matchEntire(where) ?: return Readout(where, request = request())
    return Readout(seat.groupValues[1], seat.groupValues[2], request())
}

/** "152개"처럼 센 것. 읽을 것은 숫자이므로 단위는 작게 쓴다. */
private val counted = Regex("(\\d+)([가-힣]+)")

/** 폭이 [width]인 큰 글자 줄의 높이. 어떤 말이 와도 같아야 아래의 구조도가 움직이지 않는다. */
@Composable
fun readoutHeight(width: Dp) = (if (LocalDensity.current.fontScale > 1f) 112.dp else 104.dp) * (width / 371.dp).coerceAtMost(1f)

private fun bigSize(word: String) = when {
    counted.matches(word) -> if (word.count(Char::isDigit) <= 2) 88.dp else 72.dp
    word.length <= 2 -> if (word.any { it in '가'..'힣' } && word.none(Char::isDigit)) 64.dp else 88.dp
    word.length == 3 && word.any(Char::isDigit) -> 72.dp
    // "교실 앞쪽 왼쪽"
    word.length > 7 -> 32.dp
    else -> 40.dp
}

/**
 * 큰 글자 줄. [spoken]은 읽어 주는 기능에 넘기는 온전한 문장이다.
 *
 * [now]면 지금 확인할 곳이라 분홍이다. 폭이 좁은 휴대폰에서는 줄 전체를 같은 비율로 줄인다.
 */
@Composable
fun ReadoutRow(readout: Readout, spoken: String, seconds: Long?, now: Boolean, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth().padding(horizontal = EdgePadding), Alignment.BottomStart) {
        val fit = (maxWidth / 371.dp).coerceAtMost(1f)
        Spacer(Modifier.height(readoutHeight(maxWidth)))
        val grow = LocalDensity.current.fontScale.coerceIn(1f, 1.2f)
        val wide = bigSize(readout.big) <= 40.dp
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp * fit)) {
            val said = Modifier.clearAndSetSemantics { text = AnnotatedString(spoken); liveRegion = LiveRegionMode.Polite }
            if (wide) {
                Column(Modifier.weight(1f).alignBy(LastBaseline).then(said)) {
                    Big(readout.big.wholeWords(), bigSize(readout.big) * fit, if (now) Now else Bright, maxLines = 2)
                    if (readout.request.isNotEmpty()) Big(readout.request, 28.dp * fit * grow, Bright)
                }
            } else {
                Row(Modifier.weight(1f).alignBy(LastBaseline).then(said), Arrangement.spacedBy(14.dp * fit)) {
                    Big(readout.big, bigSize(readout.big) * fit, if (now) Now else Bright, Modifier.alignBy(LastBaseline))
                    Column(Modifier.alignBy(LastBaseline)) {
                        if (readout.side.isNotEmpty()) Big(readout.side, 24.dp * fit * grow, Bright, weight = FontWeight.Bold)
                        if (readout.request.isNotEmpty()) Big(readout.request, 28.dp * fit * grow, Bright)
                    }
                }
            }
            if (seconds != null) {
                // "1분 35초"는 큰 글자 옆에 한 줄로 들어가지 않아 단위마다 줄을 나눈다. 큰 글자가 한 줄뿐이면 옆에 자리가 있다.
                val time = lengthOf(seconds)
                val lines = if (wide) listOf(time) else time.split(" ")
                Column(Modifier.alignBy(LastBaseline), horizontalAlignment = Alignment.End) {
                    for (l in lines) Big(l, (if (' ' in time) 28.dp else 40.dp) * fit)
                }
            }
        }
    }
}

/** 휴대폰의 글자 크기 설정을 따르지 않는 큰 글자. 이미 충분히 크다. */
@Composable
fun Big(
    word: String,
    size: Dp,
    color: Color = Bright,
    modifier: Modifier = Modifier,
    weight: FontWeight = FontWeight.Black,
    maxLines: Int = 1,
) = Text(
    buildAnnotatedString {
        val (count, unit) = counted.matchEntire(word)?.destructured ?: return@buildAnnotatedString append(word)
        append(count)
        withStyle(SpanStyle(fontSize = 0.5.em)) { append(unit) }
    },
    modifier,
    color = color,
    maxLines = maxLines,
    softWrap = maxLines > 1,
    style = TextStyle(
        fontSize = with(LocalDensity.current) { size.toSp() },
        fontWeight = weight,
        lineHeight = 1.15.em,
        letterSpacing = (-0.03).em,
        fontFeatureSettings = "tnum",
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
    ),
)
