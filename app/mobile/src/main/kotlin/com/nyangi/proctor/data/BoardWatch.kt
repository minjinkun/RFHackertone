package com.nyangi.proctor.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.place.channel
import com.nyangi.proctor.place.isHopping
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.BoardState
import com.nyangi.proctor.scan.BoardTarget
import com.nyangi.proctor.scan.DeviceKeys
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.HotspotBoard
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import com.nyangi.proctor.scan.beepOnAlarm
import com.nyangi.proctor.scan.vibrateOnAlarm
import java.time.Instant
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 0.1초마다 하나씩 20초 */
const val BOARD_HISTORY = 200
private const val MEDIAN_MS = 250

/** 이어폰은 핫스팟보다 약하게 보낸다. 재어서 정한 값은 아니므로 시연할 기기로 맞춘다. */
private const val BLE_ALERT_DBM = -45
private const val MEASURE_TICKS = SurveyState.SECONDS * 10

/** 한 거리에서 잰 세기(dBm). [low]와 [high] 사이에 가운데 80%가 들어간다. */
data class Strength(val median: Int, val low: Int, val high: Int)

/** 서버(HackRF) 활성 이벤트에서 추출한 ESP32 추천 대역과 채널. */
data class BoardCue(
    val eventId: String,
    val band: BoardBand,
    val channel: Int? = null,
    val label: String,
)

/** 1초 넘게 못 들었으면 지금 값이 아니다. */
val BoardState.now get() = (this as? BoardState.Hearing)?.takeIf { it.heardMsAgo < 1000 }

/** USB로 꽂은 ESP32의 핫스팟 감시. 화면이 보는 것이고, 시험에서는 가짜로 바꾼다. */
interface BoardPanel {
    val state: BoardState

    /** [state]는 초당 수십 번 바뀐다. 꽂혔는지만 볼 때는 이것을 써야 앱 전체를 매번 다시 그리지 않는다. */
    val plugged: Boolean get() = state != BoardState.Unplugged

    /** 못 들은 순간은 0이 아니라 null이다. */
    val history: List<Int?>
    val target: BoardTarget
    /** 거리(m)마다 잰 세기 */
    val strengths: Map<Int, Strength>
    val measuring: Int?
    val message: String?
    /** 서버(HackRF)가 현재 제안한 대역/채널. 없으면 null. */
    val cue: BoardCue? get() = null
    fun aim(target: BoardTarget)
    fun listenTo(band: BoardBand)
    fun followCue(cue: BoardCue?) = Unit

    /** 블루투스에서 지금 들리는 기기를 빼거나, 뺀 것을 되돌린다. */
    fun skipNearby(skip: Boolean)
    fun measure(meters: Int)
    fun askPermission()
}

class BoardWatch(private val context: Context) : BoardPanel, SignalMeter {
    private val saved = context.getSharedPreferences("board", Context.MODE_PRIVATE)
    private val store = DistanceStore(saved)
    private val keys = DeviceKeys()
    private val alone = Mutex()
    private val requests = MutableSharedFlow<Int>(extraBufferCapacity = 1)

    override var target by mutableStateOf(
        runCatching { BoardTarget(saved.getString("ssid", "") ?: "", saved.getInt("alert", -35)) }.getOrDefault(BoardTarget("", -35)).let { if (saved.getBoolean("ble", false)) it.on(BoardBand.BLE) else it },
    )
        private set
    private val board = HotspotBoard(context, target)
    override var state by mutableStateOf<BoardState>(BoardState.Unplugged)
        private set
    override val plugged by derivedStateOf { state != BoardState.Unplugged }
    override val history = mutableStateListOf<Int?>()
    override var strengths by mutableStateOf(store.load(target.place))
        private set
    override var measuring by mutableStateOf<Int?>(null)
        private set
    override var message by mutableStateOf<String?>(null)
        private set
    override var cue by mutableStateOf<BoardCue?>(null)
        private set
    private var appliedCueKey: Triple<String, BoardBand, Int>? = null

    /** 앱이 보이는 동안 돌린다. 어느 화면에 있어도 경보가 울린다. */
    suspend fun run() = alone.withLock { watch() }

    private suspend fun watch(): Unit = coroutineScope {
        launch { board.state.collect { state = it } }
        launch { board.vibrateOnAlarm(context) }
        launch { board.beepOnAlarm() }
        launch {
            while (true) {
                if (board.state.value == BoardState.Unplugged) history.clear() else history += board.state.value.now?.rssiDbm
                if (history.size > BOARD_HISTORY) history.removeRange(0, history.size - BOARD_HISTORY)
                delay(100)
            }
        }
        launch { requests.collectLatest { take(it) } }
        board.run()
    }

    private suspend fun take(meters: Int) {
        val aimed = target
        measuring = meters
        message = null
        try {
            val found = strengthOf(listen(aimed))
            if (found == null) message = "신호가 자주 끊겨 재지 못했습니다. 다시 재 주세요" else store.save(aimed.place, meters, found)
            strengths = store.load(target.place)
        } finally {
            measuring = null
        }
    }

    /** [SurveyState.SECONDS]초 동안 0.1초마다 읽는다. 못 들은 순간은 null이다. */
    private suspend fun listen(aimed: BoardTarget) = List(MEASURE_TICKS) {
        delay(100)
        board.state.value.now?.takeIf { it.matches(aimed) }?.rssiDbm
    }

    override val problem = board.state.map { it.problem() }.distinctUntilChanged()

    override suspend fun measure(zoneId: String): ZoneMeasurement {
        val startedAt = Instant.now()
        val heard = listen(target)
        val found = strengthOf(heard)
        // 보드는 Wi-Fi만 듣는다. 블루투스는 없는 것이 아니라 재지 않은 것이다.
        return ZoneMeasurement(
            zoneId, startedAt, MEASURE_TICKS * 100L, 0,
            if (found == null) SignalKind.entries.toSet() else setOf(SignalKind.BLE),
            listOfNotNull(found?.let { reading(heard.filterNotNull()) }),
        )
    }

    override fun reading(rssiDbm: List<Int>): DeviceReading? {
        val label = target.ssid.ifBlank { "미등록 2.4GHz 신호" }
        val median = strengthOf(rssiDbm)?.median ?: return null
        return DeviceReading(keys.keyOf(SignalKind.WIFI_AP, label), SignalKind.WIFI_AP, target.ssid.ifBlank { null }, median.toDouble(), rssiDbm.max(), rssiDbm.size, emptyList())
    }

    /** 보드 값은 0.25초의 가운데값이라 그 가운데쯤의 시각으로 본다. */
    override val heard = board.state.mapNotNull { state ->
        state.now?.takeIf { it.band == BoardBand.HOTSPOT && it.matches(target) }?.let { Heard(SystemClock.elapsedRealtime() - it.heardMsAgo - MEDIAN_MS / 2, it.rssiDbm) }
    }

    override fun aim(target: BoardTarget) {
        this.target = target
        board.target = target
        strengths = store.load(target.place)
        val ble = target.band == BoardBand.BLE
        saved.edit().putString("ssid", target.ssid).putBoolean("ble", ble).putInt(if (ble) "alertBle" else "alert", target.alertDbm).apply()
    }

    override fun listenTo(band: BoardBand) {
        if (measuring == null) aim(target.on(band))
    }

    override fun followCue(cue: BoardCue?) {
        this.cue = cue
        if (cue == null) {
            appliedCueKey = null
            if (target.cueChannel != 0 && measuring == null) aim(target.copy(cueChannel = 0))
            return
        }
        val ch = if (cue.band == BoardBand.HOTSPOT) (cue.channel ?: 0).coerceIn(0, 13) else 0
        val key = Triple(cue.eventId, cue.band, ch)
        if (key == appliedCueKey || measuring != null) return
        appliedCueKey = key
        val next = target.on(cue.band).copy(
            // HackRF 기반 추적은 이름 필터 없이 해당 대역·채널의 미등록 신호 전체를 추적한다.
            ssid = if (cue.band == BoardBand.HOTSPOT) "" else target.ssid,
            cueChannel = ch,
        )
        if (next != target) aim(next)
    }

    override fun skipNearby(skip: Boolean) = board.skipNearby(skip)

    /** 대역마다 세기가 달라 경보 기준을 따로 기억한다. */
    private fun BoardTarget.on(band: BoardBand) =
        BoardTarget(ssid, if (band == BoardBand.BLE) saved.getInt("alertBle", BLE_ALERT_DBM) else saved.getInt("alert", -35), band, if (band == BoardBand.HOTSPOT) cueChannel else 0)

    override fun measure(meters: Int) {
        if (measuring == null) requests.tryEmit(meters)
    }

    override fun askPermission() = board.askPermission()
}

/** 거리별로 잰 값을 묶는 이름. 핫스팟 이름과 겹치지 않게 32바이트보다 길게 둔다. */
private val BoardTarget.place
    get() = when {
        band == BoardBand.BLE -> "Bluetooth Low Energy, strongest device"
        ssid.isBlank() -> "2.4GHz unregistered Wi-Fi, strongest device"
        else -> ssid
    }

private fun BoardState.Hearing.matches(aimed: BoardTarget) =
    band == aimed.band && (aimed.ssid.isBlank() || ssid == null || ssid == aimed.ssid)

internal fun BoardState.problem() = when (this) {
    BoardState.Unplugged -> MeterProblem.UNPLUGGED
    BoardState.WrongPort -> MeterProblem.WRONG_PORT
    BoardState.NeedsPermission -> MeterProblem.PERMISSION
    BoardState.Silent, is BoardState.Failed -> MeterProblem.SILENT
    is BoardState.Searching -> if (band == BoardBand.BLE) MeterProblem.WRONG_BAND else MeterProblem.NO_HOTSPOT
    is BoardState.Hearing -> MeterProblem.WRONG_BAND.takeIf { band == BoardBand.BLE }
}

/** 절반도 못 들었으면 그 거리의 세기라고 할 수 없어 null */
internal fun strengthOf(heard: List<Int?>): Strength? {
    val sorted = heard.filterNotNull().sorted()
    if (sorted.isEmpty() || sorted.size * 2 < heard.size) return null
    fun at(share: Double) = sorted[(share * (sorted.size - 1)).toInt()]
    return Strength(at(.5), at(.1), at(.9))
}

/** 잴 때마다 바로 남긴다. 핫스팟마다 따로 둔다. */
internal class DistanceStore(private val saved: SharedPreferences) {
    fun save(ssid: String, meters: Int, found: Strength) =
        saved.edit().putString("$meters m $ssid", "${found.median} ${found.low} ${found.high}").apply()

    fun load(ssid: String): Map<Int, Strength> = saved.all.mapNotNull { (key, value) ->
        val meters = key.takeIf { it.endsWith(" m $ssid") }?.removeSuffix(" m $ssid")?.toIntOrNull() ?: return@mapNotNull null
        val (median, low, high) = (value as? String)?.split(" ")?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 3 } ?: return@mapNotNull null
        meters to Strength(median, low, high)
    }.toMap()
}

/** 활성 이벤트 한 건에서 ESP32가 감시할 추천 대역과 채널을 뽑는다. */
fun RfEvent.suggestedBoardCue(): BoardCue? {
    if (status != EventStatus.ACTIVE || reviewStatus == ReviewStatus.DISMISSED) return null
    val bandLower = bandName.lowercase()
    val isBleHint = isHopping ||
        reasonCodes.any { it.equals("WIDEBAND_FHSS", ignoreCase = true) } ||
        "ble" in bandLower ||
        "bluetooth" in bandLower
    if (isBleHint) {
        return BoardCue(eventId, BoardBand.BLE, label = "HackRF 제안: 블루투스(BLE) 대역")
    }
    val ch = channel
    if (ch != null) {
        return BoardCue(eventId, BoardBand.HOTSPOT, ch, "HackRF 제안: 2.4GHz ${ch}번 채널")
    }
    if ("wifi" in bandLower || "hotspot" in bandLower || "2.4" in bandLower) {
        return BoardCue(eventId, BoardBand.HOTSPOT, label = "HackRF 제안: 2.4GHz 핫스팟")
    }
    return null
}

/** 진행 중인 이벤트 가운데 가장 시급하고 최신인 HackRF 추천 대역을 고른다. */
fun List<RfEvent>.suggestedBoardCue(): BoardCue? =
    filter { it.status == EventStatus.ACTIVE && it.reviewStatus != ReviewStatus.DISMISSED }
        .sortedWith(compareByDescending<RfEvent> { it.state }.thenByDescending { it.updatedAt })
        .firstNotNullOfOrNull(RfEvent::suggestedBoardCue)
