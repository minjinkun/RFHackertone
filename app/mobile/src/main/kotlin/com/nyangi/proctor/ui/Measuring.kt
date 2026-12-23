package com.nyangi.proctor.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.nyangi.proctor.core.RoomCheck
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.scanPermissions
import kotlinx.coroutines.delay

// 신호를 재는 화면들이 함께 쓰는 것. 재는 장비를 바꾸면 이 파일의 말만 고친다.

/** 풀지 않으면 잴 수 없는 문제. Wi-Fi 검색 제한은 느려질 뿐이라 뺀다. */
val Set<ScanProblem>.blocking get() = this - ScanProblem.WIFI_THROTTLED

/** 재기 전에 풀 것이 있을 때의 큰 글자. 없으면 null. */
fun Set<ScanProblem>.readout() = when {
    ScanProblem.PERMISSION in this -> Readout("권한", request = "필요")
    blocking.isNotEmpty() -> Readout("설정", request = "필요")
    else -> null
}

fun Set<ScanProblem>.guide() =
    if (ScanProblem.PERMISSION in this) "권한을 허용해야 주변 신호를 잴 수 있습니다" else "아래의 것을 켜면 바로 잴 수 있습니다"

const val SLOW_WIFI = "Wi-Fi 검색이 제한돼 있어 오래 걸릴 수 있습니다. 개발자 옵션에서 끌 수 있습니다"

/** 점검하며 재는 동안 하는 말. 최소 시간이 지나면 왜 더 기다리는지 말한다. */
fun waitGuide(elapsed: Long) =
    if (elapsed < RoomCheck.LEAST_SECONDS) "이 자리에 가만히 서 있어 주세요. ${RoomCheck.LEAST_SECONDS}초 넘게 걸립니다"
    else "Wi-Fi 결과를 기다립니다. 길면 ${RoomCheck.MOST_SECONDS}초까지 걸립니다"

/** 재기 시작한 뒤 지난 시간(초). 재지 않을 때는 0이다. */
@Composable
fun elapsedSeconds(measuring: Boolean, startedAt: Long?, clock: () -> Long): Long {
    var now by remember { mutableLongStateOf(clock()) }
    LaunchedEffect(measuring, startedAt) {
        while (measuring) {
            now = clock()
            delay(250)
        }
    }
    return if (measuring && startedAt != null) ((now - startedAt) / 1000).coerceAtLeast(0) else 0
}

/** 큰 글자 아래의 선. 재는 동안에는 최소 시간까지 차오른다. 굵기가 달라져도 아래의 구조도가 밀리지 않게 높이는 같다. */
@Composable
fun MeasureLine(measuring: Boolean, elapsed: Long) = Box(Modifier.fillMaxWidth().height(4.dp)) {
    if (measuring) LinearProgressIndicator({ elapsed / SurveyState.SECONDS.toFloat() }, Modifier.fillMaxWidth(), color = Bright, trackColor = Cell, gapSize = 0.dp, drawStopIndicator = {})
    else HorizontalDivider(Modifier.padding(horizontal = EdgePadding), color = Rule)
}

/** 풀어야 할 문제와 푸는 버튼. 설정에 다녀오면 저절로 다시 확인한다. */
@Composable
fun Problems(problems: Set<ScanProblem>, onRecheck: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    var denied by rememberSaveable { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answer ->
        denied = answer.values.any { !it }
        onRecheck()
    }
    LifecycleResumeEffect(Unit) {
        onRecheck()
        onPauseOrDispose {}
    }
    Column(modifier) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            for (problem in ScanProblem.entries) if (problem in problems) LineRow {
                Column(Modifier.weight(1f)) {
                    Sentence(problem.title, style = MaterialTheme.typography.titleMedium)
                    Hint(problem.help)
                }
                problem.settings?.let { screen -> SideButton("설정 열기", { context.open(Intent(screen)) }) }
            }
        }
        val permission = ScanProblem.PERMISSION in problems
        // 두 번 거절하면 휴대폰이 더 묻지 않으므로 설정에서 켜는 길을 준다.
        if (permission && denied) Hint("허용하지 않은 권한이 있습니다. 설정의 권한에서 근처 기기와 위치를 허용하고, 위치는 '정확한 위치 사용'까지 켜 주세요", Modifier.padding(horizontal = EdgePadding), Bright)
        MainButton(
            if (!permission) "다시 확인" else if (denied) "설정에서 허용하기" else "권한 허용하기",
            {
                if (!permission) onRecheck()
                else if (denied) context.open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                else ask.launch(scanPermissions)
            },
            Modifier.fillMaxWidth().padding(horizontal = EdgePadding, vertical = 12.dp),
        )
    }
}

/** 제조사가 화면을 뺐으면 열리지 않을 수 있다. 그때도 설명은 남아 있다. */
private fun Context.open(intent: Intent) {
    runCatching { startActivity(intent) }
}

private val ScanProblem.title
    get() = when (this) {
        ScanProblem.PERMISSION -> "근처 기기와 위치 권한"
        ScanProblem.BLUETOOTH_OFF -> "블루투스가 꺼져 있습니다"
        ScanProblem.WIFI_OFF -> "Wi-Fi가 꺼져 있습니다"
        ScanProblem.LOCATION_OFF -> "위치가 꺼져 있습니다"
        ScanProblem.WIFI_THROTTLED -> "Wi-Fi 검색이 제한돼 있습니다"
    }

private val ScanProblem.help
    get() = when (this) {
        ScanProblem.PERMISSION -> "안드로이드는 주변 신호를 찾는 앱에 위치 권한을 요구합니다. '정확한 위치'로 허용해 주세요"
        ScanProblem.BLUETOOTH_OFF -> "설정에서 블루투스를 켜 주세요"
        ScanProblem.WIFI_OFF -> "설정에서 Wi-Fi를 켜 주세요. 연결하지 않아도 됩니다"
        ScanProblem.LOCATION_OFF -> "꺼져 있으면 주변 신호를 들을 수 없습니다. 설정에서 켜 주세요"
        ScanProblem.WIFI_THROTTLED -> "개발자 옵션에서 Wi-Fi 검색 제한을 끄면 빨라집니다"
    }

private val ScanProblem.settings
    get() = when (this) {
        ScanProblem.BLUETOOTH_OFF -> Settings.ACTION_BLUETOOTH_SETTINGS
        ScanProblem.WIFI_OFF -> Settings.ACTION_WIFI_SETTINGS
        ScanProblem.LOCATION_OFF -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
        ScanProblem.PERMISSION, ScanProblem.WIFI_THROTTLED -> null
    }
