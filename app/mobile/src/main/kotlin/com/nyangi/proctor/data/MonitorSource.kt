package com.nyangi.proctor.data

import com.nyangi.proctor.core.LocationResult
import kotlinx.coroutines.flow.StateFlow

/** 감독 화면의 데이터가 들어오는 곳. 서버와 예시 재생이 같은 모양이다. */
interface MonitorSource {
    val feed: StateFlow<Feed>

    /** 취소할 때까지 받는다. */
    suspend fun run()

    suspend fun review(eventId: String, action: ReviewAction)

    /** 휴대폰이 직접 찾은 위치를 더한다. */
    fun locate(result: LocationResult)
}
