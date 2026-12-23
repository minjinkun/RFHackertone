package com.nyangi.proctor.core

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * 찍은 사진 한 장.
 *
 * rotation은 찍는 순간의 3x3 회전 행렬이다(휴대폰 좌표를 세계 좌표로 바꿈, 행 우선 9개).
 * fovDeg는 사진 긴 변 방향의 화각이다.
 */
data class CapturedPhoto(val path: String, val rotation: FloatArray, val fovDeg: Float)

interface PhotoCamera {
    @Composable
    fun Preview(modifier: Modifier)

    suspend fun take(): CapturedPhoto
}

interface DeskRecognizer {
    /** rows와 cols를 주면 그 수에 맞춰 다시 계산하고, null이면 스스로 정한다. */
    suspend fun recognize(photos: List<CapturedPhoto>, rows: Int?, cols: Int?): ClassroomLayout
}
