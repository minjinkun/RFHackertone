package com.nyangi.proctor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.PatrolLeg
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.seats
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import kotlin.math.roundToInt

/** 구조도에 그릴 이벤트 하나. */
data class Spot(
    val eventId: String,
    val state: RfState,
    val place: Place,
    /** false면 지난 위치라서 빗금과 점선으로 그린다. */
    val current: Boolean,
    val reviewed: Boolean,
    /** 지난 위치에 붙이는 말. 예: "23초 전 위치" */
    val note: String?,
)

/** 급한 것이 나중에 그려져 위로 오게 뒤에서부터 늘어놓는다. */
fun MonitorState.spots(events: List<RfEvent> = snapshot.activeEvents) = events.byUrgency().asReversed().mapNotNull { e ->
    val place = places[e.eventId] ?: return@mapNotNull null
    val current = isCurrent(place)
    val note = if (current) null else placeTime(place)?.let { "${ago(now, it)} 위치" } ?: "지난 위치"
    Spot(e.eventId, e.state, place, current, e.reviewStatus != ReviewStatus.UNREVIEWED, note)
}

private val podiumHeight = 34.dp
private val maxPitch = 104.dp

/** 순찰 경로를 그릴 때 책상 바깥에 비워 두는 폭. */
private val patrolRoom = 20.dp

/**
 * 책상 구조도와 그 위의 위치 표시.
 *
 * [onSpot]은 칠해진 좌석을 눌렀을 때 부른다. [zoomable]이면 두 손가락으로 움직이고 두 번 눌러 확대한다.
 */
@Composable
fun SeatMap(
    layout: ClassroomLayout,
    spots: List<Spot>,
    modifier: Modifier = Modifier,
    /** 좌석의 지금 상태를 모르면 사람 자리의 색을 뺀다. */
    live: Boolean = true,
    zoomable: Boolean = false,
    /** 비어 있지 않으면 감독관이 도는 길을 그린다. */
    patrol: List<PatrolLeg> = emptyList(),
    onSpot: ((String) -> Unit)? = null,
) {
    val text = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelMedium
    val seatNames = remember(layout) { layout.seats().associate { (it.desk.row to it.desk.col) to it.indexInDesk to it.id } }
    val seatSpots = remember(spots) { spots.flatMap { s -> s.place.seatIds.map { it to s } }.toMap() }

    Zoomable(modifier, zoomable, layout, onTap = { g, p ->
        val (row, col) = g.cellAt(p) ?: return@Zoomable
        val desk = layout.desks.firstOrNull { it.found && it.row == row && it.col == col } ?: return@Zoomable
        val index = (0 until desk.seats).minBy { kotlin.math.abs(g.seat(desk, it).center.x - p.x) }
        seatSpots[seatNames[(row to col) to index]]?.let { onSpot?.invoke(it.eventId) }
    }, description = describe(layout, spots), head = if (patrol.isEmpty()) 0.dp else patrolRoom, side = if (patrol.isEmpty()) 0.dp else patrolRoom) { g, zoom, pan ->
        withTransform({ translate(pan.x, pan.y); scale(zoom, zoom, Offset.Zero) }) {
            // 옅은 채움은 책상 아래에 깔고, 같은 곳의 이벤트가 여럿이어도 진해지지 않게 한 번에 칠한다.
            val ranges = Path()
            for (spot in spots) if (spot.current) outlinePath(g, spot)?.let(ranges::addPath)
            drawPath(ranges, Red.copy(alpha = 0.12f))
            drawPodium(g, text)
            drawPatrol(g.patrol(patrol))
            val desks = layout.desks.filter { it.found }
            fun name(desk: Desk) = { i: Int -> seatNames[(desk.row to desk.col) to i].orEmpty() }
            fun spot(desk: Desk) = { i: Int -> seatSpots[seatNames[(desk.row to desk.col) to i]] }
            for (desk in desks) drawDesk(g, desk, live, spot(desk))
            for (spot in spots) drawArea(g, spot)
            // 범위의 선이 좌석 이름을 가리지 않게 이름을 나중에 쓴다.
            for (desk in desks) drawNames(g, desk, text, name(desk), spot(desk))
            for (spot in spots) spot.place.center?.let { drawCat(g.point(it), (g.pitch * 0.42f).coerceIn(12.dp.toPx(), 34.dp.toPx()), spot.current) }
        }
        for (spot in spots) drawNote(g, spot, seatNames, layout, text, label, zoom, pan)
    }
}

private fun describe(layout: ClassroomLayout, spots: List<Spot>) = buildString {
    append("책상 구조도 ${layout.rows}줄 ${layout.cols}칸, ${layout.seats().size}석.")
    for (s in spots.asReversed()) append(" ${s.place.label} ${s.state.word}${s.note?.let { ", $it" } ?: ""}.")
}

/** 확대와 이동을 맡는 틀. [draw]에는 확대 배율과 이동 거리를 넘긴다. */
@Composable
fun Zoomable(
    modifier: Modifier,
    zoomable: Boolean,
    layout: ClassroomLayout,
    description: String,
    onTap: (MapGeometry, Offset) -> Unit,
    doubleTap: Boolean = true,
    head: Dp = 0.dp,
    side: Dp = 0.dp,
    draw: DrawScope.(MapGeometry, Float, Offset) -> Unit,
) {
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val area = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val g = remember(layout, area, density, head, side) {
            with(density) { MapGeometry(layout, area, minOf(podiumHeight.toPx(), area.height * 0.11f), maxPitch.toPx(), head.toPx(), side.toPx()) }
        }
        var zoom by remember { mutableFloatStateOf(1f) }
        var pan by remember { mutableStateOf(Offset.Zero) }
        val tap by rememberUpdatedState(onTap)
        val geometry by rememberUpdatedState(g)

        fun move(next: Float, around: Offset, by: Offset) {
            val z = next.coerceIn(1f, 4f)
            val moved = (pan - around) * (z / zoom) + around + by
            zoom = z
            pan = Offset(
                moved.x.coerceIn(geometry.area.width * (1 - z), 0f),
                moved.y.coerceIn(geometry.area.height * (1 - z), 0f),
            )
        }

        val gestures = if (!zoomable) Modifier else Modifier.pointerInput(Unit) {
            detectTransformGestures { center, by, change, _ -> move(zoom * change, center, by) }
        }
        Canvas(
            Modifier.fillMaxSize().clipToBounds().then(gestures)
                .pointerInput(doubleTap && zoomable) {
                    detectTapGestures(
                        onDoubleTap = if (doubleTap && zoomable) {
                            { at -> if (zoom > 1f) move(1f, at, Offset.Zero) else move(2.2f, at, Offset.Zero) }
                        } else {
                            null
                        },
                    ) { at -> tap(geometry, (at - pan) / zoom) }
                }
                .semantics { contentDescription = description },
        ) { draw(g, zoom, pan) }

        if (zoom > 1f) {
            Box(Modifier.align(Alignment.TopEnd)) {
                IconButton(
                    { move(1f, Offset.Zero, Offset.Zero) },
                    Modifier.size(48.dp).background(Paper, RoundedCornerShape(8.dp)).border(1.5.dp, Ink, RoundedCornerShape(8.dp)),
                ) { Icon(Icons.Whole, "구조도 전체 보기") }
            }
        }
    }
}

fun DrawScope.drawPodium(g: MapGeometry, text: TextMeasurer) {
    val r = CornerRadius(4.dp.toPx())
    drawRoundRect(Tint, g.podium.topLeft, g.podium.size, r)
    drawRoundRect(Line, g.podium.topLeft, g.podium.size, r, Stroke(1.5.dp.toPx()))
    drawCentered(text, "교탁", g.podium, TextStyle(Print, minOf(14.dp.toPx(), g.podium.height * 0.5f).toSp(), FontWeight.Bold))
}

fun DrawScope.drawDesk(
    g: MapGeometry,
    desk: Desk,
    live: Boolean = true,
    spot: (Int) -> Spot? = { null },
) {
    val round = CornerRadius(3.dp.toPx())
    val whole = g.desk(desk.row, desk.col)
    val thin = (g.pitch * 0.028f).coerceIn(1.2.dp.toPx(), 2.2.dp.toPx())

    drawRoundRect(Line, whole.topLeft, whole.size, round, Stroke(thin))
    for (i in 1 until desk.seats) {
        val x = g.seat(desk, i).left
        drawLine(Line, Offset(x, whole.top), Offset(x, whole.bottom), thin / 2)
    }
    for (i in 0 until desk.seats) {
        val seat = g.seat(desk, i)
        val chair = g.chair(desk, i)
        val s = spot(i)
        when {
            s == null -> Unit
            !s.current -> {
                drawHatch(seat)
                drawRoundRect(Ink, seat.topLeft, seat.size, round, Stroke(thin * 1.2f))
            }
            s.alarm -> drawRoundRect(Red, seat.topLeft, seat.size, round)
            s.state >= RfState.WATCH -> {
                if (!s.reviewed) drawRoundRect(Tint, seat.topLeft, seat.size, round)
                drawRoundRect(Red, seat.topLeft, seat.size, round, Stroke(thin * 1.8f))
            }
            else -> drawRoundRect(Ink, seat.topLeft, seat.size, round, Stroke(thin * 1.4f))
        }
        if (s == null) {
            drawMark(chair.topLeft, chair.size, 0f, Line, thin, empty = if (live) Soft else Paper)
        } else if (s.current) {
            drawMark(chair.topLeft, chair.size, s.state.fill, Ink, thin, empty = Paper)
        } else {
            drawHatch(chair, chair.width / 2)
            drawMark(chair.topLeft, chair.size, 0f, Ink, thin)
        }
    }
}

/** 빨강으로 채우는 자리. 지금 가서 봐야 하는 곳에만 쓴다. */
private val Spot.alarm get() = current && !reviewed && state == RfState.ALERT

fun DrawScope.drawNames(g: MapGeometry, desk: Desk, text: TextMeasurer, name: (Int) -> String, spot: (Int) -> Spot? = { null }) {
    val size = seatFont(g, desk, name(desk.seats - 1))
    for (i in 0 until desk.seats) {
        val s = spot(i)
        val color = when {
            s == null -> Print
            s.alarm -> Paper
            else -> Ink
        }
        drawCentered(text, name(i), g.seat(desk, i), TextStyle(color, size, FontWeight.Bold), if (s != null && !s.current) Paper else null)
    }
}

private fun DrawScope.seatFont(g: MapGeometry, desk: Desk, longest: String) = minOf(
    g.desk(desk.row, desk.col).height * 0.52f,
    g.seat(desk, 0).width / (longest.length.coerceAtLeast(2) * 0.78f),
    22.dp.toPx(),
).toSp()

private fun DrawScope.drawHatch(area: Rect, radius: Float = 0f) {
    val gap = 5.dp.toPx()
    val shape = Path().apply { addRoundRect(androidx.compose.ui.geometry.RoundRect(area, CornerRadius(radius))) }
    clipPath(shape) {
        drawRect(Paper, area.topLeft, area.size)
        var x = area.left - area.height
        while (x < area.right) {
            drawLine(Ink, Offset(x, area.bottom), Offset(x + area.height, area.top), 1.2.dp.toPx())
            x += gap
        }
    }
}

fun DrawScope.drawCentered(text: TextMeasurer, value: String, area: Rect, style: TextStyle, behind: Color? = null) {
    val t = text.measure(value, style, softWrap = false, maxLines = 1)
    val at = Offset(area.center.x - t.size.width / 2f, area.center.y - t.size.height / 2f)
    if (behind != null) {
        val trim = t.size.height * 0.14f
        drawRect(behind, at + Offset(-3.dp.toPx(), trim), Size(t.size.width + 6.dp.toPx(), t.size.height - 2 * trim))
    }
    drawText(t, topLeft = at)
}

/** 감독관이 도는 길. 긴 구간마다 가운데에 걷는 방향을 화살촉으로 표시한다. */
private fun DrawScope.drawPatrol(points: List<Offset>) {
    if (points.size < 2) return
    val line = Path().apply {
        moveTo(points[0].x, points[0].y)
        for (p in points.drop(1)) lineTo(p.x, p.y)
    }
    drawPath(line, Ink, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
    drawCircle(Ink, 4.dp.toPx(), points[0])
    val size = 5.dp.toPx()
    for ((a, b) in points.zipWithNext()) {
        val length = (b - a).getDistance()
        if (length < size * 6) continue
        val along = (b - a) / length * size
        val across = Offset(-along.y, along.x)
        val tip = (a + b) / 2f + along
        drawPath(
            Path().apply {
                moveTo(tip.x, tip.y)
                for (p in listOf(tip - along * 2f + across, tip - along * 2f - across)) lineTo(p.x, p.y)
                close()
            },
            Ink,
        )
    }
}

/** 95% 범위의 테두리. */
private fun outlinePath(g: MapGeometry, spot: Spot): Path? {
    if (spot.place.outline.size < 3) return null
    return Path().apply {
        spot.place.outline.map(g::point).forEachIndexed { i, p -> if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
        close()
    }
}

/** 95% 범위의 테두리와 지나온 길. */
private fun DrawScope.drawArea(g: MapGeometry, spot: Spot) {
    outlinePath(g, spot)?.let { path ->
        val dash = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 5.dp.toPx()))
        if (spot.current) drawPath(path, Red, style = Stroke(2.5.dp.toPx())) else drawPath(path, Ink, style = Stroke(2.dp.toPx(), pathEffect = dash))
    }
    val trail = spot.place.trail.map(g::point)
    trail.forEachIndexed { i, p ->
        val r = (2.5f + 2f * (i + 1) / trail.size).dp.toPx()
        drawCircle(Paper, r + 1.5.dp.toPx(), p)
        if (spot.current) drawCircle(Ink, r, p) else drawCircle(Ink, r, p, style = Stroke(1.5.dp.toPx()))
    }
}

/** 영상에서 의자 자리에 나타나는 까만 고양이 머리. 지난 위치면 속을 비운다. */
private fun DrawScope.drawCat(at: Offset, width: Float, current: Boolean) {
    // 영상의 좌표는 폭 38, 높이 52인 타원과 두 귀다.
    val s = width / 38f
    fun p(x: Float, y: Float) = Offset(at.x + x * s, at.y + y * s)
    val head = Path().apply {
        val a = p(-19f, 0f)
        moveTo(a.x, a.y)
        for (q in listOf(p(-18f, -15f), p(-15.5f, -34f), p(-4f, -24f), p(4f, -24f), p(15.5f, -34f), p(18f, -15f), p(19f, 0f))) lineTo(q.x, q.y)
        val b1 = p(19f, 27f)
        val b2 = p(-19f, 27f)
        cubicTo(b1.x, b1.y, b2.x, b2.y, a.x, a.y)
        close()
    }
    drawPath(head, Paper, style = Stroke(5.dp.toPx(), join = androidx.compose.ui.graphics.StrokeJoin.Round))
    if (current) {
        drawPath(head, Ink)
        for (x in listOf(-8f, 8f)) drawCircle(Paper, 4.6f * s, p(x, -4f))
    } else {
        drawPath(head, Paper)
        drawPath(head, Ink, style = Stroke(2.dp.toPx(), join = androidx.compose.ui.graphics.StrokeJoin.Round))
    }
}

/** 지난 위치라는 말. 확대해도 글자 크기가 그대로다. 앞줄 의자를 가리고 좌석 이름은 가리지 않게 책상 바로 아래에 붙인다. */
private fun DrawScope.drawNote(
    g: MapGeometry,
    spot: Spot,
    names: Map<Pair<Pair<Int, Int>, Int>, String>,
    layout: ClassroomLayout,
    text: TextMeasurer,
    style: TextStyle,
    zoom: Float,
    pan: Offset,
) {
    val note = spot.note ?: return
    val center = spot.place.center
    val below = if (center != null) {
        Offset(g.point(center).x, g.desk(center.y.roundToInt().coerceIn(0, layout.rows - 1), 0).bottom)
    } else {
        layout.desks.filter { it.found }
            .flatMap { d -> List(d.seats) { d to it } }
            .filter { (d, i) -> names[(d.row to d.col) to i] in spot.place.seatIds }
            .map { (d, i) -> g.seat(d, i) }
            .ifEmpty { return }
            .let { seats -> Offset(seats.map { it.center.x }.average().toFloat(), seats.maxOf { it.bottom }) }
    }
    val at = below * zoom + pan
    val t = text.measure(note, style.copy(color = Paper), softWrap = false)
    val pad = Offset(8.dp.toPx(), 4.dp.toPx())
    val box = Size(t.size.width + pad.x * 2, t.size.height + pad.y * 2)
    val corner = Offset(
        (at.x - box.width / 2).coerceIn(0f, (size.width - box.width).coerceAtLeast(0f)),
        (at.y + 4.dp.toPx()).coerceIn(0f, (size.height - box.height).coerceAtLeast(0f)),
    )
    drawRoundRect(Ink, corner, box, CornerRadius(4.dp.toPx()))
    drawText(t, topLeft = corner + pad)
}
