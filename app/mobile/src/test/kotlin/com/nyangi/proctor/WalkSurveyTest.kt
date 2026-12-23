package com.nyangi.proctor

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Desk
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.Listening
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.data.Heard
import com.nyangi.proctor.data.toJson
import com.nyangi.proctor.data.StepCounter
import com.nyangi.proctor.data.WalkRecord
import com.nyangi.proctor.data.knownRooms
import com.nyangi.proctor.data.locate
import com.nyangi.proctor.route.OUTSIDE
import com.nyangi.proctor.route.Step
import com.nyangi.proctor.route.WalkPath
import com.nyangi.proctor.route.follow
import com.nyangi.proctor.route.metersOf
import com.nyangi.proctor.route.walkStops
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkSurveyTest {
    private val rooms = mapOf("48석" to Samples.large) + knownRooms.associate { it.name.room to it.layout }

    /** 가상으로 걸은 것. [real]은 그때 정말 있던 자리(m)다. */
    private class Walked(val steps: List<Step>, val end: Long, val real: (Long) -> Double)

    /** 보폭이 고르지 않고, 걸음을 빠뜨리거나 잘못 세고, 방향이 흔들리며, 중간에 한 번 서 있는다. */
    private fun WalkPath.walk(random: Random, stride: Double, turn: Double, until: Double = meters): Walked {
        val at = mutableListOf(1_000L to 0.0)
        val steps = mutableListOf<Step>()
        var ms = 1_000L
        var m = 0.0
        val rest = until * .4
        while (m < until) {
            if (m < rest && m + stride >= rest) { ms += 8_000; at += ms to m }
            ms += 600 + random.nextInt(150)
            m = (m + stride * (1 + .12 * random.nextGaussian())).coerceAtMost(until)
            at += ms to m
            val yaw = headingAt(m) + turn + ms / 1000.0 * .05 + random.nextGaussian() * 12
            if (random.nextDouble() > .05) steps += Step(ms, yaw)
            if (random.nextDouble() < .04) steps += Step(ms + 250, yaw)
        }
        return Walked(steps, ms) { t ->
            val i = at.indexOfFirst { it.first >= t }.let { if (it < 0) at.lastIndex else it }.coerceAtLeast(1)
            val (a, b) = at[i - 1] to at[i]
            a.second + (b.second - a.second) * ((t - a.first).toDouble() / (b.first - a.first)).coerceIn(0.0, 1.0)
        }
    }

    private fun List<Double>.at(share: Double) = sorted()[(size * share).toInt()]

    @Test
    fun `통로를 모두 지나고 통로가 하나면 옆으로도 걷는다`() {
        for (room in rooms.values) for (open in listOf(true, false)) {
            val path = WalkPath(room, room.walkStops(open)!!)
            for (aisle in room.aisles) assertTrue(path.points.any { abs(it.x - aisle - .5f) < .01f })
            assertTrue(path.points.map { it.x }.distinct().size >= 2)
            assertEquals("번호가 겹치면 시작점이 가려진다", path.stops.size, path.stops.distinct().size)
            assertEquals(path.meters, path.stopMeters.last(), 1e-6)
            assertEquals(path.stopMeters.sorted(), path.stopMeters)
            if (!open) assertTrue("뒤로는 지나가지 않는다", path.points.all { it.y <= room.rows - 1 + .01f })
        }
        assertEquals(2, gridLayout(4, 3).walkStops()!!.map { it.x }.distinct().size)
        assertNull(ClassroomLayout(0, 0, emptyList()).walkStops())
    }

    @Test
    fun `걸음과 방향만으로 길의 어디인지 안다`() {
        for ((name, room) in rooms) for (open in listOf(true, false)) {
            val path = WalkPath(room, room.walkStops(open)!!)
            val random = Random(5)
            val errors = List(12) {
                val walked = path.walk(random, .45 + random.nextDouble() * .35, random.nextDouble() * 360)
                val track = path.follow(1_000, walked.steps, finished = true)
                assertTrue("$name ${track.astray}", track.astray < .3)
                (1_000..walked.end step 500).map { abs(track.metersAt(it) - walked.real(it)) }
            }.flatten()
            println("POS $name 뒤 $open 길 %.0fm: 중앙 %.2f, 90%% %.2f".format(path.meters, errors.at(.5), errors.at(.9)))
            assertTrue("$name $open ${errors.at(.9)}", errors.at(.5) < .6 && errors.at(.9) < 1.5)
        }
    }

    @Test
    fun `서 있는 동안에는 움직이지 않고 중간에 끝내면 끝까지 갔다고 하지 않는다`() {
        val path = WalkPath(Samples.large, Samples.large.walkStops()!!)
        val walked = path.walk(Random(1), .6, 40.0, until = path.meters / 2)
        val track = path.follow(1_000, walked.steps, finished = true)
        assertEquals(path.meters / 2, track.meters.last(), 2.0)
        val rest = walked.steps.zipWithNext().first { (a, b) -> b.atMs - a.atMs > 5_000 }.first.atMs
        assertEquals(track.metersAt(rest + 1_000), track.metersAt(rest + 6_000), .01)
        assertEquals(0.0, path.follow(0, emptyList(), true).metersAt(5_000), 0.0)
    }

    @Test
    fun `다른 길로 걸으면 위치를 내지 않는다`() {
        val room = Samples.large
        val path = WalkPath(room, room.walkStops()!!)
        // 제자리를 뱅뱅 돌았다.
        val steps = List(60) { Step(1_000L + it * 650, it * 47.0) }
        val heard = List(400) { Heard("k", 1_000L + it * 100, -50) }
        val result = room.locate(path, WalkRecord(1_000, steps, heard), true, 0)
        assertNotNull(result.error)
        assertTrue(result.devices.isEmpty())
        assertNotNull(room.locate(path, WalkRecord(1_000, steps.take(2), heard), true, 0).error)
        assertNotNull(room.locate(path, WalkRecord(1_000, steps, emptyList()), true, 0).error)
    }

    /** 0.25m마다의 가림. 1.5m쯤 떨어지면 서로 상관이 거의 없다. */
    private fun shade(random: Random): List<Double> {
        val keep = exp(-.25 / 1.5)
        return generateSequence(random.nextGaussian() * 5) { it * keep + sqrt(1 - keep * keep) * random.nextGaussian() * 5 }.take(600).toList()
    }

    /**
     * 채널을 도는 보드가 드문드문 들은 것. 0.5초에 한 번 그 채널을 듣고, 세도 [most]만큼만 들리며 약할수록 더 놓친다.
     * 절반을 놓치는 세기(-87dBm)는 교실에서 ESP32-S3를 고정하고 잰 자료(a/room-measurements의 model/hotspot/measured-v1)에서 가져왔다.
     */
    private fun ClassroomLayout.hear(id: String, power: Double, desk: Desk, path: WalkPath, walked: Walked, random: Random, most: Double = .9, everyMs: Int = 500): List<Heard> {
        val (sx, sy) = metersOf(GridPoint(desk.col.toFloat(), desk.row.toFloat()))
        val shade = shade(random)
        return (1_000L + random.nextInt(everyMs)..walked.end step everyMs.toLong()).mapNotNull { t ->
            val m = walked.real(t)
            val (x, y) = metersOf(path.pointAt(m))
            val dbm = power - 25 * log10(hypot(hypot(x - sx, y - sy), .5)) + shade[(m * 4).toInt()] + random.nextGaussian() * 2.5
            if (random.nextDouble() < most / (1 + exp(-(dbm + 87) / 2.2))) Heard(id, t, dbm.roundToInt(), 6) else null
        }
    }

    private class Found(val error: Double, val inCircle: Boolean)

    /** 책상 [each]곳에 둔 기기를 한 번 걸으며 모두 찾는다. 못 찾은 것은 null. */
    private fun ClassroomLayout.find(random: Random, power: Double, most: Double, each: Int, everyMs: Int, listening: Listening = Listening()): List<Found?> {
        val path = WalkPath(this, walkStops()!!)
        val walked = path.walk(random, .5 + random.nextDouble() * .25, random.nextDouble() * 360)
        val at = desks.filter { it.found }.let { all -> List(each) { all[random.nextInt(all.size)] } }
        val heard = at.flatMapIndexed { i, desk -> hear("$i", power, desk, path, walked, random, most, everyMs) }.sortedBy { it.atMs }
        val devices = locate(path, WalkRecord(1_000, walked.steps, heard, listening), true, 0).devices.associateBy { it.key }
        return at.mapIndexed { i, desk ->
            val place = devices["$i"]?.place
            val (x, y) = metersOf(place?.center ?: return@mapIndexed null)
            val (sx, sy) = metersOf(GridPoint(desk.col.toFloat(), desk.row.toFloat()))
            val radius = place.outline.maxOf { p -> metersOf(p).let { hypot(it.first - x, it.second - y) } }
            Found(hypot(x - sx, y - sy), hypot(x - sx, y - sy) <= radius)
        }
    }

    /** 가까운 자리끼리 비슷하게 가려지는 가상 신호로 위치까지 구한다. 실제 교실의 정확도가 아니다. */
    @Test
    fun `하나만 추적하며 걸으면 그 기기의 위치를 찾는다`() {
        for ((name, room) in rooms) {
            val random = Random(11)
            val found = List(24) { room.find(random, -42.0, 1.0, 1, 100, Listening(focus = "0")).single() }
            val errors = found.map { it?.error ?: 9.0 }
            println("ONE $name: 중앙 %.2fm, 90%% %.2fm".format(errors.at(.5), errors.at(.9)))
            assertTrue("$name ${errors.at(.5)}", errors.at(.5) < 2.0)
        }
    }

    /** 드물게 들려도 버리지 않고, 못 들은 곳을 넘겨짚어 원을 좁히지 않는다. */
    @Test
    fun `한 번 걸으며 들리는 기기를 모두 찾고 원이 너무 좁지 않다`() {
        for ((what, power, most) in listOf(Triple("센 기기", -42.0, .9), Triple("약한 기기", -72.0, .9), Triple("드물게 들리는 기기", -60.0, .2))) {
            val random = Random(11)
            val found = List(6) { rooms.values.flatMap { room -> room.find(random, power, most, 10, 500) } }.flatten()
            val got = found.filterNotNull()
            val errors = got.map { it.error }
            println("ALL $what: ${got.size}/${found.size}대, 중앙 %.2fm, 90%% %.2fm, 80%% 원 안 %.0f%%".format(errors.at(.5), errors.at(.9), 100.0 * got.count { it.inCircle } / got.size))
            assertTrue(what, got.size > found.size * .85)
            assertTrue("$what ${errors.at(.5)}", errors.at(.5) < 2.0)
            assertTrue("$what 원", got.count { it.inCircle } > got.size * .8)
        }
    }

    /** 블루투스를 모두 들으면 300대쯤이 1초에 200번 넘게 온다. */
    @Test
    fun `기기가 300대여도 계산과 기록이 감당할 만하다`() {
        val room = Samples.large
        val path = WalkPath(room, room.walkStops()!!)
        val random = Random(3)
        val walked = path.walk(random, .5, 0.0)
        val desks = room.desks.filter { it.found }
        val heard = List(300) { room.hear("%012x".format(it), -40.0 - it % 30, desks[it % desks.size], path, walked, random) }.flatten().sortedBy { it.atMs }
        val record = WalkRecord(1_000, walked.steps, heard)
        val from = System.nanoTime()
        val result = room.locate(path, record, true, 0)
        val took = (System.nanoTime() - from) / 1_000_000
        val size = record.toJson(room, path, result).length / 1024
        println("CROWD ${heard.size}번 들음, 계산 ${took}ms, 기록 ${size}KB")
        assertEquals(12, result.devices.size)
        assertEquals("걷는 동안에는 자주 다시 구하므로 줄인다", 4, room.locate(path, record, false, 0).devices.size)
        assertTrue("$size", size < heard.size * 14 / 1024 + 20)
    }

    /** [tilt]만큼 세워 든 휴대폰이 받는 가속도. */
    private fun StepCounter.feel(seconds: Int, tilt: Double, up: (Double) -> Double): Int {
        val random = Random(2)
        return (0 until seconds * 50).count { i ->
            val g = 9.81 + up(i / 50.0)
            push(1_000_000_000L + i * 20_000_000L, 0f, (g * sin(tilt)).toFloat() + random.nextGaussian().toFloat() * .1f, (g * sqrt(1 - sin(tilt) * sin(tilt))).toFloat() + random.nextGaussian().toFloat() * .1f) != null
        }
    }

    @Test
    fun `어떻게 들어도 걸음을 세고 서 있으면 세지 않는다`() {
        for (tilt in listOf(0.0, .5, 1.2)) for (hz in listOf(1.4, 1.8)) for (size in listOf(1.2, 3.0)) {
            val steps = StepCounter().feel(30, tilt) { size * sin(2 * PI * hz * it) }
            assertEquals("$tilt $hz $size", 30 * hz, steps.toDouble(), 3.0)
            assertEquals(0, StepCounter().feel(30, tilt) { .15 * sin(2 * PI * 1.5 * it) })
            assertTrue("손떨림", StepCounter().feel(30, tilt) { .8 * sin(2 * PI * 9 * it) } < 2)
        }
    }

    @Test
    fun `왼쪽으로 돌면 각도가 는다`() {
        val counter = StepCounter()
        counter.push(1, 0f, 9.81f, 0f)
        for (i in 0..100) counter.turn(1_000_000L + i * 20_000_000L, 0f, (PI / 4).toFloat(), 0f)
        var step: Step? = null
        for (i in 0..100) step = counter.push(1 + i * 20_000_000L, 0f, 9.81f + 3 * sin(2 * PI * 1.8 * i / 50).toFloat(), 0f) ?: step
        assertEquals(90.0, step!!.yawDeg, 1.0)
    }
}
