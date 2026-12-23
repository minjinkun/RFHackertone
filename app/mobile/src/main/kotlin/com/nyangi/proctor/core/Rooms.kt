package com.nyangi.proctor.core

import kotlinx.serialization.Serializable

/** 교실을 가리키는 이름. 예: 세종대학교, 공학관, 301호. */
@Serializable
data class RoomName(val school: String, val building: String, val room: String) {
    val isComplete get() = parts.none(String::isBlank)

    /** 띄어쓰기와 대소문자만 다르면 같은 교실이다. */
    fun sameAs(other: RoomName?) = other != null && parts.map(::plain) == other.parts.map(::plain)

    /** 저장할 모양. 서버가 100자까지만 받는다. */
    fun trimmed() = RoomName(school.trim().take(100), building.trim().take(100), room.trim().take(100))

    private val parts get() = listOf(school, building, room)

    private fun plain(text: String) = text.filterNot(Char::isWhitespace).lowercase()
}

/** 저장해 둔 교실. */
@Serializable
data class SavedRoom(val name: RoomName, val layout: ClassroomLayout, /** 마지막으로 저장한 때(밀리초). */ val savedAt: Long)

/** 교실을 서버로 나눠 쓰는 상태. 어느 때든 이 휴대폰에는 저장된다. */
enum class RoomSharing {
    /** 서버에 연결하지 않아 이 휴대폰에만 있다. */
    OFF,
    WORKING,
    /** 서버에 있는 교실과 같다. */
    ON,
    /** 서버와 주고받지 못했다. 다시 연결되면 저절로 다시 한다. */
    FAILED,
}

/** 서버에서 받은 교실을 합친다. 같은 교실이면 나중에 저장한 것을 쓴다. 원래 있던 순서는 그대로 둔다. */
fun List<SavedRoom>.mergedWith(shared: List<SavedRoom>): List<SavedRoom> {
    val newest = shared.sortedByDescending(SavedRoom::savedAt)
    val mine = map { room -> newest.named(room.name)?.takeIf { it.savedAt > room.savedAt } ?: room }
    return newest.fold(mine) { all, room -> if (all.named(room.name) == null) all + room else all }
}

fun List<SavedRoom>.named(name: RoomName?): SavedRoom? = firstOrNull { it.name.sameAs(name) }
