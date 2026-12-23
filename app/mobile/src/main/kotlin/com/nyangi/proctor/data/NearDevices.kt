package com.nyangi.proctor.data

import com.nyangi.proctor.core.Arrival
import com.nyangi.proctor.scan.BoardSighting

/** 이 시간(ms) 안에 들은 것을 지금 들리는 것으로 본다. 보드가 채널을 도느라 약한 기기는 몇 초에 한 번만 들린다. */
private const val WINDOW_MS = 10_000L

/** 교실에서는 백 대가 넘게 들린다. 고를 만한 것만 보여 준다. */
private const val MOST_SHOWN = 6

/** 지금 들리는 기기 하나. */
data class NearDevice(
    /** 보드가 해시한 주소. 화면에 보이지 않는다. */
    val id: String,
    val name: String?,
    /** 최근 10초의 가운데값(dBm). */
    val rssiDbm: Int,
    val channel: Int?,
    /** 시험 전 점검에 비추어 본 것. 점검하지 않았으면 null. */
    val arrival: Arrival?,
)

/** 보드가 알려 준 기기들을 잠깐 기억한다. 한 스레드에서만 쓴다. */
internal class NearDevices {
    private val recent = HashMap<String, ArrayDeque<BoardSighting>>()
    private val ever = HashSet<String>()

    fun add(all: List<BoardSighting>) {
        for (one in all) {
            recent.getOrPut(one.id, ::ArrayDeque) += one
            ever += one.id
        }
    }

    /** 이 보드로 하나라도 들은 적이 있는지. */
    fun hasHeard(ids: Set<String>) = ids.any(ever::contains)

    fun strongest(now: Long, nameOf: (String) -> String?, leaveOut: (String) -> Boolean = { false }, arrivalOf: (String, Int) -> Arrival?): List<NearDevice> {
        recent.values.removeAll { heard ->
            while (heard.isNotEmpty() && now - heard.first().atMs > WINDOW_MS) heard.removeFirst()
            heard.isEmpty()
        }
        return recent.filterKeys { !leaveOut(it) }.map { (id, heard) ->
            val dbm = heard.map { it.rssiDbm }.sorted()[heard.size / 2]
            NearDevice(id, nameOf(id), dbm, heard.last().channel, arrivalOf(id, dbm))
        }.sortedWith(compareBy<NearDevice> { it.arrival != Arrival.NEW }.thenByDescending { it.rssiDbm }).take(MOST_SHOWN)
    }

    /** 최근 10초에 들은 것. 보드가 등록하는 것과 같은 시간이다. */
    fun ids(now: Long): Set<String> = recent.filterValues { heard -> heard.any { now - it.atMs <= WINDOW_MS } }.keys.toSet()

    /** 대역이나 추적할 기기를 바꿨다. 보드는 그대로다. */
    fun forget() = recent.clear()

    /** 보드를 뽑았다. */
    fun clear() {
        recent.clear()
        ever.clear()
    }
}
