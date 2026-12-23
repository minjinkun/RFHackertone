package com.nyangi.proctor.core

import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfEvent
import com.nyangi.proctor.data.Snapshot
import kotlinx.serialization.Serializable

/** 구조도 위 좌표. x는 칸, y는 줄 단위이고 책상 (row, col)의 가운데가 (col, row)다. */
@Serializable
data class GridPoint(val x: Float, val y: Float)

/** 이벤트 하나를 구조도 어디에 표시할지. seatIds와 center가 모두 비었으면 위치를 모르는 것이다. */
@Serializable
data class Place(
    /** 예: "B3 부근", "교실 앞쪽", "위치 모름" */
    val label: String,
    /** 칠할 좌석. 후보 묶음이며 한 자리로 단정하지 않는다. */
    val seatIds: List<String> = emptyList(),
    val center: GridPoint? = null,
    /** 추정 범위의 테두리. 서버가 준 위치는 95% 타원, 돌아다니며 직접 잰 위치는 80% 원이다. */
    val outline: List<GridPoint> = emptyList(),
    /** 지나온 위치. 오래된 것부터. */
    val trail: List<GridPoint> = emptyList(),
    val tracking: TrackingState? = null,
    /** 0~1. */
    val quality: Float? = null,
    val measuredAt: Long? = null,
    /** true면 지금 위치가 아니라 마지막으로 확인한 위치다. */
    val stale: Boolean = false,
    /** 감독관이 직접 재고 이 이벤트의 자리로 고른 것. [measuredAt]에 잰 위치이고 그 뒤로 따라가지 않는다. */
    val pinned: Boolean = false,
)

/** 이벤트에 붙여 둔, 직접 잰 자리. 기기 이름은 누구의 것인지 드러날 수 있어 남기지 않는다. */
@Serializable
data class Pin(
    val eventId: String,
    val place: Place,
    /** 이 구조도 위의 자리다. 다른 구조도에는 그리지 않는다. */
    val layout: ClassroomLayout,
    /** 붙인 때(서버 시계, 밀리초). */
    val pinnedAt: Long,
)

enum class Connection { CONNECTING, LIVE, LOST }

enum class SourceMode { EXAMPLE, SERVER }

/**
 * 감독, 이벤트 상세, 센서, 기록 화면이 받는 전체 상태. 시각은 모두 epoch ms이고 서버 시계 기준이다.
 * 서버나 예시를 아직 고르지 않았으면 이 상태 자체가 null이다.
 */
data class MonitorState(
    /** 서버 규격 1.0 그대로. 아직 받은 것이 없으면 센서와 이벤트가 빈 값이다. */
    val snapshot: Snapshot,
    /** 키는 event_id. */
    val places: Map<String, Place>,
    val connection: Connection,
    val mode: SourceMode,
    /** null이면 아직 아무것도 받지 못했다. */
    val lastReceivedAt: Long?,
    /** 화면이 "3초 전"을 셀 때 쓰는 현재 시각. 1초마다 바뀐다. */
    val now: Long,
    /** 연결 실패나 확인 전송 실패. 연결 오류는 다시 연결될 때까지, 나머지는 잠시 보인다. */
    val error: String? = null,
) {
    /** 끝날 때까지 확인하지 않은 이벤트. 최근에 끝난 것이 앞이다. */
    val missed: List<RfEvent> get() = snapshot.recentEvents.filter { it.reviewStatus == ReviewStatus.UNREVIEWED }

    /** 잰 자리를 붙일 만한 이벤트. 진행 중인 것이 먼저고, 재러 다니는 사이 끝난 것이 뒤를 잇는다. */
    val pinnable: List<RfEvent>
        get() = snapshot.activeEvents + snapshot.recentEvents.filter { now - (it.endedAt ?: it.updatedAt).toEpochMilli() <= PIN_AFTER_END_MS }

    private companion object {
        /** 여섯 곳을 다 돌며 재고 고르기에 넉넉한 시간. */
        const val PIN_AFTER_END_MS = 10 * 60_000L
    }
}

/** 교실 준비 화면의 상태. */
data class SetupState(
    val photos: List<CapturedPhoto> = emptyList(),
    /** 사진에서 책상을 찾는 중. */
    val working: Boolean = false,
    val layout: ClassroomLayout? = null,
    val error: String? = null,
    /** 지금 준비하는 교실. 이름을 정하지 않았으면 null. */
    val room: RoomName? = null,
    /** 저장해 둔 교실. 최근에 쓴 것이 앞이다. */
    val rooms: List<SavedRoom> = emptyList(),
    val sharing: RoomSharing = RoomSharing.OFF,
    val serverAddress: String = "",
    /** 서버에서 토큰을 발급받은 로그인 계정 이름. 미로그인이면 null. */
    val authUser: String? = null,
    val authError: String? = null,
    val authBusy: Boolean = false,
) {
    /** 지금 구조도가 저장해 둔 것과 다른지. 이름을 정하지 않은 구조도도 저장하지 않은 것이다. */
    val unsaved get() = layout != null && rooms.named(room)?.layout != layout
}

/** 화면이 부르는 동작. */
interface AppActions {
    fun takePhoto()
    fun removePhoto(index: Int)

    /** 찍은 사진으로 구조도를 만든다. */
    fun findDesks()

    /** 줄·칸 수를 고친다. 사진이 있으면 그 수에 맞춰 다시 계산한다. */
    fun setCounts(rows: Int, cols: Int)

    /** 손으로 고친 구조도를 저장한다. */
    fun editLayout(layout: ClassroomLayout)

    /**
     * 교실을 고른다. 저장해 둔 교실이면 구조도를 불러오고, 처음 보는 이름이면 구조도를 비워 새로 만들게 한다.
     * 찍어 둔 사진과 저장하지 않은 구조도는 사라진다.
     */
    fun chooseRoom(name: RoomName)

    /** 지금 구조도를 이 이름으로 저장한다. 같은 이름이 있으면 바꾼다. 서버에 연결돼 있으면 서버에도 저장한다. */
    fun saveRoom(name: RoomName)

    /** 저장해 둔 교실을 이 휴대폰에서 지운다. 화면에 떠 있는 구조도와 서버에 있는 것은 그대로 둔다. */
    fun deleteRoom(name: RoomName)

    /** 다른 감독관이 저장한 교실을 다시 받아 온다. 교실을 고르는 화면을 열 때 부른다. 서버가 없으면 아무 일도 없다. */
    fun refreshRooms()

    /** 이 지점들을 돌며 재기 시작한다. 처음부터 다시 한다. 권한이나 설정 문제는 SurveyState.problems로 알린다. */
    fun startSurvey(stops: List<GridPoint>)

    /** 지금 선 곳이 [stop]번 지점이라고 보고 잰다. 이미 잰 곳이면 새 값으로 바꾼다. */
    fun measureStop(stop: Int)

    /** 권한을 받거나 설정을 바꾼 뒤 다시 확인한다. */
    fun recheckSurvey()

    /** 정해진 길을 걸으며 재는 준비를 한다. 재던 것은 지운다. [backOpen]은 맨 뒷줄 뒤로 지나갈 수 있는지다. */
    fun prepareWalk(backOpen: Boolean = true) = Unit
    fun startWalk() = Unit
    fun finishWalk() = Unit

    /** 측정을 끝내고 결과를 지운다. */
    fun endSurvey()

    /** 시험 전 점검 화면을 연다. 권한을 받거나 설정을 바꾼 뒤에도 부른다. 문제는 RoomCheck.problems로 알린다. */
    fun openCheck()

    /** 지금 선 자리에서 재어 기억한다. [RoomCheck.ADD_WITHIN_MS] 안에 다시 재면 앞의 것에 더한다. */
    fun measureCheck()

    /** 점검 화면을 닫는다. 잰 것은 남는다. */
    fun closeCheck()

    /** 기억한 것을 모두 지운다. */
    fun clearCheck()

    /** 재어 찾은 기기([FoundDevice.key])의 자리를 이 이벤트의 자리로 붙인다. 이미 붙인 것이 있으면 바꾼다. 이 휴대폰에만 남는다. */
    fun pinDevice(eventId: String, key: String)

    /** 붙인 자리를 떼고 서버가 알려 준 위치로 되돌린다. */
    fun unpin(eventId: String)

    fun review(eventId: String, action: ReviewAction)
    fun useExample()
    fun useServer(address: String)
    fun login(address: String, username: String, password: String) = Unit
    fun logout() = Unit
}
