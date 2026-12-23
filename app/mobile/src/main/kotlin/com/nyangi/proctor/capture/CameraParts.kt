package com.nyangi.proctor.capture

import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo

/** 카메라가 적은 시각을 센서와 같은 시계(SystemClock.elapsedRealtimeNanos)로 바꾼다. 기준 시계는 기기마다 다르다. */
@OptIn(ExperimentalCamera2Interop::class)
internal fun CameraInfo.elapsedAt(timestamp: Long): Long {
    val source = Camera2CameraInfo.from(this).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
    if (source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) return timestamp
    return timestamp + SystemClock.elapsedRealtimeNanos() - System.nanoTime()
}

/** 사진 긴 변의 화각. aspect는 사진의 긴 변 나누기 짧은 변이다. */
@OptIn(ExperimentalCamera2Interop::class)
internal fun CameraInfo.longSideFov(aspect: Float): Float {
    val camera = Camera2CameraInfo.from(this)
    val size = checkNotNull(camera.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE))
    val all = checkNotNull(camera.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE))
    val active = checkNotNull(camera.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
    // 렌즈마다 잰 초점거리가 있으면 그것을 쓴다. 센서 크기로 어림하면 2~3도 크게 나오는 휴대폰이 있다.
    val measured = if (Build.VERSION.SDK_INT >= 28) camera.getCameraCharacteristic(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) else null
    if (measured != null && measured[0] > 0) return longSideFov(active.width().toFloat(), active.height().toFloat(), measured[0], aspect)
    val focal = checkNotNull(camera.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)).first()
    val w = size.width * active.width() / all.width
    val h = size.height * active.height() / all.height
    return longSideFov(maxOf(w, h), minOf(w, h), focal, aspect)
}
