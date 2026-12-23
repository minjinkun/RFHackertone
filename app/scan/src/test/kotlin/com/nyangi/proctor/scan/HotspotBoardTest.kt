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
    private var cue: Int? = null
    private var old = false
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
                    val cueJson = cue?.let { ""","cue":$it""" } ?: ""
                    val line = if (now == null) """{"state":"searching","ssid":"$ssid","limit":$limit,"band":"$band"$cueJson}""" else
                        """{"state":"ok","rssi":$now,"raw":$now,"count":9,"ago":80,"ch":6,"alarm":${now >= limit}${if (clock > 0) ""","t":${clock * ++said}""" else ""},"ssid":"$ssid","limit":$limit,"band":"$band"$cueJson,"name":"","devices":3}"""
                    val bytes = (line + "\r\n").toByteArray()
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
                        if (command.startsWith("C")) cue = command.drop(1).toInt()
                    }
                }

                override fun close() { closed++ }
            }
        }
    }

    /** 가짜 보드는 기다리지 않으므로 읽기 [steps]번만큼만 돌리고 멈춘다. */
    private fun board(steps: Int, target: BoardTarget = BoardTarget("ms1234", -50), at: (Int, HotspotBoard) -> Unit = { _, _ -> }): Pair<HotspotBoard, List<BoardState>> {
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
        assertEquals(BoardState.Hearing("ms1234", -42, 80, 6, -50, true, devices = 3), seen.last())
        assertEquals(1, closed)
    }

    @Test
    fun sendsSettingsOnceWhenTheBoardAgrees() {
        val (_, seen) = board(100, BoardTarget("다른 폰", -35))
        assertEquals(listOf("T-35\nS다른 폰\nB0\n"), written)
        assertEquals(BoardState.Hearing("다른 폰", -42, 80, 6, -35, false, devices = 3), seen.last())
    }

    @Test
    fun repeatsSettingsTheBoardMissed() {
        deaf = true
        board(65, BoardTarget("ms1234", -35)) { n, _ -> if (n == 40) deaf = false }
        assertEquals(3, written.size)
        assertEquals(-35, limit)
    }

    @Test
    fun changesTheTargetWhileConnected() {
        board(20) { n, board -> if (n == 10) board.target = BoardTarget("b", -60) }
        assertEquals("T-60\nSb\nB0\n", written.last())
        assertEquals("b", ssid)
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

    /** 대역을 모르는 예전 펌웨어가 보낸 핫스팟 값을 블루투스 값으로 보여 주지 않는다. */
    @Test
    fun anOldBoardNeverPassesHotspotValuesAsBluetooth() {
        old = true
        val (_, seen) = board(20, BoardTarget("ms1234", -50, BoardBand.BLE))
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
        assertEquals(BoardState.Searching("ms1234"), board(3).second.last())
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
    fun supportsNamelessRfModeAndHackRfChannelCue() {
        val (_, seen) = board(20, BoardTarget("", -40, BoardBand.HOTSPOT, cueChannel = 6)) { n, board ->
            if (n == 8) board.skipNearby(true)
            if (n == 12) board.target = board.target.copy(cueChannel = 0)
        }
        assertEquals("T-40\nS\nC6\nB0\n", written.first())
        assertTrue("X\n" in written)
        assertEquals("T-40\nS\nC0\nB0\n", written.last())
        assertEquals("", ssid)
        assertEquals(0, cue)
        assertNull((seen.last() as BoardState.Hearing).ssid)
    }

    @Test
    fun refusesNamesThatCouldInjectCommands() {
        for (bad in listOf("a\nT-1", "가".repeat(11))) assertThrows(IllegalArgumentException::class.java) { BoardTarget(bad, -35) }
        assertThrows(IllegalArgumentException::class.java) { BoardTarget("a", 0) }
        assertThrows(IllegalArgumentException::class.java) { BoardTarget("", -35, cueChannel = 14) }
    }
}
