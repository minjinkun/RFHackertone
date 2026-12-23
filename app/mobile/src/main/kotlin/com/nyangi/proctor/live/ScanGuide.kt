package com.nyangi.proctor.live

import com.nyangi.proctor.core.ScanAim
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

/** 책상이 있을 만한데 아직 제대로 보지 못한 자리. inside면 찾은 책상들 사이의 빈칸이고, 아니면 바로 바깥이다. */
class Unseen(val u: Double, val v: Double, val width: Double, val inside: Boolean)

/** blank는 여러 번 봐도 책상이 없던 (줄, 칸)이다. */
class Guidance(val aim: ScanAim, val unseen: List<Unseen>, val blank: Set<Pair<Int, Int>> = emptySet())

/** 마지막 책상을 찾고 이만큼 더 봐도 새 책상이 없어야 다 찾은 것이다. */
private const val QUIET = 10

/** 한 자리를 이만큼 크게 봤는데도 책상이 없으면 빈자리로 본다. */
private const val ENOUGH = 4

/** 줄이나 칸의 끝자리는 이만큼 크게 봐도 책상이 없으면 문이나 교탁 앞이다. 책상 사이의 빈자리는 가려져서 못 본 것이다. */
private const val SURELY = 8

/** 맨 앞줄과 맨 뒷줄은 이 비율은 찾아야 나머지도 있다고 본다. */
private const val MOST_OF_ROW = 0.34

/** 확실하지 않은 책상이라도 이 거리(m) 안에 보였으면 빈자리가 아니다. */
private const val NEARBY = 0.5

/** 장면 폭의 이 비율보다 작게 보이면 있어도 놓칠 수 있다. */
private const val TOO_SMALL = 0.07

/** 안내는 이만큼 이어서 같게 나와야 바꾼다. 화살표가 좌우로 깜박이지 않게 한다. */
private const val STEADY = 3

/** 가리키던 쪽을 바꾸려면 반대쪽이 이만큼(라디안) 더 가까워야 한다. */
private const val TURN_BACK = 0.5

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
    private var aim = ScanAim.FIND_DESKS
    private var next = aim
    private var times = 0

    private fun steady(new: ScanAim): ScanAim {
        if (new != next) times = 0
        next = new
        if (++times >= STEADY || aim == ScanAim.FIND_DESKS) aim = new
        return aim
    }

    fun saw(look: Look) {
        val near = looks.asReversed().take(9).any {
            it.tanX == look.tanX && hypot(it.a - look.a, it.b - look.b) < SAME_PLACE && abs(it.yaw - look.yaw) < SAME_WAY && abs(it.pitch - look.pitch) < SAME_WAY
        }
        // 가만히 있어도 조금은 더 확실해지지만, 같은 장면만 쌓이면 확인한 셈 치지 않는다.
        if (!near || looks.size % 3 == 0) looks += look
        if (looks.size > 900) looks.subList(0, 300).clear()
    }

    fun check(plan: RoomPlan, now: Look): Guidance {
        // 책상 하나가 확실했다 말았다 해도 새로 찾은 것으로 치지 않게, 가장 많았을 때와 견준다.
        val placed = plan.grid?.cells.orEmpty().count { it.desk != null }
        quiet = if (placed > found) 0 else quiet + 1
        found = max(found, placed)
        val grid = plan.grid ?: return Guidance(steady(ScanAim.FIND_DESKS), emptyList())
        val turned = looks.map { it.turned(plan.turn) }
        fun views(p: Unseen) = turned.count { it.sees(p, plan) }
        val unseen = placesToCheck(grid).filter { views(it) < ENOUGH }
        val blank = blanks(plan, grid, ::views)
        val here = now.turned(plan.turn)
        // 화면 한가운데에서 가장 덜 돌려도 되는 곳부터. 책상 사이의 빈칸을 바깥보다 먼저 본다.
        val target = unseen.minByOrNull { p ->
            val side = here.sideways(p, plan)
            val back = aim == ScanAim.LEFT && side > 0 || aim == ScanAim.RIGHT && side < 0
            abs(side) + (if (back) TURN_BACK else 0.0) + (if (p.inside) 0.0 else 0.5) + 0.05 * hypot(p.u - here.a, p.v - here.b)
        } ?: return Guidance(steady(if (quiet < QUIET) ScanAim.HOLD else ScanAim.DONE), emptyList(), blank)
        return Guidance(steady(here.aimAt(target, plan)), unseen, blank)
    }

    /**
     * 책상이 없다고 봐도 되는 칸. 문이나 교탁 앞처럼 칸의 앞뒤 끝에서부터 이어진 자리만 비워 두고, 나머지 빈칸은 책상이 있는데
     * 가려졌거나 멀어서 못 찾은 것으로 본다.
     */
    private fun blanks(plan: RoomPlan, grid: RoomGrid, views: (Unseen) -> Int): Set<Pair<Int, Int>> {
        val at = grid.cells.associateBy { it.row to it.col }
        val thin = listOf(0, grid.rows - 1).filter { r -> grid.cells.count { it.row == r && it.desk != null } < MOST_OF_ROW * grid.cols.size }
        fun isBlank(cell: GridCell) = cell.desk == null && (cell.row in thin ||
            views(Unseen(cell.u, cell.v, cell.width, true)) >= SURELY && plan.desks.none { hypot(it.u - cell.u, it.v - cell.v) < NEARBY })
        return grid.cols.indices.flatMap { c ->
            val line = (0 until grid.rows).map { at.getValue(it to c) }
            line.takeWhile(::isBlank) + line.takeLastWhile(::isBlank)
        }.mapTo(HashSet()) { it.row to it.col }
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
