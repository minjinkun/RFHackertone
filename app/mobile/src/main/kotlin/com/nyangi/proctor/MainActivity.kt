package com.nyangi.proctor

import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nyangi.proctor.capture.CaptureSession
import com.nyangi.proctor.data.BoardWatch
import com.nyangi.proctor.data.CheckMemory
import com.nyangi.proctor.data.StepSensor
import com.nyangi.proctor.data.knownRooms
import com.nyangi.proctor.detect.PhotoDeskRecognizer
import com.nyangi.proctor.live.LiveScanner
import com.nyangi.proctor.ui.NyangiApp
import java.io.File
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: AppViewModel by viewModels {
        viewModelFactory {
            initializer {
                val saved = getSharedPreferences("proctor", MODE_PRIVATE)
                val checks = CheckMemory(saved)
                val board = BoardWatch(applicationContext, checks::baseline)
                AppViewModel(
                    saved = saved,
                    camera = CaptureSession(applicationContext),
                    recognizer = PhotoDeskRecognizer(applicationContext),
                    meter = board,
                    board = board,
                    checks = checks,
                    stepping = StepSensor(applicationContext),
                    // PC에 꽂으면 꺼내 볼 수 있는 앱 폴더다. 저장하지 못해도 재는 일은 이어 간다.
                    keepWalk = { name, json -> runCatching { File(applicationContext.getExternalFilesDir("walks"), "$name.json").writeText(json) } },
                    known = knownRooms,
                    // 저장소에는 없는 파일이다. 없으면 서버 주소를 묻는다.
                    builtInServer = runCatching { applicationContext.assets.open("server.txt").use { it.readBytes().decodeToString().trim() } }.getOrNull()?.ifEmpty { null },
                    readExample = { name -> applicationContext.assets.open(name).use { it.readBytes().decodeToString() } },
                )
            }
        }
    }

    private var boardPlugged by mutableIntStateOf(0)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        noticeBoard(intent)
    }

    private fun noticeBoard(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) boardPlugged++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) noticeBoard(intent)
        val board = model.board
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { board?.run() } }
        setContent {
            val setup by model.setup.collectAsStateWithLifecycle()
            val monitor by model.monitor.collectAsStateWithLifecycle()
            val survey by model.survey.collectAsStateWithLifecycle()
            val check by model.check.collectAsStateWithLifecycle()
            val watching = monitor != null || board?.plugged == true
            LaunchedEffect(watching) {
                // 시험 내내 켜 두는 화면이라 감독 중에는 저절로 꺼지지 않게 한다.
                if (watching) window.addFlags(KEEP_ON) else window.clearFlags(KEEP_ON)
            }
            NyangiApp(setup, monitor, model, survey, check.takeIf { model.canCheck }, newScan = { LiveScanner(this) }, board, boardPlugged) { modifier ->
                model.camera.Preview(modifier)
            }
        }
    }

    private companion object {
        const val KEEP_ON = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    }
}
