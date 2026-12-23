package com.nyangi.proctor.live

import java.util.BitSet
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 방 안에서 찾은 책상 하나. 방 좌표(m)로 적는다. u는 줄을 따라 오른쪽, v는 뒤쪽이 +다.
 * u는 책상 가운데, v는 먼 쪽 변의 자리다. 앞쪽은 처음 카메라를 든 사람이 선 쪽이다.
 */
data class MappedDesk(
    val id: Int, val u: Double, val v: Double, val width: Double,
    /** 여러 장면에서 같은 자리에 보여 믿을 수 있는지. */
    val sure: Boolean,
    /** 자리의 오차(m). */
    val su: Double, val sv: Double,
    /** 얼마나 자주 제자리에 보였는지. 0~1. */
    val trust: Double = 1.0,
    /** 모델이 가장 자신 있게 책상이라고 한 점수. 0~1. */
    val score: Double = 1.0,
    /** 방금 본 상자에 맞춰 화면에 그릴 자리가 u, v에서 벗어난 만큼(m). */
    val nudgeU: Double = 0.0, val nudgeV: Double = 0.0,
)

/** 책상 상판이 놓인 바닥. 방 좌표를 휴대폰이 재는 좌표로 되돌릴 때 쓴다. */
data class RoomFrame(val turn: Double, val height: Double, val depth: Double)

/**
 * 휴대폰이 재는 자리가 걸어 다니는 동안 조금씩 밀린 만큼. 책상을 적어 둔 좌표는 그대로 두고, 휴대폰의 좌표만 여기에 맞춘다.
 */
class Drift(val turn: Double = 0.0, val a: Double = 0.0, val b: Double = 0.0, val h: Double = 0.0) {
    /** 휴대폰이 잰 카메라를 책상 좌표로 옮긴다. */
    fun fix(look: Look): Look = look.turned(turn).run { Look(this.a + this@Drift.a, this.b + this@Drift.b, this.h + this@Drift.h, yaw, pitch, tanX, tanY) }

    /** 책상 좌표의 바닥 위 자리를 휴대폰이 재는 좌표로 되돌린다. */
    fun undo(pa: Double, pb: Double): DoubleArray {
        val x = pa - a
        val y = pb - b
        return doubleArrayOf(x * cos(turn) + y * sin(turn), -x * sin(turn) + y * cos(turn))
    }
}

/** 카메라를 처음 든 높이에서 책상 상판까지. 가슴 높이로 든 값이고, 여러 각도에서 본 뒤에는 스스로 고친다. */
private const val START_HEIGHT = -0.75
private const val START_DEPTH = 0.45

/** 바닥에서 짐작한 상판 높이의 오차(m). 걷기 시작할 때 더 크다. */
private const val SETTLED = 0.03
private const val UNSETTLED = 0.15

/** 이보다 좁거나 넓으면 책상으로 보지 않는다(m). */
private const val NARROWEST = 0.4
private const val WIDEST = 3.8

/** 이보다 멀면(m) 상자의 몇 픽셀 차이가 한 줄보다 크게 벌어진다. */
private const val FARTHEST = 16.0

/** 책상 하나마다 남기는 장면 수. */
private const val KEEP = 24

/** 앞뒤로 이보다 가까운(m) 책상은 자리가 겹친다. */
private const val SAME_ROW = 0.35

/**
 * 앞뒤로 이보다 가까우면(m) 한 책상을 두 번 잡았는지 의심한다. 앉을 자리까지 있는 두 줄은 이보다 멀다.
 * 마주 붙여 놓은 책상도 있으므로, 한 장면에 함께 보인 적이 있으면 서로 다른 책상으로 본다.
 */
private const val SUSPECT = 0.85
private const val TOGETHER = 3

private const val SURE = 2.5
private const val MOST = 12.0
private const val MISS = 0.4

/** 넓은 책상 자리에 좁은 책상 하나만 보였을 때 넓은 쪽을 의심하는 정도. */
private const val HALF = 1.5

/** 상판 높이를 이만큼(m) 정확히 알기 전에는 밀림을 재지 않는다. 높이가 틀려서 어긋난 것을 밀린 것으로 잘못 안다. */
private const val HEIGHT_KNOWN = 0.012

/** 보여야 할 책상이 [MANY]개가 넘는데 이 비율도 못 찾으면 휴대폰의 자리가 튄 것이다. 이만큼 이어지면 자리를 다시 찾는다. */
private const val MANY = 6
private const val LOST_SHARE = 0.25
private const val PATIENCE = 5

/** 장면 사이는 0.2초쯤이다. 그사이에 이만큼(m) 걸을 수는 없다. */
private const val JUMP = 1.5

/** 그릴 자리가 한 장면 사이에 움직일 수 있는 정도(m²)와, 상자를 믿는 정도. 작을수록 상자를 그대로 따라간다. */
private const val FOLLOW_STEP = 0.0004
private const val FOLLOW_NOISE = 0.3

/** 이만큼(m) 옮겨 다니며 봐야 책상까지의 거리를 상자만으로 알 수 있다. */
private const val FAR_ENOUGH = 0.8

/** 밀림은 믿을 수 있는 책상이 이만큼은 함께 보일 때만 잰다. */
private const val ENOUGH_DESKS = 5

private const val GLOBALS = 3
private const val EPS = 1e-4

/**
 * 장면마다 찾은 상자를 모아 책상이 방 어디에 있는지 알아낸다.
 *
 * 휴대폰의 자리는 ARCore가 알려 준다. 같은 책상을 여러 자리에서 본 상자가 모두 맞아떨어지게 책상의 자리와 폭,
 * 상판의 높이, 방의 방향을 함께 고친다. 장면을 더할수록 정확해진다.
 */
class DeskMap(private val axis: RoomAxis, /** 방의 두 방향 가운데 어느 쪽을 줄 방향으로 볼지. */ private val across: Boolean = false) {
    private class Seen(val world: Look, val box: SeenBox) {
        lateinit var look: Look
        lateinit var tilted: Look

        fun turn(angle: Double) {
            look = world.turned(angle)
            tilted = world.turned(angle + EPS)
        }
    }

    private class Desk(val id: Int, var u: Double, var v: Double, var width: Double) {
        val seen = ArrayList<Seen>()

        /** 이 책상이 보인 장면의 번호. */
        val shownIn = BitSet()
        var evidence = 0.0
        var chosen = false
        var su = 1.0
        var sv = 1.0
        var score = 0.0
        val nudge = Nudge()
    }

    /**
     * 화면에 그릴 자리가 지도의 자리에서 벗어난 만큼. 지도는 천천히 정확해지고, 이것은 방금 본 상자를 바로 따라간다.
     * 휴대폰의 자리가 몇 cm 밀려도 칸이 눈앞의 책상에서 떨어지지 않게 한다.
     */
    private class Nudge {
        var u = 0.0
        var v = 0.0
        var uu = 0.0
        var uv = 0.0
        var vv = 0.0
    }

    private val desks = ArrayList<Desk>()
    private var nextId = 1
    private var count = 0
    private var startYaw = Double.NaN
    private var usualWidth = 1.3
    private var knowsWidth = false

    /** 상판 높이의 어림값과 그 오차. 바닥이 보이면 [floorAt]으로 더 정확해진다. */
    private var expectedHeight = START_HEIGHT
    private var heightSpread = 0.12

    var frame = RoomFrame(0.0, START_HEIGHT, START_DEPTH)
        private set

    /** 마지막 장면에서 상자와 표시가 어긋난 정도. 앞쪽 거리로 나눈 값의 가운데값이다. */
    var mismatch = 0.0
        private set

    /**
     * 요즘 장면의 상자가 지금까지 모은 책상과 얼마나 안 맞는지. 0이면 모두 맞고 1이면 하나도 안 맞는다.
     * 줄 방향을 거꾸로 잡으면 같은 책상이 보는 자리마다 다른 폭으로 보여서 커진다.
     */
    var misfit = 1.0
        private set

    /** 휴대폰의 자리가 지금까지 밀린 만큼. */
    var drift = Drift()
        private set
    private var before: Look? = null
    private var heightError = 1.0

    /** 마지막 장면의 상자가 어느 책상인지. 상자와 같은 순서이고 새 책상이거나 버린 상자면 null이다. */
    var matched: List<Int?> = emptyList()
        private set

    /** ARCore가 찾은 바닥의 높이. 강의실 책상의 상판은 바닥에서 73~80cm 위에 있다. */
    fun floorAt(height: Double) {
        expectedHeight = height + 0.77
        // 휴대폰은 켜고 몇 걸음 걷는 동안 거리를 1할쯤 짧게 재기도 한다. 그동안에는 바닥까지의 높이도 덜 믿는다.
        heightSpread = SETTLED + UNSETTLED * exp(-reach() / 2)
    }

    fun mapped(): List<MappedDesk> = desks.filter { it.chosen }.map {
        MappedDesk(it.id, it.u, it.v, it.width, it.evidence >= SURE && it.seen.size >= 3, it.su, it.sv, it.evidence / MOST, it.score, it.nudge.u, it.nudge.v)
    }

    /** 장면 하나에서 찾은 상자를 더한다. raw는 휴대폰이 잰 그대로의 카메라다. */
    fun add(raw: Look, all: List<SeenBox>) {
        val boxes = withoutPairs(all)
        if (startYaw.isNaN()) startYaw = raw.yaw
        val angle = axis.angle ?: return
        turnTo(quarterNear(angle, startYaw) + if (across) PI / 2 else 0.0)
        count++

        var world = drift.fix(raw)
        var match = Match(world, boxes)
        val jumped = before?.let { hypot(raw.a - it.a, raw.b - it.b) > JUMP } == true
        if (jumped || match.isLost()) {
            // 추적을 놓쳤다 다시 잡는 순간에는 휴대폰의 자리가 몇 미터씩 튄다. 그 장면을 더하면 없는 책상이 잔뜩 생긴다.
            strange++
            if (strange < PATIENCE) return
            // 튄 자리에서 돌아오지 않으면, 마지막으로 선 자리 둘레에서 찾아 둔 책상과 맞는 자리를 다시 찾는다.
            val found = relocate(raw, boxes)
            if (found == null && strange < 4 * PATIENCE) return
            if (found != null) drift = found
            world = drift.fix(raw)
            match = Match(world, boxes)
            before = null
        }
        strange = 0
        match.measure()
        if (steady(raw, match)) {
            world = drift.fix(raw)
            match = Match(world, boxes)
        }
        before = raw
        stood = world
        fromA = min(fromA, world.a)
        toA = max(toA, world.a)
        fromB = min(fromB, world.b)
        toB = max(toB, world.b)
        val look = match.look
        matched = match.deskOf.map { it?.let { d -> desks[d].id } }

        val joined = match.joined()
        for (d in desks.indices) {
            val desk = desks[d]
            val b = match.boxOf[d]
            val part = joined[d]
            if (part != null) {
                desk.remember(Seen(world, part).also { it.turn(frame.turn) })
                desk.shownIn.set(count)
                desk.evidence = min(MOST, desk.evidence + part.score)
            } else if (b != null) {
                desk.remember(Seen(world, boxes[b]).also { it.turn(frame.turn) })
                desk.shownIn.set(count)
                desk.score = max(desk.score, boxes[b].score)
                desk.evidence = min(MOST, desk.evidence + min(1.0, 2 * boxes[b].score))
            } else if (match.shown[d]?.let { look.shouldSee(it) } == true) {
                desk.evidence -= MISS
            }
        }
        for (b in boxes.indices) if (match.deskOf[b] == null && b !in match.shared) startDesk(world, look, boxes[b])
        splitSeen(match)

        if (count < 24 || count % 4 == 0) {
            improve()
            improve()
        } else {
            for (d in match.of.indices) if (match.boxOf[d] != null || joined[d] != null) match.of[d].fitAlone()
        }
        splitJoined()
        for ((d, desk) in match.of.withIndex()) follow(desk, look, match.boxOf[d]?.let(boxes::get))
        settleRivals()
    }

    /** 그릴 자리를 방금 본 상자 쪽으로 옮긴다. 안 보이면 지도의 자리로 천천히 돌아간다. */
    private fun follow(desk: Desk, look: Look, box: SeenBox?) {
        val n = desk.nudge
        n.uu += FOLLOW_STEP
        n.vv += FOLLOW_STEP
        if (box == null) {
            n.u *= 0.97
            n.v *= 0.97
            return
        }
        val (_, height, depth) = frame
        val u = desk.u + n.u
        val v = desk.v + n.v
        if (!off(look, box, u, v, desk.width, height, depth, now)) return
        val base = now.copyOf()
        val slopeU = DoubleArray(3)
        val slopeV = DoubleArray(3)
        if (!off(look, box, u + EPS, v, desk.width, height, depth, next)) return
        for (r in 0..2) slopeU[r] = (next[r] - base[r]) / EPS
        if (!off(look, box, u, v + EPS, desk.width, height, depth, next)) return
        for (r in 0..2) slopeV[r] = (next[r] - base[r]) / EPS
        // 왼쪽, 오른쪽, 위쪽 변을 하나씩 반영한다. 한 변만 크게 어긋나면 가려진 것이라 덜 믿는다.
        for (r in 0..2) {
            val a = slopeU[r]
            val b = slopeV[r]
            val rest = base[r] + a * (n.u - (u - desk.u)) + b * (n.v - (v - desk.v))
            val pu = n.uu * a + n.uv * b
            val pv = n.uv * a + n.vv * b
            val spread = a * pu + b * pv + FOLLOW_NOISE * (1 + sq(base[r] / 2.5))
            val ku = pu / spread
            val kv = pv / spread
            n.u -= ku * rest
            n.v -= kv * rest
            n.uu -= ku * pu
            n.uv -= ku * pv
            n.vv -= kv * pv
        }
        n.u = n.u.coerceIn(-0.4, 0.4)
        n.v = n.v.coerceIn(-0.4, 0.4)
    }

    /** 장면 하나의 상자를 지금까지 찾은 책상과 하나씩 짝지은 것. */
    private inner class Match(val world: Look, val boxes: List<SeenBox>) {
        val look = world.turned(frame.turn)

        /** 짝지을 때의 책상들. 그 뒤에 늘거나 줄어도 순서가 바뀌지 않는다. */
        val of = desks.toList()
        val shown = desks.map { look.show(it.u, it.v, it.width, frame.depth, frame.height) }
        val boxOf = arrayOfNulls<Int>(desks.size)
        val deskOf = arrayOfNulls<Int>(boxes.size)

        init {
            val pairs = desks.indices.flatMap { d ->
                val at = shown[d] ?: return@flatMap emptyList()
                boxes.indices.mapNotNull { b -> unlike(look, desks[d], at, boxes[b])?.let { Triple(it, d, b) } }
            }.sortedBy { it.first }
            for ((_, d, b) in pairs) if (boxOf[d] == null && deskOf[b] == null) {
                boxOf[d] = b
                deskOf[b] = d
            }
        }

        /** 여러 책상에 나눠 쓴 상자. */
        val shared = HashSet<Int>()

        /**
         * 멀리서는 나란히 붙은 책상이 상자 하나로 잡힌다. 이미 아는 이웃 책상들과 꼭 맞는 상자면 왼쪽 책상에는 왼쪽 변만,
         * 오른쪽 책상에는 오른쪽 변만 쓴다. 돌려주는 것은 책상 번호마다의 상자다.
         */
        fun joined(): Map<Int, SeenBox> {
            val parts = HashMap<Int, SeenBox>()
            for (b in boxes.indices) {
                if (deskOf[b] != null) continue
                val box = boxes[b]
                val inside = desks.indices.filter { d ->
                    val at = shown[d] ?: return@filter false
                    if (!desks[d].chosen || desks[d].evidence < SURE || desks[d].width > 0.72 * (box.right - box.left) * at.nearest) return@filter false
                    val wide = at.right - at.left
                    min(at.right, box.right) - max(at.left, box.left) > 0.7 * wide && abs(at.top - box.top) < 3 * topError(wide)
                }.sortedBy { desks[it].u }
                if (inside.size !in 2..4 || inside.zipWithNext().any { (p, q) -> abs(desks[p].v - desks[q].v) > SAME_ROW }) continue
                val first = checkNotNull(shown[inside.first()])
                val last = checkNotNull(shown[inside.last()])
                val left = min(first.left, last.left)
                val right = max(first.right, last.right)
                val slack = 0.3 * (right - left) / inside.size + 0.004
                if (!box.cutLeft && abs(left - box.left) > slack || !box.cutRight && abs(right - box.right) > slack) continue
                shared += b
                // 방을 뒤에서 보면 u가 작은 책상이 화면 오른쪽에 있다.
                val flipped = first.left + first.right > last.left + last.right
                for ((k, d) in inside.withIndex()) {
                    // 이미 제 상자를 찾은 책상에는 더 쓰지 않는다.
                    if (boxOf[d] != null || d in parts) continue
                    val onLeft = if (flipped) k == inside.lastIndex else k == 0
                    val onRight = if (flipped) k == 0 else k == inside.lastIndex
                    val at = checkNotNull(shown[d])
                    parts[d] = SeenBox(if (onLeft) box.left else at.left, if (onRight) box.right else at.right, box.top, !onLeft || box.cutLeft, !onRight || box.cutRight, 0.5 * box.score)
                }
            }
            return parts
        }

        /** 지금 보여야 할 믿을 만한 책상 가운데 짝을 찾은 비율이 아주 낮은지. */
        fun isLost(): Boolean {
            val expected = desks.indices.filter { d -> desks[d].isFirm && shown[d]?.let { look.shouldSee(it) } == true }
            return expected.size >= MANY && expected.count { boxOf[it] != null } < LOST_SHARE * expected.size
        }

        /** 짝을 찾은 믿을 만한 책상 수. */
        fun score() = desks.indices.count { desks[it].isFirm && boxOf[it] != null }

        fun measure() {
            measureMismatch(look, boxes, boxOf)
            measureMisfit(shown, boxes, deskOf)
        }
    }

    private var strange = 0
    private var stood: Look? = null

    /** 자리를 다시 맞출 때 기준으로 삼아도 될 만큼 여러 번 본 책상. */
    private val Desk.isFirm get() = chosen && evidence >= 2 * SURE && seen.size >= 5

    /** 마지막으로 선 자리의 둘레 1.5m와 좌우 8도 안에서 찾아 둔 책상과 가장 잘 맞는 자리. 웬만큼 맞는 곳이 없으면 null이다. */
    private fun relocate(raw: Look, boxes: List<SeenBox>): Drift? {
        val from = stood ?: return null
        var best: Drift? = null
        var most = max(MANY - 1, boxes.count { !it.cutLeft && !it.cutRight } / 3)
        for (t in -4..4) for (i in -6..6) for (j in -6..6) {
            val turn = drift.turn + t * PI / 90
            val here = raw.turned(turn)
            val tried = Drift(turn, from.a + i * 0.25 - here.a, from.b + j * 0.25 - here.b, from.h - here.h)
            val score = Match(tried.fix(raw), boxes).score()
            if (score > most) {
                most = score
                best = tried
            }
        }
        return best
    }

    /**
     * 믿을 수 있는 책상들과 상자가 한쪽으로 고르게 어긋났으면 휴대폰의 자리가 밀린 것이다. 밀림을 고쳤으면 true를 돌려준다.
     *
     * 휴대폰이 짧은 사이에 움직인 거리는 정확하므로, 앞 장면에서 움직인 만큼에 비례해 조금씩만 고친다.
     */
    private fun steady(raw: Look, match: Match): Boolean {
        val last = before ?: return false
        val pairs = desks.indices.mapNotNull { d ->
            val b = match.boxOf[d] ?: return@mapNotNull null
            desks[d].takeIf { it.isFirm }?.let { it to match.boxes[b] }
        }
        if (heightError > HEIGHT_KNOWN || pairs.size < ENOUGH_DESKS) return false
        val moved = hypot(raw.a - last.a, raw.b - last.b)
        val turned = abs(Math.IEEEremainder(raw.yaw - last.yaw, 2 * PI))
        val spread = doubleArrayOf(DRIFT_STEP + DRIFT_SHARE * moved, DRIFT_STEP + DRIFT_SHARE * moved, 0.5 * (DRIFT_STEP + DRIFT_SHARE * moved), 0.0004 + 0.01 * turned)
        val by = DoubleArray(4)
        fun shifted(k: Int, more: Double): Look {
            fun at(i: Int) = by[i] + if (i == k) more else 0.0
            return match.world.run { Look(a + at(0), b + at(1), h + at(2), yaw + at(3), pitch, tanX, tanY) }.turned(frame.turn)
        }
        repeat(4) {
            val m = Array(4) { i -> DoubleArray(4) { j -> if (i == j) 1 / sq(spread[i]) else 0.0 } }
            val pull = DoubleArray(4) { by[it] / sq(spread[it]) }
            val here = shifted(-1, 0.0)
            val tilted = List(4) { shifted(it, EPS) }
            val slope = Array(3) { DoubleArray(4) }
            for ((desk, box) in pairs) {
                if (!off(here, box, desk.u, desk.v, desk.width, frame.height, frame.depth, now)) continue
                for (k in 0..3) {
                    val ok = off(tilted[k], box, desk.u, desk.v, desk.width, frame.height, frame.depth, next)
                    for (r in 0..2) slope[r][k] = if (ok) (next[r] - now[r]) / EPS else 0.0
                }
                for (r in 0..2) {
                    val trust = 1 / (1 + sq(now[r] / 2.5))
                    for (i in 0..3) {
                        pull[i] += trust * slope[r][i] * now[r]
                        for (j in 0..3) m[i][j] += trust * slope[r][i] * slope[r][j]
                    }
                }
            }
            val step = solve(m, pull) ?: return false
            for (i in 0..3) by[i] -= step[i]
        }
        val turn = drift.turn - by[3]
        val here = raw.turned(turn)
        drift = Drift(turn, match.world.a + by[0] - here.a, match.world.b + by[1] - here.b, match.world.h + by[2] - here.h)
        return true
    }

    private fun turnTo(turn: Double) {
        val by = turn - frame.turn
        if (abs(by) < 1e-9) return
        // 조금 바뀐 것은 improve가 앞선 값에서 이어서 고치고, 크게 바뀐 것만 여기서 옮긴다.
        if (desks.isEmpty() || abs(by) > 0.03) rotate(by)
        expectedTurn = turn
    }

    private var expectedTurn = 0.0

    private fun rotate(by: Double) {
        val s = sin(by)
        val c = cos(by)
        frame = frame.copy(turn = frame.turn + by)
        for (d in desks) {
            val u = d.u * c - d.v * s
            d.v = d.u * s + d.v * c
            d.u = u
            for (seen in d.seen) seen.turn(frame.turn)
        }
    }

    /** 같은 책상이 아니면 null, 같을 만하면 다른 정도. */
    private fun unlike(look: Look, desk: Desk, at: ShownBox, box: SeenBox): Double? {
        // 막 찾은 책상은 자리와 폭이 틀렸을 수 있어 너그럽게 본다.
        val slack = (if (desk.evidence < SURE) 0.5 else 0.35) * min(at.right - at.left, box.right - box.left) + 0.006
        val left = if (box.cutLeft) max(0.0, at.left - box.left) else abs(box.left - at.left)
        val right = if (box.cutRight) max(0.0, box.right - at.right) else abs(box.right - at.right)
        if (left > slack || right > slack) return null
        // 책상을 반 줄 뒤로 옮겼을 때 장면에서 움직이는 만큼까지만 같은 책상으로 본다. 먼 책상은 상자의 오차가 그보다 크다.
        val back = look.show(desk.u, desk.v + 0.5, desk.width, frame.depth, frame.height) ?: return null
        val rise = max(abs(back.top - at.top), 2.5 * topError(box.right - box.left))
        val top = abs(box.top - at.top)
        if (top > rise) return null
        return sq(left / slack) + sq(right / slack) + sq(top / rise)
    }

    /** 이 장면에서 온전히 크게 보였어야 하는지. */
    private fun Look.shouldSee(at: ShownBox) =
        at.left > -0.93 * tanX && at.right < 0.93 * tanX && at.top < 0.93 * tanY && at.top > -0.8 * tanY && at.right - at.left > 0.07 * tanX

    private fun measureMismatch(look: Look, boxes: List<SeenBox>, boxOf: Array<Int?>) {
        val off = desks.indices.mapNotNull { d ->
            val desk = desks[d]
            val box = boxes[boxOf[d] ?: return@mapNotNull null]
            if (box.cutLeft || box.cutRight || !desk.chosen || desk.evidence < SURE) return@mapNotNull null
            val at = look.show(desk.u + desk.nudge.u, desk.v + desk.nudge.v, desk.width, frame.depth, frame.height) ?: return@mapNotNull null
            hypot((box.left + box.right - at.left - at.right) / 2, box.top - at.top)
        }.sorted()
        if (off.isNotEmpty()) mismatch = off[off.size / 2]
    }

    private fun measureMisfit(shown: List<ShownBox?>, boxes: List<SeenBox>, deskOf: Array<Int?>) {
        for (b in boxes.indices) {
            val box = boxes[b]
            if (box.cutLeft || box.cutRight) continue
            val d = deskOf[b]
            val at = d?.let(shown::get)
            val off = if (at == null || !desks[d].chosen) 1.0 else {
                val wide = box.right - box.left
                min(1.0, (abs(box.left - at.left) + abs(box.right - at.right)) / (0.3 * wide + 0.01))
            }
            misfit += 0.01 * (off - misfit)
        }
    }

    private fun startDesk(world: Look, look: Look, box: SeenBox) {
        if (box.cutLeft && box.cutRight) return
        val cut = box.cutLeft || box.cutRight
        var left = box.left
        var right = box.right
        if (cut) {
            // 한쪽이 화면 밖으로 나간 책상은 다른 책상들의 폭을 빌려 자리를 짐작한다.
            if (!knowsWidth) return
            val far = look.onFloor((left + right) / 2, box.top, frame.height)?.get(2) ?: return
            if ((right - left) * far < 0.5 * usualWidth) return
            if (box.cutLeft) left = min(left, right - usualWidth / far) else right = max(right, left + usualWidth / far)
        }
        val at = look.onFloor((left + right) / 2, box.top, frame.height) ?: return
        if (at[2] > FARTHEST) return
        val desk = Desk(nextId, at[0], at[1], (right - left) * at[2])
        val seen = Seen(world, box).also { it.turn(frame.turn) }
        desk.seen += seen
        repeat(6) { desk.fitAlone() }
        if (desk.width !in NARROWEST..WIDEST || hypot(desk.u - look.a, desk.v - look.b) > FARTHEST) return
        // 이미 믿는 책상과 겹치면 같은 것을 다르게 잡은 상자다. 확실한 쪽이 이기게 따로 두되 늦게 믿는다.
        desk.evidence = min(1.0, 2 * box.score) - if (desks.any { it.chosen && it.evidence >= SURE && it.overlaps(desk) }) 1.0 else 0.0
        desk.score = box.score
        desk.shownIn.set(count)
        nextId++
        desks += desk
    }

    private fun Desk.overlaps(other: Desk): Boolean {
        val shared = min(u + width / 2, other.u + other.width / 2) - max(u - width / 2, other.u - other.width / 2)
        if (shared < 0.3 * min(width, other.width)) return false
        val apart = abs(v - other.v)
        if (apart < SAME_ROW) return true
        if (apart > SUSPECT) return false
        val both = (shownIn.clone() as BitSet).apply { and(other.shownIn) }.cardinality()
        return both < TOGETHER || both < 0.2 * min(shownIn.cardinality(), other.shownIn.cardinality())
    }

    /** 장면을 남긴다. 꽉 차면 거의 같은 자리에서 본 두 장면 가운데 오래된 것을 버린다. */
    private fun Desk.remember(new: Seen) {
        seen += new
        if (seen.size <= KEEP) return
        var worst = 0
        var least = Double.MAX_VALUE
        for (i in seen.indices) for (j in i + 1 until seen.size) {
            val p = seen[i].world
            val q = seen[j].world
            val apart = sq(p.a - q.a) + sq(p.b - q.b) + sq(p.h - q.h) + sq(0.3 * (p.yaw - q.yaw)) + sq(0.3 * (p.tanX - q.tanX))
            if (apart < least) {
                least = apart
                worst = i
            }
        }
        seen.removeAt(worst)
    }

    /** 하나로 알고 있던 넓은 책상 자리에 좁은 책상 둘이 나란히 보이면 멀리서 묶어 본 것이다. 넓은 것을 지우고 좁은 둘을 믿는다. */
    private fun splitSeen(match: Match) {
        for ((d, desk) in match.of.withIndex()) {
            if (!desk.chosen || desk.width < 1.4 * usualWidth) continue
            val at = match.shown[d] ?: continue
            val wide = at.right - at.left
            val inside = match.boxes.filter { b ->
                val part = (b.right - b.left) / wide
                !b.cutLeft && !b.cutRight && part in 0.33..0.7 && b.left > at.left - 0.12 * wide && b.right < at.right + 0.12 * wide && abs(b.top - at.top) < max(4 * topError(wide), 0.12 * wide)
            }.sortedBy { it.left }
            if (inside.isEmpty()) continue
            val both = inside.size == 2 && inside[1].left - inside[0].right > -0.15 * wide
            if (!both) {
                if (match.boxOf[d] == null && knowsWidth) desk.evidence -= HALF
                continue
            }
            val halves = desks.filter { it !== desk && it.evidence > 0 && it.overlaps(desk) && it.width < 0.72 * desk.width }
            for (half in halves) if (inside.any { b -> half.seen.last().box === b }) half.evidence = max(half.evidence, desk.evidence)
            desks -= desk
        }
    }

    /** 붙은 책상 여럿을 하나로 알고 있었으면 나눈다. 보았던 상자는 양 끝 변만 남겨 물려준다. */
    private fun splitJoined() {
        val known = desks.filter { it.chosen && it.evidence >= SURE }
        val spots = known.map { it.u to it.width }
        for (desk in known) {
            val parts = partsOf(desk.u, desk.width, spots) ?: continue
            desks -= desk
            for ((k, part) in parts.withIndex()) desks += Desk(nextId++, part.first, desk.v, part.second).also { new ->
                new.evidence = desk.evidence
                new.score = desk.score
                new.chosen = true
                new.shownIn.or(desk.shownIn)
                for (s in desk.seen) {
                    // 책상의 왼쪽이 화면의 왼쪽인지는 어디서 봤는지에 달렸다.
                    val fromFront = cos(s.look.yaw) > 0
                    val onLeft = if (fromFront) k == 0 else k == parts.lastIndex
                    val onRight = if (fromFront) k == parts.lastIndex else k == 0
                    val each = (s.box.right - s.box.left) / parts.size
                    val at = if (fromFront) k else parts.lastIndex - k
                    val left = s.box.left + at * each
                    new.seen += Seen(s.world, SeenBox(left, left + each, s.box.top, !onLeft || s.box.cutLeft, !onRight || s.box.cutRight, s.box.score)).also { it.turn(frame.turn) }
                }
            }
        }
    }

    /** 겹치는 책상 가운데 가장 믿을 만한 것만 고르고, 믿을 수 없게 된 것은 지운다. */
    private fun settleRivals() {
        desks.removeAll { it.evidence <= 0 && !(it.chosen && it.seen.size > 6 && it.evidence > -1) }
        desks.sortWith(compareByDescending<Desk> { it.evidence }.thenByDescending { it.seen.size })
        val kept = ArrayList<Desk>()
        for (d in desks) {
            d.chosen = kept.none { it.overlaps(d) }
            if (d.chosen) kept += d
        }
        desks.removeAll { d -> !d.chosen && kept.any { it.overlaps(d) && it.evidence >= MOST - 1 && d.evidence < 3 } }
        val widths = kept.filter { it.evidence >= SURE }.map { it.width }.sorted()
        if (widths.size >= 4) usualWidth = widths[widths.size / 2]
        knowsWidth = widths.size >= 4
    }

    // 여기부터는 최소제곱 계산이다. 책상마다 u, v, 폭 세 개와 모두 함께 쓰는 높이, 앞뒤 길이, 방의 방향을 고친다.

    /** 상자 하나에서 왼쪽, 오른쪽, 위쪽이 어긋난 정도. 재는 오차로 나눈 값이다. 잘린 쪽은 0이다. */
    private fun off(look: Look, box: SeenBox, u: Double, v: Double, width: Double, height: Double, depth: Double, into: DoubleArray): Boolean {
        val at = look.show(u, v, width, depth, height) ?: return false
        val wide = box.right - box.left
        val side = 0.0025 + 0.03 * wide
        val top = topError(wide)
        into[0] = if (box.cutLeft) 0.0 else (at.left - box.left) / side
        into[1] = if (box.cutRight) 0.0 else (at.right - box.right) / side
        into[2] = (at.top - box.top) / top
        return true
    }

    /** 폭이 [wide]인 상자에서 위쪽 변이 어긋나는 정도. */
    private fun topError(wide: Double) = 0.0025 + 0.03 * min(wide, 0.15)

    private val now = DoubleArray(3)
    private val next = DoubleArray(3)

    /** 책상 하나의 계산에 드는 값. */
    private class Block {
        val local = Array(3) { DoubleArray(3) }
        val cross = Array(3) { DoubleArray(GLOBALS) }
        val pull = DoubleArray(3)
    }

    private fun Desk.block(shared: Array<DoubleArray>?, sharedPull: DoubleArray?): Block {
        val block = Block()
        val slopes = Array(3) { DoubleArray(3 + GLOBALS) }
        val (_, height, depth) = frame
        for (s in seen) {
            if (!off(s.look, s.box, u, v, width, height, depth, now)) continue
            for (k in 0 until if (shared == null) 3 else 3 + GLOBALS) {
                val ok = off(
                    if (k == 5) s.tilted else s.look, s.box,
                    if (k == 0) u + EPS else u, if (k == 1) v + EPS else v, if (k == 2) width + EPS else width,
                    if (k == 3) height + EPS else height, if (k == 4) depth + EPS else depth, next,
                )
                for (r in 0..2) slopes[r][k] = if (ok) (next[r] - now[r]) / EPS else 0.0
            }
            for (r in 0..2) {
                // 가려지거나 잘못 잡힌 변 하나가 전체를 끌고 가지 않게 많이 어긋날수록 덜 믿는다.
                val trust = 1 / (1 + sq(now[r] / 2.5))
                val slope = slopes[r]
                for (i in 0..2) {
                    block.pull[i] += trust * slope[i] * now[r]
                    for (j in 0..2) block.local[i][j] += trust * slope[i] * slope[j]
                    if (shared != null) for (j in 0 until GLOBALS) block.cross[i][j] += trust * slope[i] * slope[3 + j]
                }
                if (shared != null && sharedPull != null) for (i in 0 until GLOBALS) {
                    sharedPull[i] += trust * slope[3 + i] * now[r]
                    for (j in 0 until GLOBALS) shared[i][j] += trust * slope[3 + i] * slope[3 + j]
                }
            }
        }
        // 폭을 거의 못 본 책상도 풀리게 한다.
        block.local[2][2] += 1 / sq(0.6)
        block.pull[2] += (width - usualWidth) / sq(0.6)
        for (i in 0..1) block.local[i][i] += 1e-3
        return block
    }

    private fun Desk.move(by: DoubleArray) {
        u += by[0].coerceIn(-0.6, 0.6)
        v += by[1].coerceIn(-0.6, 0.6)
        width = (width + by[2].coerceIn(-0.4, 0.4)).coerceIn(0.2, 5.0)
    }

    private fun Desk.fitAlone() {
        val block = block(null, null)
        val inverse = inverse3(block.local) ?: return
        move(DoubleArray(3) { i -> -(0..2).sumOf { inverse[i][it] * block.pull[it] } })
    }

    private var fromA = Double.MAX_VALUE
    private var toA = -Double.MAX_VALUE
    private var fromB = Double.MAX_VALUE
    private var toB = -Double.MAX_VALUE

    /** 지금까지 옮겨 다닌 폭(m). */
    private fun reach() = if (fromA > toA) 0.0 else hypot(toA - fromA, toB - fromB)

    /** 모든 책상과 높이, 앞뒤 길이, 방향을 한 번 함께 고친다. */
    private fun improve() {
        if (desks.isEmpty()) return
        val shared = Array(GLOBALS) { DoubleArray(GLOBALS) }
        val sharedPull = DoubleArray(GLOBALS)
        val blocks = desks.map { d ->
            // 아직 믿지 않는 책상은 모두의 값을 바꾸지 못한다.
            if (d.chosen && d.evidence >= SURE) d.block(shared, sharedPull) else d.block(null, null)
        }
        val inverses = blocks.map { inverse3(it.local) }
        for ((k, block) in blocks.withIndex()) {
            val inverse = inverses[k] ?: continue
            for (i in 0 until GLOBALS) {
                val through = DoubleArray(3) { r -> (0..2).sumOf { block.cross[it][i] * inverse[it][r] } }
                sharedPull[i] -= (0..2).sumOf { through[it] * block.pull[it] }
                for (j in 0 until GLOBALS) shared[i][j] -= (0..2).sumOf { through[it] * block.cross[it][j] }
            }
        }
        // 한자리에서 본 장면은 아무리 많아도 거리의 크기를 알려 주지 않는다. 상자의 버릇만 쌓여 엉뚱한 높이를 확신하게 된다.
        val moved = min(1.0, sq(reach() / FAR_ENOUGH))
        for (i in 0 until GLOBALS) {
            sharedPull[i] *= moved
            for (j in 0 until GLOBALS) shared[i][j] *= moved
        }
        fun expect(i: Int, value: Double, wanted: Double, spread: Double) {
            shared[i][i] += 1 / sq(spread)
            sharedPull[i] += (value - wanted) / sq(spread)
        }
        expect(0, frame.height, expectedHeight, heightSpread)
        expect(1, frame.depth, START_DEPTH, 0.12)
        expect(2, frame.turn, expectedTurn, 0.006)

        val free = inverse3(shared)
        if (free != null) heightError = sqrt(abs(free[0][0]))
        val global = free?.let { inverse -> DoubleArray(3) { i -> -(0..2).sumOf { inverse[i][it] * sharedPull[it] } } } ?: DoubleArray(3)
        global[0] = global[0].coerceIn(-0.05, 0.05)
        global[1] = global[1].coerceIn(-0.05, 0.05)
        global[2] = global[2].coerceIn(-0.01, 0.01)
        for ((k, d) in desks.withIndex()) {
            val inverse = inverses[k] ?: continue
            val block = blocks[k]
            val pull = DoubleArray(3) { i -> block.pull[i] + (0 until GLOBALS).sumOf { block.cross[i][it] * global[it] } }
            d.move(DoubleArray(3) { i -> -(0..2).sumOf { inverse[i][it] * pull[it] } })
            d.su = sqrt(inverse[0][0])
            d.sv = sqrt(inverse[1][1])
        }
        frame = RoomFrame(frame.turn + global[2], frame.height + global[0], (frame.depth + global[1]).coerceIn(0.2, 0.8))
        if (global[2] != 0.0) for (d in desks) for (s in d.seen) s.turn(frame.turn)
    }
}

private fun sq(x: Double) = x * x

/**
 * 멀리 있는 줄에서는 나란히 붙은 책상이 하나로 묶여 잡힌다. [known]은 다른 책상들의 (가운데, 폭)이다. 같은 자리의 다른 줄에
 * 좁은 책상이 나란히 있으면 그 책상들의 (가운데, 폭)을 돌려주고, 원래 넓은 책상이면 null을 돌려준다.
 */
internal fun partsOf(u: Double, width: Double, known: List<Pair<Double, Double>>): List<Pair<Double, Double>>? {
    val left = u - width / 2
    val right = u + width / 2
    val narrow = known.filter { (at, wide) -> wide < 0.72 * width && at > left && at < right }.sortedBy { it.first }
    if (narrow.size < 3) return null
    val each = narrow.map { it.second }.sorted().let { it[it.size / 2] }
    // 앞뒤로 늘어선 같은 칸의 책상끼리 모은다.
    val lines = ArrayList<MutableList<Pair<Double, Double>>>()
    for (one in narrow) if (lines.isEmpty() || one.first - lines.last().last().first > 0.45 * each) lines += mutableListOf(one) else lines.last() += one
    val parts = lines.filter { it.size >= 2 }.map { line -> line[line.size / 2].first to line.map { it.second }.sorted()[line.size / 2] }
    if (parts.size < 2) return null
    val fits = abs(parts.first().run { first - second / 2 } - left) < 0.4 * each && abs(parts.last().run { first + second / 2 } - right) < 0.4 * each
    return parts.takeIf { fits }
}

/** 한 장면 사이에 저절로 밀리는 정도(m)와, 움직인 거리에 비례해 밀리는 비율. */
private const val DRIFT_STEP = 0.004
private const val DRIFT_SHARE = 0.05

/** 연립방정식 m x = y를 푼다. 풀 수 없으면 null이다. */
private fun solve(m: Array<DoubleArray>, y: DoubleArray): DoubleArray? {
    val n = y.size
    val a = Array(n) { m[it] + y[it] }
    for (i in 0 until n) {
        val best = (i until n).maxBy { abs(a[it][i]) }
        if (abs(a[best][i]) < 1e-12) return null
        val row = a[best]
        a[best] = a[i]
        a[i] = row
        for (r in 0 until n) if (r != i) {
            val f = a[r][i] / a[i][i]
            for (c in i..n) a[r][c] -= f * a[i][c]
        }
    }
    return DoubleArray(n) { a[it][n] / a[it][it] }
}

private fun inverse3(m: Array<DoubleArray>): Array<DoubleArray>? {
    fun minor(i: Int, j: Int): Double {
        val r = (0..2).filter { it != i }
        val c = (0..2).filter { it != j }
        return m[r[0]][c[0]] * m[r[1]][c[1]] - m[r[0]][c[1]] * m[r[1]][c[0]]
    }
    val det = m[0][0] * minor(0, 0) - m[0][1] * minor(0, 1) + m[0][2] * minor(0, 2)
    if (abs(det) < 1e-12) return null
    return Array(3) { i -> DoubleArray(3) { j -> (if ((i + j) % 2 == 0) 1 else -1) * minor(j, i) / det } }
}

/** 나란히 붙은 책상 둘을 따로 찾은 장면에는 둘을 묶은 상자도 함께 나오곤 한다. 따로 찾았으면 묶은 것은 버린다. */
internal fun withoutPairs(boxes: List<SeenBox>): List<SeenBox> = boxes.filter { all ->
    val wide = all.right - all.left
    val inside = boxes.filter { b ->
        val part = (b.right - b.left) / wide
        b !== all && part in 0.3..0.7 && b.left > all.left - 0.1 * wide && b.right < all.right + 0.1 * wide && abs(b.top - all.top) < 0.12 * wide + 0.004
    }.sortedBy { it.left }
    inside.none { left -> left.left < all.left + 0.12 * wide && inside.any { right -> right.right > all.right - 0.12 * wide && abs(right.left - left.right) < 0.12 * wide } }
}

internal fun degrees(radians: Double) = radians * 180 / PI
