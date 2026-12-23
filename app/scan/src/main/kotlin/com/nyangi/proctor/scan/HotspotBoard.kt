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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 보드가 이만큼 아무 말이 없으면 옛 값을 지운다. 보드가 핫스팟을 한 번 찾는 데 2초쯤 걸리므로 그보다 길게 둔다. */
private const val SILENT_MS = 5_000L

/** 보드가 바뀐 설정을 돌려줄 때까지 기다렸다가 다시 보낸다. */
private const val RESEND_MS = 3_000L
private const val LOOK_AGAIN_MS = 500L
private const val LONGEST_LINE = 1024

/** 보드가 듣는 대역. 무선 회로가 하나라 한 번에 하나만 듣는다. */
enum class BoardBand(internal val word: String, internal val command: String) {
    /** 이름을 정한 2.4GHz 핫스팟 하나. */
    HOTSPOT("wifi", "B0"),

    /** 지금 가장 세게 들리는 저전력 블루투스 기기. 이어폰이 소리를 보내는 클래식 블루투스는 들리지 않는다. */
    BLE("ble", "B1"),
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

    /** 대상 핫스팟을 찾는 중. 꺼져 있거나 5GHz면 계속 이 상태다. */
    data class Searching(val ssid: String?, val band: BoardBand = BoardBand.HOTSPOT) : BoardState

    /** [rssiDbm]은 최근 약 0.25초의 중앙값. 폰이 잰 세기와 기준이 달라 위치 계산에 섞지 않는다. */
    data class Hearing(
        val ssid: String?, val rssiDbm: Int, val heardMsAgo: Long, val channel: Int, val alertDbm: Int, val alarm: Boolean,
        /** 보드가 보낸 뒤 폰이 읽을 때까지 밀린 시간. 가장 빨랐던 줄을 0으로 본다. */
        val lateMs: Long = 0,
        val band: BoardBand = BoardBand.HOTSPOT,
        /** 가장 세게 들린 블루투스 기기가 알린 이름. 없을 때가 많고, 잴 때마다 다른 기기일 수 있다. */
        val name: String? = null,
        /** 지금 들리는 블루투스 기기의 수. */
        val devices: Int? = null,
    ) : BoardState
}

/** 감시할 핫스팟 이름(비우면 모든 미등록 2.4GHz 신호), 경보 기준(dBm), 대역, HackRF 추천 채널(0=전체). */
data class BoardTarget(
    val ssid: String = "",
    val alertDbm: Int = -35,
    val band: BoardBand = BoardBand.HOTSPOT,
    val cueChannel: Int = 0,
) {
    init {
        require(ssid.none { it.isISOControl() } && ssid.toByteArray().size <= 32) { "핫스팟 이름은 32바이트 이하" }
        require(alertDbm in -100..-1) { "경보 기준은 -100~-1dBm" }
        require(cueChannel in 0..13) { "추천 채널은 0~13" }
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
 * USB로 꽂은 ESP32 보드가 재는 핫스팟 하나의 세기를 받는다. 폰의 Wi-Fi 검색(약 6초)보다 훨씬 자주, 초당 수십 번 온다.
 *
 * [run]을 화면이 켜져 있는 동안 돌리고 [state]를 본다. 뽑았다 꽂으면 저절로 다시 잇는다.
 */
class HotspotBoard internal constructor(
    private val usb: BoardUsb,
    target: BoardTarget,
    private val now: () -> Long,
    private val io: CoroutineDispatcher,
    private val onAlarm: (on: Boolean, lateMs: Long) -> Unit = { _, _ -> },
) {
    constructor(context: Context, target: BoardTarget) :
        this(AndroidBoardUsb(context.applicationContext), target, SystemClock::elapsedRealtime, Dispatchers.IO, { on, late -> Log.i("HotspotBoard", "alarm=$on late=${late}ms") })

    private val running = AtomicBoolean()
    private val _state = MutableStateFlow<BoardState>(BoardState.Unplugged)
    val state: StateFlow<BoardState> = _state.asStateFlow()

    /** 언제든 바꿀 수 있다. 보드가 다시 켜져도 이 값을 다시 보낸다. */
    @Volatile
    var target: BoardTarget = target

    @Volatile
    private var skipping: String? = null

    /** 블루투스에서 지금 들리는 기기를 뺀다. false면 뺀 것을 모두 되돌린다. 주소를 바꾸는 기기는 15분쯤 뒤 다시 들린다. */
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
        while (true) {
            yield()
            val said = lines.add(buffer, port.read(buffer)).mapNotNull(::boardMessage)
            if (said.isEmpty()) {
                if (now() - heardAt > SILENT_MS) _state.value = BoardState.Silent
                continue
            }
            heardAt = now()
            val last = said.last()
            val late = last.sentAt?.let { at ->
                // 보드가 다시 켜지면 시각이 0부터라 새로 견준다.
                if (at < boardAt) fastest = null
                boardAt = at
                val gap = heardAt - at
                fastest = minOf(fastest ?: gap, gap)
                gap - fastest!!
            } ?: 0
            // 대역을 바꾸면 보드가 다시 켜진다. 그동안 온 옛 대역의 값은 버린다.
            if (last.band() != target.band) _state.value = BoardState.Silent
            else last.state()?.let {
                if (it is BoardState.Hearing && it.alarm != (_state.value as? BoardState.Hearing)?.alarm) onAlarm(it.alarm, late)
                _state.value = if (it is BoardState.Hearing) it.copy(lateMs = late) else it
            }
            // 보드가 켜지는 중에 보낸 설정은 사라진다. 그래서 말을 시작한 뒤에 보내고, 돌려준 값이 다르면 다시 보낸다.
            val want = target
            if (want != sent || (!last.agreesWith(want) && now() - sentAt > RESEND_MS)) {
                val cuePart = if (want.cueChannel > 0 || (last.cue != null && last.cue != want.cueChannel) || (sent != null && sent.cueChannel != want.cueChannel)) {
                    "C${want.cueChannel}\n"
                } else {
                    ""
                }
                port.write("T${want.alertDbm}\nS${want.ssid.trim()}\n$cuePart${want.band.command}\n".toByteArray())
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
    val cue: Int? = null,
) {
    /** 대역을 알리지 않는 예전 펌웨어는 핫스팟만 듣는다. */
    fun band() = BoardBand.entries.firstOrNull { it.word == band } ?: BoardBand.HOTSPOT

    fun state(): BoardState? = when {
        state == "searching" -> BoardState.Searching(ssid?.ifBlank { null }, band())
        state == "ok" && rssi != null && heardMsAgo != null && channel != null && limit != null ->
            BoardState.Hearing(ssid?.ifBlank { null }, rssi, heardMsAgo, channel, limit, alarm, band = band(), name = name?.ifBlank { null }, devices = devices)
        else -> null
    }

    /** 보드가 알려주지 않은 값은 맞는 것으로 본다. */
    fun agreesWith(target: BoardTarget) =
        band() == target.band &&
            (ssid == null || ssid == target.ssid.trim()) &&
            (limit == null || limit == target.alertDbm) &&
            (cue == null || cue == target.cueChannel)
}

private val boardJson = Json { ignoreUnknownKeys = true }

/** 부팅 기록이나 잘린 줄은 null */
internal fun boardMessage(line: String): BoardMessage? = runCatching { boardJson.decodeFromString<BoardMessage>(line) }.getOrNull()
