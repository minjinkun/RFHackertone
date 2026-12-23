package com.nyangi.proctor

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.RoomSharing
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.data.example
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** 휴대폰 두 대가 같은 서버로 교실을 나눠 쓰는 경우. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RoomSharingTest {
    private val stored = CopyOnWriteArrayList<JsonObject>()
    private var down = false

    /** 팀 서버와 같은 규칙: 이름이 같으면 나중에 도착한 것으로 바꾼다. */
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val reply = MockResponse.Builder()
                if (down) return reply.code(503).build()
                if (request.url.encodedPath != "/api/v1/rooms") return reply.code(404).build()
                if (request.method == "PUT") {
                    val room = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    stored.removeIf { it["name"] == room["name"] }
                    stored += room
                }
                return reply.body(stored.toString()).build()
            }
        }
        start()
    }

    private val address get() = "${server.hostName}:${server.port}"
    private val room301 = RoomName("예시대학교", "공학관", "301호")

    private object NoCamera : PhotoCamera {
        @Composable
        override fun Preview(modifier: Modifier) = Unit
        override suspend fun take(): CapturedPhoto = error("카메라 없음")
    }

    private object NoRecognizer : DeskRecognizer {
        override suspend fun recognize(photos: List<CapturedPhoto>, rows: Int?, cols: Int?): ClassroomLayout = error("모델 없음")
    }

    private fun phone(name: String, clock: () -> Long = { 1_000_000 }) =
        AppViewModel(RuntimeEnvironment.getApplication().getSharedPreferences(name, Context.MODE_PRIVATE), NoCamera, NoRecognizer, ::example, clock = clock)

    private fun AppViewModel.until(condition: (SetupState) -> Boolean) = runBlocking { withTimeout(10_000) { setup.first(condition) } }
    private fun AppViewModel.synced() = until { it.sharing == RoomSharing.ON }
    private fun AppViewModel.connect(to: String = address) { useServer(to); refreshRooms(); synced() }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        server.close()
    }

    @Test
    fun `한 대가 저장한 교실을 다른 휴대폰에서 고를 수 있다`() {
        val a = phone("a")
        a.setCounts(3, 4)
        a.saveRoom(room301)
        assertEquals(RoomSharing.OFF, a.setup.value.sharing)
        a.connect()

        val b = phone("b")
        b.connect()
        assertNull(b.setup.value.layout)
        b.chooseRoom(room301)
        assertEquals(a.setup.value.layout, b.setup.value.layout)
    }

    @Test
    fun `시계가 느려도 나중에 저장한 구조도가 이기고, 고치던 것은 바뀌지 않는다`() {
        val a = phone("a") { 9_000_000 }
        a.connect()
        a.setCounts(3, 4)
        a.saveRoom(room301)
        a.synced()
        val b = phone("b") { 1_000 }
        b.connect()
        b.chooseRoom(room301)
        b.setCounts(5, 6)
        b.saveRoom(room301)
        b.synced()

        a.refreshRooms()
        assertEquals(5, a.until { it.layout!!.rows == 5 }.rooms.single().layout.rows)

        a.setCounts(2, 2)
        b.setCounts(6, 6)
        b.saveRoom(room301)
        b.synced()
        a.refreshRooms()
        a.until { it.rooms.single().layout.rows == 6 }
        assertEquals(2, a.setup.value.layout!!.rows)
        assertTrue(a.setup.value.unsaved)
    }

    @Test
    fun `지운 교실은 되살아나지 않고, 그 뒤에 새로 저장된 것은 다시 받는다`() {
        val a = phone("a")
        a.connect()
        a.setCounts(3, 4)
        a.saveRoom(room301)
        a.synced()
        a.deleteRoom(room301)
        a.connect()
        assertTrue(a.setup.value.rooms.isEmpty())

        val b = phone("b") { 2_000_000 }
        b.connect()
        b.chooseRoom(room301)
        b.saveRoom(room301)
        b.synced()
        a.refreshRooms()
        assertEquals(1, a.until { it.rooms.isNotEmpty() }.rooms.size)
    }

    @Test
    fun `서버가 멈춰도 휴대폰에는 저장되고 살아나면 올라간다`() {
        val a = phone("a")
        a.connect()
        down = true
        a.setCounts(3, 4)
        a.saveRoom(room301)
        a.until { it.sharing == RoomSharing.FAILED }
        assertEquals(1, a.setup.value.rooms.size)
        assertTrue(stored.isEmpty())
        down = false
        a.refreshRooms()
        a.synced()
        assertEquals(1, stored.size)
    }

    @Test
    fun `쓸 수 없는 교실은 빼고 고칠 수 있는 것은 고쳐서 받는다`() {
        fun put(room: String, layout: String) = stored.add(Json.parseToJsonElement("""{"name":{"school":"가","building":"나","room":"$room"},"layout":$layout,"savedAt":5}""").jsonObject)
        put("책상 없음", """{"rows":3,"cols":4,"desks":[]}""")
        put("너무 큼", """{"rows":900,"cols":900,"desks":[{"row":0,"col":0}]}""")
        put("다른 형식", """{"a":1}""")
        put("벗어난 책상", """{"rows":1,"cols":2,"desks":[{"row":0,"col":0},{"row":7,"col":7}],"aisles":[9]}""")
        val a = phone("a")
        a.connect()
        val only = a.setup.value.rooms.single()
        assertEquals("벗어난 책상", only.name.room)
        assertEquals(listOf(true, false), only.layout.desks.map { it.found })
    }

    /** 팀 서버를 켜고 RF_SERVER에 주소를 넣을 때만 돈다. 예: RF_SERVER=localhost:8000 */
    @Test
    fun `실제 팀 서버로 교실을 나눠 쓴다`() {
        val team = System.getenv("RF_SERVER").orEmpty()
        assumeTrue(team.isNotEmpty())
        val room = room301.copy(room = "시험 ${System.nanoTime()}")
        val a = phone("a", System::currentTimeMillis)
        a.useServer(team)
        a.synced() // 연결되면 부르지 않아도 맞춰진다.
        a.setCounts(4, 5)
        a.editLayout(a.setup.value.layout!!.copy(aisles = setOf(1)))
        a.saveRoom(room)
        a.synced()
        val b = phone("b", System::currentTimeMillis)
        b.useServer(team)
        b.synced()
        b.chooseRoom(room)
        assertEquals(a.setup.value.layout, b.setup.value.layout)
    }
}
