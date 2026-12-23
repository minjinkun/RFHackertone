package com.nyangi.proctor.capture

import kotlin.math.PI
import kotlin.math.floor

enum class ScanHint {
    /** 왼쪽 끝을 향하고 시작한다. */
    START,
    TURN_RIGHT,
    SLOWER,

    /** 충분히 훑었다. 더 돌려도 된다. */
    ENOUGH,
}

/**
 * 이만큼(도) 돌 때마다 장면 하나를 남긴다. 한 화면이 71도라 옆 장면과 절반 넘게 겹친다.
 * 더 촘촘히 남기면 구조도 계산만 느려진다. 15도마다 아홉 장을 남겼을 때 50초가 걸렸다.
 */
private const val STEP = 30.0

/** 이보다 빨리(도/초) 돌면 장면이 번져서 남기지 않는다. */
private const val BLURRED = 18.0

/** 이보다 빨리 돌면 천천히 돌리라고 한다. */
private const val TOO_FAST = 30.0

/** 이만큼 돌면 보통 카메라로 앞쪽 150도쯤이 다 들어온다. */
private const val SWEEP = 80.0

/** 제자리에서 휴대폰을 돌리는 동안 어떤 장면을 남길지 고르고 어떻게 돌릴지 안내한다. 방위는 라디안이고 시계 방향이 +다. */
class SweepPlan(private val startYaw: Double) {
    private val sharpest = HashMap<Int, Double>()
    private var last = 0.0
    private var from = 0.0
    private var to = 0.0

    /** 지금까지 훑은 각도(도). */
    val covered get() = to - from

    val progress get() = (covered / SWEEP).coerceIn(0.0, 1.0).toFloat()

    var hint = ScanHint.TURN_RIGHT
        private set

    /** 장면 하나를 보고, 남길 만하면 그 장면이 들어갈 자리 번호를 돌려준다. 같은 자리에는 더 또렷한 장면이 덮어쓴다. */
    fun see(yaw: Double, speed: Double, sharpness: Double): Int? {
        // 한 바퀴 경계를 넘어도 이어지게 한다.
        val turned = (yaw - startYaw) * 180 / PI
        last += Math.IEEEremainder(turned - last, 360.0)
        hint = when {
            speed > TOO_FAST -> ScanHint.SLOWER
            covered >= SWEEP -> ScanHint.ENOUGH
            else -> ScanHint.TURN_RIGHT
        }
        if (speed > BLURRED) return null
        from = minOf(from, last)
        to = maxOf(to, last)
        val slot = floor(last / STEP + 0.5).toInt()
        // 번진 정도는 같은 곳을 본 장면끼리만 견줄 수 있다.
        if (sharpness <= sharpest.getOrDefault(slot, 0.0) * 1.05) return null
        sharpest[slot] = sharpness
        return slot
    }
}
