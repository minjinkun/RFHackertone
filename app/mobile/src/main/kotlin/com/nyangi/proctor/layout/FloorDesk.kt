package com.nyangi.proctor.layout

import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** 사진 가장자리에서 잘린 쪽. */
enum class Cut { NONE, LEFT, RIGHT }

/**
 * 사진에서 찾은 책상 하나의 상자. 아래쪽 변은 쓰지 않는다.
 * 사진 한가운데가 원점이고 모든 길이는 초점거리로 나눈 값이다.
 */
data class Sighting(val photo: Int, val left: Double, val right: Double, val top: Double, val cut: Cut = Cut.NONE)

/**
 * 바닥면에 놓은 책상. 먼 쪽 변이 v 자리에 있고 left에서 right까지다. 오른쪽과 뒤쪽이 +다.
 * 잘린 쪽 끝은 사진에 보인 데까지다. su와 sv는 자리의 오차다.
 *
 * fuzz는 그 오차를 사진 위의 넓이로 바꾼 값(로그)이다. 바닥을 작게 줄여 보면 책상들이 한데 모여 더 잘 맞는 듯하지만
 * 사진에서는 그만큼 더 어긋난 것이라 이 값이 커진다.
 */
internal class FloorDesk(
    val index: Int, val photo: Int,
    val left: Double, val right: Double, val v: Double,
    val su: Double, val sv: Double, val cut: Cut, val fuzz: Double,
) {
    val u get() = (left + right) / 2
    val width get() = right - left

    fun moved(m: Move) = FloorDesk(
        index, photo, m.scale * left + m.du, m.scale * right + m.du, m.scale * v + m.dv, m.scale * su, m.scale * sv, cut, fuzz,
    )

    /** 잘린 책상의 안 보이는 쪽을 늘려 폭을 [full]로 만든다. */
    fun completed(full: Double) = when {
        cut == Cut.NONE || width >= full -> this
        cut == Cut.LEFT -> FloorDesk(index, photo, right - full, right, v, su, sv, cut, fuzz)
        else -> FloorDesk(index, photo, left, left + full, v, su, sv, cut, fuzz)
    }
}

/** 사진 한 장의 바닥 좌표를 다른 좌표로 옮긴다. 회전은 센서가 맞춰 주므로 크기와 자리만 있다. */
internal class Move(val scale: Double, val du: Double, val dv: Double) {
    fun then(next: Move) = Move(scale * next.scale, next.scale * du + next.du, next.scale * dv + next.dv)
}

/** 센서 방위와 기울기의 오차(라디안). */
private const val YAW_NOISE = 0.012
private const val PITCH_NOISE = 0.0045

/** 실제 교실에서 책상이 줄과 칸에서 어긋나게 놓이는 정도. 단위는 카메라가 책상 면보다 높은 만큼이다. */
private const val MISPLACED = 0.1

/**
 * 상자에 드러나는 책상 앞뒤 길이. 실제보다 짧게 잡는다.
 * 앞사람이나 앞 책상에 가려 덜 보일 때가 있고, 짧게 잡아도 덜 가려진 책상은 여전히 제자리에 놓인다.
 */
private const val DEPTH = 0.2

/**
 * 상자 하나를 바닥면에 놓는다. 카메라 바로 아래가 원점이고, 길이 단위는 카메라가 책상 면보다 높은 만큼이다.
 * 바닥에 닿지 않으면 null이다.
 *
 * 옆에서 비스듬히 본 책상은 앞뒤 길이까지 보여서 상자가 책상보다 넓어지고 가운데도 밀린다.
 * 책상 네 모서리를 사진에 되비춰 본 상자가 실제 상자와 같아지도록 자리와 폭을 고쳐 간다.
 */
internal fun placeOnFloor(pose: PhotoPose, s: Sighting, index: Int, slope: Double): FloorDesk? {
    val (r0, r1, r2) = pose.right
    val (d0, d1, d2) = pose.down
    val (f0, f1, f2) = pose.forward
    // 먼 쪽 변의 가운데가 보이는 자리.
    var x = (s.left + s.right) / 2
    var y = s.top
    var width = 0.0
    var step = 0
    while (true) {
        val a = x * r0 + y * d0 + f0
        val b = x * r1 + y * d1 + f1
        val down = -(x * r2 + y * d2 + f2)
        val k = slope * b + down
        if (k < 0.03 || b <= 0) return null
        val t = 1 / k
        if (t * b > 25) return null
        if (step == 0) width = (s.right - s.left) * t
        if (step == 5) {
            val boxWidth = s.right - s.left
            val sa = hypot(max(0.0014, 0.03 * boxWidth), YAW_NOISE)
            val sb = hypot(max(0.0014, 0.04 * min(boxWidth, 0.1)), PITCH_NOISE)
            val still = hypot(0.02 * t, MISPLACED)
            val su = hypot(hypot(t * b * sa, t * a / k * sb), still)
            val sv = hypot(hypot(t * b / k * sb, t * a * sa), still)
            return FloorDesk(
                index, s.photo, t * a - width / 2, t * a + width / 2, t * b, su, sv, s.cut,
                fuzz = ln(su * sv / (t * t * t * b)),
            )
        }
        step++

        var left = Double.MAX_VALUE
        var right = -Double.MAX_VALUE
        var top = Double.MAX_VALUE
        var nearest = Double.MAX_VALUE
        for (corner in 0..3) {
            val u = t * a + if (corner % 2 == 0) -width / 2 else width / 2
            val v = t * b - if (corner < 2) 0.0 else DEPTH
            val h = -t * down
            val ahead = u * f0 + v * f1 + h * f2
            if (ahead < 0.15) return null
            val cx = (u * r0 + v * r1 + h * r2) / ahead
            left = min(left, cx)
            right = max(right, cx)
            top = min(top, (u * d0 + v * d1 + h * d2) / ahead)
            nearest = min(nearest, ahead)
        }
        // 가까운 쪽 변은 먼 쪽 변보다 크게 움직인다. 지나치지 않게 그만큼 줄여 고친다.
        val calm = 2 * nearest / (nearest + t)
        y += s.top - top
        x += calm * ((s.left + s.right) - (left + right)) / 2
        width = max(0.05, width + t * calm * ((s.right - s.left) - (right - left)))
    }
}
