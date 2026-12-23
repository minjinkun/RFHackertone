package com.nyangi.proctor.live

import java.util.BitSet
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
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
)

/** 책상 상판이 놓인 바닥. 방 좌표를 휴대폰이 재는 좌표로 되돌릴 때 쓴다. */
data class RoomFrame(val turn: Double, val height: Double, val depth: Double)

/** 카메라를 처음 든 높이에서 책상 상판까지. 가슴 높이로 든 값이고, 여러 각도에서 본 뒤에는 스스로 고친다. */
private const val START_HEIGHT = -0.75
private const val START_DEPTH = 0.40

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
    }

    private val desks = ArrayList<Desk>()
    private var nextId = 1
    private var count = 0
    private var startYaw = Double.NaN
    private var usualWidth = 1.3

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

    /** 마지막 장면의 상자가 어느 책상인지. 상자와 같은 순서이고 새 책상이거나 버린 상자면 null이다. */
    var matched: List<Int?> = emptyList()
        private set

    /** ARCore가 찾은 바닥의 높이. 강의실 책상의 상판은 바닥에서 73cm쯤 위에 있다. */
    fun floorAt(height: Double) {
        expectedHeight = height + 0.73
        heightSpread = 0.05
    }

    fun mapped(): List<MappedDesk> = desks.filter { it.chosen }.map {
        MappedDesk(it.id, it.u, it.v, it.width, it.evidence >= SURE && it.seen.size >= 3, it.su, it.sv)
    }

    /** 장면 하나에서 찾은 상자를 더한다. */
    fun add(world: Look, boxes: List<SeenBox>) {
        if (startYaw.isNaN()) startYaw = world.yaw
        val angle = axis.angle ?: return
        turnTo(quarterNear(angle, startYaw) + if (across) PI / 2 else 0.0)
        val look = world.turned(frame.turn)
        count++

        val shown = desks.map { look.show(it.u, it.v, it.width, frame.depth, frame.height) }
        val pairs = desks.indices.flatMap { d ->
            val at = shown[d] ?: return@flatMap emptyList()
            boxes.indices.mapNotNull { b -> unlike(look, desks[d], at, boxes[b])?.let { Triple(it, d, b) } }
        }.sortedBy { it.first }
        val boxOf = arrayOfNulls<Int>(desks.size)
        val deskOf = arrayOfNulls<Int>(boxes.size)
        for ((_, d, b) in pairs) if (boxOf[d] == null && deskOf[b] == null) {
            boxOf[d] = b
            deskOf[b] = d
        }
        matched = deskOf.map { it?.let { d -> desks[d].id } }
        measureMismatch(shown, boxes, boxOf)
        measureMisfit(shown, boxes, deskOf)

        for (d in desks.indices) {
            val desk = desks[d]
            val b = boxOf[d]
            if (b != null) {
                desk.remember(Seen(world, boxes[b]).also { it.turn(frame.turn) })
                desk.shownIn.set(count)
                desk.evidence = min(MOST, desk.evidence + min(1.0, 2 * boxes[b].score))
            } else if (shown[d]?.let { look.shouldSee(it) } == true) {
                desk.evidence -= MISS
            }
        }
        for (b in boxes.indices) if (deskOf[b] == null) startDesk(world, look, boxes[b])

        repeat(3) { improve() }
        settleRivals()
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
        val slack = 0.35 * min(at.right - at.left, box.right - box.left) + 0.006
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

    private fun measureMismatch(shown: List<ShownBox?>, boxes: List<SeenBox>, boxOf: Array<Int?>) {
        val off = desks.indices.mapNotNull { d ->
            val at = shown[d] ?: return@mapNotNull null
            val box = boxes[boxOf[d] ?: return@mapNotNull null]
            if (box.cutLeft || box.cutRight || !desks[d].chosen || desks[d].evidence < SURE) return@mapNotNull null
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
        if (box.cutLeft || box.cutRight) return
        val at = look.onFloor((box.left + box.right) / 2, box.top, frame.height) ?: return
        if (at[2] > FARTHEST) return
        val desk = Desk(nextId, at[0], at[1], (box.right - box.left) * at[2])
        val seen = Seen(world, box).also { it.turn(frame.turn) }
        desk.seen += seen
        repeat(6) { desk.fitAlone() }
        if (desk.width !in NARROWEST..WIDEST || hypot(desk.u - look.a, desk.v - look.b) > FARTHEST) return
        // 이미 믿는 책상과 겹치면 같은 것을 다르게 잡은 상자다. 확실한 쪽이 이기게 따로 두되 늦게 믿는다.
        desk.evidence = min(1.0, 2 * box.score) - if (desks.any { it.chosen && it.evidence >= SURE && it.overlaps(desk) }) 1.0 else 0.0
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

    /** 모든 책상과 높이, 앞뒤 길이, 방향을 한 번 함께 고친다. */
    private fun improve() {
        if (desks.isEmpty()) return
        val shared = Array(GLOBALS) { DoubleArray(GLOBALS) }
        val sharedPull = DoubleArray(GLOBALS)
        fun expect(i: Int, value: Double, wanted: Double, spread: Double) {
            shared[i][i] += 1 / sq(spread)
            sharedPull[i] += (value - wanted) / sq(spread)
        }
        expect(0, frame.height, expectedHeight, heightSpread)
        expect(1, frame.depth, START_DEPTH, 0.08)
        expect(2, frame.turn, expectedTurn, 0.006)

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
        val global = inverse3(shared)?.let { inverse -> DoubleArray(3) { i -> -(0..2).sumOf { inverse[i][it] * sharedPull[it] } } } ?: DoubleArray(3)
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

internal fun degrees(radians: Double) = radians * 180 / PI
