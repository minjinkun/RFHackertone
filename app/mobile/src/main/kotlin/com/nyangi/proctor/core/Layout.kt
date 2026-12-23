package com.nyangi.proctor.core

import kotlinx.serialization.Serializable

/** 책상 하나. row 0은 교탁에서 가장 가까운 줄(A), col 0은 교탁을 아래에 둔 구조도에서 맨 왼쪽 칸이다. */
@Serializable
data class Desk(
    val row: Int,
    val col: Int,
    val seats: Int = 1,
    /** false면 책상이 없는 칸이다. 좌석으로 세지 않는다. */
    val found: Boolean = true,
    /** 직접 보지 못했지만 있다고 보고 채운 책상. 좌석으로 세고 흐린 점선으로 그린다. */
    val guessed: Boolean = false,
)

@Serializable
data class ClassroomLayout(
    val rows: Int,
    val cols: Int,
    val desks: List<Desk>,
    /** 바로 오른쪽이 통로인 칸 번호(0부터). */
    val aisles: Set<Int> = emptySet(),
    /** 미터 좌표와 맞추는 값. 없으면 미터로 온 위치를 구조도에 그릴 수 없다. */
    val scale: RoomScale? = null,
)

/**
 * 교실 좌표(m)로 잰 A줄 첫 칸 책상과 맨 뒷줄 마지막 칸 책상의 가운데 위치.
 * 좌우가 구조도와 반대인 좌표계면 firstX가 lastX보다 크다.
 */
@Serializable
data class RoomScale(val firstX: Float, val firstY: Float, val lastX: Float, val lastY: Float)

data class Seat(val id: String, val desk: Desk, val indexInDesk: Int)

fun gridLayout(rows: Int, cols: Int, seats: Int = 1) =
    ClassroomLayout(rows, cols, List(rows * cols) { Desk(it / cols, it % cols, seats) })

/** 좌석 이름은 줄 글자와 왼쪽부터 센 번호다. 같은 칸이면 줄이 달라도 번호가 같다. */
fun ClassroomLayout.seats(): List<Seat> {
    val real = desks.filter { it.found }.sortedWith(compareBy(Desk::row, Desk::col))
    val width = List(cols) { c -> real.filter { it.col == c }.maxOfOrNull(Desk::seats) ?: 1 }
    val start = width.runningFold(0, Int::plus)
    return real.flatMap { d -> List(d.seats) { i -> Seat("${'A' + d.row}${start[d.col] + i + 1}", d, i) } }
}

/** 짐작해서 채운 책상도 확인한 것으로 본다. 감독관이 구조도를 보고 저장하면 부른다. */
fun ClassroomLayout.confirmed() = copy(desks = desks.map { it.copy(guessed = false) })

/** 줄·칸 수를 바꾼다. 남는 칸의 책상과 통로, 책상 사이 거리는 그대로 둔다. */
fun ClassroomLayout.resized(rows: Int, cols: Int): ClassroomLayout {
    val usual = desks.groupingBy(Desk::seats).eachCount().maxByOrNull { it.value }?.key ?: 1
    val added = List(rows * cols) { Desk(it / cols, it % cols, usual) }.filter { it.row >= this.rows || it.col >= this.cols }
    return ClassroomLayout(
        rows = rows,
        cols = cols,
        desks = desks.filter { it.row < rows && it.col < cols } + added,
        aisles = aisles.filterTo(HashSet()) { it < cols - 1 },
        scale = scale?.run {
            copy(lastX = moved(firstX, lastX, this@resized.cols, cols), lastY = moved(firstY, lastY, this@resized.rows, rows))
        },
    )
}

private fun moved(first: Float, last: Float, before: Int, after: Int) = if (before < 2) last else first + (last - first) / (before - 1) * (after - 1)
