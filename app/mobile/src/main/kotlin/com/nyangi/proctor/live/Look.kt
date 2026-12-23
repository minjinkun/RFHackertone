package com.nyangi.proctor.live

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 책상을 찾으려고 본 장면 하나의 카메라. 좌우로 기울지 않게 바로 세운 것이다.
 *
 * 길이는 모두 m다. a와 b는 바닥 위의 자리이고 h는 높이다. a를 오른쪽에 두면 b가 앞쪽이다.
 * yaw는 b 쪽에서 시계 방향으로 잰 방위, pitch는 위를 볼 때 +인 기울기다(라디안).
 * tanX와 tanY는 장면 한가운데에서 오른쪽 끝과 위쪽 끝까지의 각도(탄젠트)다.
 */
class Look(
    val a: Double, val b: Double, val h: Double,
    val yaw: Double, val pitch: Double,
    val tanX: Double, val tanY: Double,
) {
    private val sinYaw = sin(yaw)
    private val cosYaw = cos(yaw)
    private val sinPitch = sin(pitch)
    private val cosPitch = cos(pitch)

    /** 방을 위에서 볼 때 시계 방향으로 [angle]만큼 돌린 좌표로 같은 카메라를 적는다. */
    fun turned(angle: Double): Look {
        val s = sin(angle)
        val c = cos(angle)
        return Look(a * c - b * s, a * s + b * c, h, yaw - angle, pitch, tanX, tanY)
    }

    /** 카메라 앞쪽으로 떨어진 거리. 0보다 작으면 뒤에 있다. */
    fun ahead(pa: Double, pb: Double, ph: Double) = ((pa - a) * sinYaw + (pb - b) * cosYaw) * cosPitch + (ph - h) * sinPitch

    /** 장면에서 오른쪽으로 치우친 만큼. 앞쪽 거리로 나눈 값이다. */
    fun x(pa: Double, pb: Double, ahead: Double) = ((pa - a) * cosYaw - (pb - b) * sinYaw) / ahead

    /** 장면에서 위쪽으로 치우친 만큼. 앞쪽 거리로 나눈 값이다. */
    fun y(pa: Double, pb: Double, ph: Double, ahead: Double) =
        ((ph - h) * cosPitch - ((pa - a) * sinYaw + (pb - b) * cosYaw) * sinPitch) / ahead

    /** 장면의 (x, y)로 보이는 곳이 높이 [ph]의 바닥과 만나는 자리. 만나지 않으면 null이다. */
    fun onFloor(x: Double, y: Double, ph: Double): DoubleArray? {
        val up = sinPitch + y * cosPitch
        val drop = ph - h
        if (up * drop <= 0) return null
        val t = drop / up
        val flat = cosPitch - y * sinPitch
        return doubleArrayOf(a + t * (flat * sinYaw + x * cosYaw), b + t * (flat * cosYaw - x * sinYaw), t)
    }
}

/**
 * 장면에서 찾은 책상 상자. 장면 한가운데가 원점이고 오른쪽과 위쪽이 +이며, 앞쪽 거리로 나눈 값이다.
 * 아래쪽 변은 앞 책상이나 사람에게 가려서 쓰지 않는다.
 */
class SeenBox(
    val left: Double, val right: Double, val top: Double,
    /** 장면 가장자리에서 잘려 진짜 끝을 모르는 쪽. */
    val cutLeft: Boolean, val cutRight: Boolean,
    /** 모델이 책상이라고 본 정도. 0~1. */
    val score: Double,
)

/** 책상 상판이 장면에서 차지하는 상자. 앞뒤 길이까지 보이므로 비스듬히 보면 책상보다 넓다. */
internal class ShownBox(val left: Double, val right: Double, val top: Double, val nearest: Double)

/**
 * 가운데가 u, 먼 쪽 변이 v에 있는 책상이 어디에 보일지. 책상은 방의 줄 방향과 나란하다.
 * 너무 가깝거나 뒤에 있으면 null이다.
 */
internal fun Look.show(u: Double, v: Double, width: Double, depth: Double, height: Double): ShownBox? {
    var left = Double.MAX_VALUE
    var right = -Double.MAX_VALUE
    var top = -Double.MAX_VALUE
    var nearest = Double.MAX_VALUE
    for (corner in 0..3) {
        val pu = if (corner % 2 == 0) u - width / 2 else u + width / 2
        val pv = if (corner < 2) v else v - depth
        val ahead = ahead(pu, pv, height)
        if (ahead < 0.2) return null
        val x = x(pu, pv, ahead)
        left = min(left, x)
        right = max(right, x)
        top = max(top, y(pu, pv, height, ahead))
        nearest = min(nearest, ahead)
    }
    return ShownBox(left, right, top, nearest)
}
