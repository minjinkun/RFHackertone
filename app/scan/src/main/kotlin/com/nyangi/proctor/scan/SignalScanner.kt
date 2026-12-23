package com.nyangi.proctor.scan

import android.content.Context
import android.os.SystemClock
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 안드로이드는 30초에 다섯 번 넘게 블루투스 스캔을 켜면 막는다. */
private val RETRY_AFTER = 10.seconds

/** 구역마다 끝까지 기다릴 Wi-Fi 검색 횟수. 갤럭시 S26 Ultra는 한 번에 약 6초가 걸린다. */
private const val WIFI_SWEEPS = 2

/** 검색이 거절되거나 느려도 한 구역에서 이보다 오래 붙잡지 않는다. */
private val LONGEST_MEASURE = 25.seconds

/** 이 시간 동안 안 들리면 게이지에서 뺀다. Wi-Fi는 한 번 검색에 몇 초가 걸려 더 길게 본다. */
private fun liveWindowMs(kind: SignalKind) = when (kind) {
    SignalKind.BLE -> 3_000L
    SignalKind.WIFI_AP -> 15_000L
}

sealed interface SourceState {
    data object Stopped : SourceState
    data object Running : SourceState
    data class Failed(val reason: String) : SourceState
}

/**
 * 주변 기기의 신호 세기를 잰다.
 *
 * [run]을 화면이 켜져 있는 동안 계속 돌리고, 그 사이에 [measure]와 [live]를 부른다.
 * 구역마다 스캔을 껐다 켜면 안드로이드가 스캔을 막으므로 한 번 켠 스캔을 나눠 쓴다.
 * 시작 전에 [scanProblems]로 권한과 설정을 확인한다.
 */
class SignalScanner internal constructor(
    private val sources: List<SignalSource>,
    private val keys: DeviceKeys,
    private val now: () -> Long,
    private val clock: () -> Instant,
) {
    constructor(context: Context, keys: DeviceKeys = DeviceKeys()) : this(
        listOf(BleSource(context.applicationContext), WifiSource(context.applicationContext)),
        keys,
        SystemClock::elapsedRealtime,
        Instant::now,
    )

    private val events = MutableSharedFlow<ScanEvent>(extraBufferCapacity = 4096)
    private val running = AtomicBoolean()
    private val _states = MutableStateFlow(stopped())

    /** 신호 종류별 스캔 상태 */
    val states: StateFlow<Map<SignalKind, SourceState>> = _states.asStateFlow()

    /** 취소할 때까지 스캔한다. 한쪽이 실패해도 다른 쪽은 계속하고, 실패한 쪽은 다시 시도한다. */
    suspend fun run() {
        check(running.compareAndSet(false, true)) { "이미 스캔 중" }
        try {
            coroutineScope { sources.forEach { launch { keepScanning(it) } } }
        } finally {
            _states.value = stopped()
            running.set(false)
        }
    }

    private suspend fun keepScanning(source: SignalSource) {
        while (true) {
            val reason = try {
                source.events().collect { event ->
                    if (event == ScanEvent.Started) setState(source.kind, SourceState.Running) else events.emit(event)
                }
                "스캔이 멈춤"
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                "권한이 없음"
            } catch (e: ScanException) {
                e.message.orEmpty()
            }
            setState(source.kind, SourceState.Failed(reason))
            delay(RETRY_AFTER)
        }
    }

    /**
     * 지금 자리에서 적어도 [duration] 동안 잰다. 그동안 폰을 들고 가만히 서 있어야 한다.
     * Wi-Fi 검색이 느리면 [WIFI_SWEEPS]번 끝날 때까지 더 기다린다.
     * 측정하는 동안 새로 들은 신호만 쓰며, 앞 구역에서 들은 값은 섞지 않는다.
     */
    suspend fun measure(zoneId: String, duration: Duration = 10.seconds): ZoneMeasurement = coroutineScope {
        val startedAt = clock()
        val from = now()
        val heard = ArrayList<ScanEvent>()
        val interrupted = HashSet<SignalKind>()
        val sweeps = MutableStateFlow(0)
        val listening = launch(start = CoroutineStart.UNDISPATCHED) {
            events.collect {
                heard += it
                if (it is ScanEvent.SweepDone && it.startedAt >= from) sweeps.value++
            }
        }
        val watching = launch(start = CoroutineStart.UNDISPATCHED) {
            states.collect { now -> interrupted += now.filterValues { it != SourceState.Running }.keys }
        }
        delay(duration)
        withTimeoutOrNull(LONGEST_MEASURE - duration) {
            combine(sweeps, states) { done, now -> done >= WIFI_SWEEPS || now[SignalKind.WIFI_AP] != SourceState.Running }
                .first { it }
        }
        val until = now()
        listening.cancelAndJoin()
        watching.cancelAndJoin()

        val sightings = heard.filterIsInstance<ScanEvent.Seen>().map { it.sighting }.filter { it.at in from..until }
        if (sweeps.value == 0) interrupted += SignalKind.WIFI_AP
        ZoneMeasurement(zoneId, startedAt, until - from, sweeps.value, interrupted, summarize(sightings, keys))
    }

    /** 최근 신호 세기를 계속 알려준다. 걸으면서 보는 게이지에 쓴다. */
    fun live(every: Duration = 500.milliseconds): Flow<List<LiveReading>> = channelFlow {
        val recent = ArrayDeque<Sighting>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            events.collect { if (it is ScanEvent.Seen) synchronized(recent) { recent += it.sighting } }
        }
        while (true) {
            val time = now()
            val current = synchronized(recent) {
                recent.removeAll { time - it.at > liveWindowMs(it.kind) }
                recent.toList()
            }
            send(summarizeLive(current, keys, time))
            delay(every)
        }
    }

    /** Wi-Fi 표본과 검색 결과를 묶지 않고 그대로 흘려보낸다. 학습 데이터 수집에 쓴다. [run]이 도는 동안만 나온다. */
    fun wifiEvents(): Flow<WifiEvent> = events.mapNotNull { event ->
        when (event) {
            is ScanEvent.Seen -> event.sighting.takeIf { it.kind == SignalKind.WIFI_AP }?.let {
                WifiEvent.Heard(keys.keyOf(it.kind, it.address), it.name, it.frequencyMhz ?: 0, it.rssiDbm, it.at)
            }
            is ScanEvent.SweepDone -> WifiEvent.Swept(event.startedAt, event.endedAt, ok = true)
            is ScanEvent.SweepFailed -> WifiEvent.Swept(event.startedAt, event.endedAt, ok = false)
            ScanEvent.Started -> null
        }
    }

    private fun setState(kind: SignalKind, state: SourceState) = _states.update { it + (kind to state) }

    private fun stopped(): Map<SignalKind, SourceState> = sources.associate { it.kind to SourceState.Stopped }

    companion object {
        /** 블루투스는 듣지 않고 Wi-Fi만 검색한다. */
        fun wifiOnly(context: Context, keys: DeviceKeys = DeviceKeys()) =
            SignalScanner(listOf(WifiSource(context.applicationContext)), keys, SystemClock::elapsedRealtime, Instant::now)
    }
}
