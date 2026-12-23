package com.nyangi.proctor.core

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/** 위치 찾기 방식. 어느 쪽이든 [LocationResult] 하나로 들어온다. */
enum class LocateMethod { ONE_PHONE, MULTI_DEVICE }

@Serializable
enum class TrackingState { INITIALIZING, TRACKING, LOST }

/** 미터 좌표의 점과 95% 타원. major와 minor는 축의 전체 길이, angleDeg는 x축에서 y축 쪽으로 잰 각도다. */
data class MeterArea(val x: Double, val y: Double, val major: Double, val minor: Double, val angleDeg: Double)

data class LocationResult(
    /** null이면 진행 중인 이벤트가 하나뿐일 때 그 이벤트의 위치로 본다. */
    val eventId: String?,
    val method: LocateMethod,
    val measuredAt: Long,
    /** 휴대폰 하나로 찾은 후보 좌석. 가능성 높은 순서. */
    val seatIds: List<String> = emptyList(),
    /** 기기 여러 대로 찾은 위치. 이번에 못 구했으면 null. */
    val area: MeterArea? = null,
    val tracking: TrackingState? = null,
    /** 0~1. */
    val quality: Double? = null,
)

interface LocationSource {
    val results: Flow<LocationResult>
}
