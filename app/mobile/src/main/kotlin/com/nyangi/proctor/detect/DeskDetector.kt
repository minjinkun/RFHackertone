package com.nyangi.proctor.detect

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val MODEL = "dfine_s_obj365.onnx"
private const val SIZE = 640

/**
 * D-FINE S 모델로 사진에서 책상과 의자를 찾는다. 메모리를 많이 쓰므로 다 쓰면 바로 닫는다.
 *
 * tilesPerSide가 2 이상이면 사진을 나눠 한 번씩 더 본다. 느려지는 대신 작은 책상을 더 찾는다.
 */
class DeskDetector(context: Context, private val tilesPerSide: Int = 1, private val threshold: Float = 0.3f) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val session: OrtSession = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(min(4, Runtime.getRuntime().availableProcessors()))
        environment.createSession(context.readModel(), options)
    }
    private val input: FloatBuffer = ByteBuffer.allocateDirect(3 * SIZE * SIZE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val pixels = IntArray(SIZE * SIZE)

    fun detect(path: String): PhotoDetections {
        val tiles = tiles(tilesPerSide)
        val photo = readUpright(path, shortSide = (SIZE / tiles.last().width).roundToInt())
        val found = tiles.flatMap { run(photo, it) }
        return PhotoDetections(photo.width, photo.height, mergeSame(found)).also { photo.recycle() }
    }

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
        return OnnxTensor.createTensor(environment, input, longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use { tensor ->
            session.run(mapOf("pixel_values" to tensor)).use { result ->
                fun output(name: String) = (result.get(name).get() as OnnxTensor).floatBuffer.let { FloatArray(it.remaining()).also(it::get) }
                decode(output("logits"), output("pred_boxes"), tile, threshold)
            }
        }
    }

    override fun close() = session.close()
}

/** 앱 메모리에 올리지 않고 파일을 그대로 넘긴다. 모델은 압축하지 않고 앱에 넣는다. */
private fun Context.readModel(): ByteBuffer = assets.openFd(MODEL).use { file ->
    FileInputStream(file.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, file.startOffset, file.declaredLength)
}

/** 사진을 바로 세워 읽는다. 짧은 변이 [shortSide]보다 작아지지 않는 데까지 줄인다. */
private fun readUpright(path: String, shortSide: Int): Bitmap {
    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, size)
    val sample = Integer.highestOneBit(max(1, min(size.outWidth, size.outHeight) / shortSide))
    val bitmap = checkNotNull(BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })) { "사진을 읽지 못했습니다: $path" }
    val turn = when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> return bitmap
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { setRotate(turn) }, true)
}
