package com.nyangi.proctor.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * 사진을 바로 세우려면 시계 방향으로 돌려야 하는 각도.
 *
 * 카메라는 휴대폰을 [assumed]로 들었다고 보고 [turn]을 알려 줬는데, 찍힌 순간에는 [actual]이었을 때 고친 값이다.
 * 둘 다 uprightQuarter의 번호다.
 */
internal fun correctedTurn(turn: Int, assumed: Int, actual: Int) = Math.floorMod(turn + 90 * (assumed - actual), 360)

/** 화질이 떨어지지 않게 사진은 그대로 두고, 돌려야 하는 각도만 파일에 적는다. */
internal fun writeUpright(file: File, jpeg: ByteArray, turn: Int) {
    file.writeBytes(jpeg)
    val orientation = when (turn) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }
    ExifInterface(file.path).apply {
        setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
        saveAttributes()
    }
}

/** 사진을 바로 세워 읽는다. 짧은 변이 [shortSide]보다 작아지지 않는 데까지 줄인다. */
internal fun readUpright(path: String, shortSide: Int): Bitmap {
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
