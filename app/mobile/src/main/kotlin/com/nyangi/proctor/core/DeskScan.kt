package com.nyangi.proctor.core

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.StateFlow

/** 다음에 카메라를 어디로 향하면 되는지. */
enum class ScanAim {
    /** 아직 책상을 찾지 못했다. */
    FIND_DESKS,
    LEFT, RIGHT, DOWN, UP,
    /** 너무 멀어서 다가가야 보인다. */
    CLOSER,
    /** 화면 안에 확인하는 중인 책상이 있다. 그대로 비추고 있으면 된다. */
    HOLD,
    DONE,
}

/** 휴대폰이 방 안의 자리를 놓친 까닭. */
enum class ScanLost { STARTING, TOO_FAST, TOO_DARK, TOO_PLAIN }

/** 카메라로 책상을 찾을 수 없는 까닭. */
enum class ScanBlock {
    /** "AR용 Google Play 서비스"가 없거나 옛것이다. */
    NEEDS_INSTALL,
    /** ARCore를 지원하지 않는 휴대폰이다. */
    UNSUPPORTED,
    CAMERA_BUSY,
    /** 책상을 찾는 모델 없이 만든 앱이거나 모델을 열지 못했다. */
    MODEL_UNAVAILABLE,
}

data class DeskScanState(
    /** 책상을 찾을 준비가 됐는지. 켜고 2초쯤 걸린다. */
    val ready: Boolean = false,
    val blocked: ScanBlock? = null,
    /** null이면 자리를 잘 따라가고 있다. */
    val lost: ScanLost? = ScanLost.STARTING,
    val aim: ScanAim = ScanAim.FIND_DESKS,
    /** 지금까지 찾은 구조도. 책상을 찾을 때마다 자란다. */
    val layout: ClassroomLayout? = null,
    /** 지금 카메라에 보이는 책상의 (줄, 칸). */
    val inView: Set<Pair<Int, Int>> = emptySet(),
    /** 보였지만 아직 확인하는 중인 책상 수. */
    val checking: Int = 0,
    /** 카메라 장면이 화면에 나오기 시작했는지. */
    val showing: Boolean = false,
)

/** 카메라를 비추는 동안 책상을 찾아 구조도를 만든다. */
interface DeskScan {
    val state: StateFlow<DeskScanState>

    /** 카메라 장면. 찾은 책상 위에 구조도의 칸이 함께 그려진다. */
    @Composable
    fun View(modifier: Modifier)

    /** true면 찾은 책상을 한 번만 빛내고 칸을 남기지 않는다. false면 칸을 계속 깔아 둔다. */
    fun flash(on: Boolean) = Unit

    /** 찾은 것을 모두 지우고 처음부터 다시 한다. */
    fun restart()
}
