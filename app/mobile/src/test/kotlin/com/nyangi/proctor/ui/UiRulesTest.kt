package com.nyangi.proctor.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.RoomScale
import com.nyangi.proctor.core.Samples
import com.nyangi.proctor.core.gridLayout
import com.nyangi.proctor.core.seats
import com.nyangi.proctor.data.Evidence
import com.nyangi.proctor.data.ReviewStatus
import com.nyangi.proctor.data.RfState
import com.nyangi.proctor.data.ScorePoint
import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRulesTest {
    private val event = Samples.alert.snapshot.activeEvents.single()

    @Test
    fun `확인하기 전에만 확인하라고 말한다`() {
        val place = Place("B3 부근")
        assertEquals("B3 부근 확인 필요", event.headline(place))
        assertEquals("B3 부근 확인 권장", event.copy(state = RfState.WATCH).headline(place))
        assertEquals("B3 부근", event.copy(reviewStatus = ReviewStatus.DISMISSED).headline(place))
    }

    @Test
    fun `자리를 모르면 센서가 몇 개 잡았는지 말한다`() {
        val unknown = Place("위치 모름")
        assertEquals("센서 3개 감지, 확인 필요", event.copy(locationHint = null).headline(unknown))
        assertEquals("Wi-Fi 2.4GHz, 센서 3개", event.copy(reviewStatus = ReviewStatus.ACKNOWLEDGED).headline(unknown))
    }

    @Test
    fun `큰 글자는 좌석 이름이나 센서 수 하나다`() {
        assertEquals(Readout("B3", "부근", "확인 필요"), event.readout(Place("B3 부근")))
        assertEquals(Readout("교실 앞쪽 왼쪽", request = "확인 권장"), event.copy(state = RfState.WATCH).readout(Place("교실 앞쪽 왼쪽")))
        assertEquals(Readout("3개", "센서 감지", "확인 필요"), event.copy(locationHint = null).readout(Place("위치 모름")))
        val one = event.copy(locationHint = null, sensorIds = listOf("phone"))
        assertEquals(Readout("신호", "감지", "확인 필요"), one.readout(Place("위치 모름")))
        assertEquals("신호 감지, 확인 필요", one.headline(Place("위치 모름")))
        assertEquals("Wi-Fi 2.4GHz 신호", one.title(Place("위치 모름")))
        assertEquals(Readout("B3", "부근"), event.copy(reviewStatus = ReviewStatus.DISMISSED).readout(Place("B3 부근")))
    }

    @Test
    fun `합친 막대는 1초마다 가장 높은 값이다`() {
        fun point(sensor: String, at: Long, score: Double?, state: RfState) = ScorePoint(sensor, "ble", Instant.ofEpochSecond(at), score, state)
        val merged = listOf(
            point("a", 2, 0.2, RfState.NORMAL),
            point("a", 1, 0.99, RfState.WATCH),
            point("b", 1, 0.4, RfState.NORMAL),
            point("b", 2, null, RfState.NORMAL),
        ).merged()
        assertEquals(listOf(0.99, 0.2), merged.map { it.anomalyScore })
    }

    @Test
    fun `센서가 끊기지 않고 잡은 시간만 센다`() {
        fun points(vararg states: RfState) = states.mapIndexed { i, s ->
            ScorePoint("sensor-01", "ble", Instant.ofEpochSecond(1000L + i), if (s == RfState.NORMAL) 0.1 else 0.99, s)
        }
        val (n, o, w) = RfState.entries
        assertEquals("2초", heldWord(points(w, n, o, w, w), o))
        assertEquals("1초", heldWord(points(w, n, o, w, w), w))
        assertEquals("지금은 평소", heldWord(points(w, w, n), w))
        assertEquals("지금은 관찰", heldWord(points(w, w, o), w))
        assertEquals("2초 넘게", heldWord(points(w, w, w), w))
        assertEquals("기록 없음", heldWord(emptyList(), w))
        assertEquals(RfState.WATCH, event.heldFrom)
        assertEquals(o, event.copy(state = o).heldFrom)
    }

    @Test
    fun `서버의 용어와 센서 ID를 화면의 말로 바꾼다`() {
        val e = event.copy(bandName = "wifi-2g", explanation = "경고 단계가 WATCH 아래로 내려갔습니다. wifi-2g")
        assertEquals("경고 단계가 주의 아래로 내려갔습니다. Wi-Fi 2.4GHz", e.story())
        val rssi = Evidence("sensor-01 평균 신호 세기", JsonPrimitive(-45.237), JsonPrimitive(-78.91), "dBm")
        assertEquals("sensor-01" to "평균 신호 세기", rssi.split(event.sensorIds))
        assertEquals("-45.2 dBm", rssi.word(rssi.current))
        assertEquals(null to "경고 단계 센서 수", Evidence("경고 단계 센서 수", null, null, "count").split(event.sensorIds))
    }

    @Test
    fun `값이 없으면 0으로 쓰지 않는다`() {
        val ratio = Evidence("대역 점유율", JsonPrimitive(0.31), null, "ratio")
        assertEquals("31%", ratio.word(ratio.current))
        assertEquals("값 없음", ratio.word(ratio.baseline))
        assertEquals("0%", ratio.word(JsonPrimitive(0)))
        assertEquals("3개", ratio.copy(unit = "count").word(JsonPrimitive(3)))
        assertEquals("값 없음", scoreWord(null))
    }

    @Test
    fun `끊기면 어떤 위치도 지금 위치가 아니다`() {
        val place = Samples.alert.places.getValue(event.eventId)
        assertTrue(Samples.alert.isCurrent(place))
        assertFalse(Samples.disconnected.isCurrent(place))
        assertEquals(Samples.disconnected.lastReceivedAt, Samples.disconnected.placeTime(place))
    }

    @Test
    fun `직접 재어 붙인 자리는 지금 위치가 아니고 묶어서 확인하지 않는다`() {
        val state = Samples.pinned
        val mine = state.snapshot.activeEvents.last()
        val place = state.places.getValue(mine.eventId)
        assertFalse(state.isCurrent(place))
        assertEquals("1분 50초 전에 잰 자리", state.spots().first { it.eventId == mine.eventId }.note)
        val twin = mine.copy(eventId = "twin", reviewStatus = ReviewStatus.UNREVIEWED)
        val both = state.copy(
            snapshot = state.snapshot.copy(activeEvents = listOf(mine.copy(reviewStatus = ReviewStatus.UNREVIEWED), twin)),
            places = mapOf(mine.eventId to place, "twin" to place.copy(pinned = false)),
        )
        assertEquals(1, both.together(both.snapshot.activeEvents.first()).size)
        assertEquals(listOf(twin), both.together(twin))
    }

    @Test
    fun `확인할 것과 놓친 것을 겹쳐 세지 않는다`() {
        val state = Samples.busy
        assertTrue(state.toCheck.all { it.endedAt == null })
        assertTrue(state.missed.all { it.endedAt != null })
        assertEquals(2, state.toCheck.size)
        assertEquals(1, state.missed.size)
    }

    @Test
    fun `학교와 건물을 찾고 없는 이름만 추가하게 한다`() {
        val names = listOf("한국세종학교", "세종대학교", "예시대학교")
        assertEquals(listOf("세종대학교", "한국세종학교"), names.matching("세종"))
        assertEquals(listOf("세종대학교"), names.matching("세종 대"))
        assertFalse("치는 도중에는 추가하지 않는다", names.lacks("세종대"))
        assertTrue(names.lacks("없는학교"))
        assertFalse(names.lacks(" "))
        val campuses = listOf(Campus("예시대학교", mapOf("공학관" to listOf("301호", "302호"), "본관" to emptyList())))
        assertEquals(listOf("공학관", "학생회관 별관 국제교육센터", "본관"), campuses.buildingsOf("예시 대학교", Samples.rooms))
        assertEquals("저장한 강의실은 뺀다", listOf("302호"), campuses.roomsWithoutMap("예시대학교", "공학관", Samples.rooms))
    }

    @Test
    fun `넣어 둔 학교와 건물은 이름이 겹치지 않고 서버가 받는 길이다`() {
        val campuses = kotlinx.serialization.json.Json.decodeFromString<List<Campus>>(java.io.File("src/main/res/raw/campuses.json").readText())
        assertTrue("학교 ${campuses.size}곳", campuses.size > 300)
        assertEquals(campuses.map { it.name }, campuses.map { it.name }.distinctNames())
        for (campus in campuses) {
            assertEquals(campus.name, campus.buildings.keys.toList(), campus.buildings.keys.toList().distinctNames())
            for (name in campus.buildings.keys + campus.buildings.values.flatten() + campus.name) assertTrue(name, name.isNotBlank() && name.length <= 100 && name == name.trim())
        }
        val names = campuses.map { it.name }
        assertEquals(listOf("세종대학교"), names.matching("세종대").filter { it.startsWith("세종대") })
        assertTrue("대양AI센터" in campuses.first { it.name == "세종대학교" }.buildings)
    }

    @Test
    fun `확인 전 이벤트가 먼저 온다`() {
        val sorted = Samples.busy.snapshot.activeEvents.byUrgency()
        assertEquals(listOf(RfState.ALERT, RfState.OBSERVE, RfState.WATCH), sorted.map { it.state })
        assertEquals(ReviewStatus.ACKNOWLEDGED, sorted.last().reviewStatus)
    }

    @Test
    fun `같은 곳의 확인 전 이벤트만 묶는다`() {
        val twin = event.copy(eventId = "twin", bandName = "ble")
        val seen = event.copy(eventId = "seen", reviewStatus = ReviewStatus.ACKNOWLEDGED)
        val place = Samples.alert.places.getValue(event.eventId)
        val state = Samples.alert.copy(
            snapshot = Samples.alert.snapshot.copy(activeEvents = listOf(event, twin, seen)),
            places = listOf(event, twin, seen).associate { it.eventId to place },
        )
        assertEquals(listOf(event, twin), state.together(event))
        val unknown = state.copy(places = state.places.mapValues { Place("위치 모름") })
        assertEquals(listOf(event), unknown.together(event))
    }

    @Test
    fun `한 번 눌러 책상을 빼고 다시 놓는다`() {
        val room = gridLayout(2, 3)
        val removed = room.toggleDesk(1, 1)
        assertEquals(5, removed.seats().size)
        assertEquals(room.seats().map { it.id }, removed.toggleDesk(1, 1).seats().map { it.id })
        // 인식 결과에 아예 없던 칸도 놓을 수 있다.
        assertEquals(6, room.copy(desks = room.desks.drop(1)).toggleDesk(0, 0).seats().size)
    }

    @Test
    fun `좌석 수는 4석 다음에 1석이다`() {
        var room = gridLayout(1, 2)
        val counts = List(4) { room = room.nextSeats(0, 0); room.deskAt(0, 0).seats }
        assertEquals(listOf(2, 3, 4, 1), counts)
        assertEquals(3, room.allSeats(3).sameSeats())
        assertNull(room.nextSeats(0, 0).sameSeats())
    }

    @Test
    fun `통로를 켰다 끈다`() {
        val room = gridLayout(2, 3)
        assertEquals(setOf(1), room.toggleAisle(1).aisles)
        assertEquals(room, room.toggleAisle(1).toggleAisle(1))
    }

    @Test
    fun `통로가 있어도 구조도 좌표가 칸 사이를 잇는다`() {
        val room = Samples.large
        val g = MapGeometry(room, Size(1000f, 1200f), 80f, 300f)
        val left = g.point(GridPoint(1f, 0f)).x
        val right = g.point(GridPoint(2f, 0f)).x
        assertTrue(right - left > g.pitch * 1.5f)
        assertEquals((left + right) / 2, g.point(GridPoint(1.5f, 0f)).x, 0.5f)
        assertEquals(1, g.boundaryAt((left + right) / 2))
        // 뒷줄이 위, 교탁이 아래다.
        assertTrue(g.point(GridPoint(0f, 5f)).y < g.point(GridPoint(0f, 0f)).y)
        assertTrue(g.podium.top > g.cell(0, 0).bottom)
        for (row in 0 until room.rows) for (col in 0 until room.cols) assertEquals(row to col, g.cellAt(g.cell(row, col).center))
        assertNull(g.cellAt(Offset((left + right) / 2, g.cell(0, 0).center.y)))
    }

    @Test
    fun `자리가 아주 좁아도 구조도 계산이 멈추지 않는다`() {
        for (area in listOf(Size(0f, 0f), Size(800f, 20f), Size(5f, 900f))) {
            val g = MapGeometry(Samples.large, area, 80f, 300f, head = 60f)
            assertTrue(g.pitch >= 0f)
            assertTrue(g.desk(0, 0).height >= 0f)
        }
    }

    @Test
    fun `한글은 띄어쓰기에서만 줄이 바뀐다`() {
        val text = "기준점에서 몇 m인지 (선택) 3개"
        assertEquals(text, text.wholeWords().replace("\u2060", ""))
        assertEquals("몇 m\u2060인\u2060지", "몇 m인지".wholeWords())
        assertEquals("Wi-Fi 2.4GHz", "Wi-Fi 2.4GHz".wholeWords())
    }

    @Test
    fun `위치를 재는 책상은 좌석 이름으로 부른다`() {
        assertEquals("A1" to "C4", gridLayout(3, 4).run { firstName() to lastName() })
        assertEquals("A1" to "B6", gridLayout(2, 2).allSeats(3).run { firstName() to lastName() })
        assertEquals("A줄 첫 칸", gridLayout(2, 2).toggleDesk(0, 0).firstName())
    }

    @Test
    fun `줄이나 칸을 한꺼번에 채우고 비운다`() {
        val room = gridLayout(3, 4).fill(Strip(true, 2), false)
        assertEquals(8, room.seats().size)
        assertEquals(12, room.fill(Strip(true, 2), true).seats().size)
        assertEquals(9, gridLayout(3, 4).fill(Strip(false, 0), false).seats().size)
        // 인식 결과에 아예 없던 줄도 채운다.
        assertEquals(12, gridLayout(3, 4).run { copy(desks = desks.filter { it.row < 2 }) }.fill(Strip(true, 2), true).seats().size)
    }

    @Test
    fun `빈 칸을 한 번에 채운다`() {
        val room = gridLayout(3, 4)
        val gaps = room.toggleDesk(1, 1).toggleDesk(2, 3)
        assertEquals(2, gaps.gaps())
        assertEquals(room, gaps.fillGaps())
        // 인식 결과에 아예 없는 칸도 채운다.
        assertEquals(12, room.copy(desks = room.desks.take(5)).fillGaps().seats().size)
    }

    @Test
    fun `줄을 끼우면 뒤의 줄이 밀리고 없애면 돌아온다`() {
        val gap = gridLayout(3, 4).toggleDesk(1, 1)
        val front = gap.insert(Strip(true, 0), after = false)
        assertEquals(4, front.rows)
        assertFalse(front.deskAt(2, 1).found)
        assertTrue(List(4) { front.deskAt(0, it).found }.all { it })
        assertEquals(gap.seats(), front.remove(Strip(true, 0)).seats())
        assertEquals(gridLayout(1, 4), gridLayout(1, 4).remove(Strip(true, 0)))
    }

    @Test
    fun `칸을 끼우고 빼면 통로도 따라 움직인다`() {
        val room = gridLayout(2, 4).toggleAisle(1)
        assertEquals(setOf(2), room.insert(Strip(false, 0), after = false).aisles)
        assertEquals("통로는 새 칸의 바깥에 남는다", setOf(2), room.insert(Strip(false, 1), after = true).aisles)
        assertEquals(setOf(1), room.insert(Strip(false, 2), after = false).aisles)
        assertEquals(setOf(0), room.remove(Strip(false, 0)).aisles)
        assertEquals(setOf(0), room.remove(Strip(false, 1)).aisles)
        assertEquals("맨 오른쪽에는 통로가 없다", emptySet<Int>(), gridLayout(2, 3).toggleAisle(1).remove(Strip(false, 2)).aisles)
    }

    @Test
    fun `잰 책상이 그대로 끝에 있으면 위치도 그대로다`() {
        val room = gridLayout(3, 4).copy(scale = RoomScale(1f, 1.5f, 7f, 4.5f))
        assertEquals("앞에 끼운 줄이 새 끝이다", RoomScale(1f, 0f, 7f, 4.5f), room.insert(Strip(true, 0), after = false).scale)
        assertEquals(RoomScale(1f, 1.5f, 7f, 6f), room.insert(Strip(true, 2), after = true).scale)
        assertEquals("가운데 줄은 양 끝을 바꾸지 않는다", room.scale, room.insert(Strip(true, 1), after = true).scale)
        assertEquals(RoomScale(1f, 3f, 7f, 4.5f), room.remove(Strip(true, 0)).scale)
        assertEquals(RoomScale(1f, 1.5f, 5f, 4.5f), room.remove(Strip(false, 3)).scale)
    }

    @Test
    fun `잴 곳의 번호는 추정 위치를 가리지 않는다`() {
        val area = Size(400f, 400f)
        val stops = listOf(Offset(200f, 260f), Offset(200f, 200f), Offset(200f, 140f))
        val center = Offset(206f, 208f)
        val labels = placeLabels(stops, listOf(center), listOf(Offset(160f, 200f), Offset(240f, 200f)), radius = 13f, arm = 9f, area = area)
        assertEquals("멀리 있는 번호는 그대로 둔다", stops[0] to stops[2], labels[0] to labels[2])
        assertTrue((labels[1] - center).getDistance() >= 21.9f)
        for (other in listOf(labels[0], labels[2])) assertTrue((labels[1] - other).getDistance() >= 26f)
        // 줄이 촘촘해도 잇는 선이 십자 위로 지나가지 않는다.
        val tight = placeLabels(listOf(Offset(200f, 235f), Offset(200f, 200f), Offset(200f, 165f)), listOf(center), emptyList(), 13f, 9f, area)[1] - stops[1]
        val toCenter = center - stops[1]
        assertTrue("$tight", tight.x * toCenter.x + tight.y * toCenter.y <= 0f)
        // 구석에서도 화면 밖으로 나가지 않는다.
        val corner = placeLabels(listOf(Offset(14f, 14f)), listOf(Offset(14f, 14f)), emptyList(), 13f, 9f, area).single()
        assertTrue(corner.x >= 13f && corner.y >= 13f)
    }

    @Test
    fun `바뀐 것만 말한다`() {
        val room = gridLayout(6, 8)
        assertEquals(emptyList<String>(), room.changesFrom(room))
        assertEquals("뺐다가 다시 놓으면 바뀐 것이 없다", room, room.toggleDesk(2, 3).toggleDesk(2, 3))
        assertEquals(listOf("6줄에서 7줄", "48석에서 56석"), room.insert(Strip(true, 0), after = false).changesFrom(room))
        assertEquals(listOf("통로"), room.toggleAisle(1).changesFrom(room))
        assertEquals("수가 같아도 자리가 다르면 말한다", listOf("책상 자리"), room.toggleDesk(0, 0).changesFrom(room.toggleDesk(1, 1)))
        val measured = room.copy(scale = RoomScale(1f, 1f, 7f, 6f))
        assertEquals(listOf("책상 위치"), measured.changesFrom(room))
        assertEquals("줄을 넣어 저절로 맞춰진 위치는 말하지 않는다", listOf("6줄에서 7줄", "48석에서 56석"), measured.insert(Strip(true, 5), after = true).changesFrom(measured))
    }

    @Test
    fun `띄어쓰기만 다른 이름은 하나로 모은다`() {
        val names = listOf("공학관", "공 학관", "본관").distinctNames()
        assertEquals(listOf("공학관", "본관"), names)
        assertEquals("본관", names.pick("본 관"))
        assertEquals("없는 이름이면 가장 최근 것", "공학관", names.pick("별관"))
        assertNull(emptyList<String>().pick(null))
    }

    @Test
    fun `저장한 날을 말한다`() {
        val zone = java.time.ZoneId.systemDefault()
        fun at(text: String) = java.time.LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
        val now = at("2026-12-23T00:30:00")
        assertEquals("오늘 저장", savedWord(at("2026-12-23T00:10:00"), now))
        assertEquals("어제 저장", savedWord(at("2026-12-22T23:50:00"), now))
        assertEquals("9월 24일 저장", savedWord(at("2026-09-24T12:00:00"), now))
        assertEquals("2025년 12월 23일 저장", savedWord(at("2025-12-23T12:00:00"), now))
    }

    @Test
    fun `좌석 이름은 십자와 겹치면 비킨다`() {
        val seat = Rect(0f, 0f, 40f, 40f)
        val word = Size(16f, 12f)
        assertEquals(seat, nameArea(seat, word, listOf(Offset(60f, 20f)), 8f))
        val below = nameArea(seat, word, listOf(Offset(20f, 24f)), 8f).center.y
        assertEquals("십자가 아래에 있으면 위로", 10f, below, 0.1f)
        assertTrue(nameArea(seat, word, listOf(Offset(20f, 16f)), 8f).center.y > 20f)
        val low = Rect(0f, 0f, 40f, 10f)
        assertEquals("칸이 낮으면 그대로", low, nameArea(low, word, listOf(Offset(20f, 5f)), 8f))
    }

    @Test
    fun `책상 위치는 네 숫자가 맞아야 저장된다`() {
        assertNull(scaleOf("1", "", "7", "4.5"))
        assertEquals(RoomScale(1f, 1.5f, 7f, 4.5f), scaleOf("1", "1,5", " 7 ", "4.5"))
        assertNull(gridLayout(3, 4).problemWith(RoomScale(7f, 1.5f, 1f, 4.5f)))
        assertNotNull(gridLayout(3, 4).problemWith(RoomScale(1f, 1.5f, 1f, 4.5f)))
    }
}
