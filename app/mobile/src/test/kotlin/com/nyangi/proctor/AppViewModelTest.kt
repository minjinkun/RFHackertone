package com.nyangi.proctor

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.RoomScale
import com.nyangi.proctor.core.RoomSharing
import com.nyangi.proctor.core.SourceMode
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.seats
import com.nyangi.proctor.data.knownRooms
import com.nyangi.proctor.layout.problems
import com.nyangi.proctor.route.planMeasurement
import com.nyangi.proctor.data.example
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AppViewModelTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("test", Context.MODE_PRIVATE)
    private val asked = mutableListOf<Pair<Int?, Int?>>()
    private var answer: (Int?, Int?) -> ClassroomLayout = { r, c -> gridLayout(r ?: 3, c ?: 4) }

    private val camera = object : PhotoCamera {
        var broken = false

        @Composable
        override fun Preview(modifier: Modifier) = Unit
        override suspend fun take() = if (broken) error("권한 없음") else CapturedPhoto("없는 파일.jpg", FloatArray(9), 67f)
    }

    private val recognizer = object : DeskRecognizer {
        override suspend fun recognize(photos: List<CapturedPhoto>, rows: Int?, cols: Int?): ClassroomLayout {
            asked += rows to cols
            return answer(rows, cols)
        }
    }

    private fun model() = AppViewModel(prefs, camera, recognizer, ::example)

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `사진 없이 줄과 칸을 정하면 저장되고 다시 켜도 남는다`() {
        val model = model()
        assertNull(model.setup.value.layout)
        model.setCounts(3, 4)
        model.setCounts(3, 5)
        assertEquals(15, model.setup.value.layout!!.desks.size)
        assertTrue(asked.isEmpty())
        assertEquals(model.setup.value.layout, model().setup.value.layout)
    }

    @Test
    fun `사진이 있으면 고친 수에 맞춰 다시 찾고, 재 둔 책상 위치는 지키다`() {
        val model = model()
        model.takePhoto()
        model.findDesks()
        assertEquals(1, model.setup.value.photos.size)
        val scale = RoomScale(1f, 1f, 7f, 5f)
        model.editLayout(model.setup.value.layout!!.copy(scale = scale))
        model.setCounts(4, 4)
        assertEquals(listOf(null to null, 4 to 4), asked)
        assertFalse(model.setup.value.working)
        assertEquals(1f, model.setup.value.layout!!.scale!!.firstX)
    }

    @Test
    fun `찍기나 찾기에 실패하면 이유를 알리고 구조도는 그대로 둔다`() {
        val model = model()
        camera.broken = true
        model.takePhoto()
        assertTrue(model.setup.value.error!!.startsWith("사진을 찍지 못했습니다"))
        camera.broken = false
        model.takePhoto()
        assertNull(model.setup.value.error)

        model.setCounts(2, 3)
        answer = { _, _ -> error("책상 없음") }
        model.findDesks()
        assertTrue(model.setup.value.error!!.startsWith("사진에서 책상을 찾지 못했습니다"))
        assertFalse(model.setup.value.working)
        assertEquals(6, model.setup.value.layout!!.desks.size)
    }

    @Test
    fun `예시를 고르면 바로 이어지고, 잘못된 주소는 이유를 알린다`() = runBlocking {
        val model = model()
        model.setCounts(3, 4)
        assertNull(model.monitor.value)
        model.useExample()
        val live = withTimeout(5000) { model.monitor.first { it?.connection == Connection.LIVE } }!!
        assertEquals("A 시험실", live.snapshot.session.displayName)

        model.useServer("주소 아님")
        val wrong = withTimeout(5000) { model.monitor.first { it?.connection == Connection.LOST } }!!
        assertTrue(wrong.error!!.startsWith("서버 주소를 확인해 주세요"))
        assertNull(wrong.lastReceivedAt)
        assertTrue(wrong.snapshot.sensors.isEmpty())
    }

    private val room301 = RoomName("예시대학교", "공학관", "301호")

    @Test
    fun `넣어 둔 서버가 있으면 묻지 않고 연결하고, 직접 넣은 주소가 먼저다`() = runBlocking {
        fun start(server: String?) = AppViewModel(prefs, camera, recognizer, ::example, builtInServer = server)
        assertNull(start(null).monitor.value)

        val model = start("127.0.0.1:1")
        val monitor = withTimeout(5_000) { model.monitor.first { it != null }!! }
        assertEquals(SourceMode.SERVER, monitor.mode)
        assertEquals(RoomSharing.WORKING, model.setup.value.sharing)
        // 넣어 둔 주소는 저장하지 않아야 새 주소로 다시 깔았을 때 따라간다.
        assertFalse(prefs.contains("server"))

        model.useServer("127.0.0.1:2")
        assertEquals("127.0.0.1:2", prefs.getString("server", null))
        start("127.0.0.1:1")
        assertEquals("127.0.0.1:2", prefs.getString("server", null))
    }

    @Test
    fun `저장한 교실은 앱을 다시 켜도 이름만 고르면 불러온다`() {
        val model = model()
        model.setCounts(3, 4)
        assertTrue(model.setup.value.unsaved)
        val layout = model.setup.value.layout!!.copy(aisles = setOf(1), scale = RoomScale(1f, 1f, 7f, 5f))
        model.editLayout(layout)
        model.saveRoom(room301)
        assertFalse(model.setup.value.unsaved)

        model.chooseRoom(room301.copy(room = "302호"))
        assertNull(model.setup.value.layout)
        assertFalse(model.setup.value.unsaved)

        val later = model()
        assertEquals("302호", later.setup.value.room!!.room)
        assertNull(later.setup.value.layout)
        later.chooseRoom(RoomName(" 예시 대학교", "공학관 ", "301 호"))
        assertEquals(room301, later.setup.value.room)
        assertEquals(layout, later.setup.value.layout)
    }

    @Test
    fun `교실을 바꾸면 앞 교실 사진으로 다시 찾지 않는다`() {
        val model = model()
        model.setCounts(3, 4)
        model.saveRoom(room301)
        model.chooseRoom(room301.copy(room = "302호"))
        model.takePhoto()
        model.findDesks()
        asked.clear()
        model.chooseRoom(room301)
        assertTrue(model.setup.value.photos.isEmpty())
        model.setCounts(3, 5)
        assertTrue(asked.isEmpty())
        assertTrue(model.setup.value.unsaved)
        assertEquals(4, model.setup.value.rooms.single().layout.cols)
    }

    @Test
    fun `같은 이름은 하나만 남고, 지워도 보던 구조도는 그대로다`() {
        val model = model()
        model.setCounts(3, 4)
        model.saveRoom(room301)
        model.saveRoom(room301.copy(room = "302호"))
        model.setCounts(5, 6)
        model.saveRoom(room301.copy(room = "301 호"))
        assertEquals(listOf("301 호", "302호"), model.setup.value.rooms.map { it.name.room })
        assertEquals(5, model.setup.value.rooms.first().layout.rows)

        model.deleteRoom(room301)
        assertEquals(listOf("302호"), model().setup.value.rooms.map { it.name.room })
        assertEquals(5, model.setup.value.layout!!.rows)
        assertTrue(model.setup.value.unsaved)
    }

    @Test
    fun `빈 이름이나 빈 구조도는 저장하지 않고, 읽을 수 없는 저장값은 무시한다`() {
        val model = model()
        model.saveRoom(room301)
        model.setCounts(3, 4)
        model.saveRoom(room301.copy(building = " "))
        model.chooseRoom(room301.copy(school = ""))
        assertTrue(model.setup.value.rooms.isEmpty())
        assertEquals(12, model.setup.value.layout!!.desks.size)

        prefs.edit().putString("rooms", "깨진 값").putString("room", "{}").commit()
        assertTrue(model().setup.value.rooms.isEmpty())
        assertNull(model().setup.value.room)
    }

    @Test
    fun `처음부터 들어 있는 강의실을 고를 수 있고, 고치거나 지우면 되돌아오지 않는다`() {
        fun start() = AppViewModel(prefs, camera, recognizer, ::example, known = knownRooms)
        val b105 = RoomName("세종대학교", "대양AI센터", "B105")
        val model = start()
        assertEquals(listOf("B105", "B107"), model.setup.value.rooms.map { it.name.room })
        assertEquals(listOf(42, 57), model.setup.value.rooms.map { it.layout.seats().size })
        assertTrue(knownRooms.all { it.layout.problems().isEmpty() && it.layout.planMeasurement() != null })
        assertNull(model.setup.value.layout)
        model.chooseRoom(b105)
        assertFalse(model.setup.value.unsaved)
        model.setCounts(5, 4)
        model.saveRoom(b105)
        model.deleteRoom(b105.copy(room = "B107"))
        val again = start().setup.value
        assertEquals(listOf("B105"), again.rooms.map { it.name.room })
        assertEquals(5, again.rooms.single().layout.rows)
    }
}
