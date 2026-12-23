package com.nyangi.proctor.place

import com.nyangi.proctor.core.SearchBand
import com.nyangi.proctor.data.RfEvent

/**
 * 경고를 낸 신호를 찾으려면 무엇을 들어야 하는지. 서버의 추정을 옮긴 것이라 틀릴 수 있다.
 *
 * 서버는 대역 이름으로 `wifi-2g`, `ble`, `lte`를 보낸다. 예전 재생기는 `2.4GHz`라고만 하고 채널이나 FHSS를 위치 칸에 적는다.
 */
val RfEvent.searchBand
    get() = when {
        bandName == "lte" -> SearchBand.LTE
        bandName == "wifi-5g" -> SearchBand.WIFI_5G
        bandName == "ble" || isHopping -> SearchBand.BLUETOOTH
        bandName == "wifi-2g" || channel != null -> SearchBand.HOTSPOT
        else -> SearchBand.UNKNOWN
    }
