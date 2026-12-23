package com.nyangi.proctor.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.nyangi.proctor.core.Listening
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.place.channel
import com.nyangi.proctor.place.isHopping
import com.nyangi.proctor.scan.BoardBand
import com.nyangi.proctor.scan.BoardState
import com.nyangi.proctor.scan.BoardTarget
import com.nyangi.proctor.scan.HotspotBoard
import com.nyangi.proctor.scan.ZoneMeasurement
import com.nyangi.proctor.scan.beepOnAlarm
import com.nyangi.proctor.scan.vibrateOnAlarm
import java.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** 0.1초마다 하나씩 20초 */
const val BOARD_HISTORY = 200

/** 이어폰은 핫스팟보다 약하게 보낸다. 재어서 정한 값은 아니므로 시연할 기기로 맞춘다. */
private const val BLE_ALERT_DBM = -45
private const val HOTSPOT_ALERT_DBM = -35
private const val TICK_MS = 100L
private const val MEASURE_TICKS = SurveyState.SECONDS * 10

/** 한 지점을 재는 동안 보드가 이 가운데 하나(10분의 1)보다 오래 끊겨 있었으면 안 들린 것을 믿을 수 없어 다시 재게 한다. */
private const val MOST_QUIET = 10

private const val NAMES = "registered_names"

/** 대역을 바꾼 보드가 이 안에 돌아오지 않으면 빠졌거나 고장 난 것으로 본다. */
private const val SWITCH_MS = 12_000L

/** 등록할 때 듣는 시간. 보드도 이만큼 거슬러 올라가 등록한다. */
private const val REGISTER_MS = 10_000L

/** 들리는 기기를 이 간격으로 다시 추린다. 더 자주 바꾸면 누르려던 줄이 옮겨 간다. */
private const val NEAR_EVERY_MS = 2_000L

/** 한 거리에서 잰 세기(dBm). [low]와 [high] 사이에 가운데 80%가 들어간다. */
data class Strength(val median: Int, val low: Int, val high: Int)

/** 서버(HackRF) 활성 이벤트에서 추출한 ESP32 추천 대역과 채널. */
data class BoardCue(
    val eventId: String,
    val band: BoardBand,
    val channel: Int? = null,
    val label: String,
) {
    /** 보드가 머물 채널. 정하지 않았거나 2.4GHz Wi-Fi가 아니면 0. */
    val wifiChannel get() = channel?.takeIf { band == BoardBand.HOTSPOT && it in 1..13 } ?: 0
}

/** 이보다 오래 못 들었으면 지금 값이 아니다. 모두 들을 때는 센 기기도 1초쯤 걸러 들린다. */
val BoardState.now get() = (this as? BoardState.Hearing)?.takeIf { it.heardMsAgo < 2000 }

/** USB로 꽂은 ESP32의 신호 감시. 화면이 보는 것이고, 시험에서는 가짜로 바꾼다. */
interface BoardPanel {
    /** 가장 세게 들리는 기기, 하나만 추적하면 그 기기. */
    val state: BoardState

    /** [state]는 초당 수십 번 바뀐다. 꽂혔는지만 볼 때는 이것을 써야 앱 전체를 매번 다시 그리지 않는다. */
    val plugged: Boolean get() = state != BoardState.Unplugged

    /** 대역을 바꿔 보드가 다시 켜지는 중. 이때 잠깐 빠진 것처럼 보인다. */
    val switching: Boolean get() = false

    /** 못 들은 순간은 0이 아니라 null이다. */
    val history: List<Int?>
    val target: BoardTarget

    /** 추적할 기기를 고를 수 있게 추린 것. 새로 나타난 것이 먼저고, 그 안에서는 센 순서다. */
    val near: List<NearDevice>

    /** 추적하는 기기가 알린 이름. */
    val focusName: String?

    /** 위치를 재는 동안에는 대역과 추적할 기기를 바꿀 수 없다. 섞이면 앞에서 잰 것을 못 쓴다. */
    val busy: Boolean

    /** 거리(m)마다 잰 세기. 하나만 추적할 때만 있다. */
    val strengths: Map<Int, Strength>
    val measuring: Int?
    val message: String?
    /** 서버(HackRF)가 현재 제안한 대역/채널. 없으면 null. */
    val cue: BoardCue? get() = null
    fun alertFrom(dbm: Int)
    fun listenTo(band: BoardBand)
    fun followCue(cue: BoardCue?) = Unit

    /** 이 기기 하나만 듣는다. null이면 모두 듣는다. */
    fun follow(id: String?)

    /** 등록해서 빼고 있는 기기의 수. */
    val registered: Int get() = 0

    /** 등록하려고 듣는 중. */
    val registering: Boolean get() = false

    /** 원래 있던 공유기와 기기를 10초 듣고 등록해 뺀다. 여러 번 하면 더해진다. false면 등록한 것을 모두 지운다. */
    fun skipNearby(skip: Boolean)
    fun measure(meters: Int)
    fun askPermission()
}

class BoardWatch(private val context: Context, /** 시험 전에 점검한 것 */ private val before: () -> Baseline? = { null }) : BoardPanel, SignalMeter {
    private val saved = context.getSharedPreferences("board", Context.MODE_PRIVATE)
    private val store = DistanceStore(saved)
    private val alone = Mutex()
    private val requests = MutableSharedFlow<Int>(extraBufferCapacity = 1)

    // 추적하던 기기는 저장하지 않는다. 앱을 다시 켰을 때는 그 기기가 없을 수 있어 모두 듣는 것부터 시작한다.
    override var target by mutableStateOf(targetOn(if (saved.getBoolean("ble", false)) BoardBand.BLE else BoardBand.HOTSPOT))
        private set
    private val targets = MutableStateFlow(target)

    /** 등록한 학교 와이파이의 이름. 무선을 읽는 스레드도 본다. */
    @Volatile
    private var names = saved.getStringSet(NAMES, null).orEmpty().toSet()
    private val registers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val board = HotspotBoard(context, target) { isSchoolWifi(it) || it in names }
    private val nearby = NearDevices()
    override var state by mutableStateOf<BoardState>(BoardState.Unplugged)
        private set
    override var switching by mutableStateOf(false)
        private set
    private val switches = MutableStateFlow(false)
    override val plugged by derivedStateOf { state != BoardState.Unplugged || switching }
    override val history = mutableStateListOf<Int?>()
    override var near by mutableStateOf(emptyList<NearDevice>())
        private set
    override var focusName by mutableStateOf<String?>(null)
        private set
    private var holding by mutableIntStateOf(0)
    override val busy get() = holding > 0 || measuring != null
    override var strengths by mutableStateOf(emptyMap<Int, Strength>())
        private set
    override var measuring by mutableStateOf<Int?>(null)
        private set
    override var message by mutableStateOf<String?>(null)
        private set

    override var cue by mutableStateOf<BoardCue?>(null)
        private set
    private var appliedCueKey: Triple<String, BoardBand, Int>? = null
    override var registered by mutableIntStateOf(0)
        private set
    override var registering by mutableStateOf(false)
        private set
    private var held = false

    /** 앱이 보이는 동안 돌린다. 어느 화면에 있어도 경보가 울린다. */
    suspend fun run() = alone.withLock { watch() }

    private suspend fun watch(): Unit = coroutineScope {
        launch {
            board.state.collect {
                // 뽑았다 꽂으면 다른 보드일 수 있다.
                if (it == BoardState.Unplugged) nearby.clear()
                state = it
            }
        }
        launch { board.seen.collect { nearby.add(it) } }
        launch { board.registered.collect { registered = it } }
        launch { registers.collectLatest { register() } }
        launch {
            switches.collectLatest { on ->
                switching = on
                if (!on) return@collectLatest
                withTimeoutOrNull(SWITCH_MS) { board.state.first { it.band == target.band } }
                switches.value = false
            }
        }
        launch {
            while (true) {
                val old = before()?.comparedBy(::hasHeard)
                near = nearby.strongest(SystemClock.elapsedRealtime(), ::nameOf, ::isRegistered) { id, dbm -> old?.arrivalOf(id, target.band.kind, dbm) }
                delay(NEAR_EVERY_MS)
            }
        }
        launch {
            combine(targets, board.names) { target, names -> target.focus?.let(names::get) }.collect { name ->
                focusName = name
                listening.update { it.copy(name = name) }
            }
        }
        launch { board.vibrateOnAlarm(context) }
        launch { board.beepOnAlarm() }
        launch {
            while (true) {
                if (board.state.value == BoardState.Unplugged) history.clear() else history += board.state.value.now?.rssiDbm
                if (history.size > BOARD_HISTORY) history.removeRange(0, history.size - BOARD_HISTORY)
                delay(TICK_MS)
            }
        }
        launch { requests.collectLatest { take(it) } }
        board.run()
    }

    private suspend fun take(meters: Int) {
        val focus = target.focus ?: return
        measuring = meters
        message = null
        try {
            val heard = List(MEASURE_TICKS) {
                delay(TICK_MS)
                board.state.value.now?.takeIf { it.id == focus && it.heardMsAgo < 1000 }?.rssiDbm
            }
            val found = strengthOf(heard)
            if (found == null) message = "신호가 자주 끊겨 재지 못했습니다. 다시 재 주세요" else store.save(focus, meters, found)
            strengths = store.load(focus)
        } finally {
            measuring = null
        }
    }

    override val problem = combine(board.state, targets, switches) { state, target, switching -> state.problem(target, switching) }.distinctUntilChanged()

    override val listening = MutableStateFlow(Listening(target.band))

    private inline fun <T> whileBusy(work: () -> T): T {
        holding++
        tune()
        return try { work() } finally {
            holding--
            followCue(cue)
        }
    }

    override suspend fun measure(zoneId: String, seconds: Int): ZoneMeasurement = whileBusy {
        val ticks = seconds * 10
        val startedAt = Instant.now()
        val from = SystemClock.elapsedRealtime()
        val got = ArrayList<Heard>()
        var quiet = 0
        coroutineScope {
            val listening = launch(start = CoroutineStart.UNDISPATCHED) { board.seen.collect { all -> got += all.filter { it.atMs >= from }.map { Heard(it.id, it.atMs, it.rssiDbm, it.channel) } } }
            repeat(ticks) {
                delay(TICK_MS)
                if (board.state.value.let { it !is BoardState.Hearing && it !is BoardState.Searching }) quiet++
            }
            listening.cancel()
        }
        zoneOf(zoneId, startedAt, ticks * TICK_MS, got.filterNot { isRegistered(it.id) }, listening.value, ::nameOf, interrupted = quiet > ticks / MOST_QUIET)
    }

    override fun nameOf(id: String) = board.names.value[id]

    private fun isRegistered(id: String) =
        target.band == BoardBand.HOTSPOT && target.focus != id && nameOf(id)?.let { isSchoolWifi(it) || it in names } == true

    override fun hasHeard(ids: Set<String>) = registered > 0 || nearby.hasHeard(ids)

    private fun aim(next: BoardTarget) {
        if (next.band != target.band || next.focus != target.focus) nearby.forget()
        if (next.band != target.band && board.state.value != BoardState.Unplugged) switches.value = true
        target = next
        targets.value = next
        board.target = next
        listening.value = Listening(next.band, next.focus, next.focus?.let(::nameOf))
        strengths = next.focus?.let(store::load).orEmpty()
        val ble = next.band == BoardBand.BLE
        saved.edit { putBoolean("ble", ble).putInt(alertKey(next.band), next.alertDbm) }
    }

    override fun alertFrom(dbm: Int) = aim(target.copy(alertDbm = dbm))

    override fun listenTo(band: BoardBand) {
        if (busy || band == target.band && target.focus == null) return
        aim(targetOn(band))
        tune()
    }

    override fun followCue(cue: BoardCue?) {
        this.cue = cue
        if (cue == null) appliedCueKey = null
        else {
            val key = Triple(cue.eventId, cue.band, cue.wifiChannel)
            if (key != appliedCueKey && !busy && !held) {
                appliedCueKey = key
                listenTo(cue.band)
            }
        }
        tune()
    }

    /** HackRF가 지목한 채널에 머문다. 위치를 재거나 등록할 때는 다른 채널의 기기도 들어야 해서 모든 채널을 돈다. */
    private fun tune() {
        val channel = cue?.takeIf { it.band == target.band && !busy && !held && target.focus == null }?.wifiChannel ?: 0
        if (channel != target.cueChannel) aim(target.copy(cueChannel = channel))
    }

    override fun hold(on: Boolean) {
        held = on
        followCue(cue)
    }

    private suspend fun register() {
        registering = true
        try {
            whileBusy {
                delay(REGISTER_MS)
                if (target.band == BoardBand.HOTSPOT) keepNames(names + sharedNames(nearby.ids(SystemClock.elapsedRealtime()), ::nameOf))
                board.skipNearby(true)
                nearby.forget()
            }
        } finally {
            registering = false
        }
    }

    private fun keepNames(all: Set<String>) {
        names = all
        saved.edit { putStringSet(NAMES, all) }
    }

    override fun follow(id: String?) {
        if (busy || id == target.focus) return
        aim(target.copy(focus = id, cueChannel = 0))
        tune()
    }

    override fun listenToAllHotspots() {
        if (busy) return
        aim(targetOn(BoardBand.HOTSPOT))
    }

    override fun skipNearby(skip: Boolean) {
        if (busy) return
        if (skip) registers.tryEmit(Unit)
        else {
            if (target.band == BoardBand.HOTSPOT) keepNames(emptySet())
            board.skipNearby(false)
        }
    }

    private fun alertKey(band: BoardBand) = if (band == BoardBand.BLE) "alertBle" else "alert"

    /** 대역마다 세기가 달라 경보 기준을 따로 기억한다. */
    private fun targetOn(band: BoardBand) =
        BoardTarget(saved.getInt(alertKey(band), if (band == BoardBand.BLE) BLE_ALERT_DBM else HOTSPOT_ALERT_DBM).coerceIn(-100, -1), band)

    override fun measure(meters: Int) {
        if (!busy) requests.tryEmit(meters)
    }

    override fun askPermission() = board.askPermission()
}

private val BoardState.band
    get() = when (this) {
        is BoardState.Hearing -> band
        is BoardState.Searching -> band
        else -> null
    }

internal fun BoardState.problem(target: BoardTarget, switching: Boolean = false) = when (this) {
    BoardState.Unplugged -> if (switching) MeterProblem.SWITCHING else MeterProblem.UNPLUGGED
    BoardState.WrongPort -> MeterProblem.WRONG_PORT
    BoardState.NeedsPermission -> MeterProblem.PERMISSION
    BoardState.Silent, is BoardState.Failed -> if (switching) MeterProblem.SWITCHING else MeterProblem.SILENT
    BoardState.Outdated -> MeterProblem.OUTDATED
    // 방금 바꿨으면 아직 옛 대역의 값이 남아 있다. 그것으로 재기 시작하지 않는다.
    is BoardState.Searching -> if (band != target.band) MeterProblem.SWITCHING else if (target.focus != null) MeterProblem.FOCUS_LOST else MeterProblem.NOTHING_HEARD.takeIf { leftOut == 0 }
    is BoardState.Hearing -> MeterProblem.SWITCHING.takeIf { band != target.band }
}

/** 절반도 못 들었으면 그 거리의 세기라고 할 수 없어 null */
internal fun strengthOf(heard: List<Int?>): Strength? {
    val sorted = heard.filterNotNull().sorted()
    if (sorted.isEmpty() || sorted.size * 2 < heard.size) return null
    fun at(share: Double) = sorted[(share * (sorted.size - 1)).toInt()]
    return Strength(at(.5), at(.1), at(.9))
}

/** 잴 때마다 바로 남긴다. 기기마다 따로 둔다. 이름 대신 보드가 해시한 주소로 가린다. */
internal class DistanceStore(private val saved: SharedPreferences) {
    fun save(id: String, meters: Int, found: Strength) =
        saved.edit { putString("$meters m $id", "${found.median} ${found.low} ${found.high}") }

    fun load(id: String): Map<Int, Strength> = saved.all.mapNotNull { (key, value) ->
        val meters = key.takeIf { it.endsWith(" m $id") }?.removeSuffix(" m $id")?.toIntOrNull() ?: return@mapNotNull null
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
