package com.nyangi.proctor.capture

import android.Manifest
import android.content.Context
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
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.layout.uprightQuarter
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 교실 사진을 찍는다. 사진마다 찍힌 순간의 휴대폰 방향과 화각을 함께 돌려준다.
 *
 * 한 교실의 사진은 모두 같은 CaptureSession으로 찍어야 방향이 서로 맞는다.
 */
class CaptureSession(context: Context) : PhotoCamera {
    private val app = context.applicationContext
    private val track = RotationTrack(app)
    private val shooting = Mutex()
    private var imageCapture: ImageCapture? = null
    private var cameraInfo: CameraInfo? = null

    /** 사진이 쌓이는 앱 전용 폴더. */
    val folder: File get() = File(app.getExternalFilesDir(null) ?: app.filesDir, "photos").apply { mkdirs() }

    @Composable
    override fun Preview(modifier: Modifier) {
        var allowed by remember {
            mutableStateOf(ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        }
        val ask = rememberLauncherForActivityResult(RequestPermission()) { allowed = it }
        if (allowed) {
            LivePreview(modifier)
        } else {
            LaunchedEffect(Unit) { ask.launch(Manifest.permission.CAMERA) }
            Box(modifier, contentAlignment = Alignment.Center) {
                Button(onClick = { ask.launch(Manifest.permission.CAMERA) }) { Text("카메라 허용") }
            }
        }
    }

    @Composable
    private fun LivePreview(modifier: Modifier) {
        val owner = LocalLifecycleOwner.current
        // 화면에 보이는 만큼만 찍히므로 미리보기를 자르지 않는다.
        val view = remember { PreviewView(app).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }
        // 다른 화면에 다녀와도 방향 기준이 그대로이게, 미리보기가 사라져도 앱 화면이 끝날 때까지 센서를 켜 둔다.
        LaunchedEffect(owner) {
            if (track.start()) {
                owner.lifecycle.addObserver(LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) track.stop() })
            }
            withContext(Dispatchers.IO) { deleteOrphanNotes(folder) }
            val provider = ProcessCameraProvider.awaitInstance(app)
            val shape = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
            val preview = androidx.camera.core.Preview.Builder().setResolutionSelector(shape).build()
            val capture = ImageCapture.Builder().setResolutionSelector(shape).build()
            preview.surfaceProvider = view.surfaceProvider
            try {
                cameraInfo = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture).cameraInfo
                imageCapture = capture
                awaitCancellation()
            } finally {
                if (imageCapture === capture) imageCapture = null
                provider.unbind(preview, capture)
            }
        }
        AndroidView({ view }, modifier)
    }

    override suspend fun take(): CapturedPhoto = withContext(Dispatchers.Main) {
        shooting.withLock {
            check(track.available) { "이 휴대폰에는 방향 센서가 없어 구조도를 만들 수 없습니다." }
            val capture = checkNotNull(imageCapture) { "카메라가 아직 준비되지 않았습니다." }
            val before = checkNotNull(track.latest) { "방향 센서가 아직 준비되지 않았습니다." }
            // 화면 회전을 잠가 둔 휴대폰도 있어서 화면이 아니라 센서로 위쪽을 정한다.
            val upright = uprightQuarter(before.rotation)
            capture.targetRotation = upright
            val shot = capture.shoot()
            val info = checkNotNull(cameraInfo)
            val sample = checkNotNull(sampleFor(info, shot))
            // 찍는 사이에 휴대폰을 돌렸으면 그만큼 사진 방향을 고친다.
            val turn = correctedTurn(shot.turn, upright, uprightQuarter(sample.rotation))
            val fov = info.longSideFov(maxOf(shot.width, shot.height).toFloat() / minOf(shot.width, shot.height))
            withContext(Dispatchers.IO) { save(shot, sample, turn, fov) }
        }
    }

    private class Shot(
        val jpeg: ByteArray, val width: Int, val height: Int,
        /** 바로 세우려면 시계 방향으로 돌려야 하는 각도. */
        val turn: Int,
        /** 카메라가 적은 시각. 기준 시계는 기기마다 다르다. */
        val exposedAt: Long,
        /** 앱이 촬영 시작을 안 시각. */
        val startedAt: Long,
    )

    private suspend fun ImageCapture.shoot(): Shot = suspendCancellableCoroutine { waiting ->
        takePicture(
            ContextCompat.getMainExecutor(app),
            object : ImageCapture.OnImageCapturedCallback() {
                private var startedAt = SystemClock.elapsedRealtimeNanos()

                override fun onCaptureStarted() {
                    startedAt = SystemClock.elapsedRealtimeNanos()
                }

                override fun onCaptureSuccess(image: ImageProxy) {
                    val shot = image.use {
                        val buffer = it.planes[0].buffer
                        val jpeg = ByteArray(buffer.remaining()).also(buffer::get)
                        Shot(jpeg, it.width, it.height, it.imageInfo.rotationDegrees, it.imageInfo.timestamp, startedAt)
                    }
                    waiting.resume(shot)
                }

                override fun onError(exception: ImageCaptureException) {
                    waiting.resumeWithException(IllegalStateException("사진을 찍지 못했습니다.", exception))
                }
            },
        )
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun sampleFor(info: CameraInfo, shot: Shot): RotationSample? {
        val source = Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        val sleep = if (source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) 0
        else SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        val exact = track.nearest(shot.exposedAt + sleep)
        // 카메라 시계가 엉뚱하면 앱이 안 촬영 시작 시각을 쓴다.
        return exact?.takeIf { abs(it.at - shot.exposedAt - sleep) < 100_000_000 } ?: track.nearest(shot.startedAt)
    }

    private fun save(shot: Shot, sample: RotationSample, turn: Int, fov: Float): CapturedPhoto {
        val now = System.currentTimeMillis()
        val file = File(folder, "room_$now.jpg")
        writeUpright(file, shot.jpeg, turn)
        val lag = (sample.at - shot.startedAt) / 1e6f
        saveNote(file, PhotoNote(sample.rotation.toList(), fov, now, "${Build.MANUFACTURER} ${Build.MODEL}", lag))
        deleteOrphanNotes(folder)
        return CapturedPhoto(file.path, sample.rotation, fov)
    }
}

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
