package com.nyangi.proctor.data

/**
 * 등록할 때 여러 대가 함께 쓰던 이름. 학교 와이파이는 공유기 수십 대가 같은 이름을 쓴다.
 * 등록한 자리에서 안 들리던 같은 이름의 공유기도 빼려고 쓴다.
 *
 * 한 대만 쓰는 이름은 넣지 않는다. "iPhone"처럼 흔한 이름을 넣으면 나중에 켜진 학생의 핫스팟까지 빠진다.
 * 학생이 핫스팟 이름을 학교 와이파이와 똑같이 지으면 놓친다.
 */
internal fun sharedNames(ids: Set<String>, nameOf: (String) -> String?): Set<String> =
    ids.mapNotNull(nameOf).filter(String::isNotBlank).groupingBy { it }.eachCount().filterValues { it >= 2 }.keys
