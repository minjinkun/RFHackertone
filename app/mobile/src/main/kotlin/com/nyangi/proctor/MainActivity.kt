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
import com.nyangi.proctor.data.PhoneSignalMeter
import com.nyangi.proctor.data.knownRooms
import com.nyangi.proctor.detect.PhotoDeskRecognizer
import com.nyangi.proctor.live.LiveScanner
import com.nyangi.proctor.ui.NyangiApp

class MainActivity : ComponentActivity() {
    private val model: AppViewModel by viewModels {
        viewModelFactory {
            initializer {
                AppViewModel(
                    saved = getSharedPreferences("proctor", MODE_PRIVATE),
                    camera = CaptureSession(applicationContext),
                    scan = LiveScanner(applicationContext),
                    recognizer = PhotoDeskRecognizer(applicationContext),
                    meter = PhoneSignalMeter(applicationContext),
                    known = knownRooms,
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
            val watching = monitor != null
            // 화면이 다시 만들어져도 찾던 책상을 잃지 않게 모델이 들고 있는다.
            val scan = model.scan
            LaunchedEffect(watching) {
                // 시험 내내 켜 두는 화면이라 감독 중에는 저절로 꺼지지 않게 한다.
                if (watching) window.addFlags(KEEP_ON) else window.clearFlags(KEEP_ON)
            }
            NyangiApp(setup, monitor, model, survey, scan) { modifier -> model.camera.Preview(modifier) }
        }
    }

    private companion object {
        const val KEEP_ON = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    }
}
