package com.nyangi.proctor.ui

import androidx.compose.foundation.background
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
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.RoomSharing
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.named
import com.nyangi.proctor.core.seats

private val COUNTS = 1..20

/** 구조도가 아직 없을 때. 카메라로 비추거나, 사진을 찍거나, 줄과 칸만 정해서 시작한다. */
@Composable
fun RoomStartScreen(setup: SetupState, onRooms: () -> Unit, onCamera: () -> Unit, onCreate: (Int, Int) -> Unit, modifier: Modifier = Modifier, onScan: (() -> Unit)? = null) {
    var rows by rememberSaveable { mutableIntStateOf(3) }
    var cols by rememberSaveable { mutableIntStateOf(4) }
    Column(modifier.fillMaxSize()) {
        TopBar(setup.room?.short ?: "교실 준비") {
            if (setup.rooms.isNotEmpty()) TextButton(onRooms, Modifier.heightIn(min = 48.dp)) { Text("다른 강의실", style = MaterialTheme.typography.labelLarge) }
        }
        setup.error?.let { Band(it, null) }
        if (setup.room != null) Sentence("이 강의실은 아직 구조도가 없습니다", Modifier.padding(horizontal = EdgePadding), style = MaterialTheme.typography.titleMedium)
        Sentence(
            if (setup.room == null) "시험장의 책상 배치를 먼저 만듭니다. 확인할 자리를 이 구조도에 표시합니다." else "책상을 찾은 뒤 배치를 확인하고 이 이름으로 저장하세요.",
            Modifier.padding(horizontal = EdgePadding),
        )
        Counts(rows, cols, { r, c -> rows = r; cols = c }, Modifier.padding(top = 12.dp))
        SeatMap(gridLayout(rows, cols), emptyList(), Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp))
        Column(Modifier.padding(horizontal = EdgePadding, vertical = 14.dp), Arrangement.spacedBy(10.dp)) {
            if (onScan != null) {
                MainButton("실시간 책상 스캔", onScan, Modifier.fillMaxWidth(), enabled = !setup.working)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SideButton("교실 사진으로 만들기", onCamera, Modifier.weight(1f))
                    SideButton("직접 만들기", { onCreate(rows, cols) }, Modifier.weight(1f))
                }
            } else {
                SideButton("사진 없이 이대로 만들기", { onCreate(rows, cols) }, Modifier.fillMaxWidth())
                MainButton("교실 사진으로 만들기", onCamera, Modifier.fillMaxWidth())
            }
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
    DESK("책상", "책상이나 줄, 칸의 이름을 누르세요"),
    SEATS("좌석 수", "책상을 누를 때마다 1석부터 ${MAX_SEATS}석까지 바뀝니다"),
    AISLE("통로", "통로가 있는 칸 사이를 누르세요"),
}

/** 구조도를 손으로 고친다. 한 번 누르면 한 가지가 바뀌고, 잘못 누르면 되돌린다. */
@Composable
fun RoomEditScreen(
    layout: ClassroomLayout,
    setup: SetupState,
    onRooms: () -> Unit,
    onSave: () -> Unit,
    onCounts: (Int, Int) -> Unit,
    onEdit: (ClassroomLayout) -> Unit,
    onCamera: () -> Unit,
    onScan: (() -> Unit)? = null,
    onScale: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var mode by rememberSaveable { mutableStateOf(Edit.DESK) }
    var strip by remember { mutableStateOf<Strip?>(null) }
    val picked = strip?.takeIf { mode == Edit.DESK && it.index < if (it.isRow) layout.rows else layout.cols }
    val before = remember { mutableStateListOf<ClassroomLayout>() }
    fun change(next: ClassroomLayout) {
        before += layout
        onEdit(next)
    }
    Column(modifier.fillMaxSize()) {
        RoomHeader(layout, setup, onRooms, onSave, onCamera, onScan)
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
        Row(Modifier.fillMaxWidth().padding(start = EdgePadding, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val hint = when {
                setup.working -> "사진에 맞춰 다시 찾는 중입니다"
                mode == Edit.DESK && layout.guesses() > 0 -> "점선은 짐작한 책상입니다. 없으면 누르세요"
                else -> mode.hint
            }
            Hint(hint, Modifier.weight(1f).padding(vertical = 6.dp))
            // 빈 칸이 많으면 한 번에 채우고 책상이 아닌 것만 빼는 편이 빠르다.
            val gaps = layout.gaps()
            if (mode == Edit.DESK && gaps > 0 && !setup.working) {
                TextButton({ change(layout.fillGaps()) }, Modifier.heightIn(min = 48.dp)) { Text("빈 칸 ${gaps}개 채우기", style = MaterialTheme.typography.labelLarge) }
            }
        }
        EditMap(
            layout,
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
            aisles = mode == Edit.AISLE,
            strips = mode == Edit.DESK,
            picked = picked,
            onStrip = { strip = if (it == picked) null else it },
            onDesk = { row, col -> change(if (mode == Edit.SEATS) layout.nextSeats(row, col) else layout.toggleDesk(row, col)) },
            onAisle = { change(layout.toggleAisle(it)) },
        )
        val undo = { onEdit(before.removeAt(before.lastIndex)) }
        if (picked != null) {
            StripPanel(layout, picked, before.isNotEmpty(), undo, { strip = null }) { next, moved ->
                strip = moved
                change(next)
            }
            return@Column
        }
        ScaleRow(layout, onScale)
        Row(Modifier.padding(start = EdgePadding, end = EdgePadding, bottom = 12.dp, top = 4.dp), Arrangement.spacedBy(10.dp)) {
            SideButton("되돌리기", undo, enabled = before.isNotEmpty())
            MainButton(if (setup.room != null && setup.rooms.named(setup.room) == null) "저장하고 감독으로" else "감독 화면으로", onDone, Modifier.weight(1f))
        }
    }
}

/** 어느 교실의 구조도인지와 저장했는지. 저장할 것이 있을 때만 저장 버튼이 나온다. */
@Composable
private fun RoomHeader(layout: ClassroomLayout, setup: SetupState, onRooms: () -> Unit, onSave: () -> Unit, onCamera: () -> Unit, onScan: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(onClickLabel = "다른 교실 고르기", onClick = onRooms).padding(start = EdgePadding, top = 8.dp, bottom = 8.dp, end = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    setup.room?.short ?: "이름 없는 강의실",
                    Modifier.weight(1f, fill = false).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(Icons.Down, null, Modifier.size(20.dp), tint = Dim)
            }
            Hint(savedState(layout, setup))
        }
        if (setup.unsaved) SideButton("저장", onSave)
        // 실시간으로 찾을 수 있으면 다시 찾는 길은 하나만 둔다. 사진은 그 안에서 고른다.
        IconButton(onScan ?: onCamera, Modifier.size(48.dp), enabled = !setup.working) { Icon(Icons.Camera, "카메라로 책상 다시 찾기") }
    }
}

private fun savedState(layout: ClassroomLayout, setup: SetupState): String {
    val size = listOfNotNull("${layout.seats().size}석", layout.guesses().takeIf { it > 0 }?.let { "그중 ${it}석은 짐작" }, layout.gaps().takeIf { it > 0 }?.let { "빈 칸 $it" }).joinToString(", ")
    val saved = setup.rooms.named(setup.room)
    return when {
        setup.room == null -> "$size. 저장하면 다음에 다시 씁니다"
        saved == null -> "$size. 아직 저장하지 않았습니다"
        setup.unsaved -> "바뀜: ${layout.changesFrom(saved.layout).joinToString(", ")}" +
            // 다른 감독관이 쓰는 구조도도 바뀌므로 누르기 전에 알린다.
            if (setup.sharing == RoomSharing.OFF) "" else ". 저장하면 서버의 것도 바뀝니다"
        else -> "${setup.room?.school}, $size, 저장됨"
    }
}

/** 고른 줄이나 칸을 한꺼번에 고친다. [onChange]에는 바뀐 구조도와, 바뀐 뒤에도 골라 둘 줄이나 칸을 넘긴다. */
@Composable
private fun StripPanel(
    layout: ClassroomLayout,
    strip: Strip,
    canUndo: Boolean,
    onUndo: () -> Unit,
    onClose: () -> Unit,
    onChange: (ClassroomLayout, Strip?) -> Unit,
) {
    val desks = layout.desksOf(strip)
    val found = desks.count { it.found }
    val word = if (strip.isRow) "줄" else "칸"
    val count = if (strip.isRow) layout.rows else layout.cols
    Column(Modifier.background(Cell).padding(start = EdgePadding, end = EdgePadding, bottom = 12.dp), Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(strip.name, style = MaterialTheme.typography.titleLarge)
            Hint("책상 ${desks.size}개 중 ${found}개", Modifier.weight(1f).padding(start = 10.dp))
            TextButton(onUndo, Modifier.heightIn(min = 48.dp), canUndo) { Text("되돌리기", style = MaterialTheme.typography.labelLarge) }
            TextButton(onClose, Modifier.heightIn(min = 48.dp)) { Text("닫기", style = MaterialTheme.typography.labelLarge) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val full = found == desks.size
            SideButton(if (full) "책상 모두 빼기" else "책상 모두 놓기", { onChange(layout.fill(strip, !full), strip) }, Modifier.weight(1f))
            SideButton("$word 없애기", { onChange(layout.remove(strip), null) }, Modifier.weight(1f), count > COUNTS.first)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val more = count < COUNTS.last
            val (near, far) = if (strip.isRow) "앞에" to "뒤에" else "왼쪽에" to "오른쪽에"
            SideButton("$near $word 넣기", { onChange(layout.insert(strip, after = false), strip.copy(index = strip.index + 1)) }, Modifier.weight(1f), more)
            SideButton("$far $word 넣기", { onChange(layout.insert(strip, after = true), strip) }, Modifier.weight(1f), more)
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

/**
 * 고칠 수 있는 구조도. [aisles]면 책상 대신 칸 사이를 고른다. [ends]면 위치를 재는 두 책상을 희게 칠한다.
 * [strips]면 왼쪽과 위에 줄과 칸의 이름을 적고, 누르면 [onStrip]을 부른다.
 */
@Composable
fun EditMap(
    layout: ClassroomLayout,
    modifier: Modifier = Modifier,
    aisles: Boolean = false,
    ends: Boolean = false,
    strips: Boolean = false,
    picked: Strip? = null,
    onStrip: (Strip) -> Unit = {},
    onDesk: (Int, Int) -> Unit = { _, _ -> },
    onAisle: (Int) -> Unit = {},
) {
    val text = rememberTextMeasurer()
    val names = remember(layout) { layout.seats().associate { Triple(it.desk.row, it.desk.col, it.indexInDesk) to it.id } }
    val missing = layout.gaps()
    Zoomable(
        modifier,
        zoomable = !ends,
        layout = layout,
        description = "책상 구조도 ${layout.rows}줄 ${layout.cols}칸, ${names.size}석, 짐작한 책상 ${layout.guesses()}, 빈 칸 $missing",
        // 빠르게 이어서 누를 수 있게 두 번 눌러 확대하기는 끈다.
        doubleTap = false,
        head = if (aisles || strips) 34.dp else 0.dp,
        lead = if (strips) 38.dp else 0.dp,
        // 고른 줄의 테두리가 끝에서 잘리지 않게 한다.
        side = if (strips) 2.dp else 0.dp,
        onTap = { g, p ->
            val strip = if (strips) g.stripAt(p) else null
            when {
                strip != null -> onStrip(strip)
                aisles -> g.boundaryAt(p.x)?.let(onAisle)
                else -> g.cellAt(p)?.let { (row, col) -> onDesk(row, col) }
            }
        },
    ) { g, zoom, pan ->
        withTransform({ translate(pan.x, pan.y); scale(zoom, zoom, Offset.Zero) }) {
            if (aisles) drawAisles(g, layout)
            if (strips) drawStripNames(g, layout, picked, text)
            drawPodium(g, text)
            for (row in 0 until layout.rows) for (col in 0 until layout.cols) {
                val desk = layout.deskAt(row, col)
                if (desk.found) {
                    drawDesk(g, desk, live = !desk.guessed)
                    drawNames(g, desk, text, { names[Triple(row, col, it)].orEmpty() }, faint = desk.guessed)
                } else {
                    drawEmpty(g, row, col)
                }
            }
            picked?.let { g.strip(it) }?.let { drawRoundRect(Bright, it.topLeft, it.size, CornerRadius(6.dp.toPx()), Stroke(2.dp.toPx())) }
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

/** 왼쪽에는 줄의 이름, 위에는 칸의 이름. 누를 수 있으므로 버튼처럼 테두리를 둔다. */
private fun DrawScope.drawStripNames(g: MapGeometry, layout: ClassroomLayout, picked: Strip?, text: TextMeasurer) {
    val gap = 4.dp.toPx()
    val all = List(layout.rows) { Strip(true, it) } + List(layout.cols) { Strip(false, it) }
    for (strip in all) {
        val on = strip == picked
        val area = g.strip(strip)
        val box = if (strip.isRow) {
            val half = minOf(area.height * 0.4f, 15.dp.toPx())
            Rect(area.left - 38.dp.toPx() + gap, area.center.y - half, area.left - gap, area.center.y + half)
        } else {
            Rect(area.left + area.width * 0.07f, area.top - 34.dp.toPx() + gap, area.right - area.width * 0.07f, area.top - gap)
        }
        val round = CornerRadius(4.dp.toPx())
        if (on) drawRoundRect(Bright, box.topLeft, box.size, round) else drawRoundRect(Frame, box.topLeft, box.size, round, Stroke(1.2.dp.toPx()))
        val size = minOf(14.dp.toPx(), box.width * 0.42f, box.height * 0.6f)
        drawCentered(text, strip.name, box, TextStyle(if (on) Night else Bright, size.toSp(), FontWeight.SemiBold))
    }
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
