package com.nyangi.proctor.live

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

private const val BINS = 180
private const val QUARTER = PI / 2

/**
 * 이보다 흐린 경계는 보지 않는다(밝기 0~255의 차이에 16을 곱한 값).
 * 흐린 무늬는 가로세로로 딱 떨어지게 재져서, 방의 방향이 아니라 카메라가 보는 쪽으로 답이 쏠린다.
 */
private const val FAINT = 16 * 40
private const val STRONG = 16 * 120.0

/**
 * 방이 어느 쪽으로 놓였는지 장면의 선으로 찾는다.
 *
 * 책상 모서리, 칠판, 창틀, 천장판의 가로선은 거의 모두 방의 두 방향 가운데 하나와 나란하다.
 * 휴대폰이 아래쪽을 알고 있으므로 장면의 선 하나마다 바닥에서 어느 방향인지 구할 수 있고, 가장 많이 모인 방향이 방의 방향이다.
 */
class RoomAxis {
    private val votes = DoubleArray(BINS)
    private var looks = 0

    /** 방의 방향(라디안). 90도마다 같은 방향이라 0 이상 90도 미만이다. 아직 모르면 null이다. */
    var angle: Double? = null
        private set

    /** 가장 많이 모인 방향에 표가 몰린 정도. 1이면 고르게 흩어진 것이다. */
    var clarity = 0.0
        private set

    /** 시험에서 장면 없이 방향을 정할 때 쓴다. */
    internal fun force(angle: Double) {
        this.angle = angle
    }

    /** 장면 하나를 더한다. gray는 왼쪽 위부터 적은 밝기(0~255)이고 한 줄이 [width]칸이다. */
    fun see(look: Look, gray: ByteArray, width: Int, height: Int) {
        val now = DoubleArray(BINS)
        val stepX = 2 * look.tanX / width
        val stepY = 2 * look.tanY / height
        val sinYaw = sin(look.yaw)
        val cosYaw = cos(look.yaw)
        val sinPitch = sin(look.pitch)
        val cosPitch = cos(look.pitch)
        for (j in 1 until height - 1 step 2) for (i in 1 until width - 1 step 2) {
            val at = j * width + i
            fun light(k: Int) = gray[at + k].toInt() and 0xFF
            val upLeft = light(-width - 1)
            val upRight = light(-width + 1)
            val downLeft = light(width - 1)
            val downRight = light(width + 1)
            // 둘레 여덟 점을 함께 봐야 비스듬한 선의 각도가 정확하다.
            val gx = 3 * (upRight - upLeft + downRight - downLeft) + 10 * (light(1) - light(-1))
            val gy = 3 * (downLeft - upLeft + downRight - upRight) + 10 * (light(width) - light(-width))
            if (abs(gx) + abs(gy) < FAINT) continue
            // 장면에서 선에 수직인 방향. 가로세로로 다르게 줄인 장면이라 한 칸의 각도가 서로 다르다.
            val nx = gx / stepX
            val ny = -gy / stepY
            val x = (i + 0.5) * stepX - look.tanX
            val y = look.tanY - (j + 0.5) * stepY
            val c = -(nx * x + ny * y)
            // 카메라와 선을 함께 품은 면에 수직인 방향을 방 좌표로 바꾼다.
            val flat = c * cosPitch - ny * sinPitch
            val na = nx * cosYaw + flat * sinYaw
            val nb = -nx * sinYaw + flat * cosYaw
            val nh = ny * cosPitch + c * sinPitch
            val size = sqrt(na * na + nb * nb + nh * nh)
            // 세로선과, 카메라 바로 아래로 뻗은 선은 바닥에서 어느 방향인지 알 수 없다.
            if (size == 0.0 || abs(nh) < 0.2 * size) continue
            var turn = atan2(nb, -na) % QUARTER
            if (turn < 0) turn += QUARTER
            now[(turn / QUARTER * BINS).toInt().coerceAtMost(BINS - 1)] += hypot(gx.toDouble(), gy.toDouble()).coerceAtMost(STRONG) * abs(nh) / size
        }
        val sum = now.sum()
        if (sum <= 0) return
        // 무늬가 많은 장면 하나가 전체를 끌고 가지 않게 장면마다 같은 무게를 준다.
        for (k in now.indices) votes[k] += now[k] / sum
        looks++
        settle()
    }

    private fun settle() {
        fun smooth(k: Int): Double {
            var sum = 0.0
            for (d in -4..4) sum += votes[Math.floorMod(k + d, BINS)] * (5 - abs(d))
            return sum
        }
        val best = votes.indices.maxBy(::smooth)
        // 봉우리 둘레의 가운데값으로 눈금보다 잘게 잰다.
        var weight = 0.0
        var offset = 0.0
        val floor = votes.sorted()[BINS / 4]
        for (d in -5..5) {
            val w = (votes[Math.floorMod(best + d, BINS)] - floor).coerceAtLeast(0.0)
            weight += w
            offset += w * d
        }
        val at = best + 0.5 + if (weight > 0) offset / weight else 0.0
        angle = Math.floorMod((at * 1000).toLong(), BINS * 1000L) / 1000.0 / BINS * QUARTER
        clarity = smooth(best) / 25 / (votes.sum() / BINS)
    }
}

/** 90도마다 같은 방향 가운데 [near]에 가장 가까운 것. */
fun quarterNear(angle: Double, near: Double): Double = angle + Math.round((near - angle) / QUARTER) * QUARTER
