package com.nyangi.proctor.detect

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import com.nyangi.proctor.capture.readUpright
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.min
import kotlin.math.roundToInt

private const val MODEL = "dfine_s_obj365.onnx"
const val SIZE = 640

private val BRIGHTNESS = FloatArray(256) { it / 255f }

/**
 * D-FINE S 모델로 사진에서 책상과 의자를 찾는다. 메모리를 많이 쓰므로 다 쓰면 바로 닫는다.
 *
 * tilesPerSide가 2 이상이면 사진을 나눠 한 번씩 더 본다. 느려지는 대신 작은 책상을 더 찾는다.
 * 기본값은 실제 교실 사진 한 장으로 정했다. 제자리에 놓인 책상이 0.3에서 58%, 0.2에서 88%, 나눠 보면 97%였다.
 */
class DeskDetector(context: Context, private val tilesPerSide: Int = 2, private val threshold: Float = 0.2f) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val session: OrtSession = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(min(4, Runtime.getRuntime().availableProcessors()))
        environment.createSession(context.readModel(), options)
    }
    private val input: FloatBuffer = ByteBuffer.allocateDirect(3 * SIZE * SIZE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val pixels = IntArray(SIZE * SIZE)
    private val bytes = ByteArray(SIZE * SIZE * 4)
    private val colors = FloatArray(3 * SIZE * SIZE)

    fun detect(path: String): PhotoDetections {
        val tiles = tiles(tilesPerSide)
        val photo = readUpright(path, shortSide = (SIZE / tiles.last().width).roundToInt())
        val found = tiles.flatMap { run(photo, it) }
        return PhotoDetections(photo.width, photo.height, mergeSame(found)).also { photo.recycle() }
    }

    /** 이미 640x640으로 줄인 장면을 한 번 본다. 점마다 빨강, 초록, 파랑, 빈칸 순서로 1바이트씩이다. */
    fun see(rgba: ByteBuffer): List<Detection> {
        rgba.rewind()
        rgba.get(bytes)
        var at = 0
        for (color in 0..2) for (i in color until bytes.size step 4) colors[at++] = BRIGHTNESS[bytes[i].toInt() and 0xFF]
        input.clear()
        input.put(colors)
        input.flip()
        return mergeSame(infer(tiles(1).single()))
    }

    /** 나누지 않고 한 번만 본다. 실시간으로 네모를 띄울 때 쓴다. */
    fun glance(photo: Bitmap): List<Detection> = mergeSame(run(photo, tiles(1).single()))

    private fun run(photo: Bitmap, tile: Area): List<Detection> {
        val left = (tile.left * photo.width).roundToInt()
        val top = (tile.top * photo.height).roundToInt()
        val width = min(photo.width - left, (tile.width * photo.width).roundToInt())
        val height = min(photo.height - top, (tile.height * photo.height).roundToInt())
        // 모델은 비율을 무시하고 정사각형으로 줄인 사진으로 배웠다.
        val shrink = Matrix().apply { setScale(SIZE.toFloat() / width, SIZE.toFloat() / height) }
        val square = Bitmap.createBitmap(photo, left, top, width, height, shrink, true)
        square.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        if (square !== photo) square.recycle()

        input.clear()
        for (shift in intArrayOf(16, 8, 0)) for (p in pixels) input.put((p shr shift and 0xFF) / 255f)
        input.flip()
        return infer(tile)
    }

    private fun infer(tile: Area): List<Detection> =
        OnnxTensor.createTensor(environment, input, longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use { tensor ->
            session.run(mapOf("pixel_values" to tensor)).use { result ->
                fun output(name: String) = (result.get(name).get() as OnnxTensor).floatBuffer.let { FloatArray(it.remaining()).also(it::get) }
                decode(output("logits"), output("pred_boxes"), tile, threshold)
            }
        }

    override fun close() = session.close()
}

/** 앱 메모리에 올리지 않고 파일을 그대로 넘긴다. 모델은 압축하지 않고 앱에 넣는다. */
private fun Context.readModel(): ByteBuffer = assets.openFd(MODEL).use { file ->
    FileInputStream(file.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, file.startOffset, file.declaredLength)
}
