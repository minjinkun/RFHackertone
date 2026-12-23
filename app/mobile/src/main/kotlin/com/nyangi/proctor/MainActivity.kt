package com.nyangi.proctor

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.ui.NyangiApp

class MainActivity : ComponentActivity() {
    private val model: AppViewModel by viewModels {
        viewModelFactory {
            initializer {
                AppViewModel(
                    saved = getSharedPreferences("proctor", MODE_PRIVATE),
                    camera = NoCamera,
                    recognizer = NoRecognizer,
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
            val watching = monitor != null
            LaunchedEffect(watching) {
                // 시험 내내 켜 두는 화면이라 감독 중에는 저절로 꺼지지 않게 한다.
                if (watching) window.addFlags(KEEP_ON) else window.clearFlags(KEEP_ON)
            }
            NyangiApp(setup, monitor, model) { modifier -> model.camera.Preview(modifier) }
        }
    }

    private companion object {
        const val KEEP_ON = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    }
}

// 책상 구조 인식 세션의 구현이 합쳐지면 바꾼다.
private object NoCamera : PhotoCamera {
    @Composable
    override fun Preview(modifier: Modifier) = Unit

    override suspend fun take(): CapturedPhoto = throw UnsupportedOperationException()
}

private object NoRecognizer : DeskRecognizer {
    override suspend fun recognize(photos: List<CapturedPhoto>, rows: Int?, cols: Int?): ClassroomLayout =
        throw UnsupportedOperationException()
}
