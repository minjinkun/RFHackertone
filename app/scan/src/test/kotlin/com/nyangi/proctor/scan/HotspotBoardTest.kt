package com.nyangi.proctor.scan

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val A = "0000000000aa"
private const val B = "0000000000bb"

/** 읽을 때마다 가상 시간이 100ms 흐르는 가짜 보드. 펌웨어처럼 받은 설정을 돌려준다. */
@OptIn(ExperimentalCoroutinesApi::class)
class HotspotBoardTest {
    private var plugged = true
    private var allowed = true
    private var talking = true
    private var deaf = false
    /** 예전 앱이 남긴 이름. 남아 있으면 목록을 보내지 않는다. */
    private var ssid = ""
    private var focus = ""
    private var stubborn = false
    private var limit = -50
    private var rssi: Int? = -42
    private var band = "wifi"
    private var old = false
    private var opened = 0
    private var closed = 0
    private val written = ArrayList<String>()
    private val heard = ArrayList<List<BoardSighting>>()
    private var time = 0L
    private var clock = 0
    private var said = 0
    private var counting = true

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
                    val settings = """"fw":${if (old) 3 else 4},"band":"$band","ssid":"$ssid","focus":"$focus","limit":$limit"""
                    said++
                    val t = if (clock > 0) ""","t":${clock * said}""" else ""
                    val line = when {
                        now == null -> """{"state":"searching",$settings}"""
                        focus.isNotEmpty() -> """{"state":"ok","rssi":$now,"raw":$now,"count":${if (counting) said else 7},"ago":80,"ch":6,"alarm":${now >= limit}$t,"id":"$focus","name":"예시",$settings}"""
                        said % 2 == 0 && ssid.isEmpty() && !old -> listOf(
                            """{"state":"names","band":"$band","names":{"$A":"예시 핫스팟"}}""",
                            """{"state":"seen","band":"$band"$t,"seen":[["$A",$now,6,40],["$B",-81,0,300],["엉뚱한 것",-1,1,1],["$B",null,1,1]]}""",
                        ).joinToString("\r\n")
                        else -> """{"state":"ok","rssi":$now,"ago":80,"ch":6,"alarm":${now >= limit}$t,"id":"$A","name":"","devices":3,"skipped":0,$settings}"""
                    }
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
                        if (command.startsWith("S") && !stubborn) ssid = command.drop(1)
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
        heard.clear()
        scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { board.seen.collect { heard += it } }
        val end = assertThrows(IllegalStateException::class.java) { scope.runTest { board.run() } }
        assertEquals("끝", end.message)
        return board to seen
    }

    private val strongest = BoardState.Hearing(-42, 80, 6, -50, true, id = A, devices = 3)

    @Test
    fun hearsEveryDevice() {
        val (board, seen) = board(6)
        assertEquals(strongest, seen.last())
        // 블루투스처럼 채널이 0이면 모르는 것이고, 모양이 다른 항목은 0으로 채우지 않고 버린다.
        assertEquals(listOf(BoardSighting(A, BoardBand.HOTSPOT, -42, 6, 160), BoardSighting(B, BoardBand.HOTSPOT, -81, null, -100)), heard.first())
        assertEquals(mapOf(A to "예시 핫스팟"), board.names.value)
        assertEquals(1, closed)
    }

    @Test
    fun sendsSettingsOnceWhenTheBoardAgrees() {
        val (_, seen) = board(100, BoardTarget(-35))
        assertEquals(listOf("T-35\nS\nF\nB0\n"), written)
        assertEquals(strongest.copy(alertDbm = -35, alarm = false), seen.last())
    }

    @Test
    fun repeatsSettingsTheBoardMissed() {
        deaf = true
        board(65, BoardTarget(-35)) { n, _ -> if (n == 40) deaf = false }
        assertEquals(3, written.size)
        assertEquals(-35, limit)
    }

    /** 예전 앱이 남긴 핫스팟 이름이 있으면 목록이 오지 않는다. 지워질 때까지 다시 보낸다. */
    @Test
    fun clearsTheNameAnOldAppLeft() {
        ssid = "ms1234"
        stubborn = true
        board(65) { n, _ -> if (n == 40) stubborn = false }
        assertEquals("", ssid)
        assertTrue(written.size > 1)
        assertTrue(heard.isNotEmpty())
    }

    @Test
    fun followsOneDeviceAndCountsEachReadingOnce() {
        val (board, seen) = board(30) { n, board ->
            if (n == 10) { heard.clear(); board.target = BoardTarget(-60, focus = B) }
            if (n == 20) counting = false
        }
        assertEquals("T-60\nS\nF$B\nB0\n", written.last())
        assertEquals(B, (seen.last() as BoardState.Hearing).id)
        assertEquals("예시", board.names.value[B])
        // 새로 들은 것이 없으면 같은 값을 되풀이해 보낸다.
        val followed = heard.flatten().filter { it.id == B && it.rssiDbm == -42 }
        assertTrue("${followed.size}", followed.size in 8..11)
    }

    @Test
    fun oldFirmwareIsNotReadAsHearingEverything() {
        old = true
        val (_, seen) = board(10)
        assertEquals(BoardState.Outdated, seen.last())
        assertTrue(heard.isEmpty())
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

    @Test
    fun tellsHowFarBehindTheValuesAre() {
        // 보드 시계로는 60ms씩 가는데 폰은 100ms마다 읽어 점점 밀린다.
        clock = 60
        focus = A
        val late = board(12, BoardTarget(-50, focus = A)).second.filterIsInstance<BoardState.Hearing>().map { it.lateMs }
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
    fun refusesIdsThatCouldInjectCommands() {
        for (bad in listOf("", "a\nT-1", "0000000000\n1", "ABCDEFABCDEF")) assertThrows(IllegalArgumentException::class.java) { BoardTarget(-35, focus = bad) }
        assertThrows(IllegalArgumentException::class.java) { BoardTarget(0) }
    }
}
