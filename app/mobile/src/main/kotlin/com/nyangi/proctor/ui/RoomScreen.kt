package com.nyangi.proctor.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.seats

private val COUNTS = 1..20

/** 구조도가 아직 없을 때. 사진으로 만들거나 줄과 칸만 정해서 시작한다. */
@Composable
fun RoomStartScreen(setup: SetupState, onCamera: () -> Unit, onCreate: (Int, Int) -> Unit, modifier: Modifier = Modifier) {
    var rows by rememberSaveable { mutableIntStateOf(3) }
    var cols by rememberSaveable { mutableIntStateOf(4) }
    Column(modifier.fillMaxSize()) {
        TopBar("교실 준비")
        setup.error?.let { Band(it, null) }
        Sentence("시험장의 책상 배치를 먼저 만듭니다. 확인할 자리를 이 구조도에 표시합니다.", Modifier.padding(horizontal = EdgePadding))
        Counts(rows, cols, { r, c -> rows = r; cols = c }, Modifier.padding(top = 12.dp))
        SeatMap(gridLayout(rows, cols), emptyList(), Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp))
        Column(Modifier.padding(horizontal = EdgePadding, vertical = 14.dp), Arrangement.spacedBy(10.dp)) {
            SideButton("사진 없이 이대로 만들기", { onCreate(rows, cols) }, Modifier.fillMaxWidth())
            MainButton("교실 사진으로 만들기", onCamera, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun Counts(rows: Int, cols: Int, onChange: (Int, Int) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(horizontal = 8.dp), Arrangement.SpaceEvenly) {
        Stepper("줄", rows, COUNTS, { onChange(it, cols) })
        Stepper("칸", cols, COUNTS, { onChange(rows, it) })
    }
}

private enum class Edit(val word: String, val hint: String) {
    DESK("책상", "책상을 누르면 빠지고, 점선을 누르면 책상이 됩니다"),
    SEATS("좌석 수", "책상을 누를 때마다 1석, 2석, 3석으로 바뀝니다"),
    AISLE("통로", "통로가 있는 칸 사이를 누르세요"),
}

/** 구조도를 손으로 고친다. 한 번 누르면 한 가지가 바뀌고, 잘못 누르면 되돌린다. */
@Composable
fun RoomEditScreen(
    layout: ClassroomLayout,
    setup: SetupState,
    onCounts: (Int, Int) -> Unit,
    onEdit: (ClassroomLayout) -> Unit,
    onCamera: () -> Unit,
    onScale: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var mode by rememberSaveable { mutableStateOf(Edit.DESK) }
    val before = remember { mutableStateListOf<ClassroomLayout>() }
    fun change(next: ClassroomLayout) {
        before += layout
        onEdit(next)
    }
    Column(modifier.fillMaxSize()) {
        TopBar("책상 구조도") {
            val missing = layout.rows * layout.cols - layout.desks.count { it.found }
            Hint("${layout.seats().size}석" + if (missing > 0) ", 빈 칸 $missing" else "")
            IconButton(onCamera, Modifier.size(48.dp)) { Icon(Icons.Camera, "교실 사진 찍기") }
        }
        if (setup.working) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Bright, trackColor = Cell)
        setup.error?.let { Band(it, null) }
        Counts(layout.rows, layout.cols, { r, c -> before += layout; onCounts(r, c) })
        Choices(
            Edit.entries.map { it.word },
            mode.ordinal,
            { mode = Edit.entries[it] },
            Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 6.dp),
        )
        if (mode == Edit.SEATS) {
            Row(Modifier.fillMaxWidth().padding(horizontal = EdgePadding), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Hint("모든 책상을")
                Choices(List(MAX_SEATS) { "${it + 1}석" }, layout.sameSeats()?.minus(1), { change(layout.allSeats(it + 1)) }, Modifier.weight(1f))
            }
        }
        Hint(if (setup.working) "사진에 맞춰 다시 찾는 중입니다" else mode.hint, Modifier.padding(horizontal = EdgePadding, vertical = 6.dp))
        EditMap(
            layout,
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
            aisles = mode == Edit.AISLE,
            onDesk = { row, col -> change(if (mode == Edit.SEATS) layout.nextSeats(row, col) else layout.toggleDesk(row, col)) },
            onAisle = { change(layout.toggleAisle(it)) },
        )
        ScaleRow(layout, onScale)
        Row(Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 12.dp, top = 4.dp), Arrangement.spacedBy(10.dp)) {
            SideButton("되돌리기", { onEdit(before.removeAt(before.lastIndex)) }, enabled = before.isNotEmpty())
            MainButton("감독 화면으로", onDone, Modifier.weight(1f))
        }
    }
}

@Composable
private fun ScaleRow(layout: ClassroomLayout, onScale: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onScale).heightIn(min = 56.dp).padding(start = EdgePadding, end = 14.dp),
        Arrangement.spacedBy(8.dp),
        Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("책상 위치 (선택)", style = MaterialTheme.typography.titleMedium)
            Hint(if (layout.scale == null) "넣지 않으면 추정 위치와 범위를 그릴 수 없습니다" else "넣었습니다. 추정 위치와 범위를 그립니다")
        }
        Icon(Icons.Next, null, Modifier.size(20.dp), tint = Dim)
    }
}

/** 고칠 수 있는 구조도. [aisles]면 책상 대신 칸 사이를 고른다. [ends]면 위치를 재는 두 책상을 희게 칠한다. */
@Composable
fun EditMap(
    layout: ClassroomLayout,
    modifier: Modifier = Modifier,
    aisles: Boolean = false,
    ends: Boolean = false,
    onDesk: (Int, Int) -> Unit = { _, _ -> },
    onAisle: (Int) -> Unit = {},
) {
    val text = rememberTextMeasurer()
    val names = remember(layout) { layout.seats().associate { Triple(it.desk.row, it.desk.col, it.indexInDesk) to it.id } }
    val missing = layout.rows * layout.cols - layout.desks.count { it.found }
    Zoomable(
        modifier,
        zoomable = !ends,
        layout = layout,
        description = "책상 구조도 ${layout.rows}줄 ${layout.cols}칸, ${names.size}석, 빈 칸 $missing",
        // 빠르게 이어서 누를 수 있게 두 번 눌러 확대하기는 끈다.
        doubleTap = false,
        head = if (aisles) 34.dp else 0.dp,
        onTap = { g, p -> if (aisles) g.boundaryAt(p.x)?.let(onAisle) else g.cellAt(p)?.let { (row, col) -> onDesk(row, col) } },
    ) { g, zoom, pan ->
        withTransform({ translate(pan.x, pan.y); scale(zoom, zoom, Offset.Zero) }) {
            if (aisles) drawAisles(g, layout)
            drawPodium(g, text)
            for (row in 0 until layout.rows) for (col in 0 until layout.cols) {
                val desk = layout.deskAt(row, col)
                if (desk.found) {
                    drawDesk(g, desk)
                    drawNames(g, desk, text, { names[Triple(row, col, it)].orEmpty() })
                } else {
                    drawEmpty(g, row, col)
                }
            }
            if (ends) for ((name, desk) in listOf(layout.firstName() to layout.deskAt(0, 0), layout.lastName() to layout.deskAt(layout.rows - 1, layout.cols - 1))) {
                val r = g.desk(desk.row, desk.col)
                drawRoundRect(Bright, r.topLeft, r.size, CornerRadius(4.dp.toPx()))
                drawCentered(text, name, r, TextStyle(Night, (r.height * 0.42f).coerceAtMost(18.dp.toPx()).toSp(), FontWeight.Bold))
            }
        }
    }
}

/** 못 찾았거나 뺀 칸. */
private fun DrawScope.drawEmpty(g: MapGeometry, row: Int, col: Int) {
    val r = g.desk(row, col)
    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
    drawRoundRect(Dim, r.topLeft, r.size, CornerRadius(4.dp.toPx()), Stroke(1.5.dp.toPx(), pathEffect = dash))
    val arm = r.height * 0.18f
    drawLine(Dim, r.center - Offset(arm, 0f), r.center + Offset(arm, 0f), 1.5.dp.toPx())
    drawLine(Dim, r.center - Offset(0f, arm), r.center + Offset(0f, arm), 1.5.dp.toPx())
}

private fun DrawScope.drawAisles(g: MapGeometry, layout: ClassroomLayout) {
    val radius = 9.dp.toPx()
    for (col in 0 until layout.cols - 1) {
        val x = g.boundary(col)
        val on = col in layout.aisles
        if (on) drawRect(Edge, Offset(x - g.pitch * 0.2f, g.rowsTop), Size(g.pitch * 0.4f, g.rowsBottom - g.rowsTop))
        val at = Offset(x, g.rowsTop - 18.dp.toPx())
        if (on) drawCircle(Bright, radius, at) else drawCircle(Dim, radius, at, style = Stroke(1.5.dp.toPx()))
    }
}
