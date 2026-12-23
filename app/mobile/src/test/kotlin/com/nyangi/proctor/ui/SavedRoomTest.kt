package com.nyangi.proctor.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.nyangi.proctor.core.AppActions
import com.nyangi.proctor.core.CapturedPhoto
import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.MonitorState
import com.nyangi.proctor.core.RoomName
import com.nyangi.proctor.core.RoomSharing
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.SavedRoom
import com.nyangi.proctor.core.SetupState
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.named
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 교실을 고르고 저장하는 흐름. 화면은 mobile/build/screens에도 그린다. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SavedRoomTest {
    @get:Rule
    val compose = createComposeRule()

    private val rooms = Samples.rooms
    private val first = rooms.first()
    private var setup by mutableStateOf(SetupState())
    private var refreshed = 0

    /** AppViewModel과 같은 규칙으로 교실만 바꾼다. */
    private val actions = object : AppActions by Samples.NoActions {
        override fun editLayout(layout: ClassroomLayout) { setup = setup.copy(layout = layout) }
        override fun chooseRoom(name: RoomName) {
            val known = setup.rooms.named(name)
            setup = setup.copy(photos = emptyList(), room = known?.name ?: name.trimmed(), layout = known?.layout)
        }
        override fun saveRoom(name: RoomName) {
            val room = SavedRoom(name.trimmed(), setup.layout!!, Samples.now)
            setup = setup.copy(room = room.name, rooms = listOf(room) + setup.rooms.filterNot { it.name.sameAs(name) })
        }
        override fun refreshRooms() { refreshed++ }
        override fun deleteRoom(name: RoomName) { setup = setup.copy(rooms = setup.rooms.filterNot { it.name.sameAs(name) }) }
    }

    /** [skip]이면 첫 화면의 강의실 고르기를 닫고 시작한다. */
    private fun open(start: SetupState, monitor: MonitorState? = null, skip: Boolean = true) {
        setup = start
        compose.setContent { NyangiApp(setup, monitor, actions) { Box(it) } }
        if (skip && start.rooms.isNotEmpty() && (start.layout != null || start.room != null)) compose.onNodeWithContentDescription("뒤로").performClick()
        compose.waitForIdle()
        refreshed = 0
    }

    private fun tap(vararg texts: String) = texts.forEach { compose.onAllNodesWithText(it).onFirst().performClick() }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun shoot(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("build/screens/$name.png")
    }

    private val changed = SetupState(layout = first.layout.insert(Strip(true, 5), after = true), room = first.name, rooms = rooms)
    private val unnamed = SetupState(layout = Samples.small, rooms = rooms)

    @Test
    fun `저장한 강의실로 바꾼다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms))
        tap("교실", "공학관 301호")
        shoot("rooms-list")
        enter()
        tap("세미나실 2")
        assertEquals(rooms[1].layout, setup.layout)
        assertEquals(rooms[1].name, setup.room)
        compose.onNodeWithText("감독 시작").assertExists()
        tap("교실")
        shoot("room-saved")
    }

    @Test
    fun `앱을 켜면 강의실부터 고르고 구조도가 있으면 바로 감독으로 간다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms.take(2)), Samples.quiet, skip = false)
        compose.onNodeWithText("강의실 고르기").assertExists()
        shoot("rooms-first")
        // 처음에는 학교를 찾는 칸만 있다. 아래 메뉴도 저장한 것도 늘어놓지 않는다.
        for (word in listOf("감독", "센서", "기록", "교실", "예시대학교", "공학관 301호")) compose.onNodeWithText(word).assertDoesNotExist()
        enter()
        tap("세미나실 2")
        assertEquals(rooms[1].name, setup.room)
        compose.onNodeWithText("공학관 세미나실 2 구조도, 12석").assertExists()
    }

    @Test
    fun `강의실 목록이 덮어도 확인할 이벤트를 알리고 저장하지 않은 구조도를 지킨다`() {
        open(changed, Samples.busy, skip = false)
        compose.onNodeWithText("강의실 고르기").assertExists()
        // 예시로 보는 이벤트를 진짜로 읽지 않게 한다.
        compose.onNodeWithText("예시").assertExists()
        shoot("rooms-first-alert")
        tap("확인할 이벤트 2건")
        compose.onNodeWithText("강의실 고르기").assertDoesNotExist()
        compose.onNodeWithText("B3 부근 확인 필요").assertExists()
        assertEquals(changed.layout, setup.layout)
        assertEquals(changed.room, setup.room)
    }

    @Test
    fun `지금 확인할 것이 없으면 첫 화면에 아무것도 붙이지 않는다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms.take(2)), Samples.missed, skip = false)
        compose.onNodeWithText("강의실 고르기").assertExists()
        compose.onNodeWithText("이벤트", substring = true).assertDoesNotExist()
    }

    @Test
    fun `강의실이 없으면 호실만 적고 바로 촬영으로 넘어간다`() {
        open(SetupState(rooms = rooms.take(2)), Samples.quiet)
        add("예시대", "예시대학교", "공학관", "202호")
        // 바로 촬영 화면이다. 닫으면 직접 만드는 길이 남는다.
        compose.onNodeWithText("이 강의실은 아직 구조도가 없습니다").assertDoesNotExist()
        assertEquals("202호", setup.room!!.room)
        compose.onNodeWithContentDescription("닫기").performClick()
        compose.passCurtain()
        compose.onNodeWithText("이 강의실은 아직 구조도가 없습니다").assertExists()
        shoot("room-no-data")
        tap("사진 없이 이대로 만들기")
        shoot("room-new-edit")
        tap("저장하고 감독으로")
        assertEquals(gridLayout(3, 4), setup.rooms.named(RoomName("예시대학교", "공학관", "202호"))!!.layout)
        compose.onNodeWithText("공학관 202호 구조도, 12석").assertExists()
    }

    /** 예시대학교 공학관까지 들어간다. */
    private fun enter() {
        compose.onNodeWithText("학교 이름 검색").performTextInput("예시대")
        tap("예시대학교", "건물을 고르세요", "공학관")
    }

    /** 학교를 찾아 고르고, 건물을 펼쳐 고르고, 호실을 적는다. */
    private fun add(query: String, school: String, building: String, room: String) {
        compose.onNodeWithText("학교 이름 검색").performTextInput(query)
        tap(school)
        compose.onNodeWithText("건물을 고르세요").performClick()
        tap(building, "강의실 추가")
        compose.onNodeWithText("호실").performTextInput(room)
        tap("촬영하기")
        compose.passCurtain()
    }

    @Test
    fun `학교를 찾고 건물을 펼쳐 강의실을 고른다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms), skip = false)
        compose.onNodeWithText("학교 이름 검색").performTextInput("예시고")
        shoot("rooms-search")
        tap("예시고등학교")
        shoot("rooms-school")
        // 건물은 눌러야 펼쳐진다.
        compose.onNodeWithText("본관").assertDoesNotExist()
        tap("건물을 고르세요", "본관")
        shoot("rooms-found")
        compose.onNodeWithText("2학년 3반").performClick()
        assertEquals(rooms[3].layout, setup.layout)
    }

    @Test
    fun `세종대를 치면 미리 넣어 둔 건물이 펼쳐진다`() {
        open(SetupState(rooms = rooms.take(2)))
        compose.onNodeWithText("학교 이름 검색").performTextInput("세종대")
        shoot("rooms-search-sejong")
        tap("세종대학교", "건물을 고르세요")
        shoot("rooms-buildings")
        compose.onNodeWithText("건물 이름 검색").performTextInput("광개토")
        tap("광개토관")
        shoot("rooms-building")
        // 뒤로는 한 단계씩 간다.
        compose.onNodeWithContentDescription("뒤로").performClick()
        compose.onNodeWithText("건물을 고르세요").assertExists()
        compose.onNodeWithContentDescription("뒤로").performClick()
        compose.onNodeWithText("학교 이름 검색").assertExists()
        assertNull(setup.room)
    }

    @Test
    fun `목록에 없는 학교와 건물도 적어서 추가한다`() {
        open(SetupState(rooms = rooms.take(2)))
        compose.onNodeWithText("학교 이름 검색").performTextInput("없는학교")
        shoot("rooms-add-school")
        tap("없는학교 추가", "건물을 고르세요")
        compose.onNodeWithText("건물 이름 검색").performTextInput("새 건물")
        tap("새 건물 추가", "강의실 추가")
        compose.onNodeWithText("없는학교 새 건물").assertExists()
        compose.onNodeWithText("호실").performTextInput("101호")
        shoot("room-add")
        tap("촬영하기")
        compose.passCurtain()
        assertEquals(RoomName("없는학교", "새 건물", "101호"), setup.room)
    }

    @Test
    fun `저장하지 않은 구조도가 있으면 먼저 묻는다`() {
        open(changed)
        tap("교실")
        shoot("room-changed")
        tap("공학관 301호")
        enter()
        tap("세미나실 2")
        shoot("rooms-ask")
        tap("취소")
        assertEquals(changed.layout, setup.layout)
        tap("세미나실 2", "저장하고 계속")
        assertEquals(changed.layout, setup.rooms.named(first.name)!!.layout)
        assertEquals(rooms[1].layout, setup.layout)
    }

    @Test
    fun `저장하지 않고 넘어갈 수 있다`() {
        open(changed)
        tap("교실", "공학관 301호")
        enter()
        tap("세미나실 2", "저장하지 않고 계속")
        assertEquals(first.layout, setup.rooms.named(first.name)!!.layout)
        assertEquals(rooms[1].layout, setup.layout)
    }

    @Test
    fun `이름이 없으면 이름부터 받고 하려던 일을 이어서 한다`() {
        open(unnamed)
        tap("교실", "이름 없는 강의실")
        enter()
        tap("301호", "이름 정하고 저장")
        compose.onNodeWithText("저장").assertIsNotEnabled()
        // 학교와 건물은 직전 교실의 것으로 채워져 있다.
        compose.onNodeWithText("호실").performTextInput("401호")
        shoot("room-name-save")
        tap("저장")
        assertEquals(Samples.small, setup.rooms.named(RoomName("예시대학교", "공학관", "401호"))!!.layout)
        assertEquals(first.name, setup.room)
        assertEquals(first.layout, setup.layout)
    }

    @Test
    fun `같은 이름으로 저장하면 무엇이 바뀌는지 보여 준다`() {
        open(unnamed)
        tap("교실")
        shoot("room-unnamed")
        tap("저장")
        compose.onNodeWithText("호실").performTextInput("301 호")
        compose.onNodeWithText("이 이름으로 저장한 구조도가 바뀝니다").assertExists()
        shoot("room-name-replace")
        tap("바꿔 저장하기")
        assertEquals(rooms.size, setup.rooms.size)
        assertEquals(Samples.small, setup.rooms.named(first.name)!!.layout)
        assertFalse(setup.unsaved)
    }

    @Test
    fun `새 교실은 이름을 정하고 배치를 만든다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms))
        tap("교실", "공학관 301호")
        add("예시대", "예시대학교", "공학관", "302호")
        compose.onNodeWithContentDescription("닫기").performClick()
        compose.passCurtain()
        assertNull(setup.layout)
        assertEquals("302호", setup.room!!.room)
        shoot("room-start-named")
        tap("사진 없이 이대로 만들기", "저장")
        assertEquals(gridLayout(3, 4), setup.rooms.named(setup.room)!!.layout)
    }

    @Test
    fun `새 교실의 이름이 이미 있으면 불러온다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms))
        tap("교실", "공학관 301호")
        enter()
        tap("강의실 추가")
        compose.onNodeWithText("호실").performTextInput("세미나실2")
        shoot("room-name-known")
        tap("저장된 구조도 불러오기")
        assertEquals(rooms[1].layout, setup.layout)
        assertEquals(rooms[1].name, setup.room)
    }

    @Test
    fun `같은 구조도를 다른 이름으로도 저장한다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms))
        tap("교실", "공학관 301호")
        enter()
        tap("지금 구조도 저장")
        compose.onNodeWithText("호실").performTextInput("302호")
        tap("저장")
        assertEquals(rooms.size + 1, setup.rooms.size)
        assertEquals("302호", setup.room!!.room)
        assertEquals(first.layout, setup.rooms.named(first.name)!!.layout)
    }

    @Test
    fun `지우기 전에 확인한다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms.take(2)))
        tap("교실", "공학관 301호")
        enter()
        tap("지우기")
        shoot("rooms-deleting")
        compose.onNodeWithContentDescription("301호 지우기").performClick()
        shoot("rooms-delete-ask")
        assertEquals(2, setup.rooms.size)
        tap("구조도 지우기")
        assertNull(setup.rooms.named(first.name))
        assertEquals("화면의 구조도는 남는다", first.layout, setup.layout)
        assertTrue(setup.unsaved)
    }

    @Test
    fun `서버에 연결했으면 다른 사람도 본다고 알린다`() {
        open(unnamed.copy(sharing = RoomSharing.ON))
        tap("교실", "이름 없는 강의실")
        enter()
        compose.onNodeWithText("같은 서버를 쓰는 감독관이 저장한 교실도 보입니다").assertExists()
        assertEquals("목록을 열 때 서버의 교실을 받아 온다", 1, refreshed)
        shoot("rooms-shared")
        tap("지우기")
        compose.onNodeWithContentDescription("301호 지우기").performClick()
        compose.onNodeWithText("다른 감독관에게는 남아 있습니다", substring = true).assertExists()
        shoot("rooms-shared-delete")
        tap("취소", "완료", "지금 구조도 저장")
        compose.onNodeWithText("이 휴대폰에만", substring = true).assertDoesNotExist()
        compose.onNodeWithText("같은 서버를 쓰는 사람도 볼 수 있습니다", substring = true).assertExists()
        shoot("room-name-shared")
    }

    @Test
    fun `서버에 올리지 못했어도 잃지 않았다고 먼저 알린다`() {
        open(changed.copy(sharing = RoomSharing.FAILED))
        tap("교실")
        compose.onNodeWithText("저장하면 서버의 것도 바뀝니다", substring = true).assertExists()
        shoot("room-changed-shared")
        tap("공학관 301호")
        enter()
        compose.onNodeWithText("이 휴대폰에는 저장돼 있습니다", substring = true).assertExists()
        shoot("rooms-share-failed")
        tap("지우기")
        compose.onNodeWithContentDescription("301호 지우기").performClick()
        compose.onNodeWithText("서버에 이미 올라갔으면", substring = true).assertExists()
        shoot("rooms-share-failed-delete")
    }

    @Test
    fun `이름은 100자까지만 받는다`() {
        open(unnamed)
        tap("교실", "저장")
        compose.onNodeWithText("호실").performTextInput("가".repeat(130))
        compose.onNodeWithText("가".repeat(100)).assertExists()
        tap("저장")
        assertEquals(100, setup.room!!.room.length)
    }

    @Test
    fun `서버를 쓰지 않으면 이 휴대폰에만 저장한다고 알린다`() {
        open(unnamed)
        tap("교실", "저장")
        compose.onNodeWithText("이 휴대폰에만 저장합니다", substring = true).assertExists()
    }

    @Test
    fun `구조도로 만들지 않은 사진도 묻고 지운다`() {
        open(SetupState(List(2) { CapturedPhoto("build/none-$it.jpg", FloatArray(9), 70f) }, room = RoomName("예시대학교", "공학관", "302호"), rooms = rooms))
        tap("다른 강의실")
        enter()
        tap("301호")
        shoot("rooms-ask-photos")
        tap("사진 지우고 계속")
        assertEquals(first.layout, setup.layout)
        assertTrue(setup.photos.isEmpty())
    }

    @Test
    fun `감독을 시작하기 전에 교실을 바꾼다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms))
        shoot("connection-room")
        tap("공학관 301호")
        enter()
        tap("세미나실 2")
        assertEquals(rooms[1].name, setup.room)
        compose.onNodeWithText("감독 시작").assertExists()
    }

    @Test
    fun `저장한 강의실이 하나도 없어도 이름부터 정한다`() {
        open(SetupState())
        compose.onNodeWithText("사진 없이 이대로 만들기").assertDoesNotExist()
        shoot("rooms-empty")
        add("세종대", "세종대학교", "다산관", "202호")
        assertEquals(RoomName("세종대학교", "다산관", "202호"), setup.room)
    }

    @Test
    fun `감독 화면에 구조도의 이름이 보인다`() {
        open(SetupState(layout = first.layout, room = first.name, rooms = rooms), Samples.alert)
        compose.onNodeWithText("공학관 301호 구조도, 48석").assertExists()
        shoot("monitor-room")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-320dpi")
    fun tiny() {
        open(changed)
        tap("교실")
        shoot("tiny-room-changed")
        tap("공학관 301호")
        shoot("tiny-rooms-list")
    }

    @Test
    fun big() {
        RuntimeEnvironment.setFontScale(1.5f)
        open(changed)
        tap("교실")
        shoot("big-room-changed")
        tap("공학관 301호")
        shoot("big-rooms-list")
        enter()
        tap("세미나실 2")
        shoot("big-rooms-ask")
    }
}
