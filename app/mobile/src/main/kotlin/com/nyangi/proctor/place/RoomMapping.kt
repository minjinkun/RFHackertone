package com.nyangi.proctor.place

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.MeterArea
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 미터 좌표를 구조도 좌표로 바꾼다. 첫 책상과 마지막 책상 사이는 간격이 일정하다고 본다. */
fun ClassroomLayout.toGrid(xm: Double, ym: Double): GridPoint? {
    val s = scale ?: return null
    return GridPoint(steps(xm, s.firstX, s.lastX, cols), steps(ym, s.firstY, s.lastY, rows))
}

/** 구조도 좌표를 미터 좌표로 되돌린다. */
fun ClassroomLayout.toMeters(p: GridPoint): Pair<Double, Double>? {
    val s = scale ?: return null
    return Pair(
        (s.firstX + p.x * gap(s.firstX, s.lastX, cols)).toDouble(),
        (s.firstY + p.y * gap(s.firstY, s.lastY, rows)).toDouble(),
    )
}

private fun steps(value: Double, first: Float, last: Float, count: Int) = ((value - first) / gap(first, last, count)).toFloat()

/** 이웃한 책상 사이의 거리(m). 책상이 하나뿐이면 1m로 본다. */
private fun gap(first: Float, last: Float, count: Int) = if (count > 1 && last != first) (last - first) / (count - 1) else 1f

/** 95% 타원의 테두리를 구조도 좌표로 바꾼다. */
fun ClassroomLayout.outlineOf(area: MeterArea, points: Int = 48): List<GridPoint> {
    val angle = Math.toRadians(area.angleDeg)
    return (0 until points).mapNotNull { i ->
        val t = 2 * PI * i / points
        val a = area.major / 2 * cos(t)
        val b = area.minor / 2 * sin(t)
        toGrid(area.x + a * cos(angle) - b * sin(angle), area.y + a * sin(angle) + b * cos(angle))
    }
}
