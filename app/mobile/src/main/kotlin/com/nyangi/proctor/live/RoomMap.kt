package com.nyangi.proctor.live

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 반대쪽이 이만큼 더 잘 맞아야 줄 방향을 바꾼다. 칸이 자꾸 뒤집히지 않게 한다. */
private const val CLEARLY = 0.06

/** 지금까지 알아낸 방. 처음 선 자리가 앞쪽이다. 책상의 u와 v는 [turn]만큼 돌린 좌표다. */
class RoomPlan(val desks: List<MappedDesk>, val grid: RoomGrid?, val turn: Double, val height: Double, val depth: Double) {
    /** 방 좌표를 휴대폰이 재는 바닥 좌표 (a, b)로 되돌린다. */
    fun floor(u: Double, v: Double) = doubleArrayOf(u * cos(turn) + v * sin(turn), -u * sin(turn) + v * cos(turn))
}

/**
 * 장면을 모아 방의 구조도를 만든다.
 *
 * 선만 보고는 방의 두 방향 가운데 어느 쪽이 줄인지 알 수 없다. 두 가지로 함께 풀면서 상자와 더 잘 맞는 쪽을 쓴다.
 */
class RoomMap {
    val axis = RoomAxis()
    private val both = listOf(DeskMap(axis), DeskMap(axis, across = true))
    private var start: Look? = null

    /** 지금 믿는 쪽. */
    var desks = both[0]
        private set

    fun see(look: Look, gray: ByteArray, width: Int, height: Int) = axis.see(look, gray, width, height)

    fun floorAt(height: Double) = both.forEach { it.floorAt(height) }

    fun add(look: Look, boxes: List<SeenBox>) {
        if (start == null) start = look
        for (map in both) map.add(look, boxes)
        val other = both.first { it !== desks }
        if (other.misfit < desks.misfit - CLEARLY) desks = other
    }

    fun plan(): RoomPlan {
        val (turn, height, depth) = desks.frame
        val all = desks.mapped()
        val sure = all.filter { it.sure }
        val from = start?.turned(turn)
        // 책상이 모두 처음 선 자리의 뒤쪽에 있으면 반 바퀴 돌려 본다. 그러면 가까운 쪽 변이 먼 쪽 변이 된다.
        return if (from != null && sure.isNotEmpty() && sure.map { it.v }.average() - depth / 2 < from.b) {
            val turned = all.map { it.copy(u = -it.u, v = depth - it.v) }
            RoomPlan(turned, gridOf(turned), turn + PI, height, depth)
        } else {
            RoomPlan(all, gridOf(all), turn, height, depth)
        }
    }
}
