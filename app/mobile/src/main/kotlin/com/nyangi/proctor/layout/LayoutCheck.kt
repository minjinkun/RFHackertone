package com.nyangi.proctor.layout

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk

/** 구조도를 경로 계산에 쓸 수 없는 이유. */
enum class LayoutProblem {
    /** 줄이나 칸 수가 1~20이 아니다. */
    BAD_SIZE,
    /** 확인된 책상이 하나도 없다. */
    NO_DESKS,
    /** 줄이나 칸을 벗어난 책상이 있다. */
    DESK_OUTSIDE,
    /** 같은 칸에 책상이 둘 이상 있다. */
    DUPLICATE_DESK,
    /** 좌석 수가 1~4가 아니다. */
    BAD_SEATS,
    /** 통로의 오른쪽에 칸이 없다. */
    BAD_AISLE,
}

private val COUNTS = 1..20
/** 화면에서 책상 하나에 4석까지 정할 수 있다(ui/LayoutEdits.kt의 MAX_SEATS). */
private val SEATS = 1..4

/** 확정하기 전에 구조도를 확인한다. 비어 있으면 그대로 써도 된다. */
fun ClassroomLayout.problems(): Set<LayoutProblem> = buildSet {
    if (rows !in COUNTS || cols !in COUNTS) add(LayoutProblem.BAD_SIZE)
    if (desks.none { it.found }) add(LayoutProblem.NO_DESKS)
    if (desks.any { it.outside(this@problems) }) add(LayoutProblem.DESK_OUTSIDE)
    if (desks.distinctBy { it.row to it.col }.size < desks.size) add(LayoutProblem.DUPLICATE_DESK)
    if (desks.any { it.seats !in SEATS }) add(LayoutProblem.BAD_SEATS)
    if (aisles.any { it !in 0 until cols - 1 }) add(LayoutProblem.BAD_AISLE)
}

/** 책상인지 확인하지 못한 칸 (줄, 칸). 목록에 아예 없는 칸도 넣는다. 통로로 보지 않는다. */
fun ClassroomLayout.unconfirmed(): List<Cell> {
    val known = desks.filter { it.found }.mapTo(HashSet()) { Cell(it.row, it.col) }
    return (0 until rows).flatMap { r -> (0 until cols).map { Cell(r, it) } }.filterNot(known::contains)
}

/**
 * 뜻이 분명한 잘못만 고친다. 같은 칸의 책상은 확인된 것 하나로 줄이고, 줄·칸을 벗어난 책상과 통로는 버리고,
 * 목록에 없는 칸은 확인하지 못한 칸으로 넣는다. 줄·칸 수가 틀렸거나 책상이 없으면 고칠 수 없으므로 [problems]에 남는다.
 */
fun ClassroomLayout.repaired(): ClassroomLayout {
    if (rows !in COUNTS || cols !in COUNTS) return this
    val kept = desks.filterNot { it.outside(this) }.sortedByDescending { it.found }.distinctBy { it.row to it.col }
        .map { it.copy(seats = it.seats.coerceIn(SEATS)) }
    val usual = kept.filter { it.found }.groupingBy(Desk::seats).eachCount().maxByOrNull { it.value }?.key ?: 1
    val byCell = kept.associateBy { it.row to it.col }
    return copy(
        desks = List(rows * cols) { byCell[it / cols to it % cols] ?: Desk(it / cols, it % cols, usual, found = false) },
        aisles = aisles.filterTo(HashSet()) { it in 0 until cols - 1 },
    )
}

private fun Desk.outside(room: ClassroomLayout) = row !in 0 until room.rows || col !in 0 until room.cols
