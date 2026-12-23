package com.nyangi.proctor.live

import com.nyangi.proctor.core.ScanAim
import com.nyangi.proctor.core.seats
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 가상의 강의실을 비추며 본 상자로 계산이 맞는지 본다. 실제 정확도는 강의실 기록으로 따로 잰다. */
class LiveMapTest {
    private class Placed(val row: Int, val col: Int, val u: Double, val v: Double, val width: Double)

    /** B107처럼 1인 책상이 10줄 6칸이고 가운데에 통로가 있다. 왼쪽 앞과 왼쪽 뒤는 비어 있다. */
    private val long = (0 until 10).flatMap { r ->
        (0 until 6).filterNot { c -> r == 0 && c < 2 || r == 9 && c == 0 }.map { c -> Placed(r, c, -2.6 + c * 0.8 + if (c > 2) 1.0 else 0.0, 2.6 + r * 1.05, 0.7) }
    }

    /** B105처럼 2인과 4인 책상이 섞였고 칸마다 통로가 있다. */
    private val wide = (0 until 4).flatMap { r ->
        (0 until 4).mapNotNull { c ->
            val seats = if (r == 0) listOf(0, 4, 2, 0)[c] else listOf(2, 4, 4, 2)[c]
            if (seats == 0) null else Placed(r, c, listOf(-4.2, -1.5, 1.8, 4.6)[c], 2.8 + r * 1.4, seats * 0.6)
        }
    }

    /** desks는 줄과 칸에서 조금씩 어긋나게 놓인 진짜 자리다. */
    private class Walk(val turn: Double, val height: Double, val desks: List<Placed>, val looks: List<Pair<Look, List<SeenBox>>>)

    /** 왼쪽 끝에서 오른쪽 끝까지 돌리고, [forward]면 이어서 뒤쪽으로 걸어 들어간다. 상자는 조금씩 틀리고 가끔 빠지거나 옆 책상과 묶인다. */
    private fun walk(room: List<Placed>, seed: Long, forward: Boolean, count: Int = 90): Walk {
        val random = Random(seed)
        val turn = random.nextDouble() * 2 - 1
        val height = -0.7 - random.nextDouble() * 0.12
        val desks = room.map { Placed(it.row, it.col, it.u + random.nextGaussian() * 0.04, it.v + random.nextGaussian() * 0.05, it.width) }
        return Walk(turn, height, desks, List(count) { i ->
            val t = i / (count - 1.0)
            val yaw = if (!forward) -0.96 + 1.92 * t else if (t < 0.5) -0.96 + 3.84 * t else 0.5 * sin(t * 30)
            val u = 0.35 * sin(yaw) + 0.1 * sin(i * 0.3)
            val v = 0.35 * cos(yaw) + if (forward && t > 0.5) (t - 0.5) * 12 else 0.0
            val whole = i % 3 == 0
            val aside = if (whole) 0.0 else if (i % 3 == 1) -0.31 else 0.31
            val here = Look(u, v, 0.02 * sin(i * 0.5), yaw + aside, if (whole) -0.21 + 0.07 * sin(i * 0.2) else -0.2, if (whole) 0.73 else 0.41, if (whole) 0.412 else 0.255)
            val boxes = desks.mapNotNull { box(here, it, height, random) }.toMutableList()
            if (random.nextDouble() < 0.3 && boxes.size > 3) {
                val one = boxes[random.nextInt(boxes.size)]
                boxes += SeenBox(one.left, one.right + (one.right - one.left) * 1.2, one.top, one.cutLeft, false, 0.35)
            }
            here.turned(-turn) to boxes
        })
    }

    private fun box(look: Look, desk: Placed, height: Double, random: Random): SeenBox? {
        val at = look.show(desk.u, desk.v, desk.width, 0.45, height) ?: return null
        val wide = at.right - at.left
        if (abs(at.top) > look.tanY || min(at.right, look.tanX) - max(at.left, -look.tanX) < 0.5 * wide) return null
        if (random.nextDouble() > min(0.9, wide / look.tanX / 0.12)) return null
        fun off(share: Double) = random.nextGaussian() * (0.0015 + share * wide)
        return SeenBox(
            max(-look.tanX, at.left + off(0.02)), min(look.tanX, at.right + off(0.02)), at.top + off(0.015),
            at.left < -look.tanX, at.right > look.tanX, 0.3 + 0.6 * random.nextDouble(),
        )
    }

    private fun roomAt(walk: Walk) = RoomMap().apply { axis.force(walk.turn - floor(walk.turn / (PI / 2)) * PI / 2) }

    private fun roomSeen(walk: Walk) = roomAt(walk).apply {
        for ((look, boxes) in walk.looks) add(look, boxes)
    }

    private fun check(room: List<Placed>, grid: RoomGrid?) {
        val found = checkNotNull(grid).cells.filter { it.desk != null }.map { Triple(it.row, it.col, grid.seatsOf(it)) }.toSet()
        assertEquals(room.map { Triple(it.row, it.col, max(1, Math.round(it.width / 0.6).toInt())) }.toSet(), found)
    }

    @Test
    fun `걸어 들어가며 비추면 줄과 칸을 알려 주지 않아도 똑같은 구조도가 나온다`() {
        for (seed in 0L..3L) {
            val seen = roomSeen(walk(long, seed, forward = true))
            check(long, seen.plan().grid)
            assertEquals(setOf(2), seen.plan().grid?.aisles)
            val other = roomSeen(walk(wide, seed, forward = true))
            check(wide, other.plan().grid)
            assertEquals(setOf(0, 1, 2), other.plan().grid?.aisles)
        }
    }

    @Test
    fun `제자리에서 돌리기만 해도 긴 교실이 나온다`() = check(long, roomSeen(walk(long, 1, forward = false)).plan().grid)

    /** 마지막 장면에서 진짜 책상과 거기에 그려진 칸이 떨어진 정도. 화면 폭의 비율이고 가운데값이다. [fixed]가 false면 밀림을 바로잡지 않고 그린다. */
    private fun drawnOff(walk: Walk, plan: RoomPlan, raw: Look, fixed: Boolean): Double {
        val here = walk.looks.last().first.turned(walk.turn)
        val seen = (if (fixed) plan.fix(raw) else raw).turned(plan.turn)
        val tiles = plan.desks.filter { it.sure }.mapNotNull { seen.show(it.u + it.nudgeU, it.v + it.nudgeV, it.width, plan.depth, plan.height) }
        return walk.desks.mapNotNull { here.show(it.u, it.v, it.width, 0.45, walk.height) }
            .filter { it.left > -here.tanX && it.right < here.tanX && it.top < here.tanY && it.top > -here.tanY }
            .map { real -> tiles.minOf { hypot((it.left + it.right - real.left - real.right) / 2, it.top - real.top) } / (2 * here.tanX) }
            .sorted().let { it[it.size / 2] }
    }

    @Test
    fun `걷는 동안 휴대폰의 자리가 밀려도 칸은 눈앞의 책상 위에 그려진다`() {
        for (seed in 0L..2L) {
            val walk = walk(long, seed, forward = true, count = 150)
            // 끝까지 걸으면 자리는 40cm, 방향은 2도쯤 밀린다.
            fun slip(i: Int) = (i / 149.0).let { Drift(0.035 * it, 0.3 * it, -0.26 * it, 0.03 * it) }
            val room = roomAt(walk)
            walk.looks.forEachIndexed { i, (look, boxes) -> room.add(slip(i).fix(look), boxes) }
            check(long, room.plan().grid)
            val raw = slip(149).fix(walk.looks.last().first)
            val off = drawnOff(walk, room.plan(), raw, fixed = true)
            val blind = drawnOff(walk, room.plan(), raw, fixed = false)
            assertTrue("칸이 책상에서 화면 폭의 $off 만큼 떨어졌다", off < 0.006)
            assertTrue("바로잡지 않으면 $blind", blind > 2 * off)
        }
    }

    @Test
    fun `자리가 한순간 튄 장면은 버린다`() {
        val walk = walk(long, 1, forward = true)
        val room = roomAt(walk)
        walk.looks.forEachIndexed { i, (look, boxes) -> room.add(if (i in 60..62) Drift(0.4, 9.0, -7.0).fix(look) else look, boxes) }
        check(long, room.plan().grid)
    }

    @Test
    fun `아직 안 본 오른쪽으로 돌리라고 하다가 다 보면 끝이라고 한다`() {
        val walk = walk(long, 1, forward = false)
        val room = roomAt(walk)
        val guide = ScanGuide()
        val aims = walk.looks.map { (look, boxes) ->
            room.add(look, boxes)
            guide.saw(look)
            guide.check(room.plan(), look).aim
        }
        assertEquals(ScanAim.FIND_DESKS, aims.first())
        assertTrue(ScanAim.RIGHT in aims.take(45))
        assertTrue(ScanAim.DONE !in aims.take(45))
        assertEquals(ScanAim.DONE, aims.last())
    }

    @Test
    fun `못 찾은 책상은 있다고 보고 채우고 문과 교탁 앞만 비운다`() {
        for (seed in 0L..2L) {
            val walk = walk(long, seed, forward = true)
            // 가운데 책상 둘은 끝까지 가려져 있다.
            val hidden = walk.desks.filter { it.row == 4 && it.col == 1 || it.row == 6 && it.col == 4 }
            val room = roomAt(walk)
            val guide = ScanGuide()
            var blank = emptySet<Pair<Int, Int>>()
            for ((look, boxes) in walk.looks) {
                val here = look.turned(walk.turn)
                val behind = hidden.mapNotNull { here.show(it.u, it.v, it.width, 0.45, walk.height) }
                room.add(look, boxes.filterNot { b -> behind.any { abs(it.left - b.left) < 0.4 * (it.right - it.left) && abs(it.top - b.top) < 0.2 * (it.right - it.left) } })
                guide.saw(look)
                blank = guide.check(room.plan(), look).blank
            }
            val layout = checkNotNull(room.plan().grid).toLayout(blank)
            assertEquals(long.map { it.row to it.col }.toSet(), layout.desks.filter { it.found }.map { it.row to it.col }.toSet())
            assertTrue(layout.desks.filter { it.guessed }.map { it.row to it.col }.containsAll(setOf(4 to 1, 6 to 4)))
        }
    }

    /** 광개토관 대형강의실의 책상. 벽 쪽 한 칸과 두 칸씩 붙은 덩어리 넷이고, 창가 덩어리는 앞쪽으로 반 줄쯤 당겨져 있다. */
    private fun hall(change: (Int, Int, MappedDesk) -> MappedDesk? = { _, _, d -> d }): List<MappedDesk> {
        val across = listOf(-3.0, -1.95, -1.29, -0.2, 0.45, 1.7, 2.36, 3.66, 4.33)
        val middle = listOf(1.80, 2.80, 3.95, 5.05, 6.15, 7.25, 8.40, 9.45, 10.60, 11.65)
        val window = listOf(1.60, 2.40, 3.34, 4.35, 5.50, 7.35, 8.45, 9.55, 10.65, 11.65)
        return (0 until 10).flatMap { r -> across.indices.mapNotNull { c ->
            change(r, c, MappedDesk(r * 9 + c + 1, across[c], (if (c < 7) middle else window)[r], 0.68, true, 0.02, 0.02, score = 0.8))
        } }
    }

    private fun sizeOf(desks: List<MappedDesk>) = checkNotNull(gridOf(desks)).let { Triple(it.rows, it.cols.size, it.toLayout().seats().size) }

    @Test
    fun `창가 앞쪽 책상을 일부만 찾아도 줄이 늘지 않는다`() {
        assertEquals(Triple(10, 9, 90), sizeOf(hall()))
        // 8칸은 앞의 세 줄을, 9칸은 가운데 두 줄을 못 찾았다.
        assertEquals(Triple(10, 9, 90), sizeOf(hall { r, c, d -> d.takeIf { !(c == 7 && r < 3 || c == 8 && r in 4..5) } }))
    }

    @Test
    fun `붙은 책상 둘을 하나로 봐도 좌석이 늘지 않는다`() {
        // 창가의 뒤쪽 두 칸은 가려져서 조금 넓은 책상 하나로만 보였다.
        val merged = hall { r, c, d -> if (r < 4 || c < 7) d else if (c == 7) d.copy(u = 3.8, width = 0.98) else null }
        assertEquals(Triple(10, 9, 90), sizeOf(merged))
        // 두 배로 넓게 보인 것은 둘로 나눈다.
        val double = hall { r, c, d -> if (r != 6 || c < 7) d else if (c == 7) d.copy(u = 4.0, width = 1.36) else null }
        assertEquals(Triple(10, 9, 90), sizeOf(double))
    }

    @Test
    fun `창가 선반과 교탁은 칸이나 줄이 되지 않는다`() {
        val shelf = listOf(2.4, 6.1, 9.8).mapIndexed { i, v -> MappedDesk(200 + i, 5.4, v, 2.1, true, 0.1, 0.1, score = 0.45) }
        val lectern = MappedDesk(300, 3.7, 0.0, 0.7, true, 0.05, 0.05, score = 0.83)
        assertEquals(Triple(10, 9, 90), sizeOf(hall() + shelf + lectern))
    }

    @Test
    fun `안내가 좌우로 깜박이지 않는다`() {
        for (seed in 0L..2L) {
            val walk = walk(long, seed, forward = true)
            val room = roomAt(walk)
            val guide = ScanGuide()
            val aims = walk.looks.map { (look, boxes) ->
                room.add(look, boxes)
                guide.saw(look)
                guide.check(room.plan(), look).aim
            }
            val changes = aims.zipWithNext().count { (a, b) -> a != b }
            assertTrue("90장면에 $changes 번 바뀌었다", changes <= 14)
        }
    }

    private fun boxAt(left: Double, right: Double, cutRight: Boolean = false) = SeenBox(left, right, -0.1, false, cutRight, 0.8)

    @Test
    fun `나란한 책상 둘을 따로 찾았으면 둘을 묶은 상자는 버린다`() {
        val left = boxAt(-0.2, 0.0)
        val right = boxAt(0.01, 0.2)
        assertEquals(listOf(left, right), withoutPairs(listOf(boxAt(-0.2, 0.2), left, right)))
        // 한쪽만 찾았으면 묶은 상자가 나머지 책상을 알려 준다.
        assertEquals(2, withoutPairs(listOf(boxAt(-0.2, 0.2), left)).size)
    }

    @Test
    fun `눈앞의 책상은 이름이 정해지기 전에도 칸을 깐다`() {
        val room = RoomMap().apply { axis.force(0.0) }
        val look = Look(0.0, 0.0, 0.0, 0.0, -0.3, 0.73, 0.41)
        val at = checkNotNull(look.show(0.2, 2.5, 0.7, 0.45, -0.75))
        room.add(look, listOf(SeenBox(at.left, at.right, at.top, false, false, 0.8)))
        val plan = room.plan()
        assertNull(plan.grid)
        assertEquals(0.2, plan.loose.single().u, 0.05)
        // 점수가 낮은 것은 책상인지 더 본다.
        val doubtful = RoomMap().apply { axis.force(0.0) }
        doubtful.add(look, listOf(SeenBox(at.left, at.right, at.top, false, false, 0.45)))
        assertTrue(doubtful.plan().loose.isEmpty())
    }

    @Test
    fun `화면 끝에서 잘린 책상은 다른 책상의 폭을 빌려 자리를 짐작한다`() {
        val room = RoomMap().apply { axis.force(0.0) }
        val spots = listOf(-0.9 to 2.6, -0.1 to 2.6, -0.9 to 3.7, -0.1 to 3.7, 0.7 to 3.7)
        val look = Look(0.0, 0.0, 0.0, 0.0, -0.25, 0.5, 0.41)
        fun boxes(all: List<Pair<Double, Double>>) = all.map { (u, v) -> checkNotNull(look.show(u, v, 0.7, 0.45, -0.75)).let { SeenBox(it.left, it.right, it.top, false, false, 0.8) } }
        repeat(4) { room.add(look, boxes(spots)) }
        val cut = checkNotNull(look.show(1.2, 2.6, 0.7, 0.45, -0.75))
        assertTrue(cut.left < look.tanX && cut.right > look.tanX)
        room.add(look, boxes(spots) + SeenBox(cut.left, look.tanX, cut.top, false, true, 0.8))
        val found = room.plan().desks.minBy { hypot(it.u - 1.2, it.v - 2.6) }
        assertEquals(1.2, found.u, 0.15)
        assertEquals(0.7, found.width, 0.15)
    }

    @Test
    fun `책상을 하나도 못 찾으면 구조도도 없다`() {
        val room = RoomMap().apply { axis.force(0.3) }
        val look = Look(0.0, 0.0, 0.0, 0.0, -0.2, 0.7, 0.4)
        repeat(5) { room.add(look, emptyList()) }
        assertNull(room.plan().grid)
        assertEquals(ScanAim.FIND_DESKS, ScanGuide().check(room.plan(), look).aim)
    }

    @Test
    fun `장면에 보인 자리를 바닥에 놓으면 원래 자리로 돌아온다`() {
        val look = Look(0.4, -0.2, 0.1, 0.7, -0.25, 0.7, 0.4)
        val ahead = look.ahead(2.0, 3.0, -0.7)
        val back = checkNotNull(look.onFloor(look.x(2.0, 3.0, ahead), look.y(2.0, 3.0, -0.7, ahead), -0.7))
        assertEquals(2.0, back[0], 1e-9)
        assertEquals(3.0, back[1], 1e-9)
        assertEquals(ahead, back[2], 1e-9)
    }

    @Test
    fun `비스듬히 놓인 방의 방향을 바닥의 선으로 찾는다`() {
        val size = 320
        for (turn in listOf(0.1, 0.4, 0.75, 1.2)) {
            val look = Look(0.0, 0.0, 0.0, 0.2, -0.35, 0.73, 0.41)
            // 방과 나란한 60cm 타일을 위에서 내려다본 장면. 카메라처럼 한 점에 여러 곳의 밝기를 섞는다.
            fun light(i: Double, j: Double): Double {
                val (a, b) = look.onFloor((i / size * 2 - 1) * look.tanX, (1 - j / size * 2) * look.tanY, -1.4) ?: return 90.0
                val u = a * cos(turn) - b * sin(turn)
                val v = a * sin(turn) + b * cos(turn)
                // 방과 나란한 벽에서 바닥이 끝난다.
                if (abs(u) > 4.8 || abs(v) > 7.2) return 90.0
                return if (Math.floorMod((floor(u / 0.6) + floor(v / 0.6)).toInt(), 2) == 0) 200.0 else 60.0
            }
            val gray = ByteArray(size * size) { at ->
                (0 until 16).sumOf { k -> light(at % size + (k % 4 + 0.5) / 4, at / size + (k / 4 + 0.5) / 4) }.div(16).toInt().toByte()
            }
            val axis = RoomAxis().apply { see(look, gray, size, size) }
            assertEquals(turn, checkNotNull(axis.angle), 0.02)
        }
    }

    private operator fun DoubleArray.component1() = get(0)
    private operator fun DoubleArray.component2() = get(1)
}
