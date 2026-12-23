package com.nyangi.proctor.live

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.RecordingConfig
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableException
import com.nyangi.proctor.capture.WithCamera
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskScan
import com.nyangi.proctor.core.DeskScanState
import com.nyangi.proctor.core.ScanBlock
import com.nyangi.proctor.core.ScanLost
import com.nyangi.proctor.core.seats
import com.nyangi.proctor.detect.DeskDetector
import com.nyangi.proctor.detect.Detection
import com.nyangi.proctor.detect.SIZE
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.concurrent.thread
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 본 장면과 거기서 찾은 것을 남기고 싶을 때 쓴다. 모델 스레드에서 부른다. */
internal fun interface LookWatcher {
    fun seen(picture: Picture, found: List<Detection>, floor: Float?, room: RoomMap, plan: RoomPlan)
}

private const val TAG = "LiveScan"

/**
 * 카메라를 비추는 동안 책상을 찾아 그 위에 구조도의 칸을 깐다.
 *
 * 휴대폰의 자리는 ARCore가 카메라 장면마다 함께 준다. 칸은 방 안의 자리로 기억해 두었다가 그 장면이 찍힌 순간의
 * 자리로, 그 장면과 한 화면에 그린다. 그래서 책상 찾기가 늦게 끝나도 칸이 책상에서 밀리지 않는다.
 */
class LiveScanner(context: Context) : DeskScan {
    private val app = context.applicationContext
    private val _state = MutableStateFlow(DeskScanState())
    override val state: StateFlow<DeskScanState> = _state.asStateFlow()

    /** 시험용 수치. */
    internal val note = MutableStateFlow("")

    internal var watcher: LookWatcher? = null

    /** 카메라 장면과 센서를 모두 담아 둘 파일. 강의실에서 담은 것을 [playback]에 넣으면 책상 앞에서 똑같이 다시 볼 수 있다. */
    internal var tape: File? = null
    internal var playback: File? = null

    private var scene: Scene? = null

    internal companion object {
        /** 시험판에서 화면을 열 때마다 본 장면을 남기려고 쓴다. 평소에는 비어 있다. */
        var keeper: ((LiveScanner, Context) -> AutoCloseable)? = null
    }

    @Volatile
    private var flashing = false

    override fun flash(on: Boolean) {
        flashing = on
    }

    override fun restart() {
        scene?.restart = true
    }

    @Composable
    override fun View(modifier: Modifier) = WithCamera(modifier) {
        val activity = LocalActivity.current ?: return@WithCamera
        var available by remember(activity) { mutableStateOf(false) }
        LaunchedEffect(activity) {
            ArCoreApk.getInstance().checkAvailabilityAsync(app) { status ->
                // 인터넷이 없는 시험장에서는 지원하는지 모른다고 나올 수 있다. 그때는 일단 열어 보고, 안 되면 open이 까닭을 알린다.
                if (status == ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE) _state.update { it.copy(blocked = ScanBlock.UNSUPPORTED) } else available = true
            }
        }
        if (!available) return@WithCamera
        val owner = LocalLifecycleOwner.current
        val scene = remember(activity) { Scene(activity) }
        DisposableEffect(owner, scene) {
            this@LiveScanner.scene = scene
            val watch = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) scene.resume() else if (event == Lifecycle.Event.ON_PAUSE) scene.pause()
            }
            owner.lifecycle.addObserver(watch)
            onDispose {
                owner.lifecycle.removeObserver(watch)
                scene.pause()
                scene.close()
                if (this@LiveScanner.scene === scene) this@LiveScanner.scene = null
            }
        }
        AndroidView({ scene.view }, modifier)
    }

    /** 화면 하나가 떠 있는 동안의 인식. 새로 열면 휴대폰이 재는 좌표도 새로 시작하므로 찾은 책상을 이어서 쓸 수 없다. */
    private inner class Scene(private val activity: Activity) : GLSurfaceView.Renderer {
        val view = GLSurfaceView(activity).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(3)
            setEGLConfigChooser(::smoothest)
            setRenderer(this@Scene)
        }

        @Volatile
        private var session: Session? = null

        @Volatile
        private var running = false
        private var rotation = -1
        private var asked = false

        /** 모델을 돌리고 책상을 모으는 스레드. */
        private val worker: ExecutorService = Executors.newSingleThreadExecutor()

        @Volatile
        private var detector: DeskDetector? = null

        @Volatile
        private var busy = false

        @Volatile
        private var floor: Float? = null

        @Volatile
        private var closed = false

        @Volatile
        var restart = false

        @Volatile
        private var tiles: List<DeskTile> = emptyList()

        private val kept = if (watcher == null) keeper?.invoke(this@LiveScanner, app) else null

        init {
            worker.execute {
                try {
                    detector = DeskDetector(app)
                    tell { it.copy(ready = true) }
                } catch (e: Exception) {
                    Log.e(TAG, "책상 인식 모델을 열지 못했다", e)
                    tell { it.copy(ready = false, blocked = ScanBlock.MODEL_UNAVAILABLE) }
                }
            }
        }

        /** 이미 닫은 화면의 일이 다음에 연 화면의 상태를 바꾸지 않게 한다. */
        private fun tell(change: (DeskScanState) -> DeskScanState) {
            if (!closed) _state.update(change)
        }

        fun resume() {
            if (running || _state.value.blocked == ScanBlock.MODEL_UNAVAILABLE) return
            try {
                val session = session ?: open() ?: return
                session.resume()
                tell { if (it.blocked == ScanBlock.MODEL_UNAVAILABLE) it else it.copy(blocked = null) }
                running = true
                view.onResume()
            } catch (e: CameraNotAvailableException) {
                Log.e(TAG, "카메라를 열지 못했다", e)
                tell { it.copy(blocked = ScanBlock.CAMERA_BUSY) }
            }
        }

        fun pause() {
            if (!running) return
            running = false
            view.onPause()
            session?.pause()
            tell { it.copy(lost = ScanLost.STARTING) }
        }

        fun close() {
            closed = true
            val old = session
            session = null
            // 보고 있던 장면까지 끝난 다음에 모델을 닫는다. 세션을 닫는 데는 몇 초가 걸릴 수 있다.
            worker.execute {
                detector?.close()
                kept?.close()
            }
            worker.shutdown()
            if (old != null) thread { old.close() }
            _state.update { DeskScanState() }
        }

        private fun open(): Session? {
            try {
                if (ArCoreApk.getInstance().requestInstall(activity, !asked) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    asked = true
                    return null
                }
                return Session(activity).also {
                    configure(it)
                    playback?.let { file -> it.setPlaybackDatasetUri(Uri.fromFile(file)) }
                    tape?.let { file -> it.startRecording(RecordingConfig(it).setMp4DatasetUri(Uri.fromFile(file)).setAutoStopOnPause(true)) }
                    session = it
                    fresh = true
                }
            } catch (e: UnavailableException) {
                Log.e(TAG, "ARCore를 쓸 수 없다", e)
                val blocked = when (e) {
                    is com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException -> ScanBlock.UNSUPPORTED
                    else -> ScanBlock.NEEDS_INSTALL
                }
                tell { it.copy(blocked = blocked) }
                return null
            }
        }

        private fun configure(session: Session) {
            val choices = session.getSupportedCameraConfigs(CameraConfigFilter(session).setTargetFps(EnumSet.allOf(CameraConfig.TargetFps::class.java)))
            for (c in choices) Log.i(TAG, "카메라 ${c.cameraId} 장면 ${c.textureSize} 메모리 ${c.imageSize} 초당 ${c.fpsRange} 깊이 ${c.depthSensorUsage}")
            // 뒷줄 책상이 크게 보이게 장면은 가장 큰 것으로 고른다. 메모리 쪽은 담아 둘 때만 쓰므로 평소에는 가장 작은 것으로 고른다.
            val memory = if (tape == null) -1 else 1
            session.cameraConfig = choices.filter { it.fpsRange.upper <= 30 }.ifEmpty { choices }
                .maxWith(compareBy({ it.textureSize.width * it.textureSize.height }, { memory * it.imageSize.width * it.imageSize.height }))
            session.configure(
                Config(session).apply {
                    updateMode = Config.UpdateMode.BLOCKING
                    focusMode = Config.FocusMode.AUTO
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                    lightEstimationMode = Config.LightEstimationMode.DISABLED
                    depthMode = Config.DepthMode.DISABLED
                },
            )
        }

        // 여기부터는 GL 스레드다.

        private lateinit var picture: CameraPicture
        private lateinit var reader: PictureReader
        private lateinit var painter: TilePainter
        private lateinit var names: NamePainter
        private val pixels = ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.nativeOrder())
        private var width = 1
        private var height = 1

        @Volatile
        private var fresh = true
        private var part = Part.WHOLE
        private val lens = FloatArray(16)
        private val place = FloatArray(16)
        private val camera = FloatArray(16)

        /** 화면에 보이는 칸. 자리를 고친 만큼 한 번에 튀지 않고 부드럽게 따라간다. */
        private val shown = LinkedHashMap<Int, Shown>()
        private var frames = 0
        private var since = 0L

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            picture = CameraPicture()
            reader = PictureReader(SIZE)
            painter = TilePainter()
            names = NamePainter()
            fresh = true
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            this.width = width
            this.height = height
            fresh = true
        }

        override fun onDrawFrame(gl: GL10?) {
            glClearColor(0f, 0f, 0f, 1f)
            glClear(GL_COLOR_BUFFER_BIT)
            if (!running || _state.value.blocked != null) return
            val session = session ?: return
            @Suppress("DEPRECATION")
            val displayRotation = activity.windowManager.defaultDisplay.rotation
            if (fresh || rotation != displayRotation) {
                fresh = false
                session.setCameraTextureName(picture.texture)
                rotation = displayRotation
                session.setDisplayGeometry(rotation, width, height)
            }
            val frame = try {
                session.update()
            } catch (e: CameraNotAvailableException) {
                Log.w(TAG, "카메라 장면을 받지 못했다", e)
                tell { it.copy(blocked = ScanBlock.CAMERA_BUSY, lost = ScanLost.STARTING) }
                return
            }
            // 켜자마자는 아직 장면이 없다.
            if (frame.timestamp == 0L) return
            glViewport(0, 0, width, height)
            glDisable(GL_BLEND)
            picture.draw(frame)
            if (!_state.value.showing) tell { it.copy(showing = true) }
            follow(frame)
            if (frame.camera.trackingState != TrackingState.TRACKING) return

            frame.camera.getProjectionMatrix(lens, 0, 0.1f, 60f)
            frame.camera.getViewMatrix(place, 0)
            Matrix.multiplyMM(camera, 0, lens, 0, place, 0)
            paint(frame)
            ask(frame)
            if (++frames % 30 == 0) lookForFloor(session, frame.camera.pose.ty())
        }

        private fun follow(frame: Frame) {
            val lost = when {
                frame.camera.trackingState == TrackingState.TRACKING -> null
                frame.camera.trackingFailureReason == TrackingFailureReason.EXCESSIVE_MOTION -> ScanLost.TOO_FAST
                frame.camera.trackingFailureReason == TrackingFailureReason.INSUFFICIENT_LIGHT -> ScanLost.TOO_DARK
                frame.camera.trackingFailureReason == TrackingFailureReason.INSUFFICIENT_FEATURES -> ScanLost.TOO_PLAIN
                else -> ScanLost.STARTING
            }
            if (_state.value.lost != lost) tell { it.copy(lost = lost) }
        }

        private fun paint(frame: Frame) {
            val step = if (since == 0L) 0f else ((frame.timestamp - since) / 1e9f).coerceIn(0f, 0.2f)
            since = frame.timestamp
            val now = tiles
            val alive = now.associateBy(DeskTile::id)
            for (tile in now) shown.getOrPut(tile.id) { Shown(tile) }
            shown.entries.removeAll { (id, s) -> s.follow(alive[id], step) }
            light(now, step, frame.camera.pose)
            if (shown.isEmpty()) return
            glEnable(GL_BLEND)
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
            val thick = max(2f, 2.2f * activity.resources.displayMetrics.density)
            val pose = frame.camera.pose
            // 먼 것부터 그려야 앞 책상의 칸이 위에 온다.
            val far = shown.values.sortedByDescending { it.farFrom(pose.tx(), pose.tz()) }
            if (flashing) {
                for (s in far) s.spot?.light?.takeIf { it > 0f }?.let { painter.glow(s.tile, camera, thick, it) }
                return
            }
            for (s in far) painter.draw(s.tile, camera, thick, s.shown)
            for (s in far) name(s)
        }

        /** 빛낸 적이 있는 자리. 책상의 번호는 계산하다 바뀌기도 하므로 자리로 기억한다. */
        private val spots = ArrayList<Spot>()

        private fun light(now: List<DeskTile>, step: Float, at: Pose) {
            if (now.isEmpty()) spots.clear()
            for (spot in spots) if (spot.near) spot.age += step
            for (s in shown.values) {
                if (s.tile.kind != TileKind.FOUND) {
                    s.spot = null
                    continue
                }
                val (x, z) = s.middle()
                val known = spots.minByOrNull { hypot(it.x - x, it.z - z) }?.takeIf { hypot(it.x - x, it.z - z) < 0.4f }
                s.spot = (known ?: Spot(x, z).also(spots::add)).also {
                    it.x = x
                    it.z = z
                    // 멀리서 작게 보일 때 빛나면 보이지 않는다. 가까이 와서 화면에 들어왔을 때 빛낸다.
                    if (!it.near && hypot(x - at.tx(), z - at.tz()) < GLOW_WITHIN) it.near = spot(s.tile, 0.5f, 0.5f)?.let { (px, py) -> px > 0f && px < width && py > 0f && py < height } == true
                }
            }
        }

        private val corner = FloatArray(4)
        private val onScreen = FloatArray(4)

        /** 상판 위의 점이 화면 어디(픽셀)에 보이는지. across는 왼쪽에서, back은 가까운 쪽에서 잰 비율이다. 카메라 뒤에 있으면 null이다. */
        private fun spot(tile: DeskTile, across: Float, back: Float): FloatArray? {
            val c = cos(tile.heading)
            val s = sin(tile.heading)
            val x = across * tile.width
            val z = back * tile.depth
            corner[0] = tile.x + x * c + z * s
            corner[1] = tile.y
            corner[2] = tile.z + x * s - z * c
            corner[3] = 1f
            Matrix.multiplyMV(onScreen, 0, camera, 0, corner, 0)
            if (onScreen[3] < 0.2f) return null
            return floatArrayOf((onScreen[0] / onScreen[3] + 1) / 2 * width, (1 - onScreen[1] / onScreen[3]) / 2 * height)
        }

        /** 좌석마다 이름을 쓴다. 칸보다 크면 옆 칸과 섞이므로 작게 보이는 먼 책상에는 쓰지 않는다. */
        private fun name(s: Shown) {
            val seats = s.tile.names.size
            if (seats == 0) return
            val density = activity.resources.displayMetrics.density
            for ((i, name) in s.tile.names.withIndex()) {
                val at = (i + 0.5f) / seats
                val center = spot(s.tile, at, 0.5f) ?: continue
                val near = spot(s.tile, at, 0f) ?: continue
                val back = spot(s.tile, at, 1f) ?: continue
                val left = spot(s.tile, i.toFloat() / seats, 0.5f) ?: continue
                val right = spot(s.tile, (i + 1f) / seats, 0.5f) ?: continue
                val size = min(hypot(near[0] - back[0], near[1] - back[1]) * 0.8f, hypot(right[0] - left[0], right[1] - left[1]) / (name.length * 0.62f))
                if (size < 14 * density) continue
                names.draw(name, center[0], center[1], min(size, 30 * density), width, height, s.shown)
            }
        }

        /** 모델이 쉬고 있으면 지금 장면을 줄여서 넘긴다. */
        private fun ask(frame: Frame) {
            if (!reader.idle) {
                val picture = reader.take(pixels) ?: return
                busy = true
                worker.execute {
                    try {
                        look(picture)
                    } catch (e: Exception) {
                        Log.e(TAG, "장면을 보다가 멈췄다", e)
                    } finally {
                        busy = false
                    }
                }
            } else if (!busy && detector != null) {
                part = Part.entries[(part.ordinal + 1) % Part.entries.size]
                reader.start(frame.camera, picture.texture, part, frame.timestamp)
                glViewport(0, 0, width, height)
            }
        }

        private fun lookForFloor(session: Session, camera: Float) {
            floor = session.getAllTrackables(Plane::class.java)
                .filter { it.type == Plane.Type.HORIZONTAL_UPWARD_FACING && it.trackingState == TrackingState.TRACKING && it.subsumedBy == null }
                .filter { it.extentX * it.extentZ > 0.6f && camera - it.centerPose.ty() in 1.0f..2.1f }
                .minOfOrNull { it.centerPose.ty() } ?: floor
        }

        // 여기부터는 모델 스레드다.

        private val gray = ByteArray(SIZE * SIZE)
        private var room = RoomMap()
        private var guide = ScanGuide()
        private var looks = 0

        private fun look(picture: Picture) {
            if (restart) {
                restart = false
                room = RoomMap()
                guide = ScanGuide()
                looks = 0
                tiles = emptyList()
            }
            val began = SystemClock.elapsedRealtimeNanos()
            if (looks < 12 || looks % 5 == 0) {
                for (i in gray.indices) gray[i] = picture.pixels[i * 4 + 1]
                room.see(picture.look, gray, SIZE, SIZE)
            }
            looks++
            val turned = SystemClock.elapsedRealtimeNanos()
            val found = checkNotNull(detector).see(picture.pixels)
            val seen = SystemClock.elapsedRealtimeNanos()
            floor?.let { room.floorAt(it.toDouble()) }
            room.add(picture.look, found.mapNotNull { picture.boxOf(it) })
            val plan = room.plan()
            val here = plan.fix(picture.look)
            guide.saw(here)
            val guidance = guide.check(plan, here)
            val layout = plan.grid?.toLayout(guidance.blank)
            tiles = tilesOf(plan, guidance, layout)
            val sure = plan.desks.count { it.sure }
            tell {
                it.copy(aim = guidance.aim, layout = layout, inView = inView(plan, here), checking = plan.desks.size - sure)
            }
            val done = SystemClock.elapsedRealtimeNanos()
            watcher?.seen(picture, found, floor, room, plan)

            val map = room.desks
            note.value = "%s 방향 %dms 찾기 %dms 자리 %dms, 책상 %d/%d, 어긋남 %.4f(%.0fpx), 상판 %.2fm 앞뒤 %.2fm 방향 %.1f도(%.1f) 바닥 %s, %s".format(
                picture.part, (turned - began) / 1_000_000, (seen - turned) / 1_000_000, (done - seen) / 1_000_000, sure, plan.desks.size,
                map.mismatch, map.mismatch * 1920 / (2 * picture.look.tanX) * if (picture.part == Part.WHOLE) 1.0 else 0.56,
                plan.height, plan.depth, degrees(plan.turn), room.axis.clarity, floor?.let { "%.2f".format(it) } ?: "모름", guidance.aim,
            )
            Log.d(TAG, note.value)
        }

        /** 지금 카메라에 가운데가 보이는 책상의 (줄, 칸). */
        private fun inView(plan: RoomPlan, look: Look): Set<Pair<Int, Int>> {
            val here = look.turned(plan.turn)
            return plan.grid?.cells.orEmpty().filter { cell ->
                val desk = cell.desk ?: return@filter false
                val at = here.show(desk.u, desk.v, desk.width, plan.depth, plan.height) ?: return@filter false
                at.right > -here.tanX && at.left < here.tanX && at.top < here.tanY && at.top > -here.tanY
            }.mapTo(HashSet()) { it.row to it.col }
        }

        private fun tilesOf(plan: RoomPlan, guidance: Guidance, layout: ClassroomLayout?): List<DeskTile> {
            fun tile(id: Int, u: Double, v: Double, width: Double, kind: TileKind, names: List<String> = emptyList()): DeskTile {
                // 가까운 왼쪽 모서리를 ARCore 좌표 (a, 높이, -b)로 되돌린다.
                val (a, b) = plan.floor(u - width / 2, v - plan.depth)
                return DeskTile(id, a.toFloat(), plan.rawHeight.toFloat(), (-b).toFloat(), plan.rawTurn.toFloat(), width.toFloat(), plan.depth.toFloat(), kind, names)
            }
            val names = layout?.seats().orEmpty().groupBy({ it.desk.row to it.desk.col }, { it.id })
            val cells = plan.grid?.cells.orEmpty()
            val shares = HashMap<Int, Int>()
            val found = cells.mapNotNull { cell ->
                val desk = cell.desk ?: return@mapNotNull null
                // 묶여 잡힌 책상은 칸마다 따로 그린다.
                val share = shares.merge(desk.id, 1, Int::plus) ?: 1
                tile(desk.id * 8 + share, cell.u + desk.nudgeU, cell.v + desk.nudgeV, cell.drawn, TileKind.FOUND, names[cell.row to cell.col].orEmpty())
            }
            // 눈앞의 책상에는 바로 칸을 깔고, 이름은 구조도에 자리가 정해지면 쓴다.
            val loose = plan.loose.map { tile(it.id * 8, it.u + it.nudgeU, it.v + it.nudgeV, it.width, TileKind.FOUND) }
            // 못 찾은 자리에도 책상이 있다고 보고 똑같이 깐다. 그 자리에 확인하는 중인 책상이 있으면 거기에 맞춘다.
            val taken = plan.loose.toMutableSet()
            val filled = cells.filter { it.desk == null && it.row to it.col !in guidance.blank }.mapNotNull { c ->
                val near = plan.desks.filter { !it.sure }.minByOrNull { hypot(it.u - c.u, it.v - c.v) }?.takeIf { hypot(it.u - c.u, it.v - c.v) < 0.5 }
                if (near != null && !taken.add(near)) return@mapNotNull null
                tile(-1 - c.row * 100 - c.col, near?.u ?: c.u, near?.v ?: c.v, c.width, TileKind.FOUND, names[c.row to c.col].orEmpty())
            }
            // 확실한데도 구조도에 들지 못한 것은 창가 선반이나 교탁이라 그리지 않는다.
            val checking = plan.desks.filter { !it.sure && it !in taken }.map { tile(it.id * 8, it.u + it.nudgeU, it.v + it.nudgeV, it.width, TileKind.CHECKING) }
            return found + loose + filled + checking
        }
    }
}

/** 책상이 이만큼(m) 안에 들어오면 빛낸다. */
private const val GLOW_WITHIN = 4f

/** 책상을 찾은 자리와, 빛나기 시작한 뒤 지난 시간(초). */
private class Spot(var x: Float, var z: Float) {
    var near = false
    var age = 0f

    /** 바로 밝아져 1.2초쯤 켜져 있다가 천천히 스러진다. */
    val light get() = if (age < 0.15f) age / 0.15f else ((2.6f - age) / 1.3f).coerceIn(0f, 1f)
}

/** 화면에 나타난 칸 하나. */
private class Shown(start: DeskTile) {
    var tile = start
        private set
    var shown = 0f
        private set
    var spot: Spot? = null

    /** 상판 한가운데의 (x, z). */
    fun middle(): Pair<Float, Float> {
        val c = cos(tile.heading)
        val s = sin(tile.heading)
        return tile.x + tile.width / 2 * c + tile.depth / 2 * s to tile.z + tile.width / 2 * s - tile.depth / 2 * c
    }

    /** [step]초 동안 목표 자리로 다가간다. 목표가 없으면 옅어지고, 다 옅어지면 true를 돌려준다. */
    fun follow(goal: DeskTile?, step: Float): Boolean {
        shown = (shown + step * if (goal == null) -4f else 5f).coerceIn(0f, 1f)
        if (goal == null) return shown <= 0f
        val by = 1 - Math.exp(-step / 0.12).toFloat()
        fun near(now: Float, to: Float) = now + (to - now) * by
        tile = DeskTile(
            goal.id, near(tile.x, goal.x), near(tile.y, goal.y), near(tile.z, goal.z), near(tile.heading, goal.heading),
            near(tile.width, goal.width), near(tile.depth, goal.depth), goal.kind, goal.names,
        )
        return false
    }

    fun farFrom(x: Float, z: Float) = (tile.x - x) * (tile.x - x) + (tile.z - z) * (tile.z - z)
}

/** 모델이 찾은 상자를 앞쪽 거리로 나눈 값으로 바꾼다. 책상이 아니거나 위가 잘려 쓸 수 없으면 null이다. */
internal fun Picture.boxOf(found: Detection): SeenBox? {
    if (!found.isDesk) return null
    val area = found.area
    val left = (2 * area.left - 1) * look.tanX
    val right = (2 * area.right - 1) * look.tanX
    val top = (1 - 2 * area.top) * look.tanY
    val bottom = (1 - 2 * area.bottom) * look.tanY
    val middle = (top + max(bottom, top - (right - left))) / 2
    if (area.top < 0.006f || isOutside((left + right) / 2, top)) return null
    return SeenBox(
        left, right, top,
        cutLeft = area.left < 0.006f || isOutside(left - 0.01 * look.tanX, middle),
        cutRight = area.right > 0.994f || isOutside(right + 0.01 * look.tanX, middle),
        score = found.score.toDouble(),
    )
}

/** 테두리가 매끄러운 화면을 먼저 고르고, 없으면 보통 화면을 고른다. */
private fun smoothest(egl: EGL10, display: EGLDisplay): EGLConfig {
    for (samples in intArrayOf(4, 0)) {
        val wanted = intArrayOf(
            EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_RENDERABLE_TYPE, 0x40, EGL10.EGL_SAMPLES, samples, EGL10.EGL_NONE,
        )
        val found = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (egl.eglChooseConfig(display, wanted, found, 1, count) && count[0] > 0) return checkNotNull(found[0])
    }
    error("쓸 수 있는 화면 설정이 없습니다.")
}
