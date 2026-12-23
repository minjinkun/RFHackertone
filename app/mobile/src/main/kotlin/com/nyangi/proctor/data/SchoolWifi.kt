package com.nyangi.proctor.data

/** 교실에서 ESP32로 들은 학교 와이파이의 이름. 다른 학교에서 쓰려면 여기를 고친다. */
private val SCHOOL = setOf("eduroam", "sejong", "sejong-guest", "sejong-help", "sejongcopy")

/** 학교 에어컨과 공기청정기가 내는 와이파이. 뒤에 기기마다 다른 글자가 붙는다. */
private val FACILITY = listOf("[LG_", "Samsung AirPurifier")

/**
 * 이름만 보고 거른다. 학생이 핫스팟 이름을 학교 와이파이와 똑같이 지으면 놓친다.
 * 비슷하기만 한 이름까지 빼지 않게, 학교 와이파이는 이름 전체가 같아야 한다.
 */
fun isSchoolWifi(name: String) = name.trim().lowercase() in SCHOOL || FACILITY.any { name.startsWith(it) }
