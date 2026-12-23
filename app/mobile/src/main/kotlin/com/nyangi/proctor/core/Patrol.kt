package com.nyangi.proctor.core

/** 앞뒤로 걷는 길 하나. [gap]은 바로 왼쪽 칸 번호다. -1은 왼쪽 끝, cols - 1은 오른쪽 끝이다. */
data class PatrolLeg(val gap: Int, /** true면 교탁에서 뒤쪽으로 걷는다. */ val toBack: Boolean)

/**
 * 감독관이 도는 길. 교탁에서 출발해 왼쪽 끝부터 통로마다 앞뒤를 번갈아 걷고 교탁으로 돌아온다.
 *
 * 양쪽 끝과 통로로 표시한 곳만 지나간다. 통로 표시가 없는 책상 사이는 붙어 있을 수 있어서 지나가지 않는다.
 * 걷는 길이 홀수 개면 뒤쪽에서 끝나므로 마지막 길을 되돌아 내려온다. 책상이 없으면 비어 있다.
 */
fun ClassroomLayout.patrol(): List<PatrolLeg> {
    if (desks.none { it.found }) return emptyList()
    val gaps = listOf(-1) + aisles.filter { it in 0 until cols - 1 }.sorted() + (cols - 1)
    val legs = gaps.mapIndexed { i, gap -> PatrolLeg(gap, toBack = i % 2 == 0) }
    return if (legs.last().toBack) legs + PatrolLeg(cols - 1, toBack = false) else legs
}

/** 순찰 경로를 말로. 통로는 양옆 좌석 번호로 부른다. */
fun ClassroomLayout.patrolWords(): String {
    val inside = patrol().map { it.gap }.filter { it in 0 until cols - 1 }
    if (inside.isEmpty()) return "바깥쪽만 돕니다. 교실 화면에서 통로를 표시하면 책상 사이로도 지나갑니다"
    val names = inside.map { gap ->
        val left = (0..gap).sumOf { c -> desks.filter { it.found && it.col == c }.maxOfOrNull(Desk::seats) ?: 1 }
        "$left·${left + 1}번 사이"
    }
    return "교탁에서 왼쪽 끝, ${names.joinToString()}, 오른쪽 끝 순서로 돌고 돌아옵니다"
}
