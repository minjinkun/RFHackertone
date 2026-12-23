package com.nyangi.proctor.scan

import kotlinx.coroutines.flow.Flow

/** 신호를 한 번 들은 기록. 시각은 모두 부팅 후 흐른 시간(ms)이다. */
internal data class Sighting(
    val kind: SignalKind,
    val address: String,
    val name: String?,
    val rssiDbm: Int,
    val at: Long,
    val manufacturerIds: Set<Int> = emptySet(),
    /** Wi-Fi만 채운다. */
    val frequencyMhz: Int? = null,
)

internal sealed interface ScanEvent {
    /** 스캔이 실제로 시작됐다. */
    data object Started : ScanEvent

    data class Seen(val sighting: Sighting) : ScanEvent

    /** Wi-Fi 검색 한 번이 끝났다. */
    data class SweepDone(val startedAt: Long, val endedAt: Long = startedAt) : ScanEvent

    /** Wi-Fi 검색이 거절됐거나 새 결과 없이 끝났다. */
    data class SweepFailed(val startedAt: Long, val endedAt: Long) : ScanEvent
}

internal interface SignalSource {
    val kind: SignalKind

    /** 받는 동안만 스캔한다. 스캔할 수 없으면 [ScanException]으로 끝난다. */
    fun events(): Flow<ScanEvent>
}

class ScanException(message: String, cause: Throwable? = null) : Exception(message, cause)
