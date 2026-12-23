package com.nyangi.proctor.scan

import java.time.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json

/** 폰이나 ESP32 보드가 들을 수 있는 신호. 공유기에 접속한 기기와 LTE/5G 기기는 들을 수 없다. */
enum class SignalKind {
    /** 블루투스 광고 */
    BLE,

    /** 핫스팟과 공유기 */
    WIFI_AP,
}

/** 기기 하나의 신호 세기. 못 들은 기기는 0으로 넣지 않고 아예 넣지 않는다. */
@Serializable
data class DeviceReading(
    /** 주소를 해시한 값. 같은 [DeviceKeys]를 쓰는 동안만 같은 기기를 가리킨다. */
    @SerialName("device_key") val deviceKey: String,
    @SerialName("type") val kind: SignalKind,
    /** 기기가 알린 이름. 숨긴 핫스팟이나 이름 없는 기기는 null */
    val name: String?,
    @SerialName("median_rssi_dbm") val medianRssiDbm: Double,
    @SerialName("max_rssi_dbm") val maxRssiDbm: Int,
    @SerialName("sample_count") val sampleCount: Int,
    /** 블루투스 광고에 담긴 제조사 번호. 핫스팟은 비어 있다. */
    @SerialName("manufacturer_ids") val manufacturerIds: List<Int>,
    /** ESP32 보드로 들은 2.4GHz 핫스팟의 채널. 폰으로 쟀거나 블루투스면 null */
    val channel: Int? = null,
)

/** 걸으면서 볼 기기 하나의 지금 세기. */
data class LiveReading(
    val device: DeviceReading,
    /** 블루투스는 최근 3초의 중앙값, Wi-Fi는 마지막 검색에서 들은 값 */
    val rssiDbm: Double,
    /** 마지막으로 들은 뒤 흐른 시간. Wi-Fi는 몇 초씩 늦으므로 함께 보여줘야 한다. */
    val heardMsAgo: Long,
)

/** [SignalScanner.wifiEvents]가 내보내는 것. 시각은 모두 부팅 후 흐른 시간(ms)이다. */
sealed interface WifiEvent {
    /** 표본 하나. [at]은 폰이 실제로 들은 시각이라, 저장돼 있던 옛 결과면 검색 시작보다 앞선다. [name]은 화면에만 쓴다. */
    data class Heard(val deviceKey: String, val name: String?, val frequencyMhz: Int, val rssiDbm: Int, val at: Long) : WifiEvent

    /** 검색 한 번. [ok]가 거짓이면 거절됐거나 새 결과가 없었다. */
    data class Swept(val startedAt: Long, val endedAt: Long, val ok: Boolean) : WifiEvent
}

/** 한 구역에서 잰 결과. */
@Serializable
data class ZoneMeasurement(
    @SerialName("zone_id") val zoneId: String,
    @SerialName("started_at") @Serializable(InstantText::class) val startedAt: Instant,
    @SerialName("duration_ms") val durationMs: Long,
    /** 측정하는 동안 시작해서 끝난 Wi-Fi 검색 횟수 */
    @SerialName("wifi_scan_count") val wifiScanCount: Int,
    /** 제대로 재지 못한 신호. 여기 있으면 "기기 없음"이 아니라 "모름"이다. */
    val unmeasured: Set<SignalKind>,
    /** 신호가 센 순서 */
    val devices: List<DeviceReading>,
    /** 이 기기 하나만 추적하며 쟀으면 그 [DeviceReading.deviceKey]. 다른 기기는 안 들린 것이 아니라 듣지 않은 것이다. */
    @SerialName("focus_key") val focusKey: String? = null,
) {
    fun toJson(): String = Json.encodeToString(serializer(), this)

    /** 이 구역에서 그 기기를 들으려고 했는지. 거짓이면 들리지 않은 것이 아니라 모르는 것이다. */
    fun listenedFor(deviceKey: String, kind: SignalKind) = kind !in unmeasured && (focusKey == null || focusKey == deviceKey)
}

internal object InstantText : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}
