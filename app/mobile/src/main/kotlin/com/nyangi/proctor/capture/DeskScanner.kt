package com.nyangi.proctor.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.detect.Area
import com.nyangi.proctor.detect.DeskDetector
import com.nyangi.proctor.detect.Detection
import com.nyangi.proctor.layout.photoPose
import com.nyangi.proctor.layout.uprightQuarter
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.TreeMap
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

data class ScanState(
    /** 모델까지 준비돼 시작할 수 있다. */
    val ready: Boolean = false,
    val scanning: Boolean = false,
    val hint: ScanHint = ScanHint.START,
    /** 지금 화면에서 찾은 책상 수. */
    val desksInView: Int = 0,
    /** 남긴 장면 수. */
    val frames: Int = 0,
    /** 훑은 정도. 1이면 충분하다. */
    val progress: Float = 0f,
)

/**
 * 제자리에서 휴대폰을 왼쪽에서 오른쪽으로 돌리는 동안 책상을 찾아 네모로 보여 주고, 구조도에 쓸 장면을 골라 남긴다.
 *
 * [Preview]를 띄우고 [start]로 시작해 [finish]로 끝낸다. 돌려받은 장면은 사진과 똑같이 DeskRecognizer에 넣는다.
 */
class DeskScanner(context: Context) {
    private val app = context.applicationContext
    private val track = RotationTrack(app)

    private val _state = MutableStateFlow(ScanState())
    val state: StateFlow<ScanState> = _state.asStateFlow()

    /** 지금 화면에서 찾은 책상과, 그때 어느 쪽을 위로 들고 있었는지. */
    private class Seen(val desks: List<Area>, val quarter: Int)

    private val seen = MutableStateFlow(Seen(emptyList(), 0))

    private class Frame(val jpeg: ByteArray, val rotation: FloatArray, val fovDeg: Float, val lagMs: Float)

    /** 구조도를 만드는 동안에는 실시간으로 찾지 않는다. 함께 돌면 둘 다 느려진다. */
    @Volatile
    private var paused = false

    private val lock = Any()
    private var plan: SweepPlan? = null
    private val frames = TreeMap<Int, Frame>()

    /** 네모 찾기를 멈추거나 다시 시작한다. 미리보기는 계속 보인다. */
    fun pause(on: Boolean) {
        paused = on
        if (on) {
            seen.value = Seen(emptyList(), 0)
            _state.update { it.copy(desksInView = 0) }
        }
    }

    /** 지금 향한 곳부터 새로 훑는다. */
    fun start() {
        pause(false)
        val now = checkNotNull(track.latest) { "방향 센서가 아직 준비되지 않았습니다." }
        synchronized(lock) {
            frames.clear()
            plan = SweepPlan(photoPose(now.rotation).yaw)
        }
        _state.update { it.copy(scanning = true, hint = ScanHint.TURN_RIGHT, frames = 0, progress = 0f) }
    }

    /** 훑기를 끝내고 남긴 장면을 왼쪽부터 돌려준다. 네모 찾기도 멈춘다. */
    suspend fun finish(): List<CapturedPhoto> {
        val kept = synchronized(lock) {
            plan = null
            frames.values.toList()
        }
        pause(true)
        _state.update { it.copy(scanning = false, hint = ScanHint.START) }
        return withContext(Dispatchers.IO) {
            val folder = File(app.getExternalFilesDir(null) ?: app.filesDir, "photos").apply { mkdirs() }
            deleteOrphanNotes(folder)
            val now = System.currentTimeMillis()
            kept.mapIndexed { i, f ->
                val file = File(folder, "scan_${now}_$i.jpg")
                writeUpright(file, f.jpeg, 0)
                saveNote(file, PhotoNote(f.rotation.toList(), f.fovDeg, now, "${Build.MANUFACTURER} ${Build.MODEL}", f.lagMs))
                CapturedPhoto(file.path, f.rotation, f.fovDeg)
            }
        }
    }

    /** 카메라 화면 위에 찾은 책상을 네모로 그린다. */
    @Composable
    fun Preview(modifier: Modifier) = WithCamera(modifier) {
        val owner = LocalLifecycleOwner.current
        val view = remember { PreviewView(app).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }
        LaunchedEffect(owner) {
            if (track.start()) {
                owner.lifecycle.addObserver(LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) track.stop() })
            }
            val detector = withContext(Dispatchers.IO) { DeskDetector(app) }
            val worker = Executors.newSingleThreadExecutor()
            val provider = ProcessCameraProvider.awaitInstance(app)
            val shape = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            val preview = androidx.camera.core.Preview.Builder().setResolutionSelector(shape.build()).build()
            // 나눠 볼 때 조각 하나가 모델 입력(640)보다 커지는 크기. 더 크면 느려지기만 한다.
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(shape.setResolutionStrategy(ResolutionStrategy(Size(1920, 1440), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build())
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            preview.surfaceProvider = view.surfaceProvider
            try {
                val info = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis).cameraInfo
                val assumed = analysis.targetRotation
                analysis.setAnalyzer(worker) { image -> image.use { look(it, info, assumed, detector) } }
                _state.update { it.copy(ready = true) }
                awaitCancellation()
            } finally {
                analysis.clearAnalyzer()
                provider.unbind(preview, analysis)
                // 보고 있던 장면까지 끝난 다음에 모델을 닫는다.
                worker.execute(detector::close)
                worker.shutdown()
                _state.update { ScanState() }
                seen.value = Seen(emptyList(), 0)
            }
        }
        Box(modifier) {
            AndroidView({ view }, Modifier.fillMaxSize())
            Boxes()
        }
    }

    @Composable
    private fun Boxes() {
        val now by seen.collectAsState()
        val display = LocalView.current.display?.rotation ?: 0
        Canvas(Modifier.fillMaxSize()) {
            // 미리보기는 자르지 않고 가운데에 맞춰 보인다. 화면이 세로면 3:4, 가로면 4:3이다.
            val shape = if (display % 2 == 0) 3f / 4 else 4f / 3
            val width = minOf(size.width, size.height * shape)
            val height = width / shape
            val corner = Offset((size.width - width) / 2, (size.height - height) / 2)
            for (desk in now.desks) {
                val a = desk.turned(Math.floorMod(now.quarter - display, 4))
                val at = corner + Offset(a.left * width, a.top * height)
                val box = androidx.compose.ui.geometry.Size(a.width * width, a.height * height)
                drawRoundRect(Color.Black.copy(alpha = 0.5f), at, box, CornerRadius(4.dp.toPx()), Stroke(4.dp.toPx()))
                drawRoundRect(Color.White, at, box, CornerRadius(4.dp.toPx()), Stroke(2.dp.toPx()))
            }
        }
    }

    /** 장면 하나를 본다. 카메라 스레드에서 불린다. */
    private fun look(image: ImageProxy, info: CameraInfo, assumed: Int, detector: DeskDetector) {
        if (paused) return
        val began = SystemClock.elapsedRealtimeNanos()
        val at = info.elapsedAt(image.imageInfo.timestamp)
        val sample = track.nearest(at) ?: return
        val quarter = uprightQuarter(sample.rotation)
        val speed = track.speed(at)
        val frame = image.toUpright(correctedTurn(image.imageInfo.rotationDegrees, assumed, quarter))
        val ready = SystemClock.elapsedRealtimeNanos()

        val desks = detector.glance(frame).filter(Detection::isDesk).map(Detection::area)
        val found = SystemClock.elapsedRealtimeNanos()
        seen.value = Seen(desks, quarter)

        synchronized(lock) {
            val plan = plan ?: return@synchronized
            val slot = plan.see(photoPose(sample.rotation).yaw, speed, sharpness(frame))
            if (slot != null) {
                val jpeg = ByteArrayOutputStream().also { frame.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
                val fov = info.longSideFov(maxOf(frame.width, frame.height).toFloat() / minOf(frame.width, frame.height))
                frames[slot] = Frame(jpeg, sample.rotation, fov, (sample.at - at) / 1e6f)
            }
            _state.update { it.copy(hint = plan.hint, frames = frames.size, progress = plan.progress) }
        }
        _state.update { it.copy(desksInView = desks.size) }
        Log.d(
            TAG,
            "%dx%d 준비 %dms 찾기 %dms 전체 %dms 책상 %d 빠르기 %.0f도/초 센서차 %.0fms".format(
                frame.width, frame.height, (ready - began) / 1_000_000, (found - ready) / 1_000_000,
                (SystemClock.elapsedRealtimeNanos() - began) / 1_000_000, desks.size, speed, (sample.at - at) / 1e6,
            ),
        )
        frame.recycle()
    }

    private companion object {
        const val TAG = "DeskScan"
    }
}

private fun ImageProxy.toUpright(turn: Int): Bitmap {
    val raw = toBitmap()
    if (turn == 0) return raw
    val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { setRotate(turn.toFloat()) }, true)
    raw.recycle()
    return upright
}

/** 이웃한 점끼리 밝기가 얼마나 다른지. 번진 장면일수록 작다. */
private fun sharpness(frame: Bitmap): Double {
    val row = IntArray(frame.width)
    var total = 0.0
    var count = 0
    // 교실 사진에서 책상이 있는 가운데 아래쪽만, 열여섯 줄마다 한 줄씩 본다.
    for (y in frame.height * 2 / 5 until frame.height step 16) {
        frame.getPixels(row, 0, frame.width, 0, y, frame.width, 1)
        for (x in 2 until frame.width) {
            val d = (row[x] shr 8 and 0xFF) - (row[x - 2] shr 8 and 0xFF)
            total += d * d
            count++
        }
    }
    return total / count
}

/** 사진을 시계 방향으로 90도씩 [times]번 돌렸을 때의 자리. */
internal fun Area.turned(times: Int): Area = if (times == 0) this else Area(1 - bottom, left, 1 - top, right).turned(times - 1)
