package com.nyangi.proctor.live

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 반대쪽이 이만큼 더 잘 맞아야 줄 방향을 바꾼다. 칸이 자꾸 뒤집히지 않게 한다.
 * 막 시작했을 때는 둘 다 아는 것이 없으므로 조금만 나아도 바꾸고, 장면이 쌓일수록 신중해진다.
 */
private const val CLEARLY = 0.06
private const val AT_FIRST = 0.005
private const val EACH_LOOK = 0.002

/** 지금까지 알아낸 방. 처음 선 자리가 앞쪽이다. 책상의 u와 v는 [turn]만큼 돌린 좌표다. */
class RoomPlan(val desks: List<MappedDesk>, val grid: RoomGrid?, val turn: Double, val height: Double, val depth: Double, private val drift: Drift = Drift()) {
    /** 휴대폰이 지금 재는 좌표로 본 상판의 높이와 방의 방향. */
    val rawHeight get() = height - drift.h
    val rawTurn get() = turn + drift.turn

    /** 방 좌표를 휴대폰이 지금 재는 바닥 좌표 (a, b)로 되돌린다. */
    fun floor(u: Double, v: Double) = drift.undo(u * cos(turn) + v * sin(turn), -u * sin(turn) + v * cos(turn))

    /** 휴대폰이 잰 카메라를 책상을 적어 둔 좌표로 옮긴다. */
    fun fix(look: Look) = drift.fix(look)

    /** 구조도에는 아직 들지 못했지만 책상으로 보이는 것. 칸은 바로 깔고 이름은 자리가 정해진 다음에 쓴다. */
    val loose: List<MappedDesk> by lazy {
        val placed = grid?.cells.orEmpty().mapNotNullTo(HashSet()) { it.desk?.id }
        val usual = desks.filter { it.sure }.ifEmpty { desks }.map { it.width }.middle() ?: 0.0
        desks.filter { d ->
            val inLine = grid?.cols.orEmpty().any { abs(it - d.u) < IN_LINE }
            d.id !in placed && d.width in 0.6 * usual..1.6 * usual && (d.score >= FAIR || inLine && !d.sure) && d.trust >= SEEN_ONCE
        }
    }
}

/** 이름 없이 칸만 까는 책상은 모델이 이만큼은 자신 있어 하거나, 이미 찾은 칸의 줄에 있어야 한다. */
private const val FAIR = 0.5
private const val IN_LINE = 0.35
private const val SEEN_ONCE = 0.07

/**
 * 장면을 모아 방의 구조도를 만든다.
 *
 * 선만 보고는 방의 두 방향 가운데 어느 쪽이 줄인지 알 수 없다. 두 가지로 함께 풀면서 상자와 더 잘 맞는 쪽을 쓴다.
 */
class RoomMap {
    val axis = RoomAxis()
    private val both = listOf(DeskMap(axis), DeskMap(axis, across = true))
    private var start: Look? = null
    private var looks = 0
    private var settled = false

    /** 지금 믿는 쪽. */
    var desks = both[0]
        private set

    fun see(look: Look, gray: ByteArray, width: Int, height: Int) = axis.see(look, gray, width, height)

    fun floorAt(height: Double) = both.forEach { it.floorAt(height) }

    fun add(look: Look, boxes: List<SeenBox>) {
        if (start == null) start = look
        val other = both.first { it !== desks }
        desks.add(look, boxes)
        // 한쪽이 확실히 틀렸으면 더 풀지 않는다. 책상이 많은 방에서는 계산이 두 배로 걸린다.
        if (settled) return
        other.add(look, boxes)
        if (other.misfit < desks.misfit - min(CLEARLY, AT_FIRST + EACH_LOOK * looks)) desks = other
        settled = ++looks > 60 && other !== desks && other.misfit > desks.misfit + 2 * CLEARLY
    }

    fun plan(): RoomPlan {
        val (turn, height, depth) = desks.frame
        val all = desks.mapped()
        val sure = all.filter { it.sure }
        val from = start?.turned(turn)
        // 책상이 모두 처음 선 자리의 뒤쪽에 있으면 반 바퀴 돌려 본다. 그러면 가까운 쪽 변이 먼 쪽 변이 된다.
        return if (from != null && sure.isNotEmpty() && sure.map { it.v }.average() - depth / 2 < from.b) {
            val turned = all.map { it.copy(u = -it.u, v = depth - it.v, nudgeU = -it.nudgeU, nudgeV = -it.nudgeV) }
            RoomPlan(turned, gridOf(turned), turn + PI, height, depth, desks.drift)
        } else {
            RoomPlan(all, gridOf(all), turn, height, depth, desks.drift)
        }
    }
}
