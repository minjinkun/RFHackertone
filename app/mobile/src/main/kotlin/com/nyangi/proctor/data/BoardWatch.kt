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
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.BoardState
import com.nyangi.proctor.scan.BoardTarget
import com.nyangi.proctor.scan.DeviceKeys
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.HotspotBoard
import com.nyangi.proctor.scan.BoardSighting
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import com.nyangi.proctor.scan.beepOnAlarm
import com.nyangi.proctor.scan.vibrateOnAlarm
import java.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 0.1초마다 하나씩 20초 */
const val BOARD_HISTORY = 200

/** 이어폰은 핫스팟보다 약하게 보낸다. 재어서 정한 값은 아니므로 시연할 기기로 맞춘다. */
private const val BLE_ALERT_DBM = -45
private const val MEASURE_TICKS = SurveyState.SECONDS * 10

/** 한 거리에서 잰 세기(dBm). [low]와 [high] 사이에 가운데 80%가 들어간다. */
data class Strength(val median: Int, val low: Int, val high: Int)

/** 채널을 한 바퀴 도는 데 0.6초쯤 걸려 센 기기도 1초 넘게 안 들릴 때가 있다. 2초 넘게 못 들었으면 지금 값이 아니다. */
val BoardState.now get() = (this as? BoardState.Hearing)?.takeIf { it.heardMsAgo < 2000 }

/** USB로 꽂은 ESP32의 신호 감시. 화면이 보는 것이고, 시험에서는 가짜로 바꾼다. */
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
    fun aim(target: BoardTarget)
    fun listenTo(band: BoardBand)

    /** 지금 들리는 기기를 빼거나, 뺀 것을 되돌린다. */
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
        aimAt(if (saved.getBoolean("ble", false)) BoardBand.BLE else BoardBand.HOTSPOT),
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
        board.state.value.now?.takeIf { it.band == aimed.band }?.rssiDbm
    }

    override val problem = board.state.map { it.problem() }.distinctUntilChanged()

    private val _band = MutableStateFlow(target.band.kind)
    override val band = _band.asStateFlow()

    override suspend fun measure(zoneId: String): ZoneMeasurement = coroutineScope {
        val startedAt = Instant.now()
        val from = SystemClock.elapsedRealtime()
        val aimed = target.band
        val heard = mutableListOf<BoardSighting>()
        var broken = false
        val listening = listOf(
            // 옮겨 오는 동안 들은 것은 이 지점의 값이 아니다.
            launch(start = CoroutineStart.UNDISPATCHED) { board.sightings.collect { all -> heard += all.filter { it.band == aimed && it.atMs >= from } } },
            launch(start = CoroutineStart.UNDISPATCHED) { board.state.collect { if (it.problem() != null) broken = true } },
        )
        delay(SurveyState.SECONDS * 1000L)
        listening.forEach { it.cancel() }
        // 한 대역만 듣는다. 다른 대역은 없는 것이 아니라 재지 않은 것이다.
        ZoneMeasurement(
            zoneId, startedAt, SurveyState.SECONDS * 1000L, 0,
            if (broken) SignalKind.entries.toSet() else SignalKind.entries.toSet() - aimed.kind,
            if (broken) emptyList() else readings(heard, board.names::get) { keys.keyOf(it.band.kind, it.id) },
        )
    }

    override fun aim(target: BoardTarget) {
        this.target = target
        board.target = target
        strengths = store.load(target.place)
        val ble = target.band == BoardBand.BLE
        _band.value = target.band.kind
        saved.edit().putBoolean("ble", ble).putInt(if (ble) "alertBle" else "alert", target.alertDbm).apply()
    }

    override fun listenTo(band: BoardBand) {
        if (measuring == null) aim(aimAt(band))
    }

    override fun skipNearby(skip: Boolean) = board.skipNearby(skip)

    /** 대역마다 세기가 달라 경보 기준을 따로 기억한다. */
    private fun aimAt(band: BoardBand) = BoardTarget(if (band == BoardBand.BLE) saved.getInt("alertBle", BLE_ALERT_DBM) else saved.getInt("alert", -35), band)

    override fun measure(meters: Int) {
        if (measuring == null) requests.tryEmit(meters)
    }

    override fun askPermission() = board.askPermission()
}

/** 거리별로 잰 값을 묶는 이름. 예전에 핫스팟 이름으로 묶은 것과 겹치지 않게 32바이트보다 길게 둔다. */
private val BoardTarget.place get() = if (band == BoardBand.BLE) "Bluetooth Low Energy, strongest device" else "2.4 GHz hotspots and routers, strongest device"

/** 한 곳에서 들은 것을 기기마다 하나로 묶는다. 5초에 한 번만 들린 기기도 넣는다. 세기는 그때도 거의 같다. */
internal fun readings(heard: List<BoardSighting>, nameOf: (String) -> String?, keyOf: (BoardSighting) -> String): List<DeviceReading> =
    heard.groupBy { it.id }.values.map { same ->
        val levels = same.map { it.rssiDbm }.sorted()
        val middle = (levels[(levels.size - 1) / 2] + levels[levels.size / 2]) / 2.0
        DeviceReading(keyOf(same[0]), same[0].band.kind, nameOf(same[0].id), middle, levels.last(), levels.size, emptyList())
    }

internal fun BoardState.problem() = when (this) {
    BoardState.Unplugged -> MeterProblem.UNPLUGGED
    BoardState.WrongPort -> MeterProblem.WRONG_PORT
    BoardState.NeedsPermission -> MeterProblem.PERMISSION
    BoardState.Silent, is BoardState.Failed -> MeterProblem.SILENT
    // 지금 들리는 것이 없어도 재는 일은 할 수 있다.
    is BoardState.Searching, is BoardState.Hearing -> null
}

/** 절반도 못 들었으면 그 거리의 세기라고 할 수 없어 null */
internal fun strengthOf(heard: List<Int?>): Strength? {
    val sorted = heard.filterNotNull().sorted()
    if (sorted.isEmpty() || sorted.size * 2 < heard.size) return null
    fun at(share: Double) = sorted[(share * (sorted.size - 1)).toInt()]
    return Strength(at(.5), at(.1), at(.9))
}

/** 잴 때마다 바로 남긴다. 대역마다 따로 둔다. */
internal class DistanceStore(private val saved: SharedPreferences) {
    fun save(ssid: String, meters: Int, found: Strength) =
        saved.edit().putString("$meters m $ssid", "${found.median} ${found.low} ${found.high}").apply()

    fun load(ssid: String): Map<Int, Strength> = saved.all.mapNotNull { (key, value) ->
        val meters = key.takeIf { it.endsWith(" m $ssid") }?.removeSuffix(" m $ssid")?.toIntOrNull() ?: return@mapNotNull null
        val (median, low, high) = (value as? String)?.split(" ")?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 3 } ?: return@mapNotNull null
        meters to Strength(median, low, high)
    }.toMap()
}
