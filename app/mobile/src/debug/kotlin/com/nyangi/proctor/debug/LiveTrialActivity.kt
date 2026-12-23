package com.nyangi.proctor.debug

import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nyangi.proctor.live.LiveScanner
import com.nyangi.proctor.live.attachLog
import com.nyangi.proctor.live.numbers
import kotlinx.coroutines.delay

/**
 * 실시간 책상 인식만 시험하는 화면. 켜 있는 동안 카메라 장면과 센서를 모두 담는다. 디버그판에만 있다.
 * 담아 둔 것을 다시 보려면 adb로 "play"에 파일 경로를 넣어 켠다.
 */
class LiveTrialActivity : ComponentActivity() {
    private lateinit var scanner: LiveScanner
    private var log: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val play = intent.getStringExtra("play")
        scanner = LiveScanner(this)
        log = scanner.attachLog(this, play)
        setContent {
            val state by scanner.state.collectAsState()
            val note by scanner.numbers.collectAsState()
            val seconds by produceState(0L) {
                val began = SystemClock.elapsedRealtime()
                while (true) {
                    value = (SystemClock.elapsedRealtime() - began) / 1000
                    delay(500)
                }
            }
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                scanner.View(Modifier.fillMaxSize())
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), Arrangement.SpaceBetween) {
                    val now = when {
                        state.blocked != null -> "문제: ${state.blocked}"
                        !state.ready -> "모델 준비 중"
                        state.lost != null -> "자리 찾는 중: ${state.lost}"
                        else -> "${state.aim}, 책상 ${state.layout?.desks?.count { it.found } ?: 0}개, 확인 중 ${state.checking}개"
                    }
                    Text(
                        "${if (play == null) "담는 중" else "다시 보는 중"} ${seconds}초, $now",
                        Modifier.background(Color.Black.copy(alpha = 0.65f)).padding(8.dp), color = Color.White, fontSize = 20.sp,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) {
                        Button(::finish) { Text("끝내기") }
                        Text(note, Modifier.background(Color.Black.copy(alpha = 0.65f)).padding(6.dp), color = Color.White, fontSize = 12.sp)
                    }
                }
            }
        }
    }

    /** 강의실마다 따로 담기게, 화면을 떠나면 끝낸다. */
    override fun onStop() {
        super.onStop()
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        log?.close()
    }
}
