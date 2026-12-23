package com.nyangi.proctor.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOutQuart
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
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
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.seats
import com.nyangi.proctor.data.EventStatus
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.RfState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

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
    /** 직접 재서 찾은 기기. 확인할 이벤트가 아니므로 흰색으로만 그린다. */
    val found: Boolean = false,
) {
    /** 지금 가서 봐야 하는 곳. 분홍과 빨강은 여기에만 쓴다. */
    val isNow get() = current && !reviewed
}

/** 걸어 다니며 잴 지점과 그 사이의 길. */
data class Walk(
    val stops: List<GridPoint>,
    val route: List<GridPoint>,
    val measured: Set<Int> = emptySet(),
    /** 지금 재거나 다음에 잴 지점. */
    val current: Int? = null,
    /** 재는 중이면 지점마다 잰 것, 지금, 남은 것을 다르게 그린다. */
    val surveying: Boolean = false,
)

/** 급한 것이 나중에 그려져 위로 오게 뒤에서부터 늘어놓는다. */
fun MonitorState.spots(events: List<RfEvent> = snapshot.activeEvents) = events.byUrgency().asReversed().mapNotNull { e ->
    val place = places[e.eventId] ?: return@mapNotNull null
    val current = isCurrent(place)
    val note = when {
        current -> null
        place.pinned -> place.measuredAt?.let { "${if (e.status == EventStatus.ACTIVE) ago(now, it) else clockTime(it)}에 잰 자리" } ?: "직접 잰 자리"
        else -> placeTime(place)?.let { "${ago(now, it)} 위치" } ?: "지난 위치"
    }
    Spot(e.eventId, e.state, place, current, e.reviewStatus != ReviewStatus.UNREVIEWED, note)
}

private val podiumHeight = 32.dp
private val maxPitch = 104.dp

/**
 * 폭이 [width]인 구조도의 높이. 화면에 무엇이 더 나오든 같아야 감독관이 익힌 자리가 옮겨 가지 않는다.
 * [room]은 그 화면에서 가장 많은 것이 나올 때도 구조도에 줄 수 있는 높이다.
 */
fun ClassroomLayout.mapHeight(width: Dp, room: Dp) =
    (rowsHeight(width.value, maxPitch.value).dp + podiumHeight * 1.35f).coerceAtMost(room).coerceAtLeast(120.dp)

/** 측정 경로를 그릴 때 책상 바깥에 비워 두는 폭. */
private val walkRoom = 24.dp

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
    /** 좌석의 지금 상태를 모르면 점선으로 비운다. */
    live: Boolean = true,
    zoomable: Boolean = false,
    walk: Walk? = null,
    /** 고르지 않은 기기의 자리. 작은 점으로만 그린다. */
    others: List<GridPoint> = emptyList(),
    /** 새 이벤트가 온 순간 1에서 0으로 내려오는 값. 그동안 [alerted]의 좌석으로 테두리가 좁혀 든다. */
    pulse: () -> Float = { 0f },
    alerted: String? = null,
    onStop: ((Int) -> Unit)? = null,
    onSpot: ((String) -> Unit)? = null,
) {
    val room = if (walk == null) 0.dp else walkRoom
    val reach = with(LocalDensity.current) { 30.dp.toPx() }
    val text = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelMedium
    val seatNames = remember(layout) { layout.seats().associate { (it.desk.row to it.desk.col) to it.indexInDesk to it.id } }
    val motion = rememberSpotMotion(spots, layout)
    val seatSpots = remember(spots) { spots.flatMap { s -> s.place.seatIds.map { it to s } }.toMap() }

    Zoomable(modifier, zoomable, layout, onTap = { g, p ->
        if (walk != null && onStop != null) {
            val near = walk.stops.indices.minByOrNull { (g.walk(walk.stops[it]) - p).getDistance() }
            if (near != null && (g.walk(walk.stops[near]) - p).getDistance() < reach) return@Zoomable onStop(near)
        }
        val (row, col) = g.cellAt(p) ?: return@Zoomable
        val desk = layout.desks.firstOrNull { it.found && it.row == row && it.col == col } ?: return@Zoomable
        val index = (0 until desk.seats).minBy { kotlin.math.abs(g.seat(desk, it).center.x - p.x) }
        seatSpots[seatNames[(row to col) to index]]?.let { onSpot?.invoke(it.eventId) }
    }, description = describe(layout, spots, walk, others.size), head = room, side = room) { g, zoom, pan ->
        withTransform({ translate(pan.x, pan.y); scale(zoom, zoom, Offset.Zero) }) {
            drawPodium(g, text)
            val desks = layout.desks.filter { it.found }
            fun name(desk: Desk) = { i: Int -> seatNames[(desk.row to desk.col) to i].orEmpty() }
            fun spot(desk: Desk) = { i: Int -> seatSpots[seatNames[(desk.row to desk.col) to i]] }
            for (desk in desks) drawDesk(g, desk, live, spot(desk), motion::urgency)
            val moved = spots.map(motion::moved)
            // 같은 곳의 이벤트가 여럿이어도 진해지지 않게 범위를 한 번에 칠한다.
            val ranges = Path()
            for (spot in moved) if (spot.isNow) outlinePath(g, spot)?.let(ranges::addPath)
            drawPath(ranges, Hot.copy(alpha = 0.2f))
            // 방금 확인한 것은 옅어지는 중이다.
            for (spot in moved) if (!spot.isNow && motion.urgency(spot) > 0f) outlinePath(g, spot)?.let { drawPath(it, Hot.copy(alpha = 0.2f * motion.urgency(spot))) }
            for (spot in moved) if (spot.found) outlinePath(g, spot)?.let { drawPath(it, Bright.copy(alpha = 0.14f)) }
            // 걸을 길과 지나온 길이 섞이지 않게, 측정 경로를 보는 동안에는 지나온 길을 뺀다.
            walk?.let { drawPath(lines(it.route.map(g::walk)), if (it.surveying) Frame else Dim, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round)) }
            for (spot in moved) drawArea(g, spot, way = walk == null, motion.urgency(spot))
            walk?.let { plan ->
                val seats = desks.flatMap { d -> List(d.seats) { g.seat(d, it).center } }
                drawStops(plan, plan.stops.map(g::walk), spots.mapNotNull { it.place.center?.let(g::point) }, seats, text)
            }
            for (at in others) g.point(at).let { drawCircle(Night, 6.dp.toPx(), it); drawCircle(Bright, 4.dp.toPx(), it) }
            for (spot in moved) drawEstimate(g, spot, motion.urgency(spot))
            // 범위의 선과 십자가 좌석 이름을 가리지 않게 이름을 나중에 쓴다.
            for (desk in desks) drawNames(g, desk, text, name(desk), spots.mapNotNull { it.place.center?.let(g::point) }, spot(desk))
            val left = pulse()
            if (left > 0f) spots.firstOrNull { it.eventId == alerted && it.isNow }?.let { s ->
                drawPulse(desks.flatMap { d -> List(d.seats) { d to it } }.filter { (d, i) -> spot(d)(i)?.eventId == s.eventId }.map { (d, i) -> g.seat(d, i) }, left)
            }
        }
        val urgent = spots.filter { it.isNow }.flatMap { it.place.seatIds }.toSet()
        for (spot in spots) drawNote(g, spot, urgent, seatNames, layout, text, label, zoom, pan)
    }
}

private fun describe(layout: ClassroomLayout, spots: List<Spot>, walk: Walk?, others: Int) = buildString {
    append("책상 구조도 ${layout.rows}줄 ${layout.cols}칸, ${layout.seats().size}석.")
    for (s in spots.asReversed()) append(if (s.found) " 고른 기기는 ${s.place.label}." else " ${s.place.label} ${s.state.word}${s.note?.let { ", $it" } ?: ""}.")
    if (others > 0) append(" 다른 기기 ${others}대는 점으로 표시.")
    if (walk != null) append(" 측정 지점 ${walk.stops.size}곳.")
    if (walk != null && walk.measured.isNotEmpty()) append(" 잰 곳 ${walk.measured.sorted().joinToString(", ") { "${it + 1}번" }}.")
    if (walk?.current != null) append(" 지금 ${walk.current + 1}번.")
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
    lead: Dp = 0.dp,
    draw: DrawScope.(MapGeometry, Float, Offset) -> Unit,
) {
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val area = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val g = remember(layout, area, density, head, side, lead) {
            with(density) { MapGeometry(layout, area, minOf(podiumHeight.toPx(), area.height * 0.11f), maxPitch.toPx(), head.toPx(), side.toPx(), lead.toPx()) }
        }
        var zoom by remember { mutableFloatStateOf(1f) }
        var pan by remember { mutableStateOf(Offset.Zero) }
        val tap by rememberUpdatedState(onTap)
        val geometry by rememberUpdatedState(g)

        val scope = rememberCoroutineScope()
        var gliding by remember { mutableStateOf<Job?>(null) }

        fun goal(next: Float, around: Offset, by: Offset): Pair<Float, Offset> {
            val z = next.coerceIn(1f, 4f)
            val moved = (pan - around) * (z / zoom) + around + by
            return z to Offset(
                moved.x.coerceIn(geometry.area.width * (1 - z), 0f),
                moved.y.coerceIn(geometry.area.height * (1 - z), 0f),
            )
        }

        /** 손가락을 따라간다. */
        fun move(next: Float, around: Offset, by: Offset) {
            gliding?.cancel()
            goal(next, around, by).let { (z, p) -> zoom = z; pan = p }
        }

        /** 한 번에 확대하거나 돌아갈 때. 배율과 자리를 같은 빠르기로 바꿔야 누른 곳이 제자리에 있다. */
        fun glide(next: Float, around: Offset) {
            gliding?.cancel()
            val (fromZoom, fromPan) = zoom to pan
            val (toZoom, toPan) = goal(next, around, Offset.Zero)
            gliding = scope.launch {
                Animatable(0f).animateTo(1f, tween(GLIDE_MS, easing = EaseOutQuart)) {
                    zoom = fromZoom + (toZoom - fromZoom) * value
                    pan = fromPan + (toPan - fromPan) * value
                }
            }
        }

        val gestures = if (!zoomable) Modifier else Modifier.pointerInput(Unit) {
            detectTransformGestures { center, by, change, _ -> move(zoom * change, center, by) }
        }
        Canvas(
            Modifier.fillMaxSize().clipToBounds().then(gestures)
                .pointerInput(doubleTap && zoomable) {
                    detectTapGestures(
                        onDoubleTap = if (doubleTap && zoomable) {
                            { at -> glide(if (zoom > 1f) 1f else 2.2f, at) }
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
                    { glide(1f, Offset.Zero) },
                    Modifier.size(48.dp).background(Cell, ControlShape).border(1.5.dp, Frame, ControlShape),
                ) { Icon(Icons.Whole, "구조도 전체 보기") }
            }
        }
    }
}

/** 교탁은 선 하나와 글자다. 구조도에서 어느 쪽이 앞인지만 알려 준다. */
fun DrawScope.drawPodium(g: MapGeometry, text: TextMeasurer) {
    val r = g.podium
    drawLine(Dim, r.topLeft, r.topRight, 3.dp.toPx())
    val below = Rect(r.left, r.top + 3.dp.toPx(), r.right, r.bottom)
    drawCentered(text, "교탁", below, TextStyle(Dim, minOf(14.dp.toPx(), below.height * 0.62f).toSp(), FontWeight.Medium))
}

private fun DrawScope.dashed(width: Float) =
    Stroke(width, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))

fun DrawScope.drawDesk(
    g: MapGeometry,
    desk: Desk,
    live: Boolean = true,
    spot: (Int) -> Spot? = { null },
    /** 1이면 지금 확인할 곳의 색이고, 확인하면 0까지 옅어진다. */
    urgency: (Spot) -> Float = { if (it.isNow) 1f else 0f },
) {
    val round = CornerRadius(4.dp.toPx())
    val whole = g.desk(desk.row, desk.col)
    val thin = 1.2.dp.toPx()

    if (live) drawRoundRect(Cell, whole.topLeft, whole.size, round)
    drawRoundRect(if (live) Edge else Frame, whole.topLeft, whole.size, round, if (live) Stroke(thin) else dashed(thin))
    for (i in 1 until desk.seats) {
        val x = g.seat(desk, i).left
        drawLine(Edge, Offset(x, whole.top), Offset(x, whole.bottom), thin)
    }
    for (i in 0 until desk.seats) {
        val seat = g.seat(desk, i)
        val s = spot(i) ?: continue
        val urgent = urgency(s)
        when {
            !s.current -> {
                drawHatch(seat)
                drawRoundRect(Dim, seat.topLeft, seat.size, round, Stroke(1.5.dp.toPx()))
            }
            s.reviewed || s.state < RfState.WATCH -> drawRoundRect(Bright, seat.topLeft, seat.size, round, Stroke(1.8.dp.toPx()))
        }
        if (urgent > 0f) when {
            s.state == RfState.ALERT -> drawRoundRect(Alarm, seat.topLeft, seat.size, round, alpha = urgent)
            s.state == RfState.WATCH -> {
                drawRoundRect(Warm, seat.topLeft, seat.size, round, alpha = urgent)
                drawRoundRect(Now, seat.topLeft, seat.size, round, Stroke(1.8.dp.toPx()), alpha = urgent)
            }
        }
    }
}

/** 새 이벤트의 좌석을 둘러싼 테두리. 넓게 시작해 좌석으로 좁혀 들고, 닿으면 사라진다. 후보가 여럿이면 하나를 고른 것처럼 보이지 않게 함께 두른다. */
private fun DrawScope.drawPulse(seats: List<Rect>, left: Float) {
    if (seats.isEmpty()) return
    val around = Rect(seats.minOf { it.left }, seats.minOf { it.top }, seats.maxOf { it.right }, seats.maxOf { it.bottom })
        .inflate(2.dp.toPx() + 40.dp.toPx() * left)
    drawRoundRect(Now, around.topLeft, around.size, CornerRadius(4.dp.toPx() + 8.dp.toPx() * left), Stroke(3.dp.toPx()), alpha = (left * 8).coerceAtMost(1f))
}

/** 좌석 이름. [marks]의 십자와 겹치면 이름을 칸의 위나 아래로 비켜서 둘 다 보이게 한다. */
fun DrawScope.drawNames(
    g: MapGeometry,
    desk: Desk,
    text: TextMeasurer,
    name: (Int) -> String,
    marks: List<Offset> = emptyList(),
    spot: (Int) -> Spot? = { null },
) {
    val size = seatFont(g, desk, name(desk.seats - 1))
    for (i in 0 until desk.seats) {
        val s = spot(i)
        val seat = g.seat(desk, i)
        val place = nameArea(seat, Size(size.toPx() * 0.6f * name(i).length, size.toPx() * 0.8f), marks, markArm(g) + 1.dp.toPx())
        drawCentered(
            text,
            name(i),
            place,
            TextStyle(if (s != null) Bright else Dim, size, if (s == null) FontWeight.SemiBold else FontWeight.ExtraBold),
            if (s != null && !s.current) Night else null,
        )
    }
}

/** 크기가 [word]인 이름을 가운데에 쓸 네모. 십자가 [reach] 안에 있으면 반대쪽으로 비킨다. 칸이 낮으면 비킬 수 있는 만큼만 비킨다. */
fun nameArea(seat: Rect, word: Size, marks: List<Offset>, reach: Float): Rect {
    val c = seat.center
    val mark = marks.firstOrNull { abs(it.x - c.x) < word.width / 2 + reach && abs(it.y - c.y) < word.height / 2 + reach } ?: return seat
    val away = word.height / 2 + reach
    val most = ((seat.height - word.height) / 2).coerceAtLeast(0f)
    val y = (if (mark.y >= c.y) mark.y - away else mark.y + away).coerceIn(c.y - most, c.y + most)
    return seat.translate(0f, y - c.y)
}

private fun DrawScope.markArm(g: MapGeometry) = (g.pitch * 0.15f).coerceIn(7.dp.toPx(), 14.dp.toPx())

private fun DrawScope.seatFont(g: MapGeometry, desk: Desk, longest: String) = minOf(
    g.desk(desk.row, desk.col).height * 0.42f,
    g.seat(desk, 0).width / (longest.length.coerceAtLeast(2) * 0.78f),
    22.dp.toPx(),
).toSp()

private fun DrawScope.drawHatch(area: Rect, radius: Float = 0f) {
    val gap = 5.dp.toPx()
    val shape = Path().apply { addRoundRect(androidx.compose.ui.geometry.RoundRect(area, CornerRadius(radius))) }
    clipPath(shape) {
        drawRect(Night, area.topLeft, area.size)
        var x = area.left - area.height
        while (x < area.right) {
            drawLine(Frame, Offset(x, area.bottom), Offset(x + area.height, area.top), 1.2.dp.toPx())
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

/** 범위의 테두리. 이벤트는 95% 범위, 직접 재서 찾은 기기는 80% 원이다. */
private fun outlinePath(g: MapGeometry, spot: Spot): Path? {
    if (spot.place.outline.size < 3) return null
    return Path().apply {
        spot.place.outline.map(g::point).forEachIndexed { i, p -> if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
        close()
    }
}

private fun lines(points: List<Offset>) = Path().apply { points.forEachIndexed { i, p -> if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) } }

/**
 * 멈춰서 잴 곳. 순서를 적은 흰 동그라미다. 재는 동안에는 지금 지점만 희게 채우고, 남은 곳은 테두리, 잰 곳은 회색에 체크로 그린다.
 *
 * 잴 곳은 의심 자리 바로 옆 통로일 때가 많다. 추정 위치([centers])를 가리면 번호를 옆으로 비키고 선으로 잇는다.
 */
private fun DrawScope.drawStops(walk: Walk, stops: List<Offset>, centers: List<Offset>, seats: List<Offset>, text: TextMeasurer) {
    val r = 11.dp.toPx()
    val rim = 2.dp.toPx()
    val labels = placeLabels(stops, centers, seats, r + rim, 9.dp.toPx(), size)
    stops.zip(labels).forEach { (stop, label) ->
        if (stop == label) return@forEach
        drawLine(Night, stop, label, rim * 3)
        drawLine(Bright, stop, label, rim)
        drawCircle(Night, 5.dp.toPx(), stop)
        drawCircle(Bright, 3.5.dp.toPx(), stop)
    }
    labels.forEachIndexed { i, at ->
        val now = i == walk.current
        val done = !now && i in walk.measured
        val left = !now && !done && walk.surveying
        drawCircle(Night, r + rim * if (now) 3 else 1, at)
        drawCircle(if (done) Frame else if (left) Night else Bright, r, at)
        if (left) drawCircle(Bright, r - rim / 2, at, style = Stroke(rim))
        if (now) drawCircle(Bright, r + rim * 2, at, style = Stroke(rim))
        if (done) {
            val tick = listOf(Offset(-0.46f, 0.02f), Offset(-0.12f, 0.36f), Offset(0.48f, -0.34f)).map { at + it * r }
            drawPath(lines(tick), Bright, style = Stroke(rim * 1.2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        } else {
            drawCentered(text, "${i + 1}", Rect(at, r), TextStyle(if (left) Bright else Night, 14.dp.toSp(), FontWeight.ExtraBold))
        }
    }
}

/** 번호를 적을 자리. 추정 위치에서 [radius] + [arm]보다 가까우면 다른 번호와 좌석 이름을 가장 덜 가리는 곳으로 비킨다. */
fun placeLabels(stops: List<Offset>, centers: List<Offset>, seats: List<Offset>, radius: Float, arm: Float, area: Size): List<Offset> {
    val clear = radius + arm
    val placed = stops.toMutableList()
    for ((i, stop) in stops.withIndex()) {
        if (centers.none { (it - stop).getDistance() < clear }) continue
        placed[i] = List(DIRECTIONS * 3) { n ->
            val angle = 2 * Math.PI * n / DIRECTIONS
            stop + Offset(cos(angle).toFloat(), sin(angle).toFloat()) * (clear * (1.05f + n / DIRECTIONS * 0.35f))
        }.minBy { at ->
            fun over(others: List<Offset>, need: Float) = others.sumOf { (need - (it - at).getDistance()).coerceAtLeast(0f).toDouble() }
            val outside = maxOf(radius - at.x, radius - at.y, at.x + radius - area.width, at.y + radius - area.height, 0f)
            // 번호를 잇는 선도 추정 위치를 지나지 않게 한다. 원래 지점이 이미 그만큼 가까우면 더 다가가지만 않으면 된다.
            val crossing = centers.sumOf { c -> (minOf(arm, (c - stop).getDistance()) - toSegment(c, stop, at)).coerceAtLeast(0f).toDouble() }
            over(centers, clear) * 4 + crossing * 12 + over(placed.filterIndexed { j, _ -> j != i }, radius * 2) * 4 + over(seats, radius * 1.7f) + outside * 8 + (at - stop).getDistance() * 0.1
        }
    }
    return placed
}

private const val DIRECTIONS = 16

private fun toSegment(p: Offset, a: Offset, b: Offset): Float {
    val d = b - a
    val t = (((p.x - a.x) * d.x + (p.y - a.y) * d.y) / d.getDistanceSquared()).coerceIn(0f, 1f)
    return (p - (a + d * t)).getDistance()
}

/** 범위의 테두리와 지나온 길. 지난 위치면 점선이다. */
private fun DrawScope.drawArea(g: MapGeometry, spot: Spot, way: Boolean, urgency: Float) {
    val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())).takeUnless { spot.current }
    val color = if (spot.found) Bright else lerp(Dim, Bright, urgency)
    outlinePath(g, spot)?.let { drawPath(it, if (spot.found) color else lerp(Dim, Now, urgency), style = Stroke(2.dp.toPx(), pathEffect = dash)) }

    val center = spot.place.center?.let(g::point) ?: return
    if (way && spot.place.trail.isNotEmpty()) {
        drawPath(lines(spot.place.trail.map(g::point) + center), color, style = Stroke(2.dp.toPx(), pathEffect = dash))
    }
}

/** 추정 위치의 십자. 지난 위치면 빈 동그라미다. */
private fun DrawScope.drawEstimate(g: MapGeometry, spot: Spot, urgency: Float) {
    val center = spot.place.center?.let(g::point) ?: return
    val color = if (spot.found) Bright else lerp(Dim, Bright, urgency)
    val arm = markArm(g)
    if (spot.current) {
        for (o in listOf(Offset(arm, 0f), Offset(0f, arm))) drawLine(color, center - o, center + o, (arm * 0.22f).coerceAtLeast(2.dp.toPx()))
    } else {
        drawCircle(Night, arm * 0.7f, center)
        drawCircle(Dim, arm * 0.7f, center, style = Stroke(2.dp.toPx()))
    }
}

/** 지난 위치라는 말. 확대해도 글자 크기가 그대로다. 좌석 이름을 가리지 않게 책상 바로 아래에 붙이고, 지금 확인할 좌석([urgent])을 덮게 되면 쓰지 않는다. */
private fun DrawScope.drawNote(
    g: MapGeometry,
    spot: Spot,
    urgent: Set<String>,
    names: Map<Pair<Pair<Int, Int>, Int>, String>,
    layout: ClassroomLayout,
    text: TextMeasurer,
    style: TextStyle,
    zoom: Float,
    pan: Offset,
) {
    val note = spot.note ?: return
    fun seats(ids: Collection<String>) = layout.desks.filter { it.found }
        .flatMap { d -> List(d.seats) { d to it } }
        .filter { (d, i) -> names[(d.row to d.col) to i] in ids }
        .map { (d, i) -> g.seat(d, i) }
    val center = spot.place.center
    val below = if (center != null) {
        Offset(g.point(center).x, g.desk(center.y.roundToInt().coerceIn(0, layout.rows - 1), 0).bottom)
    } else {
        seats(spot.place.seatIds).ifEmpty { return }
            .let { seats -> Offset(seats.map { it.center.x }.average().toFloat(), seats.maxOf { it.bottom }) }
    }
    val at = below * zoom + pan
    val t = text.measure(note, style.copy(color = Night), softWrap = false)
    val pad = Offset(8.dp.toPx(), 4.dp.toPx())
    val box = Size(t.size.width + pad.x * 2, t.size.height + pad.y * 2)
    val corner = Offset(
        (at.x - box.width / 2).coerceIn(0f, (size.width - box.width).coerceAtLeast(0f)),
        // 줄 사이가 좁으면 앞줄의 이름에 닿기 전에 멈춘다.
        minOf(at.y + 3.dp.toPx(), at.y + g.nextName * zoom - box.height).coerceIn(0f, (size.height - box.height).coerceAtLeast(0f)),
    )
    if (seats(urgent).any { Rect(it.topLeft * zoom + pan, it.size * zoom).overlaps(Rect(corner, box)) }) return
    drawRoundRect(Bright, corner, box, CornerRadius(4.dp.toPx()))
    drawText(t, topLeft = corner + pad)
}
