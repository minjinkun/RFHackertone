package com.nyangi.proctor.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.data.RfState

/** 단계마다 OMR 타원을 얼마나 칠하는지. */
val RfState.fill
    get() = when (this) {
        RfState.NORMAL -> 0f
        RfState.OBSERVE -> 1 / 3f
        RfState.WATCH -> 2 / 3f
        RfState.ALERT -> 1f
    }

/** OMR 타원 하나. 아래부터 [fill]만큼 칠한다. */
fun DrawScope.drawMark(topLeft: Offset, size: Size, fill: Float, color: Color, stroke: Float, empty: Color? = null) {
    val round = CornerRadius(size.width / 2)
    if (empty != null) drawRoundRect(empty, topLeft, size, round)
    if (fill > 0f) {
        clipRect(topLeft.x - stroke, topLeft.y + size.height * (1 - fill), topLeft.x + size.width + stroke, topLeft.y + size.height + stroke) {
            drawRoundRect(color, topLeft, size, round)
        }
    }
    drawRoundRect(color, topLeft, size, round, Stroke(stroke))
}

@Composable
fun Mark(fill: Float, modifier: Modifier = Modifier, color: Color = Ink) {
    Canvas(modifier.size(13.dp, 20.dp)) {
        val s = 2.dp.toPx()
        drawMark(Offset(s / 2, s / 2), Size(size.width - s, size.height - s), fill, color, s)
    }
}

@Composable
fun StateLabel(state: RfState, color: Color = Ink) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Mark(state.fill, color = color)
        Text(state.word, color = color, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun Tag(text: String) = Text(
    text,
    Modifier.background(Ink, RoundedCornerShape(4.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
    color = Paper,
    style = MaterialTheme.typography.labelMedium,
    maxLines = 1,
)

/** 두 줄이 넘을 수 있는 글. 읽어 주는 기능에는 원래 글자를 그대로 넘긴다. */
@Composable
fun Sentence(text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified, style: TextStyle = LocalTextStyle.current) =
    Text(text.wholeWords(), modifier.clearAndSetSemantics { this.text = AnnotatedString(text) }, color = color, style = style)

@Composable
fun Hint(text: String, modifier: Modifier = Modifier, color: Color = Print) =
    Sentence(text, modifier, color, MaterialTheme.typography.bodyMedium)

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) = Text(
    text,
    modifier.padding(start = EdgePadding, end = EdgePadding, top = 28.dp, bottom = 8.dp).semantics { heading() },
    style = MaterialTheme.typography.titleMedium,
)

@Composable
fun TopBar(title: String, onBack: (() -> Unit)? = null, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = if (onBack == null) EdgePadding else 4.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) IconButton(onBack, Modifier.size(48.dp)) { Icon(Icons.Back, "뒤로") }
        Text(
            title,
            Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailing()
    }
}

@Composable
fun MainButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) = Button(
    onClick,
    modifier.heightIn(min = 52.dp),
    enabled,
    shape = RoundedCornerShape(8.dp),
    colors = ButtonDefaults.buttonColors(Ink, Paper, disabledContainerColor = Tint, disabledContentColor = Print),
    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
) { Text(text, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center) }

@Composable
fun SideButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    color: Color = Ink,
) = OutlinedButton(
    onClick,
    modifier.heightIn(min = 52.dp),
    enabled,
    shape = RoundedCornerShape(8.dp),
    colors = ButtonDefaults.outlinedButtonColors(Color.Transparent, color, disabledContentColor = Print),
    border = BorderStroke(1.5.dp, if (enabled) color else Soft),
    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
) {
    if (icon != null) {
        Icon(icon, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
    }
    Text(text, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
}

/** 검정 띠. 지금 화면을 그대로 믿으면 안 될 때 쓴다. */
@Composable
fun Band(title: String, detail: String?, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().background(Ink).padding(horizontal = EdgePadding, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Notice, null, tint = Paper)
        Column {
            Sentence(title, color = Paper, style = MaterialTheme.typography.titleMedium)
            if (detail != null) Hint(detail, color = Paper)
        }
    }
}

/** 몇 개 중 하나를 고르는 줄. 고른 칸은 펜으로 칠한 것처럼 검정이다. */
@Composable
fun Choices(options: List<String>, selected: Int?, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.clip(RoundedCornerShape(8.dp)).background(Tint)) {
        options.forEachIndexed { i, name ->
            val on = i == selected
            Text(
                name,
                Modifier.weight(1f)
                    .selectable(on, role = Role.RadioButton) { onSelect(i) }
                    .background(if (on) Ink else Color.Transparent, RoundedCornerShape(8.dp))
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 4.dp, vertical = 14.dp),
                color = if (on) Paper else Ink,
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 이름과 수를 -와 + 버튼으로 고친다. */
@Composable
fun Stepper(name: String, value: Int, range: IntRange, onChange: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        IconButton({ onChange(value - 1) }, Modifier.size(48.dp), value > range.first) { Icon(Icons.Minus, "$name 줄이기") }
        Text(
            "$value$name",
            Modifier.weight(1f, fill = false).widthForNumber().semantics { contentDescription = "$name $value" },
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
        IconButton({ onChange(value + 1) }, Modifier.size(48.dp), value < range.last) { Icon(Icons.Plus, "$name 늘리기") }
    }
}

private fun Modifier.widthForNumber() = width(56.dp)

/** 목록의 한 줄. 답안지처럼 한 줄 걸러 분홍이다. */
@Composable
fun StripeRow(index: Int, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) = Row(
    modifier.fillMaxWidth().background(if (index % 2 == 0) Tint else Paper).padding(horizontal = EdgePadding, vertical = 12.dp),
    horizontalArrangement = Arrangement.spacedBy(14.dp),
    verticalAlignment = Alignment.CenterVertically,
    content = content,
)

/** 이름과 값이 양쪽에 있는 줄. */
@Composable
fun FactRow(index: Int, name: String, value: String) = StripeRow(index) {
    Text(name, color = Print, style = MaterialTheme.typography.bodyMedium)
    Text(value, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.End)
}
