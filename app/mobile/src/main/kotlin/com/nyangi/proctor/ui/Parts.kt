package com.nyangi.proctor.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.nyangi.proctor.data.RfState

private val barHeights = listOf(0.45f, 0.72f, 1f)

/** 단계를 센서 막대와 같은 모양으로 나타낸다. 평소는 모두 비고 경고는 셋 다 찬다. */
@Composable
fun Level(state: RfState, modifier: Modifier = Modifier, color: Color = Bright) {
    Canvas(modifier.size(18.dp, 16.dp)) {
        val bar = 4.dp.toPx()
        val step = (size.width - bar) / 2
        barHeights.forEachIndexed { i, h ->
            drawRect(if (i < state.ordinal) color else Frame, Offset(i * step, size.height * (1 - h)), Size(bar, size.height * h))
        }
    }
}

@Composable
fun StateLabel(state: RfState, color: Color = Bright) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Level(state, color = color)
        Text(state.word, color = color, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun Tag(text: String) = Text(
    text,
    Modifier.border(1.5.dp, Dim, RoundedCornerShape(4.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
    style = MaterialTheme.typography.labelMedium,
    maxLines = 1,
)

/** 두 줄이 넘을 수 있는 글. 읽어 주는 기능에는 원래 글자를 그대로 넘긴다. */
@Composable
fun Sentence(text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified, style: TextStyle = LocalTextStyle.current) =
    Text(text.wholeWords(), modifier.clearAndSetSemantics { if (text.isNotEmpty()) this.text = AnnotatedString(text) }, color = color, style = style)

@Composable
fun Hint(text: String, modifier: Modifier = Modifier, color: Color = Dim) =
    Sentence(text, modifier, color, MaterialTheme.typography.bodyMedium)

/** 큰 글자 아래에 비워 둘 줄 수. 폭이 좁거나 글자가 크면 한 줄이 두 줄이 되므로 처음부터 두 줄을 비운다. */
@Composable
fun linesUnder(width: Dp) = if (width < 380.dp || LocalDensity.current.fontScale > 1.15f) 2 else 1

/** 흐린 글자 [lines]줄의 높이. 글자마다 줄 높이가 조금씩 달라서 넉넉히 잡는다. */
@Composable
fun linesHeight(lines: Int) = with(LocalDensity.current) { if (fontScale > 1.15f) 14.sp.toDp() * 1.9f else 23.sp.toDp() } * lines

/** 큰 글자와 그 아래 [lines]줄의 높이. */
@Composable
fun topHeight(width: Dp, lines: Int) = 26.dp + readoutHeight(width - EdgePadding * 2) + linesHeight(lines)

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, top: Dp = 28.dp) = Text(
    text,
    modifier.padding(start = EdgePadding, end = EdgePadding, top = top, bottom = 8.dp).semantics { heading() },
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

/** 화면의 첫 번째 동작. [now]면 지금 할 일이라 분홍이다. */
@Composable
fun MainButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, now: Boolean = false) = Button(
    onClick,
    modifier.heightIn(min = if (now) 58.dp else 52.dp),
    enabled,
    shape = ControlShape,
    colors = ButtonDefaults.buttonColors(if (now) Now else Bright, if (now) NowInk else Night, disabledContainerColor = Cell, disabledContentColor = Dim),
    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
) { Sentence(text, style = MaterialTheme.typography.labelLarge.copy(textAlign = TextAlign.Center)) }

@Composable
fun SideButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) = OutlinedButton(
    onClick,
    modifier.heightIn(min = 52.dp),
    enabled,
    shape = ControlShape,
    colors = ButtonDefaults.outlinedButtonColors(Color.Transparent, Bright, disabledContentColor = Dim),
    border = BorderStroke(1.5.dp, if (enabled) Frame else Rule),
    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
) {
    if (icon != null) {
        Icon(icon, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
    }
    Sentence(text, style = MaterialTheme.typography.labelLarge.copy(textAlign = TextAlign.Center))
}

/** 흰 띠. 지금 화면을 그대로 믿으면 안 될 때 쓴다. 어두운 화면에서 하나뿐인 밝은 면이다. */
@Composable
fun Band(title: String, detail: String?, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().background(Bright).padding(horizontal = EdgePadding, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Notice, null, tint = Night)
        Column {
            Sentence(title, color = Night, style = MaterialTheme.typography.titleMedium)
            if (detail != null) Hint(detail, color = Night)
        }
    }
}

/** 몇 개 중 하나를 고르는 줄. 고른 칸은 흰색이다. */
@Composable
fun Choices(options: List<String>, selected: Int?, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.clip(ControlShape).background(Cell)) {
        options.forEachIndexed { i, name ->
            val on = i == selected
            Text(
                name,
                Modifier.weight(1f)
                    .selectable(on, role = Role.RadioButton) { onSelect(i) }
                    .background(if (on) Bright else Color.Transparent, ControlShape)
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 4.dp, vertical = 14.dp),
                color = if (on) Night else Bright,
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

/** 목록의 한 줄. 줄마다 아래에 가는 선을 긋는다. */
@Composable
fun LineRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) = Row(
    modifier.fillMaxWidth().ruled().padding(horizontal = EdgePadding, vertical = 13.dp),
    horizontalArrangement = Arrangement.spacedBy(14.dp),
    verticalAlignment = Alignment.CenterVertically,
    content = content,
)

fun Modifier.ruled() = drawBehind {
    val y = size.height - 0.5.dp.toPx()
    drawLine(Rule, Offset(EdgePadding.toPx(), y), Offset(size.width - EdgePadding.toPx(), y), 1.dp.toPx())
}

/** 다른 것을 보는 동안에도 볼 이벤트가 있음을 알리는 줄. [now]면 지금 확인할 것이라 분홍이다. 제목 옆에 "예시"가 없는 화면에서는 [tag]로 알린다. */
@Composable
fun Notice(title: String, now: Boolean, onClick: () -> Unit, detail: String? = null, tag: String? = null) = Row(
    Modifier.fillMaxWidth().clickable(onClickLabel = "보러 가기", onClick = onClick).background(Cell).heightIn(min = 48.dp)
        .padding(start = EdgePadding, end = 12.dp, top = 8.dp, bottom = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(10.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Sentence(title, color = if (now) Now else Bright, style = MaterialTheme.typography.titleMedium)
        if (detail != null) Hint(detail)
    }
    if (tag != null) Tag(tag)
    Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
}

/** 이름과 값이 양쪽에 있는 줄. */
@Composable
fun FactRow(name: String, value: String) = LineRow {
    Hint(name)
    Text(value, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.End)
}

/** 고를 수 있는 이름 하나. */
@Composable
fun Pick(name: String, on: Boolean, onClick: () -> Unit) = Text(
    name,
    Modifier.clip(ControlShape)
        .background(if (on) Bright else Color.Transparent)
        .border(1.5.dp, if (on) Bright else Frame, ControlShape)
        .selectable(on, role = Role.RadioButton, onClick = onClick)
        .heightIn(min = 48.dp)
        .padding(horizontal = 16.dp, vertical = 14.dp),
    color = if (on) Night else Bright,
    style = MaterialTheme.typography.labelLarge,
)

/** 되돌릴 수 없는 일을 하기 전에 묻는다. 엄지가 닿게 화면 아래에 띄운다. 바깥을 누르면 취소다. */
@Composable
fun Ask(title: String, body: String, onCancel: () -> Unit, answers: @Composable ColumnScope.() -> Unit) =
    Dialog(onCancel, DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onCancel() } }, Alignment.BottomCenter) {
            Column(
                Modifier.fillMaxWidth().background(Cell).pointerInput(Unit) { detectTapGestures {} }.padding(EdgePadding),
                Arrangement.spacedBy(10.dp),
            ) {
                Sentence(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                Sentence(body, Modifier.padding(bottom = 8.dp))
                answers()
                SideButton("취소", onCancel, Modifier.fillMaxWidth())
            }
        }
    }
