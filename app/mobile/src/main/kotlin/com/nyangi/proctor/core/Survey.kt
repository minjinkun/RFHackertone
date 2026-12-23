package com.nyangi.proctor.core

import com.nyangi.proctor.scan.BoardBand

/** ESP32로 잴 수 없게 하는 문제. 하나만 있다. */
enum class MeterProblem {
    UNPLUGGED,
    WRONG_PORT,
    PERMISSION,

    /** 꽂혀 있지만 값을 보내지 않는다. */
    SILENT,

    /** 들을 대역을 바꿔 보드가 다시 켜지는 중이다. */
    SWITCHING,

    /** 핫스팟 하나만 듣던 예전 펌웨어다. */
    OUTDATED,

    /** 고른 대역에서 아무것도 들리지 않는다. 기기가 없다는 뜻은 아니다. */
    NOTHING_HEARD,

    /** 하나만 추적하는데 그 기기가 들리지 않는다. */
    FOCUS_LOST,
}

/** 보드가 지금 듣는 것. 무선 회로가 하나라 한 번에 한 대역만 듣는다. */
data class Listening(
    val band: BoardBand = BoardBand.HOTSPOT,
    /** 하나만 추적하면 그 [FoundDevice.key]. null이면 대역의 기기를 모두 듣는다. */
    val focus: String? = null,
    /** 추적하는 기기가 스스로 알린 이름. */
    val name: String? = null,
)

/** 경고를 낸 신호를 찾으려면 들어야 하는 것. [board]가 null이면 보드의 대역을 바꾸지 않는다. */
enum class SearchBand(val board: BoardBand?, /** 보드로 찾아볼 수 있는지 */ val canHear: Boolean = true) {
    HOTSPOT(BoardBand.HOTSPOT),
    BLUETOOTH(BoardBand.BLE),

    /** 어느 쪽인지 모른다. 듣던 대로 듣는다. */
    UNKNOWN(null),
    WIFI_5G(null, canHear = false),
    LTE(null, canHear = false),
}

/** 경고 하나를 보고 찾으러 나선 것. */
data class Search(val eventId: String, val band: SearchBand)

enum class WalkPhase { READY, WALKING, /** 걸은 길 전체로 다시 계산하는 중 */ WORKING, DONE }

/** 멈추지 않고 걸으며 재는 일. 지나갈 곳은 [SurveyState.stops], 지나온 곳은 [SurveyState.measured]다. */
data class WalkState(
    /** 꺾이는 곳까지 모두 든 길. */
    val route: List<GridPoint>,
    val meters: Double,
    /** 맨 뒷줄 뒤로 지나갈 수 있는지. */
    val backOpen: Boolean = true,
    val phase: WalkPhase = WalkPhase.READY,
    /** 걸음으로 어림한 감독관의 자리. */
    val position: GridPoint? = null,
    val walkedM: Double = 0.0,
    val steps: Int = 0,
    /** 신호를 들은 구간의 수. */
    val spots: Int = 0,
)

/** ESP32를 꽂은 휴대폰을 들고 교실을 돌며 주변 기기의 위치를 찾는 일의 진행 상태. */
data class SurveyState(
    /** 잴 지점. 측정 경로의 번호 순서와 같다. */
    val stops: List<GridPoint>,
    /** 다 잰 지점의 번호(0부터). */
    val measured: Set<Int> = emptySet(),
    /** 지금 재고 있는 지점. 재는 동안 그 자리에 가만히 서 있어야 한다. */
    val measuring: Int? = null,
    /** 재기 시작한 때(밀리초, 휴대폰 시계). */
    val startedAt: Long? = null,
    /** 세 곳 이상 재면 채워진다. 시험 전 점검 뒤에 새로 나타난 것이 먼저고, 그 안에서는 세게 들린 순서다. */
    val devices: List<FoundDevice> = emptyList(),
    val problem: MeterProblem? = null,
    /** 방금 실패한 이유. 다시 재면 사라진다. */
    val error: String? = null,
    /** 멈춰서 재는 동안에는 null. */
    val walk: WalkState? = null,
    val listening: Listening = Listening(),
    /** 경고에서 시작했으면 그 경고. 그 뒤에 이벤트가 닫혀도 남는다. */
    val search: Search? = null,
) {
    /** 재거나 걷거나 계산하는 중. 다른 경고가 와도 대역을 바꾸거나 처음부터 다시 하지 않는다. */
    val busy get() = measuring != null || walk?.phase == WalkPhase.WALKING || walk?.phase == WalkPhase.WORKING

    /** 다음에 갈 지점. 모두 쟀으면 null. */
    val next get() = stops.indices.firstOrNull { it !in measured }

    companion object {
        /** 한 곳에서 이만큼(초) 잰다. */
        const val SECONDS = 10

        /** 이보다 적게 재면 위치를 구할 수 없다. */
        const val MIN_STOPS = 3

        /** 걸을 자리가 있으면 이만큼 잰다. */
        const val PLANNED_STOPS = 6
    }
}

/** 신호로 위치를 찾은 기기. 신호가 있다는 뜻일 뿐, 시험에 썼다는 뜻이 아니다. */
data class FoundDevice(
    /** 같은 기기인지 알아볼 때만 쓴다. 화면에 보이지 않는다. */
    val key: String,
    val bluetooth: Boolean,
    /** 기기가 스스로 알린 이름. 핫스팟 이름이나 이어폰 이름이다. 없을 때가 많다. */
    val name: String?,
    /** 가장 세게 들린 값(dBm). */
    val strongestDbm: Int,
    val place: Place,
    /** 교실 밖일 확률(0~1). 0.5를 넘으면 [place]를 믿지 않는다. */
    val outsideChance: Double,
    /** 시험 전 점검에 비추어 본 것. 점검하지 않았으면 null. */
    val arrival: Arrival? = null,
    /** 2.4GHz 채널. 블루투스는 채널을 옮겨 다녀 null. */
    val channel: Int? = null,
)
