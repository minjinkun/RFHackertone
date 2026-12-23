package com.nyangi.proctor.data

import com.nyangi.proctor.core.LocateMethod
import com.nyangi.proctor.core.LocationResult
import com.nyangi.proctor.core.MeterArea
import com.nyangi.proctor.core.TrackingState
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement

// contracts/*.schema.json 1.0을 그대로 옮긴 것. 규격에 없는 필드가 오면 ContractException이 난다.

const val SCHEMA_VERSION = "1.0"

@Serializable enum class RfState { NORMAL, OBSERVE, WATCH, ALERT }
@Serializable enum class SystemStatus { RUNNING, DEGRADED, OFFLINE }
@Serializable enum class SessionMode { BASELINE, LIVE, REPLAY }
@Serializable enum class SessionStatus { PREPARING, RUNNING, FINISHED }
@Serializable enum class ModelStatus { READY, WARMING, ERROR, OFFLINE }
@Serializable enum class SensorStatus { ONLINE, STALE, OFFLINE, ERROR }
@Serializable enum class EventStatus { ACTIVE, RESOLVED }
@Serializable enum class ReviewStatus { UNREVIEWED, ACKNOWLEDGED, DISMISSED }
@Serializable enum class ReviewAction { ACKNOWLEDGE, DISMISS, RESET }
@Serializable enum class EstimateStatus { FIXED, DEGRADED, UNAVAILABLE }

@Serializable
data class Snapshot(
    val schemaVersion: String,
    val generatedAt: Time,
    val system: SystemInfo,
    @Serializable(SessionSerializer::class)
    val session: SessionInfo,
    val model: ModelInfo,
    val summary: Summary,
    val sensors: List<Sensor>,
    val scoreHistory: List<ScorePoint>,
    val activeEvents: List<RfEvent>,
    val recentEvents: List<RfEvent>,
)

@Serializable
data class SystemInfo(val status: SystemStatus, val overallState: RfState, val lastUpdateAt: Time)

@Serializable
data class SessionInfo(
    val sessionId: String,
    val displayName: String,
    val mode: SessionMode,
    val status: SessionStatus,
    val startedAt: Time?,
) {
    companion object {
        /** 서버에 아직 등록된 시험이 없다. */
        val NONE = SessionInfo("", "", SessionMode.LIVE, SessionStatus.PREPARING, startedAt = null)
    }
}

@Serializable
data class ModelInfo(val status: ModelStatus, val version: String?, val lastInferenceAt: Time?)

@Serializable
data class Summary(val onlineSensorCount: Int, val totalSensorCount: Int, val activeEventCount: Int)

@Serializable
data class Sensor(
    val sensorId: String,
    val displayName: String,
    val location: String?,
    val status: SensorStatus,
    val lastSeenAt: Time?,
    val bands: List<BandStatus>,
)

@Serializable
data class BandStatus(val bandName: String, val anomalyScore: Double?, val state: RfState, val updatedAt: Time?)

@Serializable
data class ScorePoint(
    val sensorId: String,
    val bandName: String,
    val timestamp: Time,
    val anomalyScore: Double?,
    val state: RfState,
)

@Serializable
data class RfEvent(
    val eventId: String,
    val status: EventStatus,
    val state: RfState,
    val reviewStatus: ReviewStatus,
    val startedAt: Time,
    val updatedAt: Time,
    val endedAt: Time?,
    val durationSeconds: Double,
    val anomalyScore: Double,
    val bandName: String,
    val sensorIds: List<String>,
    val locationHint: String?,
    val reasonCodes: List<String>,
    val explanation: String,
    val evidence: List<Evidence>,
)

/** current와 baseline은 숫자, 글자, 참거짓 중 하나이거나 비어 있다. */
@Serializable
data class Evidence(val label: String, val current: JsonPrimitive?, val baseline: JsonPrimitive?, val unit: String?)

@Serializable
data class ReviewRequest(val schemaVersion: String, val action: ReviewAction, val note: String?)

@Serializable
data class ReviewResponse(
    val schemaVersion: String,
    val eventId: String,
    val reviewStatus: ReviewStatus,
    val reviewedAt: Time?,
    val reviewedBy: String?,
    val note: String?,
)

@Serializable
data class StreamMessage(
    val schemaVersion: String,
    val messageId: String,
    val type: String,
    val emittedAt: Time,
    val payload: JsonObject,
)

@Serializable
data class SystemUpdate(
    val status: SystemStatus,
    val overallState: RfState,
    val modelStatus: ModelStatus,
    val lastUpdateAt: Time,
)

@Serializable
data class SensorUpdate(
    val sensorId: String,
    val status: SensorStatus,
    val lastSeenAt: Time?,
    val errorMessage: String?,
)

@Serializable
data class StreamError(val code: String, val message: String, val recoverable: Boolean)

@Serializable
data class LocationEstimate(
    val schemaVersion: String,
    val eventId: String,
    val trackId: String,
    val sessionId: String,
    val timestamp: Time,
    val status: EstimateStatus,
    val trackingState: TrackingState,
    val method: String,
    val position: Position?,
    val uncertainty: Uncertainty?,
    val quality: Double,
    val contributingSensorIds: List<String>,
    val rejectedSensorIds: List<String>,
    val diagnostics: Diagnostics,
)

@Serializable
data class Position(val xM: Double, val yM: Double)

@Serializable
data class Uncertainty(val confidence: Double, val majorAxisM: Double, val minorAxisM: Double, val angleDeg: Double)

@Serializable
data class Diagnostics(val residualRmseDb: Double?, val geometryDop: Double?)

fun LocationEstimate.toResult() = LocationResult(
    eventId = eventId,
    method = LocateMethod.MULTI_DEVICE,
    measuredAt = timestamp.toEpochMilli(),
    // 놓친 위치를 지금 위치로 쓰지 않는다.
    area = position?.takeIf { status != EstimateStatus.UNAVAILABLE }?.let { p ->
        MeterArea(p.xM, p.yM, uncertainty?.majorAxisM ?: 0.0, uncertainty?.minorAxisM ?: 0.0, uncertainty?.angleDeg ?: 0.0)
    },
    tracking = trackingState,
    quality = quality,
)

class ContractException(message: String, cause: Throwable? = null) : Exception(message, cause)

@OptIn(ExperimentalSerializationApi::class)
val contractJson = Json { namingStrategy = JsonNamingStrategy.SnakeCase }

/** 규격 문서 하나를 읽는다. 버전이 다르거나 형식이 어긋나면 [ContractException]. */
inline fun <reified T> parseContract(text: String): T = contractErrors {
    val json = contractJson.parseToJsonElement(text)
    val version = ((json as? JsonObject)?.get("schema_version") as? JsonPrimitive)?.contentOrNull
    if (version != SCHEMA_VERSION) throw ContractException("지원하지 않는 규격 버전입니다: $version")
    contractJson.decodeFromJsonElement<T>(json)
}

/** [StreamMessage]의 내용을 종류에 맞는 형식으로 읽는다. */
inline fun <reified T> StreamMessage.payloadAs(): T = contractErrors { contractJson.decodeFromJsonElement<T>(payload) }

inline fun <T> contractErrors(block: () -> T): T = try {
    block()
} catch (e: IllegalArgumentException) { // SerializationException도 여기에 든다.
    throw ContractException("규격과 다른 데이터입니다: ${e.message}", e)
}

typealias Time = @Serializable(InstantSerializer::class) Instant

/** 등록된 시험이 없으면 서버가 session을 null로 보낸다. */
object SessionSerializer : KSerializer<SessionInfo> {
    private val inner = SessionInfo.serializer().nullable
    override val descriptor = inner.descriptor
    override fun serialize(encoder: Encoder, value: SessionInfo) = inner.serialize(encoder, value.takeIf { it != SessionInfo.NONE })
    override fun deserialize(decoder: Decoder) = inner.deserialize(decoder) ?: SessionInfo.NONE
}

/** "Z"와 "+00:00"을 모두 받는다. */
object InstantSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): Instant = decoder.decodeString().let { text ->
        try {
            OffsetDateTime.parse(text).toInstant()
        } catch (e: DateTimeException) {
            throw SerializationException("시각 형식이 잘못됐습니다: $text", e)
        }
    }
}
