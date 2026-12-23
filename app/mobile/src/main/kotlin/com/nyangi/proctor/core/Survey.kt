package com.nyangi.proctor.core

import com.nyangi.proctor.scan.ScanProblem

/** 휴대폰을 들고 정해진 지점을 돌며 주변 기기의 위치를 찾는 일의 진행 상태. */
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
    /** 잴 수 없게 하거나 결과를 줄이는 문제. 권한은 화면에서 요청한다. */
    val problems: Set<ScanProblem> = emptySet(),
    /** 방금 실패한 이유. 다시 재면 사라진다. */
    val error: String? = null,
) {
    /** 다음에 갈 지점. 모두 쟀으면 null. */
    val next get() = stops.indices.firstOrNull { it !in measured }

    companion object {
        /** 한 곳에서 적어도 이만큼(초) 잰다. Wi-Fi가 느리면 [MOST_SECONDS]초까지 늘어난다. */
        const val LEAST_SECONDS = 10
        const val MOST_SECONDS = 25

        /** 이보다 적게 재면 위치를 구할 수 없다. */
        const val MIN_STOPS = 3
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
)
