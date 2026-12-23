package com.nyangi.proctor.debug

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nyangi.proctor.capture.CaptureSession
import com.nyangi.proctor.capture.readPhoto
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.detect.Detection
import com.nyangi.proctor.detect.PhotoDeskRecognizer
import com.nyangi.proctor.layout.facingFront
import com.nyangi.proctor.layout.photoPose
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// 색과 모양은 app/DESIGN.md를 따른다.
private val Paper = Color(0xFFFFFFFF)
private val Tint = Color(0xFFFDEEF0)
private val Line = Color(0xFFE0697C)
private val Print = Color(0xFF8A3F4C)
private val Ink = Color(0xFF17151A)
private val Control = RoundedCornerShape(8.dp)

/** 휴대폰에서 촬영과 책상 인식만 따로 시험하는 화면. 디버그판에만 있다. */
class DeskTrialActivity : ComponentActivity() {
    private val trial: DeskTrial by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { TrialScreen(trial) }
    }
}

class SeenPhoto(val image: ImageBitmap, val found: List<Detection>)

class DeskTrial(app: android.app.Application) : AndroidViewModel(app) {
    val camera = CaptureSession(app)
    private var recognizer = PhotoDeskRecognizer(app)

    var photos by mutableStateOf(emptyList<CapturedPhoto>())
        private set
    var seen by mutableStateOf(emptyList<SeenPhoto>())
        private set
    var layout by mutableStateOf<ClassroomLayout?>(null)
        private set
    var message by mutableStateOf("왼쪽, 가운데, 오른쪽을 30도씩 돌려 찍습니다.")
        private set
    var working by mutableStateOf(false)
        private set
    var tiles by mutableIntStateOf(1)
        private set

    /** 0이면 스스로 정한다. */
    var rows by mutableIntStateOf(0)
    var cols by mutableIntStateOf(0)

    fun take() = work {
        show(photos + camera.take())
    }

    /** 앞서 찍어 둔 사진 가운데 마지막 세 장. PC에서 넣어 준 사진도 이걸로 시험한다. */
    fun reopen() = work {
        val saved = withContext(Dispatchers.IO) {
            camera.folder.listFiles { f -> f.extension == "jpg" }.orEmpty().sortedBy { it.name }.mapNotNull(::readPhoto).takeLast(3)
        }
        show(saved)
    }

    fun clear() {
        photos = emptyList()
        seen = emptyList()
        layout = null
        message = "다시 찍습니다."
    }

    fun changeTiles() {
        tiles = if (tiles == 1) 2 else 1
        recognizer = PhotoDeskRecognizer(getApplication(), tiles)
    }

    fun find() = work {
        val start = SystemClock.elapsedRealtime()
        val detected = recognizer.detect(photos)
        val looked = SystemClock.elapsedRealtime()
        seen = withContext(Dispatchers.IO) { photos.mapIndexed { i, p -> SeenPhoto(thumbnail(p.path), detected[i].found) } }
        val counts = detected.joinToString { d -> "책상 ${d.found.count { it.isDesk }}·의자 ${d.found.count { !it.isDesk }}" }
        message = "$counts, 찾기 ${looked - start}ms"
        layout = null
        val solving = SystemClock.elapsedRealtime()
        layout = recognizer.recognize(photos, rows.takeIf { it > 0 }, cols.takeIf { it > 0 })
        message += ", 계산 ${SystemClock.elapsedRealtime() - solving}ms"
        Log.i(TAG, "$message $layout")
    }

    private fun show(next: List<CapturedPhoto>) {
        photos = next
        seen = emptyList()
        layout = null
        val directions = facingFront(next.map { photoPose(it.rotation) }).map { p ->
            "${(p.yaw * 180 / PI).roundToInt()}°/${(asin(p.forward[2]) * 180 / PI).roundToInt()}°"
        }
        message = "사진 ${next.size}장, 방향(좌우/위아래) ${directions.joinToString()}, 화각 ${next.lastOrNull()?.fovDeg?.roundToInt() ?: "-"}°"
        Log.i(TAG, message)
    }

    private fun work(block: suspend () -> Unit) {
        if (working) return
        working = true
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "시험 실패", e)
                message = "$message\n${e.message ?: e}"
            } finally {
                working = false
            }
        }
    }

    override fun onCleared() = camera.close()

    private companion object {
        const val TAG = "DeskTrial"
    }
}

private fun thumbnail(path: String): ImageBitmap {
    val bitmap = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = 4 })
    val turn = when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { setRotate(turn) }, true).asImageBitmap()
}

@Composable
private fun TrialScreen(trial: DeskTrial) {
    Row(Modifier.fillMaxSize().background(Paper).safeDrawingPadding().padding(12.dp), Arrangement.spacedBy(12.dp)) {
        if (trial.seen.isEmpty()) {
            trial.camera.Preview(Modifier.weight(1f).fillMaxHeight())
        } else {
            Row(Modifier.weight(1f).fillMaxHeight().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                trial.seen.forEach { PhotoWithBoxes(it) }
            }
        }
        Column(Modifier.weight(.8f).fillMaxHeight().verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            Label(if (trial.working) "처리하는 중" else trial.message, Ink)
            trial.layout?.let { Grid(it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Counter("줄", trial.rows, Modifier.weight(1f)) { trial.rows = it }
                Counter("칸", trial.cols, Modifier.weight(1f)) { trial.cols = it }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Action("지우기", !trial.working && trial.photos.isNotEmpty(), Modifier.weight(1f), trial::clear)
                Action("지난 사진", !trial.working, Modifier.weight(1f), trial::reopen)
                Action(if (trial.tiles == 1) "통째로" else "나눠서", !trial.working, Modifier.weight(1f), trial::changeTiles)
            }
            Action("책상 찾기", !trial.working && trial.photos.isNotEmpty(), Modifier.fillMaxWidth(), trial::find)
            Button(
                onClick = trial::take,
                enabled = !trial.working && trial.seen.isEmpty(),
                shape = Control,
                colors = ButtonDefaults.buttonColors(Ink, Paper, Tint, Print),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("찍기 (${trial.photos.size}장)", fontSize = 16.sp, fontWeight = FontWeight.Medium) }
        }
    }
}

/** 구조도 계산에는 책상(굵은 선)을 쓴다. 의자(가는 선)는 책상이 거의 안 잡혔을 때만 쓴다. */
@Composable
private fun PhotoWithBoxes(photo: SeenPhoto) {
    val image = photo.image
    Canvas(Modifier.fillMaxHeight().aspectRatio(image.width.toFloat() / image.height, matchHeightConstraintsFirst = true)) {
        drawImage(image, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
        for (d in photo.found) {
            val topLeft = Offset(d.area.left * size.width, d.area.top * size.height)
            val box = Size(d.area.width * size.width, d.area.height * size.height)
            drawRect(Paper, topLeft, box, style = Stroke((if (d.isDesk) 5 else 3).dp.toPx()))
            drawRect(if (d.isDesk) Ink else Line, topLeft, box, style = Stroke((if (d.isDesk) 3 else 1).dp.toPx()))
        }
    }
}

/** 교탁이 아래쪽이다. 점선은 못 찾은 칸이고, 빈 틈은 통로다. */
@Composable
private fun Grid(layout: ClassroomLayout) {
    val missing = layout.desks.count { !it.found }
    Label("${layout.rows}줄 ${layout.cols}칸, 못 찾은 칸 $missing, 책상마다 ${layout.desks.map { it.seats }.distinct().sorted().joinToString()}명", Print)
    val across = layout.cols + layout.aisles.size * .5f
    Canvas(Modifier.fillMaxWidth().aspectRatio(max(1f, across / (layout.rows * .7f)))) {
        val unit = minOf(size.width / across, size.height / (layout.rows * .7f))
        for (desk in layout.desks) {
            val x = desk.col + layout.aisles.count { it < desk.col } * .5f
            val y = (layout.rows - 1 - desk.row) * .7f
            val dash = if (desk.found) null else PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
            val topLeft = Offset((x + .1f) * unit, (y + .1f) * unit)
            val box = Size(.8f * unit, .5f * unit)
            if (desk.found) drawRect(Tint, topLeft, box)
            drawRect(Line, topLeft, box, style = Stroke(1.5.dp.toPx(), pathEffect = dash))
        }
    }
    Label("교탁", Print)
}

@Composable
private fun Counter(name: String, value: Int, modifier: Modifier, change: (Int) -> Unit) {
    Row(modifier, Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
        Action("−", value > 0, Modifier.weight(1f)) { change(value - 1) }
        Label("$name ${if (value == 0) "자동" else value}", Ink)
        Action("+", value < 20, Modifier.weight(1f)) { change(value + 1) }
    }
}

@Composable
private fun Action(name: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = Control,
        border = BorderStroke(1.dp, if (enabled) Ink else Line),
        colors = ButtonDefaults.outlinedButtonColors(Paper, Ink, Tint, Print),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(4.dp),
        modifier = modifier.heightIn(min = 48.dp),
    ) { Text(name, fontSize = 14.sp, fontWeight = FontWeight.Medium) }
}

@Composable
private fun Label(text: String, color: Color) = Text(text, color = color, fontSize = 14.sp, lineHeight = 20.sp)
