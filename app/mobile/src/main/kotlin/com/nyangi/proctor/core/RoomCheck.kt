package com.nyangi.proctor.core

import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.SignalKind

/** 시험 전 점검에 비추어 본 기기. 어느 쪽이든 시험에 썼다는 뜻은 아니다. */
enum class Arrival {
    /** 점검할 때부터 들리던 기기. 그때 이미 켜 둔 학생의 휴대폰일 수도 있으므로 숨기지 않는다. */
    BEFORE,

    /** 점검한 뒤에 처음 들린 핫스팟이나 공유기. */
    NEW,

    /** 점검할 때 놓쳤을 수 있어 말할 수 없는 기기. 블루투스는 주소가 저절로 바뀌어 늘 여기에 든다. */
    UNKNOWN,
}

/** 점검하며 들은 기기. */
data class HeardDevice(
    /** 같은 기기인지 알아볼 때만 쓴다. 화면에 보이지 않는다. */
    val key: String,
    val bluetooth: Boolean,
    /** 기기가 스스로 알린 이름. 없을 때가 많다. */
    val name: String?,
    val strongestDbm: Int,
)

/** 시험이 시작되기 전에 교실에서 어떤 신호가 들리는지 기억해 두는 일의 상태. */
data class RoomCheck(
    /** 잰 자리의 수. 0이면 아직 점검하지 않았다. */
    val spots: Int = 0,
    /** 마지막으로 잰 때(밀리초, 휴대폰 시계). */
    val at: Long? = null,
    /** 기억한 기기의 수. */
    val count: Int = 0,
    /** 들은 기기. 센 순서다. 이름이 있어 저장하지 않으므로 앱을 다시 켜면 비고 [count]만 남는다. */
    val devices: List<HeardDevice> = emptyList(),
    /** 어느 자리에서도 제대로 재지 못한 신호. 여기 있으면 "없음"이 아니라 "모름"이다. */
    val unmeasured: Set<SignalKind> = emptySet(),
    val measuring: Boolean = false,
    /** 재기 시작한 때(밀리초, 휴대폰 시계). */
    val startedAt: Long? = null,
    /** 잴 수 없게 하거나 결과를 줄이는 문제. 권한은 화면에서 요청한다. */
    val problems: Set<ScanProblem> = emptySet(),
    /** 방금 실패한 이유. 다시 재면 사라진다. */
    val error: String? = null,
) {
    val done get() = spots > 0

    companion object {
        /** 한 자리에서 적어도 이만큼(초) 듣는다. 느리면 [MOST_SECONDS]초까지 늘어난다. */
        const val LEAST_SECONDS = 10
        const val MOST_SECONDS = 25

        /** 앞, 가운데, 뒤에서 한 번씩. 교실에서 잰 자료로 계산하면 두 번보다 세 번이 원래 있던 공유기를 훨씬 덜 놓친다. */
        const val GOOD_SPOTS = 3

        /** 이 시간(ms)이 지난 뒤 다시 재면 앞의 것에 더하지 않고 새로 점검한다. */
        const val ADD_WITHIN_MS = 10 * 60_000L

        /** 이 시간(ms)이 지나면 다른 시험으로 보고 지운다. */
        const val KEEP_MS = 6 * 3_600_000L
    }
}
