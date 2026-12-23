package com.nyangi.proctor.core

import kotlinx.serialization.Serializable

/** 교실을 가리키는 이름. 예: 세종대학교, 공학관, 301호. */
@Serializable
data class RoomName(val school: String, val building: String, val room: String) {
    val isComplete get() = parts.none(String::isBlank)

    /** 띄어쓰기와 대소문자만 다르면 같은 교실이다. */
    fun sameAs(other: RoomName?) = other != null && parts.map(::plain) == other.parts.map(::plain)

    fun trimmed() = RoomName(school.trim(), building.trim(), room.trim())

    private val parts get() = listOf(school, building, room)

    private fun plain(text: String) = text.filterNot(Char::isWhitespace).lowercase()
}

/** 이 휴대폰에 저장해 둔 교실. */
@Serializable
data class SavedRoom(val name: RoomName, val layout: ClassroomLayout, /** 마지막으로 저장한 때(밀리초). */ val savedAt: Long)

fun List<SavedRoom>.named(name: RoomName?): SavedRoom? = firstOrNull { it.name.sameAs(name) }
