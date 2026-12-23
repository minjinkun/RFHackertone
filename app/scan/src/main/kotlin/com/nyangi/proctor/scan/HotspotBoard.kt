package com.nyangi.proctor.scan

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long

/** 보드가 이만큼 아무 말이 없으면 옛 값을 지운다. 대역을 바꿔 다시 켜지는 데 몇 초 걸린다. */
private const val SILENT_MS = 5_000L

/** 보드가 바뀐 설정을 돌려줄 때까지 기다렸다가 다시 보낸다. */
private const val RESEND_MS = 3_000L
private const val LOOK_AGAIN_MS = 500L
private const val LONGEST_LINE = 2048

/** 이 번호부터 들리는 기기를 모두 보낸다. */
private const val LISTS_ALL = 4

/** 보드가 듣는 대역. 무선 회로가 하나라 한 번에 하나만 듣고, 그 대역에서 들리는 기기를 모두 잰다. */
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

    /** 연결됐지만 쓸 값이 오지 않는다. 막 켜졌거나 예전 펌웨어가 들어 있다. */
    data object Silent : BoardState

    data class Failed(val reason: String) : BoardState

    /** 듣고 있지만 지금 들리는 기기가 없다. */
    data class Searching(val band: BoardBand = BoardBand.HOTSPOT) : BoardState

    /** 지금 가장 세게 들리는 기기. 잴 때마다 다른 기기일 수 있다. [rssiDbm]은 최근 2초의 중앙값. 폰이 잰 세기와 기준이 달라 위치 계산에 섞지 않는다. */
    data class Hearing(
        val rssiDbm: Int, val heardMsAgo: Long, val channel: Int, val alertDbm: Int, val alarm: Boolean,
        /** 보드가 보낸 뒤 폰이 읽을 때까지 밀린 시간. 가장 빨랐던 줄을 0으로 본다. */
        val lateMs: Long = 0,
        val band: BoardBand = BoardBand.HOTSPOT,
        /** 그 기기가 알린 이름. 없을 때가 많다. */
        val name: String? = null,
        /** 지금 들리는 기기의 수. */
        val devices: Int? = null,
    ) : BoardState
}

/** 기기 하나를 한 번 들은 것. */
data class BoardSighting(
    /** 보드가 해시한 기기 주소. 같은 보드에서는 다시 켜도 같다. */
    val id: String,
    val band: BoardBand,
    val rssiDbm: Int,
    /** 들은 때(밀리초). [SystemClock.elapsedRealtime]과 같은 시계다. */
    val atMs: Long,
    /** BLE는 0 */
    val channel: Int = 0,
)

/** 들을 대역과, 가장 센 기기가 이 세기 이상이면 경보를 내는 기준(dBm). */
data class BoardTarget(val alertDbm: Int, val band: BoardBand = BoardBand.HOTSPOT) {
    init {
        require(alertDbm in -100..-1) { "경보 기준은 -100~-1dBm" }
    }
}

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
 * USB로 꽂은 ESP32 보드가 한 대역에서 듣는 모든 기기의 세기를 받는다. 이름을 미리 알 필요가 없다.
 *
 * [run]을 화면이 켜져 있는 동안 돌리고, 가장 센 기기는 [state]로, 모든 기기는 [sightings]로 본다. 뽑았다 꽂으면 저절로 다시 잇는다.
 */
class HotspotBoard internal constructor(
    private val usb: BoardUsb,
    target: BoardTarget,
    private val now: () -> Long,
    private val io: CoroutineDispatcher,
    /** 핫스팟 대역에서 가장 센 기기와 경보를 정할 때 뺄 이름. null이면 보드가 정한 대로 쓴다. [sightings]에서는 빼지 않는다. */
    private val ignored: ((name: String) -> Boolean)? = null,
    private val onAlarm: (on: Boolean, lateMs: Long) -> Unit = { _, _ -> },
) {
    constructor(context: Context, target: BoardTarget, ignored: ((name: String) -> Boolean)? = null) :
        this(AndroidBoardUsb(context.applicationContext), target, SystemClock::elapsedRealtime, Dispatchers.IO, ignored, { on, late -> Log.i("HotspotBoard", "alarm=$on late=${late}ms") })

    private val running = AtomicBoolean()
    private val _state = MutableStateFlow<BoardState>(BoardState.Unplugged)
    val state: StateFlow<BoardState> = _state.asStateFlow()

    private val _sightings = MutableSharedFlow<List<BoardSighting>>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 들리는 기기마다 1초에 많으면 두 번쯤 온다. */
    val sightings: SharedFlow<List<BoardSighting>> = _sightings.asSharedFlow()

    /** [BoardSighting.id]마다 기기가 알린 이름. 숨긴 핫스팟이나 이름 없는 기기는 없다. */
    @Volatile
    var names: Map<String, String> = emptyMap()
        private set

    /** 언제든 바꿀 수 있다. 보드가 다시 켜져도 이 값을 다시 보낸다. */
    @Volatile
    var target: BoardTarget = target

    @Volatile
    private var skipping: String? = null

    /** 지금 들리는 기기를 뺀다. false면 뺀 것을 모두 되돌린다. 대역을 바꾸면 되돌아간다. 주소를 바꾸는 기기는 15분쯤 뒤 다시 들린다. */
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
        val buffer = ByteArray(4096)
        val lines = LineReader()
        var heardAt = now()
        var sentAt = 0L
        var sent: BoardTarget? = null
        var fastest: Long? = null
        var boardAt = 0L
        val loudest = ignored?.let(::LoudestDevice)
        while (true) {
            yield()
            val said = lines.add(buffer, port.read(buffer)).mapNotNull(::boardMessage)
            if (said.isEmpty()) {
                if (now() - heardAt > SILENT_MS) _state.value = BoardState.Silent
                continue
            }
            heardAt = now()
            for (message in said) {
                val late = message.sentAt?.let { at ->
                    // 보드가 다시 켜지면 시각이 0부터라 새로 견준다.
                    if (at < boardAt) fastest = null
                    boardAt = at
                    val gap = heardAt - at
                    fastest = minOf(fastest ?: gap, gap)
                    gap - fastest!!
                } ?: 0
                // 대역을 바꾸면 보드가 다시 켜진다. 그동안 온 옛 대역의 값은 버린다.
                if (message.band() != target.band) {
                    _state.value = BoardState.Silent
                } else if (message.names != null) {
                    names = names + message.names
                } else if (message.seen != null) {
                    val heard = message.sightings(heardAt - late)
                    if (target.band == BoardBand.HOTSPOT) loudest?.add(heard)
                    _sightings.tryEmit(heard)
                } else if (message.firmware == null || message.firmware < LISTS_ALL) {
                    if (message.state() != null) _state.value = BoardState.Silent
                } else message.state()?.let { if (loudest != null && target.band == BoardBand.HOTSPOT) loudest.state(heardAt - late, target.alertDbm, names) else it }?.let {
                    if (it is BoardState.Hearing && it.alarm != (_state.value as? BoardState.Hearing)?.alarm) onAlarm(it.alarm, late)
                    _state.value = if (it is BoardState.Hearing) it.copy(lateMs = late) else it
                }
            }
            // 보드가 켜지는 중에 보낸 설정은 사라진다. 그래서 말을 시작한 뒤에 보내고, 돌려준 값이 다르면 다시 보낸다.
            val want = target
            val agrees = said.lastOrNull { it.limit != null }?.agreesWith(want) ?: true
            if (want != sent || (!agrees && now() - sentAt > RESEND_MS)) {
                // 빈 S와 F는 이름이나 기기 하나로 좁혀 둔 것을 푼다.
                port.write("T${want.alertDbm}\nS\nF\n${want.band.command}\n".toByteArray())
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
    val ssid: String? = null,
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
    /** 하나만 듣게 좁혀 둔 기기. 비어 있으면 모두 듣는다. */
    val focus: String? = null,
    @SerialName("fw") val firmware: Int? = null,
    /** 기기마다 [해시한 주소, 세기, 채널, 몇 ms 전에 들었는지] */
    val seen: List<List<JsonPrimitive>>? = null,
    val names: Map<String, String>? = null,
) {
    /** 대역을 알리지 않는 예전 펌웨어는 핫스팟만 듣는다. */
    fun band() = BoardBand.entries.firstOrNull { it.word == band } ?: BoardBand.HOTSPOT

    fun state(): BoardState? = when {
        state == "searching" -> BoardState.Searching(band())
        state == "ok" && rssi != null && heardMsAgo != null && channel != null && limit != null ->
            BoardState.Hearing(rssi, heardMsAgo, channel, limit, alarm, band = band(), name = name?.ifBlank { null }, devices = devices)
        else -> null
    }

    /** 값이 빠진 기기는 0으로 채우지 않고 뺀다. */
    fun sightings(sentAtMs: Long) = seen.orEmpty().mapNotNull { runCatching { BoardSighting(it[0].content, band(), it[1].int, sentAtMs - it[3].long, it[2].int) }.getOrNull() }

    /** 보드가 알려주지 않은 값은 맞는 것으로 본다. */
    fun agreesWith(target: BoardTarget) = band() == target.band && ssid.isNullOrEmpty() && focus.isNullOrEmpty() && (limit == null || limit == target.alertDbm)
}

private val boardJson = Json { ignoreUnknownKeys = true }

/** 부팅 기록이나 잘린 줄은 null */
internal fun boardMessage(line: String): BoardMessage? = runCatching { boardJson.decodeFromString<BoardMessage>(line) }.getOrNull()
