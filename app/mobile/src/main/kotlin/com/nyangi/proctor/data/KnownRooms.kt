package com.nyangi.proctor.data

import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.SavedRoom
import com.nyangi.proctor.core.gridLayout

/** 2026-12-23에 찍은 사진을 보고 만들었다. 감독관이 고쳐 저장하면 그쪽이 더 새것이라 바뀐다. */
private const val SEEN_AT = 1_798_005_600_000L

private const val SCHOOL = "세종대학교"
private const val AI_CENTER = "대양AI센터"

/**
 * 앱에 처음부터 들어 있는 강의실. 직접 가서 확인한 곳만 넣는다.
 * 좌석 수는 의자가 아니라 책상 크기로 셌다.
 */
val knownRooms = listOf(
    // 2석과 4석 책상이 섞여 있고 칸마다 통로가 있다. 앞줄은 가운데 두 책상뿐이다.
    room("B105", 4, 4, aisles = setOf(0, 1, 2)) { row, col ->
        if (row == 0) listOf(0, 4, 2, 0)[col] else listOf(2, 4, 4, 2)[col]
    },
    // 1석 책상이 가운데 통로 양쪽으로 세 칸씩 있다. 왼쪽 앞은 교탁, 왼쪽 뒤는 문이 있어 비어 있다.
    room("B107", 10, 6, aisles = setOf(2)) { row, col ->
        if (row == 0 && col < 2 || row == 9 && col == 0) 0 else 1
    },
)

/** [seats]가 0이면 책상이 없는 칸이다. */
private fun room(name: String, rows: Int, cols: Int, aisles: Set<Int>, seats: (Int, Int) -> Int): SavedRoom {
    val layout = gridLayout(rows, cols).run {
        copy(desks = desks.map { d -> seats(d.row, d.col).let { Desk(d.row, d.col, it.coerceAtLeast(1), found = it > 0) } }, aisles = aisles)
    }
    return SavedRoom(RoomName(SCHOOL, AI_CENTER, name), layout, SEEN_AT)
}
