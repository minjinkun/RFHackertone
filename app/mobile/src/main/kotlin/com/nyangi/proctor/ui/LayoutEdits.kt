package com.nyangi.proctor.ui

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.core.seats

/** 가로로 긴 책상 하나에 앉는 사람 수의 상한. */
const val MAX_SEATS = 4

/** 구조도의 그 칸. 인식 결과에 아예 없는 칸도 못 찾은 칸으로 본다. */
fun ClassroomLayout.deskAt(row: Int, col: Int) =
    desks.firstOrNull { it.row == row && it.col == col } ?: Desk(row, col, usualSeats(), found = false)

private fun ClassroomLayout.usualSeats() =
    desks.filter { it.found }.groupingBy(Desk::seats).eachCount().maxByOrNull { it.value }?.key ?: 1

/** 뺐다가 다시 놓으면 처음과 똑같아지도록 순서를 지킨다. 그래야 바뀐 것이 없을 때 저장하라고 하지 않는다. */
private fun ClassroomLayout.with(desk: Desk): ClassroomLayout {
    fun same(it: Desk) = it.row == desk.row && it.col == desk.col
    return copy(desks = if (desks.any(::same)) desks.map { if (same(it)) desk else it } else desks + desk)
}

/** 책상이면 빼고, 빈 칸이면 책상을 놓는다. */
fun ClassroomLayout.toggleDesk(row: Int, col: Int) = deskAt(row, col).let { with(it.copy(found = !it.found, guessed = false)) }

/** 좌석 수를 1석부터 [MAX_SEATS]석까지 돌아가며 바꾼다. 빈 칸이면 책상부터 놓는다. */
fun ClassroomLayout.nextSeats(row: Int, col: Int) = deskAt(row, col).let {
    with(if (it.found) it.copy(seats = it.seats % MAX_SEATS + 1, guessed = false) else it.copy(found = true))
}

fun ClassroomLayout.allSeats(seats: Int) = copy(desks = desks.map { it.copy(seats = seats) })

/** 모든 책상의 좌석 수가 같으면 그 수. */
fun ClassroomLayout.sameSeats() = desks.filter { it.found }.map(Desk::seats).distinct().singleOrNull()

fun ClassroomLayout.toggleAisle(col: Int) = copy(aisles = if (col in aisles) aisles - col else aisles + col)

/** 위치를 재는 두 책상의 이름. 그 칸에 책상이 없으면 줄 이름만 쓴다. */
fun ClassroomLayout.firstName() = seats().firstOrNull { it.desk.row == 0 && it.desk.col == 0 }?.id ?: "A줄 첫 칸"

fun ClassroomLayout.lastName() =
    seats().lastOrNull { it.desk.row == rows - 1 && it.desk.col == cols - 1 }?.id ?: "${'A' + rows - 1}줄 끝 칸"

/** 한꺼번에 고치는 줄 하나 또는 칸 하나. */
data class Strip(val isRow: Boolean, val index: Int) {
    val name get() = if (isRow) "${'A' + index}줄" else "${index + 1}칸"
}

fun ClassroomLayout.desksOf(strip: Strip) =
    if (strip.isRow) List(cols) { deskAt(strip.index, it) } else List(rows) { deskAt(it, strip.index) }

/** 줄이나 칸 전체에 책상을 놓거나([found]) 모두 뺀다. */
fun ClassroomLayout.fill(strip: Strip, found: Boolean) = desksOf(strip).fold(this) { room, desk -> room.with(desk.copy(found = found, guessed = false)) }

/** 책상이 없는 칸의 수. */
fun ClassroomLayout.gaps() = rows * cols - desks.count { it.found }

/** 빈 칸에 모두 책상을 놓는다. */
fun ClassroomLayout.fillGaps() = List(rows * cols) { deskAt(it / cols, it % cols) }.filterNot { it.found }.fold(this) { room, desk -> room.with(desk.copy(found = true)) }

/** 있다고 보고 채운 책상의 수. */
fun ClassroomLayout.guesses() = desks.count { it.found && it.guessed }

/** [strip]의 바로 앞(교탁 쪽)이나 왼쪽, [after]면 뒤나 오른쪽에 책상으로 채운 줄이나 칸을 끼운다. */
fun ClassroomLayout.insert(strip: Strip, after: Boolean): ClassroomLayout {
    val at = strip.index + if (after) 1 else 0
    val seats = usualSeats()
    return if (strip.isRow) {
        copy(
            rows = rows + 1,
            desks = desks.map { if (it.row >= at) it.copy(row = it.row + 1) else it } + List(cols) { Desk(at, it, seats) },
            scale = scale?.run { copy(firstY = grown(firstY, lastY, rows, at == 0), lastY = grown(lastY, firstY, rows, at == rows)) },
        )
    } else {
        copy(
            cols = cols + 1,
            desks = desks.map { if (it.col >= at) it.copy(col = it.col + 1) else it } + List(rows) { Desk(it, at, seats) },
            aisles = aisles.mapTo(HashSet()) { if (it >= strip.index) it + 1 else it },
            scale = scale?.run { copy(firstX = grown(firstX, lastX, cols, at == 0), lastX = grown(lastX, firstX, cols, at == cols)) },
        )
    }
}

/** 줄이나 칸을 없애고 나머지를 당긴다. 하나뿐이면 그대로 둔다. */
fun ClassroomLayout.remove(strip: Strip): ClassroomLayout {
    val at = strip.index
    return if (strip.isRow) {
        if (rows < 2) return this
        copy(
            rows = rows - 1,
            desks = desks.filter { it.row != at }.map { if (it.row > at) it.copy(row = it.row - 1) else it },
            scale = scale?.run { copy(firstY = shrunk(firstY, lastY, rows, at == 0), lastY = shrunk(lastY, firstY, rows, at == rows - 1)) },
        )
    } else {
        if (cols < 2) return this
        copy(
            cols = cols - 1,
            desks = desks.filter { it.col != at }.map { if (it.col > at) it.copy(col = it.col - 1) else it },
            aisles = aisles.map { if (it >= at) it - 1 else it }.filterTo(HashSet()) { it in 0 until cols - 2 },
            scale = scale?.run { copy(firstX = shrunk(firstX, lastX, cols, at == 0), lastX = shrunk(lastX, firstX, cols, at == cols - 1)) },
        )
    }
}

// 위치를 잰 것은 양 끝 책상이다. 가운데가 바뀌면 양 끝은 그대로 있고, 끝이 바뀌면 새 끝의 위치를 책상 사이 거리로 짐작한다.
private fun grown(end: Float, other: Float, count: Int, changed: Boolean) = if (changed && count > 1) end + (end - other) / (count - 1) else end

private fun shrunk(end: Float, other: Float, count: Int, changed: Boolean) = if (changed && count > 1) end - (end - other) / (count - 1) else end

fun ClassroomLayout.summary() = "${rows}줄 ${cols}칸, ${seats().size}석"

/** [old]에서 무엇이 바뀌었는지. 같으면 비어 있다. */
fun ClassroomLayout.changesFrom(old: ClassroomLayout): List<String> {
    if (this == old) return emptyList()
    val seats = seats()
    val before = old.seats()
    return buildList {
        if (rows != old.rows) add("${old.rows}줄에서 ${rows}줄")
        if (cols != old.cols) add("${old.cols}칸에서 ${cols}칸")
        if (seats.size != before.size) add("${before.size}석에서 ${seats.size}석")
        if (isEmpty() && seats != before) add("책상 자리")
        if (aisles != old.aisles) add("통로")
        // 줄이나 칸을 바꾸면 잰 위치도 저절로 맞춰지므로, 새로 재거나 지웠을 때만 말한다.
        if (scale != old.scale && (isEmpty() || scale == null || old.scale == null)) add("책상 위치")
        if (isEmpty()) add("빈 칸")
    }
}
