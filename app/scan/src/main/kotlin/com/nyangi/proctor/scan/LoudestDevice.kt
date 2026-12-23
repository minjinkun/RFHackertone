package com.nyangi.proctor.scan

/** 보드가 가장 센 기기를 고를 때와 같은 값 */
private const val RECENT_MS = 2_000L
private const val REARM_DB = 4

/** 이름은 처음 들릴 때 거의 함께 온다. 이만큼 들어도 이름이 없으면 이름을 내지 않는 신호로 보고 바로 감시한다. */
private const val NAME_WAIT_MS = 2_000L

/**
 * 이름으로 거르고 남은 기기 가운데 가장 센 것으로 경보를 낸다. 보드는 등록한 주소만 빼므로, 등록할 때 안 들리던 학교 공유기에는 경보를 낸다.
 */
internal class LoudestDevice(private val ignored: (name: String) -> Boolean) {
    private val recent = HashMap<String, List<BoardSighting>>()
    private val firstAt = HashMap<String, Long>()
    private var alarm = false

    fun add(heard: List<BoardSighting>) {
        for (one in heard) {
            recent[one.id] = recent[one.id].orEmpty() + one
            firstAt.getOrPut(one.id) { one.atMs }
        }
    }

    fun state(now: Long, alertDbm: Int, names: Map<String, String>): BoardState {
        val kept = recent.mapValues { (_, all) -> all.filter { now - it.atMs <= RECENT_MS } }.filterValues { it.isNotEmpty() }
        recent.clear()
        recent += kept
        val left = kept.filterKeys { id -> names[id]?.let { !ignored(it) } ?: (now - firstAt.getValue(id) > NAME_WAIT_MS) }
        // 한 번 튄 값으로 울리지 않게 두 번은 들어야 한다.
        val loudest = left.filterValues { it.size >= 2 }.mapValues { (_, all) -> all.map { it.rssiDbm }.sorted()[all.size / 2] }.maxByOrNull { it.value }
        alarm = loudest != null && loudest.value >= alertDbm - if (alarm) REARM_DB else 0
        if (loudest == null) return BoardState.Searching(BoardBand.HOTSPOT, leftOut = kept.size)
        val last = left.getValue(loudest.key).last()
        return BoardState.Hearing(
            loudest.value, (now - last.atMs).coerceAtLeast(0), last.channel ?: 0, alertDbm, alarm,
            band = last.band, id = loudest.key, name = names[loudest.key], devices = left.size,
        )
    }
}
