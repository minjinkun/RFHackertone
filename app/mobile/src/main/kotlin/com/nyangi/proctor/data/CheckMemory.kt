package com.nyangi.proctor.data

import android.content.SharedPreferences
import androidx.core.content.edit
import com.nyangi.proctor.core.Arrival
import com.nyangi.proctor.core.RoomCheck
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

/**
 * 이보다 약한 핫스팟이나 공유기(dBm)는 들렸다 안 들렸다 한다. 점검 때 없었다고 새로 왔다고 할 수 없다.
 * 팀이 교실에서 ESP32-S3로 일곱 번 잰 자료(a/room-measurements 브랜치의 model/hotspot/measured-v1)로 정했다.
 * 한곳에 고정하고 예전 펌웨어로 잰 값이라, 들고 다니며 잴 때도 맞는지는 확인해야 한다.
 */
private const val WEAK_DBM = -75

/** 시험 전에 들리던 핫스팟과 공유기. 이름과 원래 주소는 담지 않는다. */
@Serializable
data class Baseline(
    /** 보드가 해시한 주소. 같은 보드면 다시 켜도 같다. */
    val keys: Set<String>,
    val spots: Int,
    val at: Long,
    /** 다른 보드는 같은 기기를 다른 값으로 알려 준다. 거짓이면 견줄 수 없다. */
    @Transient val comparable: Boolean = true,
) {
    fun arrivalOf(key: String, kind: SignalKind, strongestDbm: Int): Arrival = when {
        key in keys -> Arrival.BEFORE
        // 블루투스 기기는 몇 분마다 주소를 바꾸고, 점검할 때는 듣지도 않는다.
        !comparable || kind == SignalKind.BLE || strongestDbm < WEAK_DBM -> Arrival.UNKNOWN
        else -> Arrival.NEW
    }

    /** 점검한 기기를 이 보드로 하나도 못 들었으면 다른 보드일 수 있다. 그때 모두 새로 나타났다고 하지 않게 한다. */
    fun comparedBy(hasHeard: (Set<String>) -> Boolean) = copy(comparable = keys.isEmpty() || hasHeard(keys))
}

/** 시험 전 점검을 앱을 다시 켜도 이어지게 저장한다. 점검을 지우거나 [RoomCheck.KEEP_MS]가 지나면 버린다. */
class CheckMemory(private val saved: SharedPreferences, private val clock: () -> Long = System::currentTimeMillis) {
    private var kept: Baseline? = saved.getString(CHECK, null)?.let { runCatching { Json.decodeFromString<Baseline>(it) }.getOrNull() }

    init {
        if (baseline() == null) clear()
    }

    /** 점검하지 않았거나 너무 오래됐으면 null. */
    fun baseline(): Baseline? {
        if (kept?.isFresh() == false) clear()
        return kept
    }

    fun add(zone: ZoneMeasurement): Baseline {
        val now = clock()
        val old = baseline()?.takeIf { now - it.at <= RoomCheck.ADD_WITHIN_MS }
        val next = Baseline(old?.keys.orEmpty() + zone.devices.map { it.deviceKey }, (old?.spots ?: 0) + 1, now)
        kept = next
        saved.edit { putString(CHECK, Json.encodeToString(next)) }
        return next
    }

    fun clear() {
        kept = null
        saved.edit { remove(CHECK) }
    }

    private fun Baseline.isFresh() = clock() - at in 0..RoomCheck.KEEP_MS

    private companion object {
        const val CHECK = "check"
    }
}
