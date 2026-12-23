package com.nyangi.proctor

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nyangi.proctor.core.Arrival
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.core.RoomCheck
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.data.CheckMemory
import com.nyangi.proctor.data.RoomListener
import com.nyangi.proctor.data.SignalMeter
import com.nyangi.proctor.data.example
import com.nyangi.proctor.data.findDevices
import com.nyangi.proctor.route.metersOf
import com.nyangi.proctor.route.planMeasurement
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.ScanProblem
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import java.time.Instant
import kotlin.math.hypot
import kotlin.math.log10
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** 시험 전에 들리던 신호를 기억해 두고 새로 나타난 기기를 가려내는 일. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CheckTest {
    private val room = Samples.large
    private val stops = room.planMeasurement()!!.stops
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("check", Context.MODE_PRIVATE)
    private var time = 1_000_000_000L

    private fun reading(key: String, dbm: Double, kind: SignalKind = SignalKind.WIFI_AP) = DeviceReading(key, kind, "이름 $key", dbm, dbm.toInt(), 3, emptyList())
    private fun zone(devices: List<DeviceReading>, unmeasured: Set<SignalKind> = emptySet()) = ZoneMeasurement("", Instant.EPOCH, 10_000, 2, unmeasured, devices)

    /** [at]에 놓인 기기를 [stop]에서 들은 것. */
    private fun heard(key: String, at: GridPoint, stop: GridPoint, power: Double = -45.0, kind: SignalKind = SignalKind.WIFI_AP): DeviceReading {
        val (x, y) = room.metersOf(at)
        val (sx, sy) = room.metersOf(stop)
        return reading(key, power - 24 * log10(hypot(hypot(x - sx, y - sy), .5)), kind)
    }

    private inner class FakeListener : RoomListener {
        var trouble = emptySet<ScanProblem>()
        var running = 0
        var answer: suspend (String) -> ZoneMeasurement = { zone(emptyList()) }
        override fun problems() = trouble

        /** 실제 스캐너처럼 겹쳐 돌리면 죽는다. */
        override suspend fun run() = try { check(++running == 1) { "이미 스캔 중" }; awaitCancellation() } finally { running-- }
        override suspend fun measure(zoneId: String) = answer(zoneId)
    }

    private val meter = FakeListener()

    /** 위치를 찾을 때 재는 장치. 점검과 같은 비밀값을 쓰는 것으로 친다. */
    private val board = object : SignalMeter {
        override val band = MutableStateFlow(SignalKind.WIFI_AP)
        override val problem = flowOf(null)
        override fun askPermission() = Unit
        override suspend fun measure(zoneId: String) = meter.answer(zoneId)
    }

    private fun start() = AppViewModel(
        prefs,
        object : PhotoCamera {
            @Composable
            override fun Preview(modifier: Modifier) = Unit
            override suspend fun take(): CapturedPhoto = error("카메라 없음")
        },
        object : DeskRecognizer {
            override suspend fun recognize(photos: List<CapturedPhoto>, rows: Int?, cols: Int?): ClassroomLayout = error("모델 없음")
        },
        ::example, meter = board, listener = meter, clock = { time },
    )

    private fun AppViewModel.check(vararg devices: DeviceReading, unmeasured: Set<SignalKind> = emptySet()): RoomCheck {
        meter.answer = { zone(devices.toList(), unmeasured) }
        openCheck()
        measureCheck()
        return check.value.also { assertFalse(it.measuring) }
    }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `점검한 뒤 새로 나타난 핫스팟이 더 센 기기보다 먼저 나온다`() {
        val model = start()
        model.editLayout(room)
        model.check(reading("공유기", -50.0), reading("이어폰", -60.0, SignalKind.BLE))
        model.closeCheck()
        assertEquals(0, meter.running)

        meter.answer = { id ->
            val stop = stops[id.toInt()]
            zone(listOf(
                heard("공유기", GridPoint(1f, 1f), stop, power = -30.0),
                heard("이어폰", GridPoint(5f, 3f), stop, power = -35.0, kind = SignalKind.BLE),
                heard("처음 듣는 이어폰", GridPoint(5f, 1f), stop, power = -35.0, kind = SignalKind.BLE),
                heard("핫스팟", GridPoint(3f, 3f), stop, power = -50.0),
                heard("먼 공유기", GridPoint(3f, 1f), stop, power = -80.0),
            ))
        }
        model.startSurvey(stops)
        for (i in 0..2) {
            model.measureStop(i)
            runBlocking { withTimeout(20_000) { model.survey.first { i in it!!.measured } } }
        }
        val found = model.survey.value!!.devices.associate { it.name to it.arrival }
        assertEquals("이름 핫스팟", model.survey.value!!.devices.first().name)
        assertEquals(
            mapOf(
                "이름 핫스팟" to Arrival.NEW, "이름 공유기" to Arrival.BEFORE, "이름 이어폰" to Arrival.BEFORE,
                // 주소가 바뀐 이어폰과 들렸다 안 들렸다 하는 약한 신호는 새로 왔다고 하지 않는다.
                "이름 처음 듣는 이어폰" to Arrival.UNKNOWN, "이름 먼 공유기" to Arrival.UNKNOWN,
            ),
            found,
        )
    }

    @Test
    fun `점검하지 않으면 새 기기라고 하지 않고, 점검하면 약한 새 기기도 밀려나지 않는다`() {
        val crowd = List(60) { "공유기 $it" }
        val zones = (0..2).associateWith { i ->
            zone(crowd.mapIndexed { n, key -> heard(key, GridPoint(3f, 3f), stops[i], power = -30.0 - n / 4.0) } + heard("핫스팟", GridPoint(3f, 3f), stops[i], power = -55.0))
        }
        val plain = room.findDevices(stops, zones, 0)
        assertTrue(plain.all { it.arrival == null } && plain.none { it.key == "핫스팟" })

        val memory = CheckMemory(prefs) { time }
        val before = memory.add(zone(crowd.map { reading(it, -40.0) }))
        val found = room.findDevices(stops, zones, 0, before)
        assertEquals(40, found.size)
        assertEquals("핫스팟" to Arrival.NEW, found.first().let { it.key to it.arrival })
    }

    @Test
    fun `두 곳에서 재면 합치고, 한참 뒤에 다시 재면 새로 점검한다`() {
        val model = start()
        model.editLayout(room)
        assertFalse(model.check.value.done)
        model.check(reading("a", -70.0), reading("b", -60.0), unmeasured = setOf(SignalKind.BLE))
        assertEquals(setOf(SignalKind.BLE), model.check.value.unmeasured)
        time += 60_000
        val two = model.check(reading("a", -40.0), reading("c", -80.0))
        assertEquals(Triple(2, 3, time), Triple(two.spots, two.count, two.at))
        assertEquals(listOf("a" to -40, "b" to -60, "c" to -80), two.devices.map { it.key to it.strongestDbm })
        assertTrue(two.unmeasured.isEmpty())

        time += RoomCheck.ADD_WITHIN_MS + 1
        val again = model.check(reading("d", -50.0))
        assertEquals(1 to listOf("d"), again.spots to again.devices.map { it.key })
        assertEquals(1, again.count)
    }

    @Test
    fun `앱을 다시 켜도 이어지지만 이름은 남기지 않고, 지우거나 오래되면 비밀값까지 버린다`() {
        fun memory() = CheckMemory(prefs) { time }
        fun CheckMemory.key() = deviceKeys.keyOf(SignalKind.WIFI_AP, "AA:BB:CC:DD:EE:FF")
        assertNotEquals("점검하지 않으면 켤 때마다 다르다", memory().key(), memory().key())

        val first = memory()
        first.add(zone(listOf(reading("a", -50.0), reading("b", -50.0))))
        assertEquals(first.key(), memory().key())
        assertFalse(prefs.all.values.any { "이름" in "$it" })
        val model = start()
        assertEquals(RoomCheck(1, time, 2), model.check.value)

        time += RoomCheck.KEEP_MS + 1
        model.openCheck()
        assertFalse(model.check.value.done)
        assertNull(memory().baseline())
        assertNotEquals(first.key(), memory().key())
        assertFalse(prefs.contains("check"))
    }

    @Test
    fun `다른 강의실을 고르면 지우고 같은 강의실이면 둔다`() {
        val model = start()
        val b105 = RoomName("예시대학교", "공학관", "B105")
        model.chooseRoom(b105)
        model.editLayout(room)
        model.saveRoom(b105)
        model.check(reading("a", -50.0))
        model.chooseRoom(b105)
        assertTrue(model.check.value.done)
        model.chooseRoom(b105.copy(room = "B107"))
        assertFalse(model.check.value.done)
        assertFalse(prefs.contains("check"))
    }

    @Test
    fun `재지 못하면 점검한 것으로 치지 않고, 재다 닫으면 멈춘다`() {
        val model = start()
        model.editLayout(room)
        meter.trouble = setOf(ScanProblem.PERMISSION)
        model.openCheck()
        model.measureCheck()
        assertEquals(setOf(ScanProblem.PERMISSION), model.check.value.problems)
        assertFalse(model.check.value.measuring || model.check.value.done)
        meter.trouble = emptySet()

        val failed = model.check(unmeasured = SignalKind.entries.toSet())
        assertTrue(failed.error != null && !failed.done)

        val waiting = CompletableDeferred<ZoneMeasurement>()
        meter.answer = { waiting.await() }
        model.measureCheck()
        assertTrue(model.check.value.measuring && model.check.value.error == null)
        model.closeCheck()
        waiting.complete(zone(listOf(reading("a", -50.0))))
        assertFalse(model.check.value.measuring || model.check.value.done)
        assertEquals(0, meter.running)

        // 닫자마자 다시 열거나 두 번 열어도 스캔이 겹치지 않고, 위치 재기는 다른 장치라 점검을 멈추지 않는다.
        model.openCheck()
        model.openCheck()
        assertEquals(1, meter.running)
        model.startSurvey(stops)
        model.endSurvey()
        assertEquals("점검 화면이 아직 듣고 있다", 1, meter.running)
        model.closeCheck()
        assertEquals(0, meter.running)
    }
}
