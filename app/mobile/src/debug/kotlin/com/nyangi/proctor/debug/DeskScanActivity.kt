package com.nyangi.proctor.debug

import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nyangi.proctor.capture.DeskScanner
import com.nyangi.proctor.capture.ScanHint
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.detect.PhotoDeskRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 실시간 스캔과 그 결과 구조도만 시험하는 화면. 디버그판에만 있다. */
class DeskScanActivity : ComponentActivity() {
    private val trial: ScanTrial by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { ScanScreen(trial) }
    }
}

class ScanTrial(app: Application) : AndroidViewModel(app) {
    val scanner = DeskScanner(app)
    private val recognizer = PhotoDeskRecognizer(app)
    private var frames = emptyList<CapturedPhoto>()

    var layout by mutableStateOf<ClassroomLayout?>(null)
        private set
    var message by mutableStateOf("")
        private set
    var working by mutableStateOf(false)
        private set
    var rows by mutableIntStateOf(0)
    var cols by mutableIntStateOf(0)

    fun start() = work {
        layout = null
        message = ""
        scanner.start()
    }

    fun finish() = work {
        frames = scanner.finish()
        solve()
    }

    fun again() = work { solve() }

    private suspend fun solve() {
        val began = SystemClock.elapsedRealtime()
        val counts = recognizer.detect(frames).map { d -> d.found.count { it.isDesk } }
        val looked = SystemClock.elapsedRealtime()
        layout = recognizer.recognize(frames, rows.takeIf { it > 0 }, cols.takeIf { it > 0 })
        message = "장면 ${frames.size}장(책상 ${counts.joinToString()}), 찾기 ${looked - began}ms, 계산 ${SystemClock.elapsedRealtime() - looked}ms"
        Log.i(TAG, "$message $layout")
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
                Log.e(TAG, "스캔 시험 실패", e)
                message = e.message ?: "$e"
            } finally {
                working = false
            }
        }
    }

    private companion object {
        const val TAG = "DeskScan"
    }
}

@Composable
private fun ScanScreen(trial: ScanTrial) {
    val state by trial.scanner.state.collectAsState()
    Row(Modifier.fillMaxSize().background(Paper).safeDrawingPadding().padding(12.dp), Arrangement.spacedBy(12.dp)) {
        trial.scanner.Preview(Modifier.weight(1.4f).fillMaxHeight())
        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            Text(
                when {
                    trial.working -> "구조도를 만드는 중"
                    !state.ready -> "준비하는 중"
                    state.hint == ScanHint.START -> "왼쪽 끝을 향하고 시작하세요"
                    state.hint == ScanHint.TURN_RIGHT -> "오른쪽으로 천천히 돌리세요"
                    state.hint == ScanHint.SLOWER -> "더 천천히 돌리세요"
                    else -> "충분합니다. 구조도를 만드세요"
                },
                color = Ink, fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold,
            )
            LinearProgressIndicator({ state.progress }, Modifier.fillMaxWidth(), color = Ink, trackColor = Tint)
            Label("지금 보이는 책상 ${state.desksInView}개, 남긴 장면 ${state.frames}장", Print)
            if (state.scanning) {
                Action("구조도 만들기", !trial.working && state.frames > 0, Modifier.fillMaxWidth(), trial::finish)
            } else {
                Action("시작", !trial.working && state.ready, Modifier.fillMaxWidth(), trial::start)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Counter("줄", trial.rows, Modifier.weight(1f)) { trial.rows = it }
                Counter("칸", trial.cols, Modifier.weight(1f)) { trial.cols = it }
            }
            if (trial.message.isNotEmpty()) Label(trial.message, Ink)
            trial.layout?.let {
                Action("줄·칸 수로 다시 계산", !trial.working, Modifier.fillMaxWidth(), trial::again)
                Grid(it)
            }
        }
    }
}
