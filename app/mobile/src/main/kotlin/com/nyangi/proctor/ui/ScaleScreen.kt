package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.RoomScale

/** 구조도와 교실 좌표(m)를 맞춘다. 책상 두 개의 위치만 있으면 나머지는 사이를 고르게 나눈다. */
@Composable
fun ScaleScreen(layout: ClassroomLayout, onSave: (RoomScale?) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val old = layout.scale
    var firstX by rememberSaveable { mutableStateOf(old?.firstX.word()) }
    var firstY by rememberSaveable { mutableStateOf(old?.firstY.word()) }
    var lastX by rememberSaveable { mutableStateOf(old?.lastX.word()) }
    var lastY by rememberSaveable { mutableStateOf(old?.lastY.word()) }
    val scale = scaleOf(firstX, firstY, lastX, lastY)
    val problem = scale?.let { layout.problemWith(it) }

    Column(modifier.fillMaxSize().imePadding()) {
        TopBar("책상 위치", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = EdgePadding), Arrangement.spacedBy(10.dp)) {
            Sentence("희게 칠한 두 책상의 가운데가 기준점에서 몇 m인지 적어 주세요. 기준점은 센서 위치를 잴 때와 같아야 합니다.")
            EditMap(layout, Modifier.padding(top = 6.dp).fillMaxWidth().height(230.dp), ends = true)
            Point("${layout.firstName()} 책상", firstX, { firstX = it }, firstY, { firstY = it })
            Point("${layout.lastName()} 책상", lastX, { lastX = it }, lastY, { lastY = it }, last = true)
            if (problem != null) Hint(problem, color = Bright)
        }
        Row(Modifier.padding(horizontal = EdgePadding, vertical = 12.dp), Arrangement.spacedBy(10.dp)) {
            if (old != null) SideButton("지우기", { onSave(null) })
            MainButton("저장", { onSave(scale) }, Modifier.weight(1f), scale != null && problem == null)
        }
    }
}

@Composable
private fun Point(name: String, x: String, onX: (String) -> Unit, y: String, onY: (String) -> Unit, last: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Meters("가로", x, onX, Modifier.weight(1f), ImeAction.Next)
            Meters("세로", y, onY, Modifier.weight(1f), if (last) ImeAction.Done else ImeAction.Next)
        }
    }
}

@Composable
private fun Meters(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier, action: ImeAction) = OutlinedTextField(
    value,
    onChange,
    modifier,
    label = { Text(label) },
    suffix = { Text("m") },
    isError = value.isNotBlank() && value.meters() == null,
    singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = action),
)

private fun Float?.word() = this?.toBigDecimal()?.stripTrailingZeros()?.toPlainString().orEmpty()

private fun String.meters() = trim().replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }

fun scaleOf(firstX: String, firstY: String, lastX: String, lastY: String): RoomScale? {
    val (a, b, c, d) = listOf(firstX, firstY, lastX, lastY).map { it.meters() ?: return null }
    return RoomScale(a, b, c, d)
}

/** 두 책상이 떨어져 있어야 할 방향에서 값이 같으면 거리를 잴 수 없다. */
fun ClassroomLayout.problemWith(s: RoomScale): String? = when {
    cols > 1 && s.firstX == s.lastX -> "두 책상의 가로 값이 같습니다. 다시 확인해 주세요."
    rows > 1 && s.firstY == s.lastY -> "두 책상의 세로 값이 같습니다. 다시 확인해 주세요."
    else -> null
}
