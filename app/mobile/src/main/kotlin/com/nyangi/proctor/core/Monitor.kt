package com.nyangi.proctor.core

import com.nyangi.proctor.data.ReviewAction
import com.nyangi.proctor.data.Snapshot

/** 구조도 위 좌표. x는 칸, y는 줄 단위이고 책상 (row, col)의 가운데가 (col, row)다. */
data class GridPoint(val x: Float, val y: Float)

/** 이벤트 하나를 구조도 어디에 표시할지. seatIds와 center가 모두 비었으면 위치를 모르는 것이다. */
data class Place(
    /** 예: "B3 부근", "교실 앞쪽", "위치 모름" */
    val label: String,
    /** 칠할 좌석. 후보 묶음이며 한 자리로 단정하지 않는다. */
    val seatIds: List<String> = emptyList(),
    val center: GridPoint? = null,
    /** 95% 범위의 테두리. */
    val outline: List<GridPoint> = emptyList(),
    /** 지나온 위치. 오래된 것부터. */
    val trail: List<GridPoint> = emptyList(),
    val tracking: TrackingState? = null,
    /** 0~1. */
    val quality: Float? = null,
    val measuredAt: Long? = null,
    /** true면 지금 위치가 아니라 마지막으로 확인한 위치다. */
    val stale: Boolean = false,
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
)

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

    fun review(eventId: String, action: ReviewAction)
    fun useExample()
    fun useServer(address: String)
}
