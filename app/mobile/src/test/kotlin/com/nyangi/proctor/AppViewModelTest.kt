package com.nyangi.proctor

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.Connection
import com.nyangi.proctor.core.DeskRecognizer
import com.nyangi.proctor.core.PhotoCamera
import com.nyangi.proctor.core.RoomScale
import com.nyangi.proctor.core.gridLayout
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
}
