package com.nyangi.proctor.live

import com.nyangi.proctor.core.ScanAim
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/** 책상이 있을 만한데 아직 제대로 보지 못한 자리. inside면 찾은 책상들 사이의 빈칸이고, 아니면 바로 바깥이다. */
class Unseen(val u: Double, val v: Double, val width: Double, val inside: Boolean)

class Guidance(val aim: ScanAim, val unseen: List<Unseen>)

/** 마지막 책상을 찾고 이만큼 더 봐도 새 책상이 없어야 다 찾은 것이다. */
private const val QUIET = 10

/** 한 자리를 이만큼 크게 봤는데도 책상이 없으면 빈자리로 본다. */
private const val ENOUGH = 4

/** 장면 폭의 이 비율보다 작게 보이면 있어도 놓칠 수 있다. */
private const val TOO_SMALL = 0.07

/** 이보다 조금 움직이거나 돌린 장면은 새로 본 것으로 치지 않는다. */
private const val SAME_PLACE = 0.12
private const val SAME_WAY = 3 * PI / 180

/**
 * 어디까지 봤는지 기억했다가 아직 못 본 쪽을 알려 준다.
 *
 * 찾은 책상들 사이의 빈칸과, 양옆·뒤로 한 칸 바깥을 모두 크게 본 적이 있으면 다 본 것이다.
 */
class ScanGuide {
    private val looks = ArrayList<Look>()
    private var found = 0
    private var quiet = 0

    fun saw(look: Look) {
        val near = looks.asReversed().take(9).any {
            it.tanX == look.tanX && hypot(it.a - look.a, it.b - look.b) < SAME_PLACE && abs(it.yaw - look.yaw) < SAME_WAY && abs(it.pitch - look.pitch) < SAME_WAY
        }
        // 가만히 있어도 조금은 더 확실해지지만, 같은 장면만 쌓이면 확인한 셈 치지 않는다.
        if (!near || looks.size % 3 == 0) looks += look
        if (looks.size > 900) looks.subList(0, 300).clear()
    }

    fun check(plan: RoomPlan, now: Look): Guidance {
        val sure = plan.desks.count { it.sure }
        quiet = if (sure > found) 0 else quiet + 1
        found = sure
        val grid = plan.grid ?: return Guidance(ScanAim.FIND_DESKS, emptyList())
        val turned = looks.map { it.turned(plan.turn) }
        fun views(p: Unseen) = turned.count { it.sees(p, plan) }
        val unseen = placesToCheck(grid).filter { views(it) < ENOUGH }
        val here = now.turned(plan.turn)
        // 화면 한가운데에서 가장 덜 돌려도 되는 곳부터. 책상 사이의 빈칸을 바깥보다 먼저 본다.
        val target = unseen.minByOrNull { p -> abs(here.sideways(p, plan)) + (if (p.inside) 0.0 else 0.5) + 0.05 * hypot(p.u - here.a, p.v - here.b) }
            ?: return Guidance(if (quiet < QUIET) ScanAim.HOLD else ScanAim.DONE, emptyList())
        return Guidance(here.aimAt(target, plan), unseen)
    }

    private fun placesToCheck(grid: RoomGrid): List<Unseen> {
        val inside = grid.cells.filter { it.desk == null }.map { Unseen(it.u, it.v, it.width, true) }
        // 끝 줄과 끝 칸 바깥에 책상이 더 있는지. 책상을 찾은 줄 옆만 본다.
        val last = grid.cols.lastIndex
        val beside = (0 until grid.rows).filter { r -> grid.cells.any { it.row == r && it.desk != null } }.flatMap { r ->
            listOf(
                Unseen(grid.cols.first() - grid.colGap, grid.rowAt(r, 0), grid.widths.first(), false),
                Unseen(grid.cols.last() + grid.colGap, grid.rowAt(r, last), grid.widths.last(), false),
            )
        }
        val behind = grid.cols.indices.map { c -> Unseen(grid.cols[c], grid.rowAt(grid.rows, c), grid.widths[c], false) }
        return inside + beside + behind
    }

    private fun Look.sees(p: Unseen, plan: RoomPlan): Boolean {
        val at = show(p.u, p.v, p.width, plan.depth, plan.height) ?: return false
        return at.left > -0.95 * tanX && at.right < 0.95 * tanX && at.top < 0.95 * tanY && at.top > -0.85 * tanY && at.right - at.left > 2 * TOO_SMALL * tanX
    }

    /** 카메라가 향한 쪽에서 오른쪽으로 벗어난 각도(라디안). */
    private fun Look.sideways(p: Unseen, plan: RoomPlan): Double =
        Math.IEEEremainder(atan2(p.u - a, p.v - plan.depth / 2 - b) - yaw, 2 * PI)

    private fun Look.aimAt(p: Unseen, plan: RoomPlan): ScanAim {
        val at = show(p.u, p.v, p.width, plan.depth, plan.height)
        val side = sideways(p, plan)
        return when {
            at == null -> if (abs(side) > PI / 2) (if (side < 0) ScanAim.LEFT else ScanAim.RIGHT) else ScanAim.DOWN
            at.left < -0.95 * tanX -> ScanAim.LEFT
            at.right > 0.95 * tanX -> ScanAim.RIGHT
            at.top < -0.8 * tanY -> ScanAim.DOWN
            at.top > 0.95 * tanY -> ScanAim.UP
            // 크게 보는 장면에서도 작으면 다가가야 한다.
            at.right - at.left < 2 * TOO_SMALL * 0.56 * tanX -> ScanAim.CLOSER
            else -> ScanAim.HOLD
        }
    }
}
