package com.nyangi.proctor.data

import android.content.SharedPreferences
import androidx.core.content.edit
import com.nyangi.proctor.core.Arrival
import com.nyangi.proctor.core.RoomCheck
import com.nyangi.proctor.scan.DeviceKeys
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 이보다 약한 핫스팟이나 공유기(dBm)는 들렸다 안 들렸다 한다. 점검 때 없었다고 새로 왔다고 할 수 없다.
 * 팀이 교실에서 ESP32-S3로 일곱 번 잰 자료(model/hotspot/measured-v1)로 정했다. 한곳에 고정하고 잰 값이라, 들고 다니며 잴 때도 맞는지는 확인해야 한다.
 */
private const val WEAK_DBM = -75

/** 시험 전에 들리던 신호. 기기 이름과 주소는 담지 않는다. */
@Serializable
data class Baseline(
    val keys: Set<String>,
    /** 한 자리에서라도 제대로 잰 신호의 종류. */
    val kinds: Set<SignalKind>,
    val spots: Int,
    val at: Long,
) {
    fun arrivalOf(key: String, kind: SignalKind, strongestDbm: Int): Arrival = when {
        key in keys -> Arrival.BEFORE
        // 블루투스 기기는 몇 분마다 주소를 바꾼다. 처음 듣는 주소라도 있던 기기일 수 있다.
        kind == SignalKind.BLE || kind !in kinds || strongestDbm < WEAK_DBM -> Arrival.UNKNOWN
        else -> Arrival.NEW
    }
}

/**
 * 시험 전 점검을 앱을 다시 켜도 이어지게 저장한다.
 *
 * 같은 기기인지 알아보려면 주소를 해시하는 비밀값도 함께 남겨야 한다. 점검을 지우거나 [RoomCheck.KEEP_MS]가 지나면
 * 비밀값까지 버리고, 점검하지 않았으면 앱을 켤 때마다 새로 만든다.
 */
class CheckMemory(private val saved: SharedPreferences, private val clock: () -> Long = System::currentTimeMillis) {
    @Serializable
    private data class Saved(val secret: String, val baseline: Baseline)

    private val secret: ByteArray
    private var kept: Baseline?

    init {
        val old = saved.getString(CHECK, null)?.let { runCatching { Json.decodeFromString<Saved>(it) }.getOrNull() }?.takeIf { it.baseline.isFresh() }
        if (old == null) clear()
        secret = old?.let { Base64.getDecoder().decode(it.secret) } ?: DeviceKeys.newSecret()
        kept = old?.baseline
    }

    /** 신호를 재는 쪽에 넘긴다. 이것으로 만든 값끼리만 비교할 수 있다. */
    val deviceKeys = DeviceKeys(secret)

    /** 점검하지 않았거나 너무 오래됐으면 null. */
    fun baseline(): Baseline? {
        if (kept?.isFresh() == false) clear()
        return kept
    }

    fun add(zone: ZoneMeasurement): Baseline {
        val now = clock()
        val old = baseline()?.takeIf { now - it.at <= RoomCheck.ADD_WITHIN_MS }
        val next = Baseline(
            keys = old?.keys.orEmpty() + zone.devices.map { it.deviceKey },
            kinds = old?.kinds.orEmpty() + (SignalKind.entries - zone.unmeasured),
            spots = (old?.spots ?: 0) + 1,
            at = now,
        )
        kept = next
        saved.edit { putString(CHECK, Json.encodeToString(Saved(Base64.getEncoder().encodeToString(secret), next))) }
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
