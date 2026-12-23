package com.nyangi.proctor.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskScan
import com.nyangi.proctor.core.DeskScanState
import com.nyangi.proctor.core.ScanAim
import com.nyangi.proctor.core.ScanBlock
import com.nyangi.proctor.core.ScanLost
import com.nyangi.proctor.core.seats
import com.nyangi.proctor.layout.problems
import kotlinx.coroutines.delay

/** 구조도로 쓸 수 있는 것. 줄이나 칸이 너무 많은 것처럼 뒤에서 쓸 수 없는 배치는 넘기지 않는다. */
internal fun DeskScanState.draft(): ClassroomLayout? = layout?.takeIf { ready && blocked == null && it.problems().isEmpty() }

/** 지금 할 일. [big]은 힐끗 봐도 읽히는 한 낱말이고 [rest]가 그 뒤를 잇는다. */
private class Order(val big: String, val rest: String, val aim: ScanAim? = null)

private fun DeskScanState.order(): Order = when {
    blocked == ScanBlock.NEEDS_INSTALL -> Order("설치 필요", "AR용 Google Play 서비스를 설치하고 다시 열어 주세요")
    blocked == ScanBlock.UNSUPPORTED -> Order("사진으로", "이 휴대폰은 사진으로만 책상을 찾을 수 있습니다")
    blocked == ScanBlock.CAMERA_BUSY -> Order("카메라", "다른 앱이 카메라를 쓰고 있습니다. 그 앱을 닫고 다시 열어 주세요")
    blocked == ScanBlock.MODEL_UNAVAILABLE -> Order("직접 만들기", "책상을 찾는 모델을 열지 못했습니다. 닫고 줄과 칸을 정해 주세요")
    lost == ScanLost.TOO_FAST -> Order("천천히", "너무 빨라서 자리를 놓쳤습니다")
    lost == ScanLost.TOO_DARK -> Order("불 켜기", "어두워서 책상이 보이지 않습니다")
    lost == ScanLost.TOO_PLAIN -> Order("책상 쪽", "벽이나 바닥만 보여서 자리를 모릅니다")
    !ready || lost != null -> Order("준비 중", "책상을 비추고 조금씩 움직여 주세요")
    else -> when (aim) {
        ScanAim.FIND_DESKS -> Order("책상 쪽", "가운데 통로 앞에 서서 책상을 비춰 주세요")
        ScanAim.LEFT -> Order("왼쪽", "아직 못 본 곳이 있습니다", aim)
        ScanAim.RIGHT -> Order("오른쪽", "아직 못 본 곳이 있습니다", aim)
        ScanAim.UP -> Order("위쪽", "뒷줄이 화면에 들어오게 해 주세요", aim)
        ScanAim.DOWN -> Order("아래쪽", "앞줄이 화면에 들어오게 해 주세요", aim)
        ScanAim.CLOSER -> Order("가까이", "멀어서 잘 안 보입니다. 뒤쪽으로 걸어가 주세요")
        ScanAim.HOLD -> Order("그대로", "책상을 확인하고 있습니다")
        ScanAim.DONE -> Order("다 봤음", "구조도를 확인해 주세요")
    }
}

/**
 * 가로로 들고 교실을 비추면 책상을 찾아 구조도를 만드는 화면.
 *
 * 카메라 장면과 그 위의 칸은 [scanner]가 함께 그린다. 여기서는 어디로 돌릴지와 지금까지 만든 구조도만 보여 준다.
 */
@Composable
fun ScanScreen(
    room: String?,
    scanner: DeskScan,
    onDone: (ClassroomLayout) -> Unit,
    onPhotos: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scan by scanner.state.collectAsStateWithLifecycle()
    WholeScreen()
    var flash by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(scanner, flash) { scanner.flash(flash) }
    Row(modifier.fillMaxSize().background(Color.Black)) {
        Box(Modifier.weight(1f).fillMaxHeight()) {
            scanner.View(Modifier.fillMaxSize())
            val order = steady(scan.order())
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)).padding(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IconButton(onClose, Modifier.size(48.dp).background(Veil, CircleShape)) { Icon(Icons.Close, "닫기", tint = Bright) }
                    Column(
                        Modifier.widthIn(max = 420.dp).background(Veil, ControlShape).padding(horizontal = 16.dp, vertical = 10.dp)
                            .clearAndSetSemantics { contentDescription = "${order.big}. ${order.rest}"; liveRegion = LiveRegionMode.Polite },
                    ) {
                        Big(order.big, 40.dp)
                        Sentence(order.rest, Modifier.padding(top = 4.dp), Bright, MaterialTheme.typography.bodyLarge)
                    }
                }
                Pointer(order.aim)
                TextButton({ flash = !flash }, Modifier.align(Alignment.BottomStart).heightIn(min = 48.dp).background(Veil, ControlShape)) {
                    Text(if (flash) "지금: 반짝임" else "지금: 레이아웃", color = Bright, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Panel(room, scan, onDone, scanner::restart, onPhotos)
    }
}

/** 두 손으로 들고 훑는 동안에는 화면을 누르지 않는다. 저절로 꺼지지 않게 하고, 카메라를 가리는 시계와 알림도 치운다. */
@Composable
private fun WholeScreen() {
    val view = LocalView.current
    val window = LocalActivity.current?.window
    DisposableEffect(view, window) {
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        view.keepScreenOn = true
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            view.keepScreenOn = false
            bars?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

/** 안내가 장면마다 바뀌면 읽을 수 없으므로 잠깐 이어진 것만 보여 준다. */
@Composable
private fun steady(now: Order): Order {
    var shown by remember { mutableStateOf(now) }
    LaunchedEffect(now.big, now.rest) {
        delay(450)
        shown = now
    }
    return shown
}

/** 돌릴 쪽의 가장자리에 놓는 화살표. */
@Composable
private fun BoxScope.Pointer(aim: ScanAim?) {
    val (place, angle) = when (aim) {
        ScanAim.LEFT -> Alignment.CenterStart to 180f
        ScanAim.RIGHT -> Alignment.CenterEnd to 0f
        ScanAim.UP -> Alignment.TopCenter to -90f
        ScanAim.DOWN -> Alignment.BottomCenter to 90f
        else -> return
    }
    val push by rememberInfiniteTransition(label = "돌릴 쪽").animateFloat(0f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "밀기")
    Box(
        Modifier.align(place).graphicsLayer {
            rotationZ = angle
            // 돌린 뒤의 오른쪽이 화살표가 가리키는 쪽이다.
            val by = (push - 1) * 10.dp.toPx()
            when (aim) {
                ScanAim.LEFT -> translationX = -by
                ScanAim.RIGHT -> translationX = by
                ScanAim.UP -> translationY = -by
                else -> translationY = by
            }
        }.size(72.dp).background(Veil, CircleShape),
        Alignment.Center,
    ) { Icon(Icons.Next, null, Modifier.size(48.dp), tint = Bright) }
}

@Composable
private fun Panel(room: String?, scan: DeskScanState, onDone: (ClassroomLayout) -> Unit, onRestart: () -> Unit, onPhotos: () -> Unit) {
    val layout = scan.layout
    val draft = scan.draft()
    Column(
        Modifier.fillMaxHeight().background(Night)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.End))
            .width(196.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        Arrangement.spacedBy(6.dp),
    ) {
        if (room != null) Text(room, color = Dim, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        if (layout == null) {
            Column(Modifier.weight(1f).fillMaxWidth(), Arrangement.SpaceEvenly) {
                Hint("찾은 책상이 여기에 구조도로 그려집니다")
                Disclosure()
            }
        } else {
            ScanMap(layout, scan.inView, Modifier.weight(1f).fillMaxWidth())
            Text("${layout.seats().size}석", style = MaterialTheme.typography.headlineMedium)
            Hint("${layout.rows}줄 ${layout.cols}칸")
        }
        val done = { draft?.let(onDone) ?: Unit }
        when {
            // 사진으로도 찾을 수 없으므로 닫는 것밖에 할 일이 없다.
            scan.blocked == ScanBlock.MODEL_UNAVAILABLE -> Unit
            scan.blocked != null -> MainButton("사진으로 만들기", onPhotos, Modifier.fillMaxWidth())
            // 다 봤으면 이것이 다음에 할 일이다. 덜 봤어도 손으로 채울 수 있으므로 막지 않는다.
            scan.aim == ScanAim.DONE && draft != null -> MainButton("구조도 만들기", done, Modifier.fillMaxWidth())
            else -> SideButton("여기까지로 만들기", done, Modifier.fillMaxWidth(), enabled = draft != null)
        }
        if (scan.blocked == null) {
            TextButton(onRestart, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = layout != null) {
                Text("처음부터 다시", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** ARCore를 쓰는 앱은 그 사실과 구글의 개인정보처리방침을 알려야 한다. */
@Composable
private fun Disclosure() = Text(
    buildAnnotatedString {
        append("실시간 스캔은 Google Play AR 서비스(ARCore)를 사용합니다. ")
        withLink(LinkAnnotation.Url("https://policies.google.com/privacy?hl=ko", TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline)))) {
            append("Google 개인정보처리방침")
        }
    },
    color = Dim,
    style = MaterialTheme.typography.bodyMedium,
)

/** 지금까지 찾은 구조도. 카메라에 보이는 책상은 희게, 지나온 책상은 회색으로 그린다. 빈 칸은 비워 둔다. */
@Composable
private fun ScanMap(layout: ClassroomLayout, inView: Set<Pair<Int, Int>>, modifier: Modifier = Modifier) {
    val text = rememberTextMeasurer()
    Canvas(modifier.semantics { contentDescription = "지금까지 찾은 구조도, ${layout.summary()}" }) {
        val g = MapGeometry(layout, size, 18.dp.toPx(), 44.dp.toPx())
        val round = CornerRadius(2.dp.toPx())
        for (desk in layout.desks) {
            val r = g.desk(desk.row, desk.col)
            when {
                !desk.found -> Unit
                (desk.row to desk.col) in inView -> drawRoundRect(Bright, r.topLeft, r.size, round)
                else -> drawRoundRect(Low, r.topLeft, r.size, round)
            }
        }
        drawPodium(g, text)
    }
}
