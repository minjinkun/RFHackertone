package com.nyangi.proctor.scan

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 읽을 때마다 가상 시간이 100ms 흐르는 가짜 보드. 펌웨어처럼 받은 설정을 돌려준다. */
@OptIn(ExperimentalCoroutinesApi::class)
class HotspotBoardTest {
    private var plugged = true
    private var allowed = true
    private var talking = true
    private var deaf = false
    private var ssid = "ms1234"
    private var limit = -50
    private var rssi: Int? = -42
    private var band = "wifi"
    private var old = false
    private var seen: String? = null
    private var focus = ""
    private var opened = 0
    private var closed = 0
    private val written = ArrayList<String>()
    private var time = 0L
    private var clock = 0
    private var said = 0

    private val usb = object : BoardUsb {
        override fun obstacle() = if (!plugged) BoardState.Unplugged else if (!allowed) BoardState.NeedsPermission else null
        override fun askPermission() { allowed = true }
        override fun open(): BoardPort {
            opened++
            return object : BoardPort {
                override fun read(into: ByteArray): Int {
                    time += 100
                    if (!plugged) throw IOException("보드가 빠짐")
                    if (!talking) return 0
                    val now = rssi
                    val fw = if (old) 3 else 4
                    val line = if (now == null) """{"state":"searching","ssid":"$ssid","focus":"$focus","fw":$fw,"limit":$limit,"band":"$band"}""" else
                        """{"state":"ok","rssi":$now,"raw":$now,"count":9,"ago":80,"ch":6,"alarm":${now >= limit}${if (clock > 0) ""","t":${clock * ++said}""" else ""},"ssid":"$ssid","focus":"$focus","fw":$fw,"limit":$limit,"band":"$band","name":"","devices":3}"""
                    val bytes = (line + "\r\n" + seen.orEmpty()).toByteArray()
                    bytes.copyInto(into)
                    return bytes.size
                }

                override fun write(bytes: ByteArray) {
                    val text = bytes.decodeToString()
                    written += text
                    if (deaf) return
                    for (command in text.lines()) {
                        if (command.startsWith("T")) limit = command.drop(1).toInt()
                        if (command.startsWith("B") && !old) band = if (command == "B1") "ble" else "wifi"
                        if (command.startsWith("S")) ssid = command.drop(1)
                        if (command.startsWith("F")) focus = command.drop(1)
                    }
                }

                override fun close() { closed++ }
            }
        }
    }

    /** 가짜 보드는 기다리지 않으므로 읽기 [steps]번만큼만 돌리고 멈춘다. */
    private fun board(steps: Int, target: BoardTarget = BoardTarget(-50), at: (Int, HotspotBoard) -> Unit = { _, _ -> }): Pair<HotspotBoard, List<BoardState>> {
        val seen = ArrayList<BoardState>()
        lateinit var board: HotspotBoard
        var n = 0
        val stop = IllegalStateException("끝")
        val counted = object : BoardUsb by usb {
            fun step() {
                if (n > 0) seen += board.state.value
                at(n, board)
                if (n++ == steps) throw stop
            }
            override fun obstacle(): BoardState? = usb.obstacle().also { if (it != null) step() }
            override fun open(): BoardPort = usb.open().let { port ->
                object : BoardPort by port {
                    override fun read(into: ByteArray): Int { step(); return port.read(into) }
                }
            }
        }
        val scope = TestScope(StandardTestDispatcher())
        board = HotspotBoard(counted, target, { time }, StandardTestDispatcher(scope.testScheduler))
        val end = assertThrows(IllegalStateException::class.java) { scope.runTest { board.run() } }
        assertEquals("끝", end.message)
        return board to seen
    }

    @Test
    fun readsTheStrength() {
        val (_, seen) = board(3)
        assertEquals(BoardState.Hearing(-42, 80, 6, -50, true, devices = 3), seen.last())
        assertEquals(1, closed)
    }

    @Test
    fun sendsSettingsOnceWhenTheBoardAgrees() {
        val (_, seen) = board(100, BoardTarget(-35))
        assertEquals(listOf("T-35\nS\nF\nB0\n"), written)
        assertEquals("이름 하나로 좁혀 둔 것을 푼다", "", ssid)
        assertEquals(BoardState.Hearing(-42, 80, 6, -35, false, devices = 3), seen.last())
    }

    @Test
    fun repeatsSettingsTheBoardMissed() {
        deaf = true
        board(65, BoardTarget(-35)) { n, _ -> if (n == 40) deaf = false }
        assertEquals(3, written.size)
        assertEquals(-35, limit)
    }

    @Test
    fun changesTheTargetWhileConnected() {
        board(20) { n, board -> if (n == 10) board.target = BoardTarget(-60) }
        assertEquals("T-60\nS\nF\nB0\n", written.last())
        assertEquals(-60, limit)
    }

    @Test
    fun switchesTheBandAndDropsValuesFromTheOldOne() {
        val (_, seen) = board(20) { n, board ->
            if (n == 10) board.target = board.target.copy(band = BoardBand.BLE)
            if (n == 15) board.skipNearby()
        }
        assertEquals("X\n", written.last())
        assertTrue(BoardState.Silent in seen.drop(3))
        assertEquals(BoardBand.BLE, (seen.last() as BoardState.Hearing).band)
    }

    /** 예전 펌웨어는 이름 하나만 듣는다. 들리는 기기가 그것뿐인 것처럼 보여 주지 않는다. */
    @Test
    fun anOldBoardIsNotUsed() {
        old = true
        val (_, seen) = board(20)
        assertEquals(BoardState.Silent, seen.last())
        assertTrue(seen.none { it is BoardState.Hearing })
    }

    @Test
    fun tellsHowFarBehindTheValuesAre() {
        // 보드 시계로는 60ms씩 가는데 폰은 100ms마다 읽어 점점 밀린다.
        clock = 60
        val late = board(12).second.filterIsInstance<BoardState.Hearing>().map { it.lateMs }
        assertEquals(0L, late.first())
        assertEquals(40L * (late.size - 1), late.last())
    }

    @Test
    fun dropsOldValuesWhenTheBoardGoesQuiet() {
        val (_, seen) = board(80) { n, _ -> if (n == 10) talking = false }
        assertTrue(seen[20] is BoardState.Hearing)
        assertEquals(BoardState.Silent, seen.last())
    }

    @Test
    fun reconnectsAfterUnplugging() {
        val (_, seen) = board(30) { n, _ ->
            if (n == 10) plugged = false
            if (n == 15) plugged = true
        }
        assertTrue(BoardState.Unplugged in seen)
        assertTrue(seen.last() is BoardState.Hearing)
        assertEquals(2, opened)
        assertEquals(2, closed)
    }

    @Test
    fun waitsForPermission() {
        allowed = false
        val (_, seen) = board(10) { n, board -> if (n == 4) board.askPermission() }
        assertEquals(BoardState.NeedsPermission, seen.first())
        assertTrue(seen.last() is BoardState.Hearing)
    }

    @Test
    fun showsSearchingWithoutAValue() {
        rssi = null
        assertEquals(BoardState.Searching(), board(3).second.last())
    }

    @Test
    fun joinsPiecesAndSkipsNoise() {
        val lines = LineReader()
        val bytes = "boot: 0x3\n{\"state\":\"searching\",\"ssid\":\"한글\"}\n{\"sta".toByteArray()
        val got = bytes.flatMap { lines.add(byteArrayOf(it), 1) }
        assertEquals(2, got.size)
        assertNull(boardMessage(got[0]))
        assertEquals("한글", boardMessage(got[1])?.ssid)
        // 값이 빠진 줄을 0으로 채우지 않는다.
        assertNull(boardMessage("""{"state":"ok","rssi":-40}""")!!.state())
    }

    @Test
    fun refusesAnImpossibleThreshold() {
        assertThrows(IllegalArgumentException::class.java) { BoardTarget(0) }
    }

    @Test
    fun passesOnEveryDeviceWithItsName() {
        val names = """{"state":"names","band":"wifi","names":{"aa":"한글 \"폰\"","bb":"공유기"}}"""
        seen = names + "\n" + """{"state":"seen","band":"wifi","t":5,"seen":[["aa",-40,6,30],["bb",-71,11,250],["cc",-60]]}""" + "\n"
        val (board, states) = board(6)
        assertEquals(mapOf("aa" to "한글 \"폰\"", "bb" to "공유기"), board.names)
        assertTrue("목록이 와도 가장 센 기기는 그대로 보인다", states.last() is BoardState.Hearing)
    }

    /** 값이 빠진 기기는 0으로 채우지 않고 빼고, 다른 대역의 목록은 그 대역으로 남는다. */
    @Test
    fun readsTheListOfDevices() {
        val got = boardMessage("""{"state":"seen","band":"ble","t":5,"seen":[["aa",-40,0,30],["bb",-71,0,250],["cc",-60]]}""")!!
        assertEquals(listOf(BoardSighting("aa", BoardBand.BLE, -40, 970), BoardSighting("bb", BoardBand.BLE, -71, 750)), got.sightings(1000))
        assertNull(got.state())
    }

    /** 학교 공유기가 더 세도 경보는 남은 기기로 정한다. */
    @Test
    fun theAlarmSkipsIgnoredNames() {
        val loudest = LoudestDevice { it == "school" }
        fun heard(id: String, rssi: Int, vararg at: Long) = loudest.add(at.map { BoardSighting(id, BoardBand.HOTSPOT, rssi, it, 6) })
        val names = mapOf("ap" to "school", "phone" to "폰")
        heard("ap", -20, 0, 500)
        assertEquals(BoardState.Searching(), loudest.state(600, -35, names))
        heard("phone", -50, 600, 1000)
        heard("ap", -20, 900)
        assertEquals(BoardState.Hearing(-50, 100, 6, -35, false, name = "폰", devices = 1), loudest.state(1100, -35, names))
        heard("phone", -30, 3200, 3600)
        assertTrue((loudest.state(3700, -35, names) as BoardState.Hearing).alarm)
        assertEquals("못 들으면 꺼진다", BoardState.Searching(), loudest.state(9000, -35, names))
        // 이름이 아직 오지 않은 기기에는 바로 울리지 않고, 끝내 없으면 이름을 숨긴 것으로 보고 울린다.
        heard("hidden", -20, 9000, 9400)
        assertEquals(BoardState.Searching(), loudest.state(9500, -35, names))
        heard("hidden", -20, 19000, 19400)
        assertTrue((loudest.state(19500, -35, names) as BoardState.Hearing).alarm)
    }

    @Test
    fun followsAllDevicesEvenIfTheBoardWasNarrowed() {
        focus = "aa"
        board(20)
        assertEquals("", focus)
    }
}
