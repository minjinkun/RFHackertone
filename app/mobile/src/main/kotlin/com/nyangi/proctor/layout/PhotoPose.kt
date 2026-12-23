package com.nyangi.proctor.layout

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** 세계 좌표(z가 위)로 적은 사진의 방향. right는 사진 오른쪽, down은 사진 아래쪽, forward는 찍은 쪽이다. */
class PhotoPose(val right: DoubleArray, val down: DoubleArray, val forward: DoubleArray) {
    /** 찍은 방향의 방위(라디안). 위에서 볼 때 시계 방향이 +다. */
    val yaw: Double get() = atan2(forward[0], forward[1])

    /** 방위를 [angle]만큼 왼쪽으로 돌린다. */
    fun turnedLeft(angle: Double): PhotoPose {
        val c = cos(angle)
        val s = sin(angle)
        fun turn(v: DoubleArray) = doubleArrayOf(v[0] * c - v[1] * s, v[0] * s + v[1] * c, v[2])
        return PhotoPose(turn(right), turn(down), turn(forward))
    }
}

/**
 * 휴대폰을 어느 쪽이 위로 가게 들었는지. 번호는 android.view.Surface.ROTATION_*과 같다.
 * 0은 세로, 1은 오른쪽 옆면이 위, 2는 거꾸로, 3은 왼쪽 옆면이 위다.
 */
fun uprightQuarter(rotation: FloatArray): Int {
    val x = rotation[6]
    val y = rotation[7]
    return listOf(y, x, -y, -x).withIndex().maxBy { it.value }.index
}

/** [uprightQuarter]대로 바로 세운 사진의 방향. rotation은 휴대폰 좌표를 세계 좌표로 바꾸는 행 우선 행렬이다. */
fun photoPose(rotation: FloatArray): PhotoPose {
    fun axis(column: Int, sign: Int) = DoubleArray(3) { sign * rotation[it * 3 + column].toDouble() }
    val forward = axis(2, -1)
    return when (uprightQuarter(rotation)) {
        0 -> PhotoPose(axis(0, 1), axis(1, -1), forward)
        1 -> PhotoPose(axis(1, -1), axis(0, -1), forward)
        2 -> PhotoPose(axis(0, -1), axis(1, 1), forward)
        else -> PhotoPose(axis(1, 1), axis(0, 1), forward)
    }
}

/** 맨 왼쪽과 맨 오른쪽 사진의 한가운데가 방위 0이 되게 모두 함께 돌린다. */
fun facingFront(poses: List<PhotoPose>): List<PhotoPose> {
    if (poses.isEmpty()) return poses
    val mean = atan2(poses.sumOf { sin(it.yaw) }, poses.sumOf { cos(it.yaw) })
    val offsets = poses.map { wrap(it.yaw - mean) }
    val front = mean + (offsets.min() + offsets.max()) / 2
    return poses.map { it.turnedLeft(front) }
}

private fun wrap(angle: Double) = atan2(sin(angle), cos(angle))
