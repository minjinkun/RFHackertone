package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.SetupState

/** 앱 전체 화면. 이 함수의 인자는 MainActivity와 약속한 것이고, 안쪽은 UI 세션이 만든다. */
@Composable
fun NyangiApp(
    setup: SetupState,
    monitor: MonitorState?,
    actions: AppActions,
    cameraPreview: @Composable (Modifier) -> Unit,
) {
    Surface {
        val layout = setup.layout
        Text(
            "구조도 ${layout?.rows}줄 × ${layout?.cols}칸, 이벤트 ${monitor?.snapshot?.activeEvents?.size ?: 0}건",
            Modifier.safeDrawingPadding(),
        )
    }
}
