package com.nyangi.proctor

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nyangi.proctor.capture.CaptureSession
import com.nyangi.proctor.data.CheckMemory
import com.nyangi.proctor.data.PhoneSignalMeter
import com.nyangi.proctor.data.knownRooms
import com.nyangi.proctor.detect.PhotoDeskRecognizer
import com.nyangi.proctor.live.LiveScanner
import com.nyangi.proctor.ui.NyangiApp

class MainActivity : ComponentActivity() {
    private val model: AppViewModel by viewModels {
        viewModelFactory {
            initializer {
                val saved = getSharedPreferences("proctor", MODE_PRIVATE)
                val checks = CheckMemory(saved)
                AppViewModel(
                    saved = saved,
                    camera = CaptureSession(applicationContext),
                    recognizer = PhotoDeskRecognizer(applicationContext),
                    meter = PhoneSignalMeter(applicationContext, checks.deviceKeys),
                    checks = checks,
                    known = knownRooms,
                    // 저장소에는 없는 파일이다. 없으면 서버 주소를 묻는다.
                    builtInServer = runCatching { applicationContext.assets.open("server.txt").use { it.readBytes().decodeToString().trim() } }.getOrNull()?.ifEmpty { null },
                    readExample = { name -> applicationContext.assets.open(name).use { it.readBytes().decodeToString() } },
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val setup by model.setup.collectAsStateWithLifecycle()
            val monitor by model.monitor.collectAsStateWithLifecycle()
            val survey by model.survey.collectAsStateWithLifecycle()
            val check by model.check.collectAsStateWithLifecycle()
            val watching = monitor != null
            LaunchedEffect(watching) {
                // 시험 내내 켜 두는 화면이라 감독 중에는 저절로 꺼지지 않게 한다.
                if (watching) window.addFlags(KEEP_ON) else window.clearFlags(KEEP_ON)
            }
            NyangiApp(setup, monitor, model, survey, check, newScan = { LiveScanner(this) }) { modifier ->
                model.camera.Preview(modifier)
            }
        }
    }

    private companion object {
        const val KEEP_ON = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    }
}
