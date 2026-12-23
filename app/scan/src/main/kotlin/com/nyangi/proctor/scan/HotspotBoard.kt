package com.nyangi.proctor.scan

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** 보드가 이만큼 아무 말이 없으면 옛 값을 지운다. 보드가 핫스팟을 한 번 찾는 데 2초쯤 걸리므로 그보다 길게 둔다. */
private const val SILENT_MS = 5_000L

/** 보드가 바뀐 설정을 돌려줄 때까지 기다렸다가 다시 보낸다. */
private const val RESEND_MS = 3_000L
private const val LOOK_AGAIN_MS = 500L
private const val LONGEST_LINE = 4096

/** 기기 하나만 들을 때 보드가 보내는 값은 이 시간의 중앙값이다. */
private const val MEDIAN_MS = 250L

/** 들리는 기기를 모두 알려 주기 시작한 펌웨어. */
private const val LISTS_ALL = 4

/** 보드가 듣는 대역. 무선 회로가 하나라 한 번에 하나만 듣는다. */
enum class BoardBand(internal val word: String, internal val command: String, val kind: SignalKind) {
    /** 2.4GHz 핫스팟과 공유기. */
    HOTSPOT("wifi", "B0", SignalKind.WIFI_AP),

    /** 저전력 블루투스 기기. 이어폰이 소리를 보내는 클래식 블루투스는 들리지 않는다. */
    BLE("ble", "B1", SignalKind.BLE),
}

/** USB로 꽂은 ESP32 보드(`firmware/hotspot_alarm`)의 지금 상태. */
sealed interface BoardState {
    data object Unplugged : BoardState

    /** 보드의 다른 단자에 꽂혔다. "USB"라고 적힌 단자를 써야 한다. */
    data object WrongPort : BoardState

    /** 꽂혀 있지만 감독관이 USB 사용을 허용하지 않았다. */
    data object NeedsPermission : BoardState

    /** 연결됐지만 보드가 아무것도 보내지 않는다. 막 켜졌거나 다른 펌웨어가 들어 있다. */
    data object Silent : BoardState

    data class Failed(val reason: String) : BoardState

    /** 기기 하나만 듣던 예전 펌웨어다. 그 값을 모두 들은 것처럼 보여 주지 않는다. */
    data object Outdated : BoardState

    /** 들리는 기기가 없다. 기기가 없다는 뜻은 아니다. */
    data class Searching(val band: BoardBand = BoardBand.HOTSPOT, /** 등록해서 뺀 기기의 수. 이름이 아직 오지 않은 것도 센다. */ val leftOut: Int = 0) : BoardState

    /** 지금 가장 세게 들리는 기기. [BoardTarget.focus]를 정했으면 그 기기다. 폰이 잰 세기와 기준이 달라 위치 계산에 섞지 않는다. */
    data class Hearing(
        val rssiDbm: Int, val heardMsAgo: Long, val channel: Int, val alertDbm: Int, val alarm: Boolean,
        /** 보드가 보낸 뒤 폰이 읽을 때까지 밀린 시간. 가장 빨랐던 줄을 0으로 본다. */
        val lateMs: Long = 0,
        val band: BoardBand = BoardBand.HOTSPOT,
        /** 주소를 해시한 값. 모두 들을 때는 잴 때마다 다른 기기일 수 있다. */
        val id: String? = null,
        val name: String? = null,
        /** 지금 들리는 기기의 수. 하나만 들을 때는 null. */
        val devices: Int? = null,
    ) : BoardState
}

private val boardId = Regex("[0-9a-f]{12}")

/**
 * 이 세기 이상이면 경보를 내는 기준(dBm)과 들을 대역. [focus]가 있으면 그 기기만 훨씬 자주 듣는다.
 * [cueChannel]은 HackRF가 지목한 Wi-Fi 채널이다. 0이면 1~13번을 모두 돌고, 아니면 그 채널만 듣는다.
 */
data class BoardTarget(val alertDbm: Int, val band: BoardBand = BoardBand.HOTSPOT, val focus: String? = null, val cueChannel: Int = 0) {
    init {
        require(alertDbm in -100..-1) { "경보 기준은 -100~-1dBm" }
        require(cueChannel in 0..13) { "추천 채널은 0~13" }
        require(focus == null || boardId.matches(focus)) { "보드가 알려 준 기기가 아님" }
    }
}

/** 기기 하나를 한 번 들은 것. 원래 주소는 보드 밖으로 나오지 않는다. */
data class BoardSighting(
    /** 보드에만 있는 값과 섞어 해시한 주소. 같은 보드면 다시 켜도 같다. */
    val id: String,
    val band: BoardBand,
    val rssiDbm: Int,
    /** 블루투스는 채널을 옮겨 다녀 null. */
    val channel: Int?,
    /** 들은 때. 폰이 켜진 뒤 지난 시간(ms)이다. */
    val atMs: Long,
)

/** 보드와 주고받는 선. 시험에서는 가짜로 바꾼다. */
internal interface BoardPort : Closeable {
    /** 잠깐 기다려도 온 것이 없으면 0. 선이 빠졌으면 [IOException] */
    fun read(into: ByteArray): Int
    fun write(bytes: ByteArray)
}

internal interface BoardUsb {
    /** 열 수 있으면 null, 아니면 이유. 허용이 필요하면 꽂을 때마다 한 번 묻는다. */
    fun obstacle(): BoardState?
    fun askPermission()
    fun open(): BoardPort
}

/**
 * USB로 꽂은 ESP32 보드가 고른 대역에서 듣는 기기들의 세기를 받는다. 폰의 Wi-Fi 검색(약 6초)보다 훨씬 자주 온다.
 *
 * [run]을 화면이 켜져 있는 동안 돌리고 [state]를 본다. 뽑았다 꽂으면 저절로 다시 잇는다.
 */
class HotspotBoard internal constructor(
    private val usb: BoardUsb,
    target: BoardTarget,
    private val now: () -> Long,
    private val io: CoroutineDispatcher,
    /** 핫스팟을 모두 들을 때 가장 센 기기와 경보에서 뺄 이름. null이면 보드가 정한 대로 쓴다. [seen]에서는 빼지 않는다. */
    private val ignored: ((name: String) -> Boolean)? = null,
    private val onAlarm: (on: Boolean, lateMs: Long) -> Unit = { _, _ -> },
) {
    constructor(context: Context, target: BoardTarget, ignored: ((name: String) -> Boolean)? = null) :
        this(AndroidBoardUsb(context.applicationContext), target, SystemClock::elapsedRealtime, Dispatchers.IO, ignored, { on, late -> Log.i("HotspotBoard", "alarm=$on late=${late}ms") })

    private val running = AtomicBoolean()
    private val _state = MutableStateFlow<BoardState>(BoardState.Unplugged)
    val state: StateFlow<BoardState> = _state.asStateFlow()

    private val _seen = MutableSharedFlow<List<BoardSighting>>(extraBufferCapacity = 256)

    /** 들은 것이 올 때마다 하나씩. 못 들은 기기는 들어 있지 않다. */
    val seen: SharedFlow<List<BoardSighting>> = _seen.asSharedFlow()
    private val _names = MutableStateFlow<Map<String, String>>(emptyMap())

    /** 기기가 알린 이름. 약 8초마다 오고, 이름을 숨긴 기기는 없다. */
    val names: StateFlow<Map<String, String>> = _names.asStateFlow()

    private val _registered = MutableStateFlow(0)

    /** 보드에 등록해 빼고 있는 기기의 수. 펌웨어 5부터는 대역마다 꺼져도 남는다. */
    val registered: StateFlow<Int> = _registered.asStateFlow()

    /** 언제든 바꿀 수 있다. 보드가 다시 켜져도 이 값을 다시 보낸다. */
    @Volatile
    var target: BoardTarget = target

    @Volatile
    private var skipping: String? = null

    /** 10초 안에 들린 기기를 등록해 뺀다. 여러 번 부르면 더해진다. false면 등록한 것을 모두 지운다. 주소를 바꾸는 기기는 15분쯤 뒤 다시 들린다. */
    fun skipNearby(skip: Boolean = true) {
        skipping = if (skip) "X\n" else "Y\n"
    }

    /** 거절한 뒤 다시 물을 때 쓴다. */
    fun askPermission() = usb.askPermission()

    /** 취소할 때까지 보드를 기다리고, 꽂히면 읽는다. */
    suspend fun run() {
        check(running.compareAndSet(false, true)) { "이미 읽는 중" }
        try {
            withContext(io) {
                while (true) {
                    val obstacle = usb.obstacle()
                    if (obstacle != null) {
                        _state.value = obstacle
                    } else {
                        try {
                            usb.open().use { talk(it) }
                        } catch (e: IOException) {
                            _state.value = usb.obstacle() ?: BoardState.Failed(e.message ?: "보드와 연결이 끊김")
                        }
                    }
                    delay(LOOK_AGAIN_MS)
                }
            }
        } finally {
            _state.value = BoardState.Unplugged
            running.set(false)
        }
    }

    private suspend fun talk(port: BoardPort) {
        _state.value = BoardState.Silent
        _registered.value = 0
        val buffer = ByteArray(4096)
        val lines = LineReader()
        var heardAt = now()
        var sentAt = 0L
        var sent: BoardTarget? = null
        val clock = BoardClock()
        var counted: Long? = null
        val loudest = ignored?.let(::LoudestDevice)
        while (true) {
            yield()
            val said = lines.add(buffer, port.read(buffer)).mapNotNull(::boardMessage)
            if (said.isEmpty()) {
                if (now() - heardAt > SILENT_MS) _state.value = BoardState.Silent
                continue
            }
            heardAt = now()
            val want = target
            for (one in said) {
                val late = one.sentAt?.let { clock.late(it, heardAt) } ?: 0
                // 대역을 바꾸면 보드가 다시 켜진다. 그동안 온 옛 대역의 값은 버린다.
                if (one.isOutdated) _state.value = BoardState.Outdated
                else if (one.band() != want.band) _state.value = BoardState.Silent
                else {
                    val named = one.names + listOfNotNull(one.id?.let { id -> one.name?.ifBlank { null }?.let { id to it } })
                    if (named.any { (id, name) -> _names.value[id] != name }) _names.update { it + named }
                    // 하나만 들을 때는 목록 대신 상태가 자주 온다. 새로 들은 것이 없어도 같은 값을 되풀이하므로 센 수로 가린다.
                    val fresh = one.count == null || one.count != counted
                    counted = one.count
                    if (fresh) one.sightings(want, heardAt - late).let {
                        loudest?.add(it)
                        if (it.isNotEmpty()) _seen.emit(it)
                    }
                    one.skipped?.let { _registered.value = it }
                    val state = one.state()?.let { if (loudest != null && want.band == BoardBand.HOTSPOT && want.focus == null) loudest.state(heardAt - late, want.alertDbm, _names.value) else it }
                        ?.let { if (it is BoardState.Searching) it.copy(leftOut = it.leftOut + _registered.value) else it }
                    state?.let {
                        if (it is BoardState.Hearing && it.alarm != (_state.value as? BoardState.Hearing)?.alarm) onAlarm(it.alarm, late)
                        _state.value = if (it is BoardState.Hearing) it.copy(lateMs = late) else it
                    }
                }
            }
            // 보드가 켜지는 중에 보낸 설정은 사라진다. 그래서 말을 시작한 뒤에 보내고, 돌려준 값이 다르면 다시 보낸다.
            val agrees = said.lastOrNull { it.limit != null }?.agreesWith(want) ?: true
            if (want != sent || (!agrees && now() - sentAt > RESEND_MS)) {
                // 빈 S는 예전 앱이 남긴 이름을 지운다. 이름이 있으면 보드가 목록을 보내지 않는다.
                port.write("T${want.alertDbm}\nS\nF${want.focus.orEmpty()}\nC${want.cueChannel}\n${want.band.command}\n".toByteArray())
                sent = want
                sentAt = now()
            }
            skipping?.let {
                skipping = null
                port.write(it.toByteArray())
            }
        }
    }
}

/** 보드의 시계로 온 시각을 폰의 시계에 맞춘다. 가장 빨리 온 줄이 밀리지 않은 것이라고 본다. */
private class BoardClock {
    private var fastest: Long? = null
    private var last = 0L

    /** [at]에 보낸 줄이 얼마나 밀려서 [heardAt]에 왔는지. */
    fun late(at: Long, heardAt: Long): Long {
        // 보드가 다시 켜지면 시각이 0부터라 새로 견준다.
        if (at < last) fastest = null
        last = at
        val gap = heardAt - at
        return gap - minOf(fastest ?: gap, gap).also { fastest = it }
    }
}

/** 조각으로 온 글자를 줄로 묶는다. 한글이 조각 사이에서 잘려도 깨지지 않게 바이트로 모은다. */
internal class LineReader {
    private var rest = ByteArray(0)

    fun add(bytes: ByteArray, count: Int): List<String> {
        val all = rest + bytes.copyOf(count)
        val end = all.lastIndexOf('\n'.code.toByte())
        rest = all.copyOfRange(end + 1, all.size).let { if (it.size > LONGEST_LINE) ByteArray(0) else it }
        return if (end < 0) emptyList() else all.decodeToString(0, end).lines()
    }
}

@Serializable
internal data class BoardMessage(
    val state: String,
    val rssi: Int? = null,
    @SerialName("ago") val heardMsAgo: Long? = null,
    @SerialName("ch") val channel: Int? = null,
    val limit: Int? = null,
    /** 보드가 켜진 뒤 흐른 시간(ms) */
    @SerialName("t") val sentAt: Long? = null,
    val alarm: Boolean = false,
    val band: String? = null,
    val name: String? = null,
    val devices: Int? = null,
    val id: String? = null,
    val focus: String? = null,
    /** 예전 앱이 남긴 핫스팟 이름. 있으면 보드가 목록을 보내지 않는다. */
    val ssid: String? = null,
    /** 하나만 들을 때 지금까지 들은 수. */
    val count: Long? = null,
    /** 기기마다 [해시한 주소, 세기, 채널, 몇 ms 전에 들었는지]. */
    val seen: List<JsonArray> = emptyList(),
    val names: Map<String, String> = emptyMap(),
    val fw: Int? = null,
    /** 등록해서 빼고 있는 기기의 수. */
    val skipped: Int? = null,
    /** HackRF가 지목해 머무는 채널. 펌웨어 4의 예전 것은 알리지 않고, 받아도 따르지 않는다. */
    val cue: Int? = null,
) {
    /** 목록과 이름에는 버전이 없다. 상태는 늘 버전을 함께 보낸다. */
    val isOutdated get() = (state == "ok" || state == "searching") && (fw ?: 0) < LISTS_ALL

    /** 대역을 알리지 않는 예전 펌웨어는 핫스팟만 듣는다. */
    fun band() = BoardBand.entries.firstOrNull { it.word == band } ?: BoardBand.HOTSPOT

    fun state(): BoardState? = when {
        state == "searching" -> BoardState.Searching(band())
        state == "ok" && rssi != null && heardMsAgo != null && channel != null && limit != null ->
            BoardState.Hearing(rssi, heardMsAgo, channel, limit, alarm, band = band(), id = id?.ifBlank { null }, name = name?.ifBlank { null }, devices = devices)
        else -> null
    }

    /** [now]는 보드가 이 줄을 보낸 때다. 모양이 다른 항목은 0으로 채우지 않고 버린다. */
    fun sightings(target: BoardTarget, now: Long): List<BoardSighting> = when {
        state == "seen" -> seen.mapNotNull { one ->
            runCatching {
                val (id, rssi, channel, ago) = one.map { it.jsonPrimitive }
                BoardSighting(id.content, band(), rssi.int, channel.int.takeIf { it > 0 }, now - ago.long)
            }.getOrNull()?.takeIf { boardId.matches(it.id) }
        }
        state == "ok" && count != null && id != null && id == target.focus && rssi != null && heardMsAgo != null && heardMsAgo < 1000 ->
            listOf(BoardSighting(id, band(), rssi, channel?.takeIf { it > 0 }, now - heardMsAgo - MEDIAN_MS / 2))
        else -> emptyList()
    }

    fun agreesWith(target: BoardTarget) =
        band() == target.band && limit == target.alertDbm && focus.orEmpty() == target.focus.orEmpty() && (cue == null || cue == target.cueChannel) && ssid.isNullOrEmpty()
}

private val boardJson = Json { ignoreUnknownKeys = true }

/** 부팅 기록이나 잘린 줄은 null */
internal fun boardMessage(line: String): BoardMessage? = runCatching { boardJson.decodeFromString<BoardMessage>(line) }.getOrNull()
