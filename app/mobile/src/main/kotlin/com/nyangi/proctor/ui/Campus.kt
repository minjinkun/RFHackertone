package com.nyangi.proctor.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.nyangi.proctor.R
import com.nyangi.proctor.core.SavedRoom
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 미리 넣어 둔 학교. [buildings]는 건물마다 알려진 강의실이다. 모르면 비어 있고, 강의실은 처음 쓸 때 추가한다. */
@Serializable
data class Campus(val name: String, val buildings: Map<String, List<String>> = emptyMap())

private var loaded: List<Campus>? = null

/**
 * 학교와 건물 목록. 앱을 켠 동안 한 번만 읽는다.
 *
 * 2026-12-24에 모았다. 건물은 학교 홈페이지의 캠퍼스맵에서 옮겼고, 거기서 읽지 못한 곳은 OpenStreetMap에서 가져왔다(© OpenStreetMap 기여자, ODbL).
 * 이름만 있고 건물이 없는 학교는 찾지 못한 것이다. 건물을 직접 쳐서 넣는다.
 */
@Composable
fun rememberCampuses(): List<Campus> {
    val resources = LocalContext.current.resources
    return remember {
        loaded ?: Json.decodeFromString<List<Campus>>(resources.openRawResource(R.raw.campuses).use { it.readBytes().decodeToString() }).also { loaded = it }
    }
}

fun List<Campus>.of(school: String) = filter { sameName(it.name, school) }

/** [school]의 건물. 강의실을 저장한 곳이 먼저다. */
fun List<Campus>.buildingsOf(school: String, rooms: List<SavedRoom>) =
    (rooms.filter { sameName(it.name.school, school) }.map { it.name.building } + of(school).flatMap { it.buildings.keys }).distinctNames()

/** [building]에 있다고 알려졌지만 아직 구조도를 저장하지 않은 강의실. */
fun List<Campus>.roomsWithoutMap(school: String, building: String, rooms: List<SavedRoom>): List<String> {
    val saved = rooms.filter { sameName(it.name.school, school) && sameName(it.name.building, building) }
    return of(school).flatMap { campus -> campus.buildings.filterKeys { sameName(it, building) }.values.flatten() }
        .filter { room -> saved.none { sameName(it.name.room, room) } }
}

private fun plain(text: String) = text.filterNot(Char::isWhitespace).lowercase()

/** "세종대"로 "세종대학교"를 찾는다. 앞이 같은 이름이 먼저다. */
fun List<String>.matching(query: String) = filter { plain(query) in plain(it) }.sortedBy { !plain(it).startsWith(plain(query)) }

/** 찾는 이름이 목록에 없어 새로 넣을 만한지. 치는 도중의 이름은 넣지 않는다. */
fun List<String>.lacks(query: String) = query.isNotBlank() && none { plain(it).startsWith(plain(query)) }
