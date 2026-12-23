package com.nyangi.proctor

import com.nyangi.proctor.core.Listening
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.data.Heard
import com.nyangi.proctor.data.SignalMeter
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.ZoneMeasurement
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** 보드 대신 정해 둔 답을 주는 장치. */
class FakeMeter(var answer: suspend (String) -> ZoneMeasurement = { error("답 없음") }) : SignalMeter {
    override val problem = MutableStateFlow<MeterProblem?>(null)
    override val listening = MutableStateFlow(Listening())
    override val heard = MutableSharedFlow<List<Heard>>(replay = 2000)
    val names = mutableMapOf<String, String>()

    /** 지금 꽂은 보드로 들은 기기. null이면 무엇이든 들은 것으로 친다. */
    var ever: Set<String>? = null
    /** 위치를 재는 중이라 듣는 것을 바꿀 수 없다. */
    var busy = false
    override fun askPermission() { problem.value = null }
    override suspend fun measure(zoneId: String) = answer(zoneId)
    override fun nameOf(id: String) = names[id]
    override fun follow(id: String?) { listening.value = Listening(listening.value.band, id, id?.let(names::get)) }
    override fun listenTo(band: BoardBand) { if (!busy) listening.value = Listening(band) }
    override fun listenToAllHotspots() { if (!busy) listening.value = Listening() }
    override fun hasHeard(ids: Set<String>) = ever?.any { it in ids } ?: true
}
