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

/** 이보다 흐린 경계는 보지 않는다(밝기 0~255의 차이에 16을 곱한 값). */
private const val FAINT = 16 * 30
private const val STRONG = 16 * 120.0

/** 선의 각도를 재려고 함께 보는 둘레(점). 점 하나의 경사는 가로세로로 딱 떨어지게 재져서 카메라가 보는 쪽으로 쏠린다. */
private const val AROUND = 4

/** 둘레의 경사가 이만큼은 한 방향이어야 선으로 본다. */
private const val STRAIGHT = 0.85

/**
 * 방이 어느 쪽으로 놓였는지 장면의 선으로 찾는다.
 *
 * 책상 모서리, 칠판, 창틀, 천장판의 가로선은 거의 모두 방의 두 방향 가운데 하나와 나란하다.
 * 휴대폰이 아래쪽을 알고 있으므로 장면의 선 하나마다 바닥에서 어느 방향인지 구할 수 있고, 가장 많이 모인 방향이 방의 방향이다.
 */
class RoomAxis {
    private val votes = DoubleArray(BINS)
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

    private var across = ShortArray(0)
    private var down = ShortArray(0)

    /** 장면 하나를 더한다. gray는 왼쪽 위부터 적은 밝기(0~255)이고 한 줄이 [width]칸이다. */
    fun see(look: Look, gray: ByteArray, width: Int, height: Int) {
        measureSlopes(gray, width, height)
        val now = DoubleArray(BINS)
        val stepX = 2 * look.tanX / width
        val stepY = 2 * look.tanY / height
        val sinYaw = sin(look.yaw)
        val cosYaw = cos(look.yaw)
        val sinPitch = sin(look.pitch)
        val cosPitch = cos(look.pitch)
        for (j in AROUND + 1 until height - AROUND - 1 step 3) for (i in AROUND + 1 until width - AROUND - 1 step 3) {
            val at = j * width + i
            if (abs(across[at].toInt()) + abs(down[at].toInt()) < FAINT) continue
            var xx = 0.0
            var yy = 0.0
            var xy = 0.0
            for (dj in -AROUND..AROUND) for (di in -AROUND..AROUND) {
                val gx = across[at + dj * width + di].toDouble()
                val gy = down[at + dj * width + di].toDouble()
                xx += gx * gx
                yy += gy * gy
                xy += gx * gy
            }
            val straight = hypot(xx - yy, 2 * xy) / (xx + yy)
            if (straight < STRAIGHT) continue
            val slope = atan2(2 * xy, xx - yy) / 2
            // 장면에서 선에 수직인 방향. 가로세로로 다르게 줄인 장면이라 한 칸의 각도가 서로 다르다.
            val nx = cos(slope) / stepX
            val ny = -sin(slope) / stepY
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
            now[(turn / QUARTER * BINS).toInt().coerceAtMost(BINS - 1)] +=
                hypot(across[at].toDouble(), down[at].toDouble()).coerceAtMost(STRONG) * abs(nh) / size
        }
        val sum = now.sum()
        if (sum <= 0) return
        // 무늬가 많은 장면 하나가 전체를 끌고 가지 않게 장면마다 같은 무게를 준다.
        for (k in now.indices) votes[k] += now[k] / sum
        settle()
    }

    /** 점마다 밝기가 가로와 세로로 얼마나 가파르게 바뀌는지. */
    private fun measureSlopes(gray: ByteArray, width: Int, height: Int) {
        if (across.size != gray.size) {
            across = ShortArray(gray.size)
            down = ShortArray(gray.size)
        }
        for (j in 1 until height - 1) for (at in j * width + 1 until (j + 1) * width - 1) {
            val upLeft = gray[at - width - 1].toInt() and 0xFF
            val up = gray[at - width].toInt() and 0xFF
            val upRight = gray[at - width + 1].toInt() and 0xFF
            val left = gray[at - 1].toInt() and 0xFF
            val right = gray[at + 1].toInt() and 0xFF
            val downLeft = gray[at + width - 1].toInt() and 0xFF
            val below = gray[at + width].toInt() and 0xFF
            val downRight = gray[at + width + 1].toInt() and 0xFF
            across[at] = (3 * (upRight - upLeft + downRight - downLeft) + 10 * (right - left)).toShort()
            down[at] = (3 * (downLeft - upLeft + downRight - upRight) + 10 * (below - up)).toShort()
        }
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
