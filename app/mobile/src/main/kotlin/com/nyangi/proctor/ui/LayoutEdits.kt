package com.nyangi.proctor.ui

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.core.seats

const val MAX_SEATS = 3

/** 구조도의 그 칸. 인식 결과에 아예 없는 칸도 못 찾은 칸으로 본다. */
fun ClassroomLayout.deskAt(row: Int, col: Int) =
    desks.firstOrNull { it.row == row && it.col == col } ?: Desk(row, col, usualSeats(), found = false)

private fun ClassroomLayout.usualSeats() =
    desks.filter { it.found }.groupingBy(Desk::seats).eachCount().maxByOrNull { it.value }?.key ?: 1

private fun ClassroomLayout.with(desk: Desk) = copy(desks = desks.filterNot { it.row == desk.row && it.col == desk.col } + desk)

/** 책상이면 빼고, 빈 칸이면 책상을 놓는다. */
fun ClassroomLayout.toggleDesk(row: Int, col: Int) = deskAt(row, col).let { with(it.copy(found = !it.found)) }

/** 좌석 수를 1, 2, 3석으로 돌아가며 바꾼다. 빈 칸이면 책상부터 놓는다. */
fun ClassroomLayout.nextSeats(row: Int, col: Int) = deskAt(row, col).let {
    with(if (it.found) it.copy(seats = it.seats % MAX_SEATS + 1) else it.copy(found = true))
}

fun ClassroomLayout.allSeats(seats: Int) = copy(desks = desks.map { it.copy(seats = seats) })

/** 모든 책상의 좌석 수가 같으면 그 수. */
fun ClassroomLayout.sameSeats() = desks.filter { it.found }.map(Desk::seats).distinct().singleOrNull()

fun ClassroomLayout.toggleAisle(col: Int) = copy(aisles = if (col in aisles) aisles - col else aisles + col)

/** 위치를 재는 두 책상의 이름. 그 칸에 책상이 없으면 줄 이름만 쓴다. */
fun ClassroomLayout.firstName() = seats().firstOrNull { it.desk.row == 0 && it.desk.col == 0 }?.id ?: "A줄 첫 칸"

fun ClassroomLayout.lastName() =
    seats().lastOrNull { it.desk.row == rows - 1 && it.desk.col == cols - 1 }?.id ?: "${'A' + rows - 1}줄 끝 칸"
