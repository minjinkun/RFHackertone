package com.nyangi.proctor.live

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import com.nyangi.proctor.detect.Detection
import com.nyangi.proctor.detect.SIZE
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 본 장면 하나의 기록. PC에서 똑같이 다시 계산해 볼 수 있을 만큼 적는다. */
@Serializable
data class LookNote(
    val at: Long, val part: String, val file: String,
    val a: Double, val b: Double, val h: Double, val yaw: Double, val pitch: Double, val tanX: Double, val tanY: Double,
    /** 왼쪽, 위, 오른쪽, 아래(0~1), 점수, 책상이면 1. */
    val found: List<List<Float>>,
    /** 책상으로 쓴 상자. 왼쪽, 오른쪽, 위, 왼쪽 잘림, 오른쪽 잘림, 점수. */
    val boxes: List<List<Double>>,
    val turn: Double, val height: Double, val depth: Double, val mismatch: Double,
    /** u, v, 폭, 확실하면 1. */
    val desks: List<List<Double>>,
    /** ARCore가 찾은 바닥의 높이. */
    val floor: Float? = null,
)

/**
 * 실시간 인식이 본 장면을 앱 전용 폴더에 남긴다. 강의실에서 한 번 훑은 것을 PC에서 여러 번 다시 풀어 보려는 것이다.
 * 얼굴이 나올 수 있으니 시험이 끝나면 지운다.
 */
internal class LookLog(parent: File) : LookWatcher, AutoCloseable {
    val folder = File(parent, "live_${System.currentTimeMillis()}").apply { mkdirs() }
    private val lines = File(folder, "looks.jsonl").bufferedWriter()
    private val writer = Executors.newSingleThreadExecutor()
    private var count = 0

    override fun seen(picture: Picture, found: List<Detection>, floor: Float?, room: RoomMap, plan: RoomPlan) {
        val name = "%04d.jpg".format(count++)
        val look = picture.look
        val note = LookNote(
            picture.at, picture.part.name, name, look.a, look.b, look.h, look.yaw, look.pitch, look.tanX, look.tanY,
            found.map { listOf(it.area.left, it.area.top, it.area.right, it.area.bottom, it.score, if (it.isDesk) 1f else 0f) },
            found.mapNotNull(picture::boxOf).map { listOf(it.left, it.right, it.top, if (it.cutLeft) 1.0 else 0.0, if (it.cutRight) 1.0 else 0.0, it.score) },
            plan.turn, plan.height, plan.depth, room.desks.mismatch,
            plan.desks.map { listOf(it.u, it.v, it.width, if (it.sure) 1.0 else 0.0) }, floor,
        )
        val copy = ByteBuffer.allocateDirect(picture.pixels.capacity())
        picture.pixels.rewind()
        copy.put(picture.pixels).flip()
        writer.execute {
            val image = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
            image.copyPixelsFromBuffer(copy)
            File(folder, name).outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            image.recycle()
            lines.appendLine(Json.encodeToString(note))
            lines.flush()
        }
    }

    override fun close() {
        writer.execute { lines.close() }
        writer.shutdown()
    }
}

/**
 * 이 인식이 보는 장면을 앱 전용 폴더에 모두 남긴다. 돌려준 것을 닫으면 그만 남긴다.
 * [play]가 있으면 카메라 대신 전에 담아 둔 것을 다시 본다. [all]이면 모델이 본 장면만이 아니라 카메라와 센서를 모두 담는다.
 */
fun LiveScanner.attachLog(context: Context, play: String? = null, all: Boolean = true): AutoCloseable {
    val log = LookLog(File(context.getExternalFilesDir(null) ?: context.filesDir, "live"))
    watcher = log
    if (play != null) playback = File(play) else if (all) tape = File(log.folder, "scene.mp4")
    return AutoCloseable {
        if (watcher === log) watcher = null
        log.close()
    }
}

/** 번호를 붙인 시험판에서는 앱의 실시간 스캔 화면도 본 장면을 남긴다. 앱이 켜질 때 가장 먼저 불린다. */
class KeepLooks : ContentProvider() {
    override fun onCreate(): Boolean {
        LiveScanner.keeper = { scanner, context -> scanner.attachLog(context, all = false) }
        return true
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}

/** 시험 화면에 띄울 수치. */
val LiveScanner.numbers: StateFlow<String> get() = note
