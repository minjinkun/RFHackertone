package com.nyangi.proctor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskScan
import com.nyangi.proctor.core.DeskScanState
import com.nyangi.proctor.core.ScanAim
import com.nyangi.proctor.core.ScanBlock
import com.nyangi.proctor.core.ScanLost
import com.nyangi.proctor.layout.problems

/** 추적을 잃거나 카메라를 쓸 수 없을 때 마지막으로 본 교실을 현재 결과로 채택하지 않는다. */
internal fun DeskScanState.draft(): ClassroomLayout? =
    layout?.takeIf { ready && blocked == null && lost == null && it.problems().isEmpty() }

internal fun DeskScanState.instruction(): String {
    blocked?.let {
        return when (it) {
            ScanBlock.UNSUPPORTED -> "이 기기는 AR을 지원하지 않아요. 사진으로 만들 수 있어요."
            ScanBlock.NEEDS_INSTALL -> "Google Play AR 서비스를 설치하거나 업데이트해 주세요."
            ScanBlock.CAMERA_BUSY -> "카메라를 쓰는 다른 앱을 닫고 다시 열어 주세요."
            ScanBlock.MODEL_UNAVAILABLE -> "책상 인식 모델을 열 수 없어요. 돌아가서 직접 만들어 주세요."
        }
    }
    if (!ready) return "카메라와 책상 인식을 준비하고 있어요"
    lost?.let {
        return when (it) {
            ScanLost.STARTING -> "교탁에서 앞줄을 비추며 옆으로 천천히 움직여 주세요"
            ScanLost.TOO_FAST -> "잠시 멈춰서 방금 본 곳을 다시 비춰 주세요"
            ScanLost.TOO_DARK -> "주변을 밝게 해 주세요"
            ScanLost.TOO_PLAIN -> "책상 모서리나 창틀이 보이도록 비춰 주세요"
        }
    }
    if (layout != null && layout.problems().isNotEmpty()) return "배치를 확인할 수 없어요. 사진으로 다시 시도해 주세요."
    return when (aim) {
        ScanAim.FIND_DESKS -> "앞줄부터 책상 전체가 보이게 비춰 주세요"
        ScanAim.LEFT -> "왼쪽을 더 비춰 주세요"
        ScanAim.RIGHT -> "오른쪽을 더 비춰 주세요"
        ScanAim.DOWN -> "카메라를 조금 내려 주세요"
        ScanAim.UP -> "카메라를 조금 올려 주세요"
        ScanAim.CLOSER -> "책상에 조금 더 다가가 주세요"
        ScanAim.HOLD -> "잠시 그대로 비춰 주세요"
        ScanAim.DONE -> "구조도에서 빠진 책상을 확인하세요"
    }
}

@Composable
internal fun LiveScanScreen(
    scanner: DeskScan,
    onClose: () -> Unit,
    onPhoto: () -> Unit,
    onApply: (ClassroomLayout) -> Unit,
) {
    val state by scanner.state.collectAsStateWithLifecycle()
    val draft = state.draft()
    Row(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Box(Modifier.weight(1f).fillMaxHeight()) { scanner.View(Modifier.fillMaxSize()) }
        Column(
            Modifier.widthIn(max = 268.dp).fillMaxHeight().background(Night)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClose) { Text("스캔 닫기") }
            Sentence(state.instruction(), style = MaterialTheme.typography.titleMedium)
            if (draft != null) {
                Hint("${draft.rows}줄 ${draft.cols}칸 · 책상 ${draft.desks.count { it.found }}개 · 확인 중 ${state.checking}개")
            }
            MainButton("구조도 검토하기", {
                scanner.state.value.draft()?.let(onApply)
            }, Modifier.fillMaxWidth(), enabled = draft != null)
            if (state.blocked != ScanBlock.MODEL_UNAVAILABLE) {
                SideButton("사진으로 만들기", onPhoto, Modifier.fillMaxWidth())
            }
            Text(
                buildAnnotatedString {
                    append("실시간 스캔은 Google Play AR 서비스(ARCore)를 사용합니다. ")
                    val link = LinkAnnotation.Url(
                        "https://policies.google.com/privacy?hl=ko",
                        TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline)),
                    )
                    withLink(link) { append("Google 개인정보처리방침") }
                },
                color = Dim, style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
