package com.nyangi.proctor.route

import org.junit.Assert.assertNotNull
import com.nyangi.proctor.layout.repaired
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.seats
import java.util.Random
import kotlin.math.hypot
import kotlin.math.log10
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasurePlanTest {
    private val rooms = mapOf("12석" to Samples.small, "48석" to Samples.large, "긴 책상 45석" to Samples.longDesks)
    private val signal = SignalModel()

    @Test
    fun `한 곳에서 6초씩 네 곳 이상 잰다`() {
        for (room in rooms.values) {
            val plan = room.planMeasurement()!!
            assertEquals(6, plan.dwellSeconds)
            assertTrue(plan.stops.size in 4..6)
            assertEquals(plan.stops.size, plan.stops.distinct().size)
            assertTrue(plan.route.containsAll(plan.stops))
            assertTrue(plan.totalSeconds > plan.stops.size * plan.dwellSeconds)
        }
    }

    @Test
    fun `흔들림이 클수록 오래 잰다`() {
        assertTrue(SignalModel(windowDb = 6.0).dwellSeconds > signal.dwellSeconds)
        assertEquals(4, SignalModel(windowDb = 0.5).dwellSeconds)
    }

    @Test
    fun `한 줄로 늘어선 곳에서만 재면 위치를 정할 수 없다`() {
        val line = List(6) { GridPoint(-OUTSIDE, it.toFloat()) }
        assertTrue(Samples.large.expectedErrorM(line) > 2 * Samples.large.planMeasurement()!!.expectedErrorM)
    }

    @Test
    fun `의심 자리를 알면 그 주변에서 잰다`() {
        val room = Samples.large
        val near = room.planMeasurement(listOf("B2", "B3"))!!
        fun far(plan: MeasurePlan) = plan.stops.map { hypot(it.x - 1.5, it.y - 1.0) }.average()
        assertTrue(far(near) < far(room.planMeasurement()!!))
        assertEquals(room.planMeasurement(), room.planMeasurement(listOf("Z99")))
    }

    @Test
    fun `잴 곳을 그냥 지나쳤다가 돌아오지 않는다`() {
        val plan = Samples.large.planMeasurement(listOf("B2", "B3"))!!
        val lane = plan.stops.filter { it.x == 1.5f }
        assertEquals(lane.sortedBy { it.y }, lane)
    }

    @Test
    fun `책상이 없으면 계획도 없고 가장 큰 구조도도 바로 계산한다`() {
        assertNull(ClassroomLayout(0, 0, emptyList()).planMeasurement())
        val began = System.nanoTime()
        gridLayout(20, 20).copy(aisles = (0..18).toSet()).planMeasurement()!!
        val ms = (System.nanoTime() - began) / 1_000_000
        println("20x20: ${ms}ms")
        assertTrue("$ms", ms < 5_000)
    }

    /** 가상 신호로 실제로 위치를 구해 본다. 계획에 쓴 식이 아니라 세기 값으로 찾는다. */
    @Test
    fun `고른 지점이 무작위 지점보다 위치를 잘 찾는다`() {
        for ((name, room) in rooms) for (truth in listOf(signal, signal.copy(pathLoss = 3.2, placeDb = 6.0))) {
            val plan = room.planMeasurement()!!
            val random = Random(7)
            val spots = WalkGraph(room).nodes
            val planned = locateError(room, random, truth) { plan.stops }
            val anywhere = locateError(room, random, truth) { spots.shuffled(random).take(plan.stops.size) }
            val corners = listOf(-OUTSIDE, room.rows - 1 + OUTSIDE).flatMap { y -> listOf(-OUTSIDE, (room.cols - 1) / 2f, room.cols - 1 + OUTSIDE).map { GridPoint(it, y) } }
            val edge = locateError(room, random, truth) { corners }
            println("$name 지점 ${plan.stops.size}곳 ${plan.totalSeconds}초, 감쇠 ${truth.pathLoss} 흔들림 ${truth.placeDb}dB: 고른 지점 %.2fm, 무작위 %.2fm, 모서리와 앞뒤 가운데 6곳 %.2fm, 예상 %.2fm".format(planned, anywhere, edge, plan.expectedErrorM))
            assertTrue("$name $planned $anywhere", planned < anywhere)
        }
    }

    private fun locateError(room: ClassroomLayout, random: Random, truth: SignalModel, stops: () -> List<GridPoint>): Double {
        val seats = room.seats().map { room.metersOf(GridPoint(it.desk.col.toFloat(), it.desk.row.toFloat())) }
        val (x0, y0) = room.metersOf(GridPoint(-OUTSIDE, -OUTSIDE))
        val (x1, y1) = room.metersOf(GridPoint(room.cols - 1 + OUTSIDE, room.rows - 1 + OUTSIDE))
        fun level(a: Pair<Double, Double>, b: Pair<Double, Double>, loss: Double) =
            -10 * loss * log10(hypot(hypot(a.first - b.first, a.second - b.second), truth.heightM))
        return List(1500) {
            val source = seats[random.nextInt(seats.size)]
            val at = stops().map(room::metersOf)
            val heard = at.map { p ->
                level(source, p, truth.pathLoss) + random.nextGaussian() * truth.placeDb +
                    List(signal.windows) { random.nextGaussian() * truth.windowDb }.average()
            }
            // 기기의 세기는 모르므로 평균 차이를 뺀 뒤 가장 잘 맞는 칸을 고른다.
            var best = Double.MAX_VALUE
            var found = 0.0 to 0.0
            for (i in 0..24) for (j in 0..24) {
                val here = x0 + (x1 - x0) * i / 24 to y0 + (y1 - y0) * j / 24
                val gaps = at.indices.map { heard[it] - level(here, at[it], signal.pathLoss) }
                val mean = gaps.average()
                val miss = gaps.sumOf { (it - mean) * (it - mean) }
                if (miss < best) { best = miss; found = here }
            }
            hypot(found.first - source.first, found.second - source.second)
        }.average()
    }

    @Test
    fun `4석까지 정한 책상에서도 잴 곳을 고른다`() {
        val room = gridLayout(4, 3, seats = 4).copy(aisles = setOf(0, 1))
        assertEquals(room, room.repaired())
        assertNotNull(room.planMeasurement())
    }
}
