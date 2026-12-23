package com.nyangi.proctor.detect

import com.nyangi.proctor.capture.longSideFov
import com.nyangi.proctor.layout.Cut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectionTest {
    private val whole = tiles(1).single()

    private fun desk(left: Float, top: Float, right: Float, bottom: Float, score: Float = .9f) = Detection(Area(left, top, right, bottom), score, true)

    /** 라벨 하나만 점수가 높은 모델 출력 한 줄. */
    private fun logits(label: Int, value: Float = 3f) = FloatArray(366) { if (it == label) value else -9f }

    @Test
    fun `keeps desks and chairs and ignores the rest`() {
        val boxes = floatArrayOf(.5f, .5f, .2f, .1f, .3f, .3f, .1f, .1f, .7f, .7f, .1f, .1f, .2f, .8f, .1f, .1f)
        val found = decode(logits(10) + logits(3) + logits(1) + logits(10, -3f), boxes, whole, .3f)
        assertEquals(listOf(true, false), found.map(Detection::isDesk))
        assertEquals(.4f, found[0].area.left, 1e-6f)
        assertEquals(.45f, found[0].area.top, 1e-6f)
        assertEquals(.95f, found[0].score, .01f)
    }

    @Test
    fun `tile boxes land on the whole photo and cut ones are dropped`() {
        val tiles = tiles(2)
        assertEquals(5, tiles.size)
        val last = tiles.last()
        assertEquals(1f, last.right, 1e-6f)
        assertEquals(1f, last.bottom, 1e-6f)
        val boxes = floatArrayOf(.5f, .5f, .2f, .2f, .1f, .5f, .2f, .2f, .9f, .5f, .2f, .2f)
        val found = decode(logits(10) + logits(10) + logits(10), boxes, last, .3f)
        // 왼쪽 경계는 사진 안쪽이라 버리고, 오른쪽 경계는 사진의 끝이라 남긴다.
        assertEquals(2, found.size)
        assertEquals(last.left + .4f * last.width, found[0].area.left, 1e-6f)
        assertEquals(1f, found[1].area.right, 1e-6f)
    }

    @Test
    fun `same desk found twice counts once and neighbours stay`() {
        val kept = mergeSame(
            listOf(
                desk(.10f, .5f, .20f, .6f), desk(.105f, .5f, .205f, .6f, .5f), desk(.21f, .5f, .31f, .6f),
                Detection(Area(.10f, .5f, .20f, .61f), .95f, false),
                Detection(Area(.5f, .5f, .6f, .7f), .6f, false),
            ),
        )
        assertEquals(2, kept.count(Detection::isDesk))
        assertEquals(listOf(.5f), kept.filterNot(Detection::isDesk).map { it.area.left })
    }

    @Test
    fun `chairs stand in only when desks are hardly found`() {
        fun photo(desks: Int, chairs: Int) = PhotoDetections(
            4000, 3000,
            List(desks) { desk(.1f, .1f, .2f, .2f) } + List(chairs) { Detection(Area(.3f, .1f, .4f, .2f), .9f, false) },
        )
        assertEquals(5, boxesForLayout(listOf(photo(5, 15))).single().size)
        assertEquals(15, boxesForLayout(listOf(photo(1, 15))).single().size)
    }

    @Test
    fun `boxes cut at one side are marked and boxes cut at the top are not used`() {
        val photo = PhotoDetections(
            4000, 3000,
            listOf(desk(0f, .5f, .1f, .6f), desk(.9f, .5f, 1f, .6f), desk(.4f, .9f, .5f, 1f), desk(.6f, 0f, .7f, .1f), desk(0f, .3f, 1f, .4f)),
        )
        val cuts = boxesForLayout(listOf(photo)).single().map { sightingOf(0, it, 4000, 3000, 69f).cut }
        assertEquals(listOf(Cut.LEFT, Cut.RIGHT, Cut.NONE), cuts)
    }

    @Test
    fun `sighting is measured from the photo centre in focal lengths`() {
        val s = sightingOf(2, Area(.75f, .5f, 1f, .7f), 4000, 3000, 90f)
        assertEquals(2, s.photo)
        assertEquals(.5, s.left, 1e-6)
        assertEquals(1.0, s.right, 1e-6)
        assertEquals(.0, s.top, 1e-6)
        // 세로 사진도 긴 변을 기준으로 한다.
        assertEquals(.75, sightingOf(0, Area(.4f, .875f, .6f, 1f), 3000, 4000, 90f).top, 1e-6)
    }

    @Test
    fun `field of view shrinks only when the long side is cropped`() {
        assertEquals(90f, longSideFov(8f, 6f, 4f, 4 / 3f), 1e-3f)
        assertEquals(90f, longSideFov(8f, 6f, 4f, 16 / 9f), 1e-3f)
        assertTrue(longSideFov(8f, 6f, 4f, 1f) < 74f)
    }
}
