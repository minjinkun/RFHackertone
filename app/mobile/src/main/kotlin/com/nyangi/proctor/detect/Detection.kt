package com.nyangi.proctor.detect

import com.nyangi.proctor.layout.Cut
import com.nyangi.proctor.layout.Sighting
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

// tools/check_desk_detection.py가 같은 계산을 PC에서 한다. 한쪽을 고치면 다른 쪽도 고친다.

/** Objects365 라벨 번호. 책상, 식탁, 커피 테이블, 사이드 테이블. */
private val DESK_LABELS = intArrayOf(10, 99, 168, 169)

/** 의자, 벤치, 스툴. */
private val CHAIR_LABELS = intArrayOf(3, 25, 48)

/** 사진 안의 네모. 왼쪽 위가 (0, 0), 오른쪽 아래가 (1, 1)이다. */
data class Area(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
}

data class Detection(val area: Area, val score: Float, val isDesk: Boolean)

/** 바로 세운 사진 한 장의 크기(픽셀)와 거기서 찾은 것. */
class PhotoDetections(val width: Int, val height: Int, val found: List<Detection>)

/** 사진 전체와, 1/5씩 겹치게 n x n으로 나눈 조각. 조각은 뒷줄의 작은 책상을 크게 보려고 쓴다. */
internal fun tiles(n: Int): List<Area> {
    val whole = Area(0f, 0f, 1f, 1f)
    if (n < 2) return listOf(whole)
    val side = 1 / (n - 0.2f * (n - 1))
    return listOf(whole) + List(n * n) {
        val x = it % n * 0.8f * side
        val y = it / n * 0.8f * side
        Area(x, y, x + side, y + side)
    }
}

/** 모델 출력에서 책상과 의자만 골라 사진 좌표로 바꾼다. boxes는 후보마다 중심 x, 중심 y, 폭, 높이다. */
internal fun decode(logits: FloatArray, boxes: FloatArray, tile: Area, threshold: Float): List<Detection> {
    val count = boxes.size / 4
    val labels = logits.size / count
    return (0 until count).mapNotNull { i ->
        fun best(of: IntArray) = of.maxOf { logits[i * labels + it] }
        val desk = best(DESK_LABELS)
        val chair = best(CHAIR_LABELS)
        val score = 1 / (1 + exp(-max(desk, chair)))
        if (score < threshold) return@mapNotNull null
        val (cx, cy, w, h) = boxes.slice(i * 4 until i * 4 + 4)
        val box = Area(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
        if (box.cutBy(tile)) return@mapNotNull null
        val area = Area(
            tile.left + box.left * tile.width, tile.top + box.top * tile.height,
            tile.left + box.right * tile.width, tile.top + box.bottom * tile.height,
        )
        Detection(area, score, isDesk = desk >= chair)
    }
}

/** 조각의 안쪽 경계에 걸려 잘린 상자인지. 옆 조각이나 전체 사진에서 온전한 것이 나온다. */
private fun Area.cutBy(tile: Area): Boolean {
    fun cut(edge: Float, end: Float, tileEdge: Float) = abs(edge - end) < 0.01f && tileEdge > 0.001f && tileEdge < 0.999f
    return cut(left, 0f, tile.left) || cut(top, 0f, tile.top) || cut(right, 1f, tile.right) || cut(bottom, 1f, tile.bottom)
}

/** 여러 번 잡힌 것을 하나로 줄인다. 같은 물건이 책상과 의자로 잡히면 책상으로 본다. */
internal fun mergeSame(found: List<Detection>): List<Detection> {
    fun distinct(of: List<Detection>) = of.sortedByDescending(Detection::score).fold(emptyList<Detection>()) { kept, d ->
        if (kept.none { iou(d.area, it.area) >= 0.5f || inside(d.area, it.area) >= 0.8f }) kept + d else kept
    }
    val (desks, chairs) = found.partition(Detection::isDesk)
    val keptDesks = distinct(desks)
    return keptDesks + distinct(chairs).filter { c -> keptDesks.none { iou(c.area, it.area) >= 0.5f } }
}

private fun shared(a: Area, b: Area): Float =
    max(0f, min(a.right, b.right) - max(a.left, b.left)) * max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))

private fun Area.size() = width * height

private fun iou(a: Area, b: Area) = shared(a, b).let { it / (a.size() + b.size() - it) }

private fun inside(a: Area, b: Area) = shared(a, b) / min(a.size(), b.size())

/**
 * 의자가 책상보다 이 배수 넘게 많으면 의자와 붙은 일체형 책상으로 보고 의자 상자를 대신 쓴다.
 * 세 명씩 앉는 긴 책상은 의자가 세 배쯤 되므로 그보다 커야 한다.
 */
private const val CHAIRS_PER_DESK = 4

/** 구조도 계산에 쓸 상자. 사진마다 하나씩이다. */
fun boxesForLayout(photos: List<PhotoDetections>): List<List<Area>> {
    val desks = photos.sumOf { p -> p.found.count(Detection::isDesk) }
    val chairs = photos.sumOf { p -> p.found.count { !it.isDesk } }
    val useDesks = desks * CHAIRS_PER_DESK >= chairs
    return photos.map { p -> p.found.filter { it.isDesk == useDesks }.map(Detection::area).filter(Area::isUsable) }
}

/** 이보다 가장자리에 가까우면 사진 밖으로 잘린 것으로 본다. */
private const val EDGE = 0.005f

/** 위나 양옆이 모두 잘리면 어디에 있는 책상인지 알 수 없다. 아래는 잘려도 된다. */
private fun Area.isUsable() = top > EDGE && (left > EDGE || right < 1 - EDGE)

/** 사진 좌표를 [Sighting]의 좌표로 바꾼다. fovDeg는 사진 긴 변의 화각이다. */
fun sightingOf(photo: Int, box: Area, width: Int, height: Int, fovDeg: Float): Sighting {
    val focal = max(width, height) / 2.0 / tan(fovDeg * PI / 360)
    return Sighting(
        photo = photo,
        left = (box.left - 0.5) * width / focal,
        right = (box.right - 0.5) * width / focal,
        top = (box.top - 0.5) * height / focal,
        cut = if (box.left <= EDGE) Cut.LEFT else if (box.right >= 1 - EDGE) Cut.RIGHT else Cut.NONE,
    )
}
