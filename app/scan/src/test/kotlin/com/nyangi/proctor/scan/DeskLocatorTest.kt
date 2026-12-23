package com.nyangi.proctor.scan

import java.time.Instant
import java.util.Random
import java.util.stream.IntStream
import kotlin.math.hypot
import kotlin.math.log10
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 여기 나오는 정확도는 합성 신호로 잰 값이다. 실제 교실의 정확도가 아니다. */
class DeskLocatorTest {
    private class Room(val desks: List<DeskSpot>, val width: Double, val depth: Double)

    /** 줄·칸 수, 간격, 통로, 빠진 책상이 매번 다른 교실 */
    private fun Random.room(): Room {
        val rows = 4 + nextInt(4)
        val cols = 4 + nextInt(4)
        val dx = between(0.9, 1.5)
        val dy = between(0.9, 1.4)
        val aisle = nextInt(cols - 1)
        fun x(c: Int) = 1.0 + c * dx + if (c > aisle) 0.6 else 0.0
        val desks = (0 until rows).flatMap { r -> (0 until cols).map { c -> DeskSpot("${'A' + r}${c + 1}", x(c), 2.0 + r * dy) } }
        return Room(desks.filter { nextDouble() > 0.05 }, x(cols - 1) + 1.0, 2.0 + (rows - 1) * dy + 1.2)
    }

    private fun Random.between(a: Double, b: Double) = a + nextDouble() * (b - a)

    private fun Random.anywhere(room: Room) = List(6) { nextDouble() * room.width to nextDouble() * room.depth }

    /** 교실을 여섯 칸으로 나눠 칸마다 한 곳 */
    private fun Random.spread(room: Room) = (0 until 6).map {
        (it % 2 + between(0.2, 0.8)) * room.width / 2 to (it / 2 + between(0.2, 0.8)) * room.depth / 3
    }

    private inner class Signal(val random: Random, val x: Double, val y: Double, val noise: Double) {
        val power = random.between(-65.0, -35.0)
        val decay = random.between(1.8, 3.4)

        fun at(stop: Pair<Double, Double>): StopReading {
            val d = hypot(hypot(stop.first + random.nextGaussian() * 0.3 - x, stop.second + random.nextGaussian() * 0.3 - y), 0.4)
            // 열에 한 번은 사람에게 가려 10dB 더 약하다.
            val blocked = if (random.nextDouble() < 0.1) 10.0 else 0.0
            val rssi = power - 10 * decay * log10(d) - blocked + random.nextGaussian() * noise
            return StopReading(stop.first, stop.second, rssi.takeIf { it > -95 })
        }
    }

    private class Trial(val rank: Int, val error: Double, val chance: Double, val candidates: Int, val covered: Boolean, val outside: Double)

    private fun score(room: Room, target: DeskSpot, signal: Signal, estimate: DeskEstimate): Trial {
        val top = estimate.desks.first()
        val candidates = estimate.candidates()
        return Trial(
            estimate.desks.indexOfFirst { it.desk == target } + 1,
            hypot(top.desk.x - signal.x, top.desk.y - signal.y), top.chance, candidates.size,
            candidates.any { it.desk == target }, estimate.outsideChance,
        )
    }

    private fun trials(noise: Double, extra: Int = 0, count: Int = 600, stops: Random.(Room) -> List<Pair<Double, Double>>): List<Trial?> =
        IntStream.range(0, count).parallel().mapToObj { seed ->
            val random = Random(seed * 7919L + 17)
            val room = random.room()
            val target = room.desks[random.nextInt(room.desks.size)]
            val signal = Signal(random, target.x + random.nextGaussian() * 0.2, target.y + random.nextGaussian() * 0.2, noise)
            val readings = random.stops(room).map(signal::at).toMutableList()
            // 가장 유력한데 아직 가 보지 않은 책상 옆으로 가서 다시 잰다.
            val visited = HashSet<DeskSpot>()
            repeat(extra) {
                val next = (locateDesk(room.desks, readings)?.desks?.map { it.desk } ?: room.desks).first(visited::add)
                readings += signal.at(next.x to next.y + 0.4)
            }
            locateDesk(room.desks, readings)?.let { score(room, target, signal, it) }
        }.toList()

    private fun List<Trial?>.report(name: String): List<Trial> {
        val t = filterNotNull()
        fun pct(test: (Trial) -> Boolean) = "${100 * t.count(test) / size}%"
        fun Double.short() = "%.1f".format(this)
        val errors = t.map { it.error }.sorted()
        println(
            "$name | 못 찾음 ${size - t.size} | 정확한 책상 ${pct { it.rank == 1 }} | 50cm ${pct { it.error <= 0.5 }} | " +
                "3순위 안 ${pct { it.rank <= 3 }} | 6순위 안 ${pct { it.rank <= 6 }} | " +
                "오차 중앙값 ${errors[errors.size / 2].short()}m, 90% ${errors[errors.size * 9 / 10].short()}m | " +
                "80% 후보 ${t.map { it.candidates }.average().short()}개, 실제 포함 ${pct { it.covered }} | " +
                "1순위 확률 평균 ${(t.map { it.chance }.average() * 100).short()}%",
        )
        return t
    }

    @Test
    fun randomRooms() {
        for (noise in listOf(3.0, 5.0, 7.0)) {
            trials(noise) { anywhere(it) }.report("흔들림 ${noise}dB, 무작위 6곳")
            trials(noise) { spread(it) }.report("흔들림 ${noise}dB, 고른 6곳  ")
            trials(noise, extra = 3) { spread(it) }.report("흔들림 ${noise}dB, 고른 6곳+후보 옆 3곳")
            trials(noise, extra = 6) { spread(it) }.report("흔들림 ${noise}dB, 고른 6곳+후보 옆 6곳")
        }
        val six = trials(5.0) { spread(it) }.filterNotNull()
        val nine = trials(5.0, extra = 3) { spread(it) }.filterNotNull()
        assertTrue("찍기보다 훨씬 나아야 한다", six.count { it.rank <= 6 } > six.size * 0.6)
        assertTrue("후보 옆에서 더 재면 나아져야 한다", nine.count { it.rank == 1 } > six.count { it.rank == 1 })
        assertTrue("80% 후보가 실제로도 그만큼 맞아야 한다", six.count { it.covered } > six.size * 0.7)
    }

    @Test
    fun nextRoomIsNotForcedOntoADesk() {
        fun outside(where: (Room) -> Pair<Double, Double>) = (0 until 200).mapNotNull { seed ->
            val random = Random(seed + 5L)
            val room = random.room()
            val (x, y) = where(room)
            locateDesk(room.desks, random.spread(room).map(Signal(random, x, y, 3.0)::at))?.outsideChance
        }.average()
        val next = outside { it.width + 4 to it.depth / 2 }
        val seated = outside { r -> r.desks[r.desks.size / 2].let { it.x to it.y } }
        println("바깥 확률 평균: 옆 교실 기기 %.2f, 교실 안 기기 %.2f".format(next, seated))
        assertTrue(next > seated * 2)
    }

    @Test
    fun cleanSignalFindsTheDesk() {
        val desks = (0 until 5).flatMap { r -> (0 until 6).map { c -> DeskSpot("${'A' + r}${c + 1}", c * 1.2, r * 1.2) } }
        val stops = listOf(-1.0 to 0.0, 7.0 to 0.0, -1.0 to 5.0, 7.0 to 5.0, 3.0 to -1.0, 3.0 to 6.0)
        val target = desks[14]
        val estimate = locateDesk(desks, stops.map { (x, y) -> StopReading(x, y, -50 - 20 * log10(hypot(hypot(x - target.x, y - target.y), 0.4))) })!!
        assertEquals(target, estimate.desks.first().desk)
        assertEquals(1.0, estimate.desks.sumOf { it.chance } + estimate.outsideChance, 1e-9)
    }

    @Test
    fun tooFewStopsGiveNoAnswer() {
        val desks = listOf(DeskSpot("A1", 0.0, 0.0), DeskSpot("A2", 1.0, 0.0))
        val stops = listOf(-50.0, -60.0, null, null, null, null).mapIndexed { i, r -> StopReading(i.toDouble(), 2.0, r) }
        assertNull(locateDesk(desks, stops))
        assertNull(locateDesk(emptyList(), stops))
    }

    @Test
    fun unmeasuredIsNotTheSameAsUnheard() {
        val zone = ZoneMeasurement("1", Instant.EPOCH, 10_000, 0, setOf(SignalKind.WIFI_AP), emptyList())
        assertNull(zone.at(1.0, 2.0, "key", SignalKind.WIFI_AP))
        assertEquals(StopReading(1.0, 2.0, null), zone.at(1.0, 2.0, "key", SignalKind.BLE))
    }
}
