package com.nyangi.hotspot

import java.util.Locale
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 환경의 측정 단계. 기기 하나하나의 정답은 [Truth]다. */
enum class Phase { HOTSPOT_OFF, HOTSPOT_ON }

enum class Truth { NORMAL, ANOMALY, UNKNOWN }

enum class Status {
    /** 전체 채널을 한 번 이상 훑은 윈도우에서 들렸다. */
    VALID,

    /** 들렸지만 그 윈도우에서 모든 채널을 훑지 못했다. */
    PARTIAL,

    /** 전체 채널을 훑었는데 들리지 않았다. */
    NOT_DETECTED,

    /** 제대로 훑지 못해 있었는지 없었는지 모른다. */
    FAILED,
}

/** features.jsonl의 한 줄. 이름과 순서는 A와 정한 그대로다. */
@Serializable
data class FeatureRow(
    @SerialName("session_id") val sessionId: String,
    @SerialName("window_id") val windowId: Int,
    val timestamp: String,
    @SerialName("zone_id") val zoneId: String,
    @SerialName("device_key") val deviceKey: String,
    @SerialName("frequency_mhz") val frequencyMhz: Int,
    @SerialName("mean_rssi_dbm") val mean: Double?,
    @SerialName("max_rssi_dbm") val max: Int?,
    @SerialName("median_rssi_dbm") val median: Double?,
    @SerialName("rssi_delta_db") val delta: Double?,
    @SerialName("sample_count") val sampleCount: Int,
    @SerialName("wifi_scan_count") val scanCount: Int,
    @SerialName("window_seconds") val windowSeconds: Int,
    @SerialName("measurement_status") val status: Status,
    val phase: Phase,
    @SerialName("ground_truth") val truth: Truth,
    @SerialName("is_target") val isTarget: Boolean,
)

/** raw_rssi.jsonl의 한 줄. 폰이 신호를 들은 시각마다 하나다. */
@Serializable
data class RawRow(
    @SerialName("session_id") val sessionId: String,
    val timestamp: String,
    /** 윈도우를 마감한 뒤에 늦게 도착한 표본은 null이고 특징에 쓰지 않는다. */
    @SerialName("window_id") val windowId: Int?,
    @SerialName("zone_id") val zoneId: String,
    @SerialName("device_key") val deviceKey: String,
    @SerialName("frequency_mhz") val frequencyMhz: Int,
    @SerialName("rssi_dbm") val rssi: Int,
    val phase: Phase,
)

@Serializable
data class Manifest(
    @SerialName("format_version") val formatVersion: String = "1.0",
    @SerialName("session_id") val sessionId: String,
    /** 실제 폰의 검색 결과다. 합성 데이터는 이 앱으로 만들 수 없다. */
    @SerialName("data_source") val dataSource: String = "ANDROID_WIFI_SCAN",
    @SerialName("app_version") val appVersion: String,
    val completed: Boolean,
    val environment: Environment,
    val settings: Settings,
    @SerialName("started_at") val startedAt: String,
    @SerialName("ended_at") val endedAt: String,
    val phases: List<PhaseSummary>,
    /** 단계 밖(전환 대기, 저장돼 있던 옛 결과)이거나 겹쳐서 버린 표본 */
    @SerialName("discarded_samples") val discardedSamples: Int,
    @SerialName("target_device_keys") val targets: List<String>,
    val devices: List<DeviceSummary>,
) {
    @Serializable
    data class Environment(
        @SerialName("zone_id") val zoneId: String,
        val note: String,
        @SerialName("receiver_model") val receiver: String,
        @SerialName("android_sdk") val androidSdk: Int,
        @SerialName("scan_throttled") val throttled: Boolean?,
    )

    @Serializable
    data class Settings(
        @SerialName("window_seconds") val windowSeconds: Int,
        @SerialName("stride_seconds") val strideSeconds: Int,
        @SerialName("normal_target_seconds") val normalSeconds: Int,
        @SerialName("hotspot_target_seconds") val hotspotSeconds: Int,
        @SerialName("min_normal_valid_windows") val minNormalWindows: Int,
    )

    @Serializable
    data class PhaseSummary(
        val phase: Phase,
        /** 멈췄다가 이어서 쟀으면 여러 개다. */
        val segments: List<Segment>,
        @SerialName("measured_seconds") val measuredSeconds: Int,
        @SerialName("valid_windows") val validWindows: Int,
        @SerialName("partial_windows") val partialWindows: Int,
        @SerialName("failed_windows") val failedWindows: Int,
        @SerialName("valid_samples") val samples: Int,
        @SerialName("successful_scans") val scans: Int,
        @SerialName("failed_scans") val failedScans: Int,
    )

    @Serializable
    data class Segment(@SerialName("started_at") val startedAt: String, @SerialName("ended_at") val endedAt: String)

    @Serializable
    data class DeviceSummary(
        @SerialName("device_key") val deviceKey: String,
        @SerialName("frequency_mhz") val frequencyMhz: Int,
        @SerialName("normal_samples") val normalSamples: Int,
        @SerialName("hotspot_samples") val hotspotSamples: Int,
        @SerialName("ground_truth_when_hotspot_on") val truth: Truth,
    )
}

val rowJson = Json { encodeDefaults = true }
val prettyJson = Json { encodeDefaults = true; prettyPrint = true }

private val COLUMNS = listOf(
    "session_id", "window_id", "timestamp", "zone_id", "device_key", "frequency_mhz", "mean_rssi_dbm", "max_rssi_dbm",
    "median_rssi_dbm", "rssi_delta_db", "sample_count", "wifi_scan_count", "window_seconds", "measurement_status",
    "phase", "ground_truth", "is_target",
)
val CSV_HEADER = COLUMNS.joinToString(",")

/** 값이 없으면 빈칸이다. 0으로 채우지 않는다. */
fun FeatureRow.toCsv(): String = listOf(
    sessionId, windowId, timestamp, zoneId, deviceKey, frequencyMhz, mean, max, median, delta,
    sampleCount, scanCount, windowSeconds, status, phase, truth, isTarget,
).joinToString(",") { it?.toString().orEmpty() }

/** 소수점 셋째 자리까지만 남긴다. */
internal fun Double.rounded(): Double = String.format(Locale.ROOT, "%.3f", this).toDouble()
