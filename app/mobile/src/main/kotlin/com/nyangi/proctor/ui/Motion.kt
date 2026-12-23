package com.nyangi.proctor.ui

import android.content.res.Configuration
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOutQuart
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.nyangi.proctor.core.GridPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// 움직임의 뜻은 app/DESIGN.md의 Motion에 적혀 있다. 휴대폰에서 애니메이션을 끄면 모두 바로 끝난다.

/** 상태가 바뀔 때. */
const val QUICK_MS = 200

/** 자리가 옮겨 갈 때. */
const val GLIDE_MS = 300

/** 새 이벤트를 알릴 때. */
private const val ALERT_MS = 1200

/** 강의실 이름을 읽을 수 있게 막을 더 두는 시간. */
private const val NAME_MS = 500

/** 돌지 않거나 카메라가 켜지지 않아도 막을 걷는 때. */
private const val TURN_LIMIT_MS = 900L
private const val CAMERA_LIMIT_MS = 3_000L

/** 화면 사이를 오갈 때. 깊이 들어가면 오른쪽에서, 돌아오면 왼쪽에서 짧게 밀려온다. */
fun <T> AnimatedContentTransitionScope<T>.step(forward: Boolean): ContentTransform {
    val side = if (forward) 1 else -1
    return (slideInHorizontally(tween(GLIDE_MS, easing = EaseOutQuart)) { it / 10 * side } + fadeIn(tween(QUICK_MS, delayMillis = 60)))
        .togetherWith(slideOutHorizontally(tween(QUICK_MS)) { -it / 20 * side } + fadeOut(tween(90)))
        .using(null)
}

val NoStep = EnterTransition.None togetherWith ExitTransition.None

/**
 * 세로 화면과 가로 카메라 사이를 오갈 때 덮는 막.
 *
 * 화면이 바뀌고, 휴대폰이 돌고, 카메라가 켜지는 일이 막 뒤에서 차례로 끝난 다음에 걷는다.
 */
class Curtain(private val scope: CoroutineScope, private val isSideways: () -> Boolean) {
    internal val shade = Animatable(0f)
    internal var word by mutableStateOf<String?>(null)
        private set

    /** 막 뒤에서 미리 돌려 둘 방향. null이면 화면이 정한다. */
    var sideways by mutableStateOf<Boolean?>(null)
        private set
    private var covering = false
    private var job: Job? = null

    /** [word]는 막에 쓸 강의실 이름이다. 다 덮고 돌린 뒤 [change]로 화면을 바꾸고, [ready]가 끝나면 걷는다. */
    fun turn(toSideways: Boolean, word: String? = null, ready: suspend () -> Unit = {}, change: () -> Unit) {
        // 덮는 동안 한 번 더 누른 것은 같은 일을 두 번 시킨 것이다.
        if (covering) return
        covering = true
        job?.cancel()
        job = scope.launch {
            this@Curtain.word = word
            shade.animateTo(1f, tween(QUICK_MS))
            sideways = toSideways
            withTimeoutOrNull(TURN_LIMIT_MS) { snapshotFlow(isSideways).first { it == toSideways } }
            change()
            covering = false
            withTimeoutOrNull(CAMERA_LIMIT_MS) { ready() }
            // 새 화면이 자리를 잡고, 돌면서 겹쳐 보이는 것이 끝날 때까지 기다린다.
            animate(0f, 1f, animationSpec = tween(QUICK_MS + if (word != null) NAME_MS else 0)) { _, _ -> }
            sideways = null
            shade.animateTo(0f, tween(400, easing = EaseOutQuart))
            this@Curtain.word = null
        }
    }
}

@Composable
fun rememberCurtain(): Curtain {
    val scope = rememberCoroutineScope()
    val sideways by rememberUpdatedState(LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE)
    return remember { Curtain(scope) { sideways } }
}

/** 화면 맨 위에 놓는다. 덮여 있는 동안 보이지 않는 버튼이 눌리지 않게 막는다. */
@Composable
fun CurtainCover(curtain: Curtain) {
    if (curtain.shade.value == 0f) return
    Column(
        Modifier.fillMaxSize().graphicsLayer { alpha = curtain.shade.value }.background(Night)
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } }
            .padding(horizontal = EdgePadding),
        Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        Alignment.CenterHorizontally,
    ) {
        curtain.word?.let {
            Big(it, 32.dp, maxLines = 2)
            Hint("휴대폰을 가로로 들어 주세요")
        }
    }
}

/**
 * 새 이벤트 [key]가 맨 위로 오면 1에서 0으로 한 번 내려오는 값. 위쪽의 빨강과 구조도의 테두리가 함께 쓴다.
 * [last]에 있는 이벤트로는 다시 시작하지 않는다.
 */
@Composable
fun rememberAlertPulse(key: String?, last: MutableState<String?>): Animatable<Float, *> {
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(key) {
        if (key == last.value) return@LaunchedEffect
        // 확인하면 하던 것을 멈춘다. 지난 이벤트가 계속 물들어 있으면 안 된다.
        if (key == null) return@LaunchedEffect pulse.snapTo(0f)
        last.value = key
        pulse.snapTo(1f)
        pulse.animateTo(0f, tween(ALERT_MS, easing = EaseOutQuart))
    }
    return pulse
}

/**
 * 구조도 위의 표시가 바뀌는 중인 모습.
 *
 * 확인하면 분홍과 빨강이 옅어지고, 추정 위치가 바뀌면 이전 자리에서 옮겨 간다. 급한 쪽으로 바뀔 때는 바로 칠한다.
 */
class SpotMotion {
    private val urgency = HashMap<String, Animatable<Float, *>>()
    private val centers = HashMap<String, Animatable<Offset, *>>()

    /** 1이면 지금 확인할 곳, 0이면 아니다. */
    fun urgency(spot: Spot) = urgency[spot.eventId]?.value ?: if (spot.isNow) 1f else 0f

    /** 옮겨 가는 중이면 그 순간의 자리에 놓은 것. 범위도 함께 옮긴다. */
    fun moved(spot: Spot): Spot {
        val center = spot.place.center ?: return spot
        val by = (centers[spot.eventId]?.value ?: return spot) - center.offset()
        if (by == Offset.Zero) return spot
        fun GridPoint.move() = GridPoint(x + by.x, y + by.y)
        return spot.copy(place = spot.place.copy(center = center.move(), outline = spot.place.outline.map { it.move() }))
    }

    suspend fun follow(spots: List<Spot>) = coroutineScope {
        val ids = spots.map { it.eventId }.toSet()
        urgency.keys.retainAll(ids)
        // 자리를 놓쳤다가 다시 찾으면 옛 자리에서 끌려오지 않게 한다.
        centers.keys.retainAll(spots.filter { it.place.center != null }.map { it.eventId }.toSet())
        for (spot in spots) {
            val goal = if (spot.isNow) 1f else 0f
            val shown = urgency.getOrPut(spot.eventId) { Animatable(goal) }
            launch { if (goal > shown.value) shown.snapTo(goal) else if (goal < shown.value) shown.animateTo(goal, tween(QUICK_MS)) }
            val to = spot.place.center?.offset() ?: continue
            val at = centers.getOrPut(spot.eventId) { Animatable(to, Offset.VectorConverter) }
            if (at.value != to) launch { at.animateTo(to, tween(GLIDE_MS, easing = EaseOutQuart)) }
        }
    }
}

private fun GridPoint.offset() = Offset(x, y)

/** [layout]이 바뀌면 좌표의 뜻도 바뀌므로 새로 시작한다. */
@Composable
fun rememberSpotMotion(spots: List<Spot>, layout: Any): SpotMotion {
    val motion = remember(layout) { SpotMotion() }
    // 감독 화면은 1초마다 다시 그려진다. 표시가 바뀐 때에만 움직인다.
    LaunchedEffect(motion, spots.map { Triple(it.eventId, it.isNow, it.place.center) }) { motion.follow(spots) }
    return motion
}
