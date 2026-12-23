package com.nyangi.proctor.capture

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

// 사진 찍기와 실시간 스캔이 함께 쓰는 것.

/** 카메라 권한이 있으면 [content]를, 없으면 권한을 묻고 버튼을 보여 준다. */
@Composable
internal fun WithCamera(modifier: Modifier, content: @Composable () -> Unit) {
    val context = LocalContext.current
    var allowed by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(RequestPermission()) { allowed = it }
    if (allowed) return content()
    LaunchedEffect(Unit) { ask.launch(Manifest.permission.CAMERA) }
    Box(modifier, contentAlignment = Alignment.Center) {
        Button(onClick = { ask.launch(Manifest.permission.CAMERA) }) { Text("카메라 허용") }
    }
}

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
