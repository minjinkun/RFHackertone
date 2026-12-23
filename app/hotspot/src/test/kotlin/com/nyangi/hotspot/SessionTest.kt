package com.nyangi.hotspot

import com.nyangi.proctor.scan.DeviceKeys
import com.nyangi.proctor.scan.PositionM
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.WifiEvent
import com.nyangi.proctor.scan.locateDevices
import com.nyangi.proctor.scan.zoneMeasurementFromJson
import java.io.File
import java.time.Instant
import java.util.zip.ZipFile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val AP = "AA:BB:CC:00:00:01"
private const val HOTSPOT = "AA:BB:CC:00:00:02"

/** 6초마다 한 번씩 끝나는 가짜 검색. 구현을 확인하는 데만 쓴다. */
private class FakeFeed(private val clock: () -> Long) : WifiFeed {
    override val events = MutableSharedFlow<WifiEvent>(extraBufferCapacity = 100)
    override val error = MutableStateFlow<String?>(null)
    private val keys = DeviceKeys()
    var hotspotOn = false
    var runs = 0
    val hotspotKey = keys.keyOf(SignalKind.WIFI_AP, HOTSPOT)
    val apKey = keys.keyOf(SignalKind.WIFI_AP, AP)

    override suspend fun run() {
        runs++
        while (true) {
            val from = clock()
            delay(6_000)
            events.emit(WifiEvent.Heard(keys.keyOf(SignalKind.WIFI_AP, AP), "세종학교 와이파이", 2437, -60, from + 1_000))
            if (hotspotOn) events.emit(WifiEvent.Heard(keys.keyOf(SignalKind.WIFI_AP, HOTSPOT), "상훈의 폰", 5180, -45, from + 3_000))
            events.emit(WifiEvent.Swept(from, clock(), ok = true))
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SessionTest {
    @get:Rule val folder = TemporaryFolder()

    private val opened = ArrayList<Session>()

    /** 실패해도 세션을 닫아야 가짜 검색이 멈추고 시험이 끝난다. */
    private fun check(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            opened.forEach { it.close() }
            runCurrent()
        }
    }

    private fun TestScope.open(setup: Setup = Setup(normalMinutes = 5)): Pair<Session, FakeFeed> {
        val clock = { testScheduler.currentTime + 5_000 }
        val feed = FakeFeed(clock)
        val session = Session(
            feed, setup, PhoneInfo("시험", 35, "0.1"), folder.root, clock,
            startedAt = Instant.parse("2026-12-23T06:00:00Z"), worker = StandardTestDispatcher(testScheduler),
        )
        opened += session
        session.resumeScan()
        runCurrent()
        return session to feed
    }

    private fun TestScope.pass(seconds: Int) {
        advanceTimeBy(seconds * 1000L)
        runCurrent()
    }

    @Test
    fun `정상부터 핫스팟까지 재고 내보낸 파일을 다시 읽는다`() = check {
        val (session, feed) = open()
        pass(150)
        assertEquals(Stage.NORMAL, session.view.value.stage)
        pass(165)
        with(session.view.value) {
            assertEquals(Stage.WAITING, stage)
            assertEquals(30, normalWindows)
            assertFalse(shortOfNormal)
            assertEquals(Quality.GOOD, quality)
        }
        val before = session.view.value.rawCount
        feed.hotspotOn = true
        pass(30)
        assertEquals("전환 중에는 저장하지 않는다", before, session.view.value.rawCount)
        session.setTarget(feed.hotspotKey, true)
        session.startHotspot()
        pass(75)
        assertEquals(Stage.DONE, session.view.value.stage)
        assertEquals(6, session.view.value.hotspotWindows)

        val zip = session.export(File(folder.root, "out"))
        val files = ZipFile(zip).use { z -> z.entries().toList().associate { it.name to z.getInputStream(it).reader().readText() } }
        assertEquals(setOf("raw_rssi.jsonl", "features.jsonl", "features.csv", "zone_measurements.jsonl", "manifest.json"), files.keys)

        val everything = files.values.joinToString("\n")
        for (secret in listOf(AP, HOTSPOT, "세종학교", "상훈")) assertFalse(secret, everything.contains(secret, ignoreCase = true))

        val features = files.getValue("features.jsonl").lines().filter { it.isNotEmpty() }
        assertEquals(CSV_HEADER.split(","), Json.parseToJsonElement(features[0]).jsonObject.keys.toList())
        val rows = features.map { Json.decodeFromString<FeatureRow>(it) }
        val hot = rows.filter { it.deviceKey == feed.hotspotKey && it.status == Status.VALID }
        assertTrue(hot.isNotEmpty() && hot.all { it.truth == Truth.ANOMALY && it.isTarget && it.phase == Phase.HOTSPOT_ON && it.frequencyMhz == 5180 })
        assertNull(hot.first().delta)
        val ap = rows.filter { it.deviceKey == feed.apKey }
        assertEquals("키가 두 단계에서 같다", setOf(Phase.HOTSPOT_OFF, Phase.HOTSPOT_ON), ap.map { it.phase }.toSet())
        assertTrue(ap.all { it.truth == Truth.NORMAL && !it.isTarget })

        val csv = files.getValue("features.csv").lines().filter { it.isNotEmpty() }
        assertEquals(CSV_HEADER, csv[0])
        assertEquals(rows.map { it.toCsv() }, csv.drop(1))
        assertTrue("빈값은 빈칸이다", csv[1].split(",")[9].isEmpty())
        assertEquals(17, csv[1].split(",").size)

        // E의 함수로 그대로 읽히고, 윈도우마다 한 줄이다.
        val zones = files.getValue("zone_measurements.jsonl").lines().filter { it.isNotEmpty() }.map(::zoneMeasurementFromJson)
        assertEquals(36, zones.size)
        assertEquals(rows.map { it.timestamp }.distinct(), zones.map { it.startedAt.toString() })
        val stops = zones.takeLast(3).mapIndexed { i, z -> z.copy(zoneId = "$i") }
        assertTrue(locateDevices(stops, mapOf("0" to PositionM(0.0, 0.0), "1" to PositionM(5.0, 0.0), "2" to PositionM(0.0, 5.0))).isNotEmpty())

        val manifest = Json.decodeFromString<Manifest>(files.getValue("manifest.json"))
        assertTrue(manifest.completed)
        assertEquals(listOf(300, 60), manifest.phases.map { it.measuredSeconds })
        assertEquals(listOf(feed.hotspotKey), manifest.targets)
        assertEquals(files.getValue("raw_rssi.jsonl").lines().count { it.isNotEmpty() }, session.view.value.rawCount)
    }

    @Test
    fun `화면을 벗어나면 저장하고 멈췄다가 이어서 잰다`() = check {
        val (session, feed) = open()
        pass(65)
        session.leaveScreen()
        runCurrent()
        assertTrue(session.view.value.paused)
        val kept = File(folder.root, "${session.id}/features.jsonl").readLines().size
        assertEquals(6, kept)
        pass(600)
        assertEquals("멈춘 동안 시간이 흐르지 않는다", 240_000, session.view.value.remainingMs)
        session.resumeScan()
        session.resume()
        pass(255)
        assertEquals(2, feed.runs)
        assertEquals(Stage.WAITING, session.view.value.stage)
        assertTrue(session.view.value.normalWindows in 28..30)
    }

    @Test
    fun `정상 데이터가 모자라면 알리고 더 잰다`() = check {
        val (session, _) = open()
        pass(100)
        session.pause()
        runCurrent()
        session.finishStage()
        runCurrent()
        assertTrue(session.view.value.shortOfNormal)
        repeat(3) { session.extend() }
        runCurrent()
        assertEquals(Stage.NORMAL, session.view.value.stage)
        pass(195)
        assertEquals(Stage.WAITING, session.view.value.stage)
        assertFalse(session.view.value.shortOfNormal)
    }
}
