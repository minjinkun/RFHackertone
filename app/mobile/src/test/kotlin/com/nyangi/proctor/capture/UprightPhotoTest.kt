package com.nyangi.proctor.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.nyangi.proctor.detect.Area
import com.nyangi.proctor.detect.sightingOf
import com.nyangi.proctor.layout.photoPose
import com.nyangi.proctor.layout.uprightQuarter
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UprightPhotoTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val fov = 69f

    /**
     * 세계의 한 점을 찍어 저장하고 다시 읽은 다음, 사진 속 위치와 회전 행렬로 그 점의 방향을 되찾는다.
     * 휴대폰을 어느 쪽으로 들었든, 찍는 순간에 돌렸든 원래 방향이 나와야 한다.
     */
    @Test
    fun `saved photo and rotation matrix point to the same place`() {
        val mark = unit(doubleArrayOf(.55, .8, -.35))
        for (sensor in listOf(90, 270)) for (assumed in 0..3) for (actual in 0..3) {
            val rotation = held(actual, yaw = .4, pitch = -.2, roll = .05)
            assertEquals(actual, uprightQuarter(rotation))
            // CameraX가 뒤쪽 카메라에 쓰는 계산.
            val reported = Math.floorMod(sensor - 90 * assumed, 360)
            val file = folder.newFile()
            writeUpright(file, sensorImage(rotation, mark, sensor), correctedTurn(reported, assumed, actual))

            val photo = readUpright(file.path, 600)
            val name = "센서 $sensor, 예상 $assumed, 실제 $actual"
            assertEquals(name, actual % 2 == 1, photo.width > photo.height)
            val (u, v) = brightSpot(photo)
            val s = sightingOf(0, Area(u, v, u, v), photo.width, photo.height, fov)
            val pose = photoPose(rotation)
            val found = unit(DoubleArray(3) { s.left * pose.right[it] + s.top * pose.down[it] + pose.forward[it] })
            assertArrayEquals(name, mark, found, .01)
        }
    }

    @Test
    fun `note is deleted once its photo is gone`() {
        val kept = File(folder.root, "room_1.jpg").apply { writeText("") }
        val gone = File(folder.root, "room_2.jpg")
        val note = PhotoNote(List(9) { it / 8f }, 69f, 1, "phone", 2f)
        saveNote(kept, note)
        saveNote(gone, note)
        deleteOrphanNotes(folder.root)
        assertEquals(listOf("room_1.jpg", "room_1.json"), folder.root.list().orEmpty().sorted())
        assertEquals(note.rotation, readPhoto(kept)!!.rotation.toList())
        assertTrue(readPhoto(gone) == null)
    }

    /** [quarter]번 쪽을 위로 든 휴대폰의 회전 행렬. */
    private fun held(quarter: Int, yaw: Double, pitch: Double, roll: Double): FloatArray {
        val forward = doubleArrayOf(sin(yaw) * cos(pitch), cos(yaw) * cos(pitch), sin(pitch))
        val level = doubleArrayOf(cos(yaw), -sin(yaw), .0)
        val under = cross(forward, level)
        val right = DoubleArray(3) { cos(roll) * level[it] + sin(roll) * under[it] }
        val up = cross(right, forward)
        // 화면을 보는 사람 쪽에서 반시계로 돌린다.
        val a = quarter * PI / 2
        val x = DoubleArray(3) { cos(a) * right[it] + sin(a) * up[it] }
        val y = DoubleArray(3) { -sin(a) * right[it] + cos(a) * up[it] }
        return FloatArray(9) { (when (it % 3) { 0 -> x[it / 3]; 1 -> y[it / 3]; else -> -forward[it / 3] }).toFloat() }
    }

    /** 카메라 센서가 내놓는 그대로의 사진. 시계 방향으로 [sensor]도 돌리면 세로로 든 휴대폰에 맞는다. */
    private fun sensorImage(rotation: FloatArray, mark: DoubleArray, sensor: Int): ByteArray {
        val (dx, dy, dz) = List(3) { c -> (0..2).sumOf { rotation[it * 3 + c] * mark[it] } }
        val focal = 400 / tan(fov * PI / 360)
        val x = 300 + focal * dx / -dz
        val y = 400 - focal * dy / -dz
        val (rawX, rawY) = if (sensor == 90) y to 600 - x else 800 - y to x
        val image = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        Canvas(image).apply {
            drawColor(Color.BLACK)
            drawCircle(rawX.toFloat(), rawY.toFloat(), 8f, Paint().apply { color = Color.WHITE })
        }
        return ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
    }

    private fun brightSpot(photo: Bitmap): Pair<Float, Float> {
        val bright = (0 until photo.width * photo.height).filter { Color.red(photo.getPixel(it % photo.width, it / photo.width)) > 128 }
        assertTrue("표시가 사진 안에 있어야 한다", bright.isNotEmpty())
        val u = bright.map { it % photo.width }.average() + .5
        val v = bright.map { it / photo.width }.average() + .5
        return (u / photo.width).toFloat() to (v / photo.height).toFloat()
    }

    private fun cross(a: DoubleArray, b: DoubleArray) =
        doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    private fun unit(v: DoubleArray) = sqrt(v.sumOf { it * it }).let { n -> DoubleArray(3) { v[it] / n } }
}
