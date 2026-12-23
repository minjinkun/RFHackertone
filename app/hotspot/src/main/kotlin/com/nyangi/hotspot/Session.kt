package com.nyangi.hotspot

import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.SignalScanner
import com.nyangi.proctor.scan.SourceState
import com.nyangi.proctor.scan.WifiEvent
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class Setup(val zoneId: String = "watch", val note: String = "", val normalMinutes: Int = 10, val hotspotMinutes: Int = 1)

data class PhoneInfo(val model: String, val sdk: Int, val appVersion: String)

enum class Stage { NORMAL, WAITING, HOTSPOT, DONE }

enum class Quality { NONE, GOOD, SLOW, BAD }

data class DeviceView(
    val key: String,
    val name: String?,
    val frequencyMhz: Int,
    /** 정상 측정에서 들리지 않았다. */
    val isNew: Boolean,
    val isTarget: Boolean,
    val lastRssi: Int?,
    val row: FeatureRow?,
    val recent: List<Pair<Long, Int>>,
)

data class SessionView(
    val sessionId: String,
    val setup: Setup,
    val stage: Stage,
    /** 멈춰서 이어서 재기를 기다린다. */
    val paused: Boolean = false,
    /** 시간은 다 됐고 마지막 검색 결과를 기다린다. */
    val finishing: Boolean = false,
    val elapsedMs: Long = 0,
    val remainingMs: Long = 0,
    val scans: Int = 0,
    val failures: Int = 0,
    val normalWindows: Int = 0,
    val hotspotWindows: Int = 0,
    val rawCount: Int = 0,
    val rowCount: Int = 0,
    val quality: Quality = Quality.NONE,
    val devices: List<DeviceView> = emptyList(),
    val scanError: String? = null,
    val fileError: String? = null,
    val now: Long = 0,
) {
    val measuring get() = !paused && (stage == Stage.NORMAL || stage == Stage.HOTSPOT)
    val hasTarget get() = devices.any { it.isTarget }
    val shortOfNormal get() = stage != Stage.NORMAL && normalWindows < MIN_NORMAL_WINDOWS
}

/** Wi-Fi 검색을 켜고 끄는 것. 시험에서는 가짜로 바꾼다. */
interface WifiFeed {
    val events: Flow<WifiEvent>
    /** 검색이 멈췄으면 까닭 */
    val error: Flow<String?>
    suspend fun run()
}

class ScannerFeed(private val scanner: SignalScanner) : WifiFeed {
    override val events = scanner.wifiEvents()
    override val error: Flow<String?> = scanner.states.map { (it[SignalKind.WIFI_AP] as? SourceState.Failed)?.reason }
    override suspend fun run() = scanner.run()
}

/**
 * 정상 측정부터 핫스팟 측정까지 한 세션을 진행한다. 기기 키는 세션마다 새로 만들고 세션 안에서는 바뀌지 않는다.
 * 상태는 모두 [worker] 하나에서만 바꾼다.
 */
class Session(
    private val feed: WifiFeed,
    val setup: Setup,
    private val phone: PhoneInfo,
    root: File,
    private val now: () -> Long,
    private val throttled: () -> Boolean? = { null },
    startedAt: Instant = Instant.now(),
    val id: String = "hotspot-" + startedAt.truncatedTo(ChronoUnit.SECONDS).toString().filter { it.isDigit() || it == 'T' },
    private val worker: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val began = now()
    private val zero = startedAt.truncatedTo(ChronoUnit.MILLIS).minusMillis(began)
    private val files = SessionFiles(File(root, id))
    private val recentWindows = ArrayList<Boolean>()
    private var relabeled = false
    private val recorder: Recorder = Recorder(
        id, setup.zoneId, wall = { zero.plusMillis(it) },
        onRaw = { row -> save { files.append(row) } },
        onWindow = { zone, rows -> save { files.append(zone, rows) }; recentWindows += zone.unmeasured.none { it == SignalKind.WIFI_AP }; saveManifest() },
        onRelabel = { relabeled = true },
    )
    private var stage = Stage.NORMAL
    private var paused = false
    private var leftMs = 0L
    private var scanError: String? = null
    private var fileError: String? = null
    private var stops = 0
    private var scanning: Job? = null

    private val _view = MutableStateFlow(SessionView(id, setup, Stage.NORMAL))
    val view: StateFlow<SessionView> = _view.asStateFlow()

    init {
        // 먼저 시작해 두지 않으면 아래 반복이 정상 측정이 벌써 끝난 줄 안다.
        recorder.start(Phase.HOTSPOT_OFF, now(), setup.normalMinutes * 60_000L)
        saveManifest()
        scope.launch { feed.events.collect { recorder.onEvent(it, now()); advance() } }
        scope.launch {
            feed.error.collect {
                if (it != null && it != scanError && recorder.running != null) stops++
                scanError = it
            }
        }
        scope.launch {
            while (isActive) {
                recorder.onTick(now())
                advance()
                show()
                delay(500)
            }
        }
    }

    /** 화면이 보이는 동안만 검색한다. 켜 둔 채로 단계만 바꿔야 검색이 끊기지 않는다. */
    fun resumeScan() = act {
        val before = scanning
        if (before?.isActive != true) scanning = scope.launch {
            before?.join()
            feed.run()
        }
    }

    /** 화면에서 벗어나면 안드로이드가 결과를 주지 않으므로 멈춰 두고 그때까지의 데이터를 남긴다. */
    fun leaveScreen() = act {
        pauseNow()
        scanning?.cancel()
    }

    fun pause() = act { pauseNow() }

    fun resume() = act {
        if (!paused) return@act
        paused = false
        recorder.start(if (stage == Stage.NORMAL) Phase.HOTSPOT_OFF else Phase.HOTSPOT_ON, now(), leftMs)
    }

    /** 멈춘 단계를 여기서 끝낸다. */
    fun finishStage() = act {
        if (!paused) return@act
        paused = false
        stage = if (stage == Stage.NORMAL) Stage.WAITING else Stage.DONE
        saveManifest()
    }

    fun startHotspot() = act {
        if (stage != Stage.WAITING) return@act
        stage = Stage.HOTSPOT
        recorder.start(Phase.HOTSPOT_ON, now(), setup.hotspotMinutes * 60_000L)
    }

    /** 재는 중이면 시간을 늘리고, 끝난 뒤면 같은 단계를 더 잰다. */
    fun extend(minutes: Int = 1) = act {
        val more = minutes * 60_000L
        when {
            recorder.running != null -> recorder.extend(more)
            paused -> leftMs += more
            stage == Stage.WAITING -> { stage = Stage.NORMAL; recorder.start(Phase.HOTSPOT_OFF, now(), more) }
            stage == Stage.DONE -> { stage = Stage.HOTSPOT; recorder.start(Phase.HOTSPOT_ON, now(), more) }
        }
    }

    fun setTarget(key: String, on: Boolean) = act { recorder.setTarget(key, on); saveManifest() }

    /** 지금까지 저장한 것을 ZIP 하나로 묶는다. */
    suspend fun export(folder: File): File = withContext(worker) {
        flushLabels()
        saveManifest()
        files.zipInto(folder)
    }

    fun close() {
        act { pauseNow(); scope.cancel() }
    }

    private fun act(what: () -> Unit) {
        scope.launch { what(); advance(); show() }
    }

    private fun pauseNow() {
        if (recorder.running == null) return
        leftMs = recorder.stop(now())
        paused = leftMs > 0
        saveManifest()
    }

    private fun advance() {
        flushLabels()
        if (recorder.running != null || paused) return
        val next = when (stage) {
            Stage.NORMAL -> Stage.WAITING
            Stage.HOTSPOT -> Stage.DONE
            else -> return
        }
        stage = next
        saveManifest()
    }

    private fun flushLabels() {
        if (!relabeled) return
        relabeled = false
        save { files.rewrite(recorder.rows) }
    }

    /** 저장 공간이 없어도 측정은 계속하고 화면에 알린다. */
    private fun save(what: () -> Unit) {
        try {
            what()
        } catch (e: Exception) {
            fileError = e.message ?: "파일을 저장하지 못했습니다."
        }
    }

    private fun show() {
        val time = now()
        val end = recorder.endsAt
        val remaining = if (paused) leftMs else ((end ?: time) - time).coerceAtLeast(0)
        val phase = if (stage == Stage.HOTSPOT || stage == Stage.DONE) Phase.HOTSPOT_ON else Phase.HOTSPOT_OFF
        val count = recorder.counts.getValue(phase)
        val done = count.segments.sumOf { it.second - it.first }
        val last = recentWindows.takeLast(6)
        _view.value = SessionView(
            sessionId = id, setup = setup, stage = stage, paused = paused,
            finishing = end != null && time >= end,
            elapsedMs = done + if (end == null) 0 else (minOf(time, end) - recorder.startedAt!!).coerceAtLeast(0),
            remainingMs = remaining,
            scans = recorder.counts.values.sumOf { it.scans },
            failures = recorder.counts.values.sumOf { it.failedScans } + stops,
            normalWindows = recorder.counts.getValue(Phase.HOTSPOT_OFF).valid,
            hotspotWindows = recorder.counts.getValue(Phase.HOTSPOT_ON).valid,
            rawCount = recorder.rawCount, rowCount = recorder.rows.size,
            quality = when {
                last.isEmpty() -> Quality.NONE
                last.count { it } >= last.size * 0.8 -> Quality.GOOD
                last.any { it } -> Quality.SLOW
                else -> Quality.BAD
            },
            devices = recorder.devices.values.map {
                DeviceView(it.key, it.name, it.frequencyMhz, !it.inNormal, it.key in recorder.targets, it.recent.lastOrNull()?.second, it.lastRow, it.recent.toList())
            }.sortedWith(compareByDescending<DeviceView> { it.isTarget }.thenByDescending { it.isNew }.thenByDescending { it.lastRssi ?: -200 }),
            scanError = scanError, fileError = fileError, now = time,
        )
    }

    private fun saveManifest() = save {
        fun text(at: Long) = zero.plusMillis(at).toString()
        files.write(
            Manifest(
                sessionId = id, appVersion = phone.appVersion, completed = stage == Stage.DONE,
                environment = Manifest.Environment(setup.zoneId, setup.note, phone.model, phone.sdk, throttled()),
                settings = Manifest.Settings(
                    (WINDOW_MS / 1000).toInt(), (WINDOW_MS / 1000).toInt(), setup.normalMinutes * 60, setup.hotspotMinutes * 60, MIN_NORMAL_WINDOWS,
                ),
                startedAt = text(began), endedAt = text(now()),
                phases = recorder.counts.map { (phase, c) ->
                    val all = c.segments + if (recorder.running == phase) listOf(recorder.startedAt!! to minOf(now(), recorder.endsAt!!)) else emptyList()
                    Manifest.PhaseSummary(
                        phase, all.map { Manifest.Segment(text(it.first), text(it.second)) }, all.sumOf { (it.second - it.first) / 1000 }.toInt(),
                        c.valid, c.partial, c.failed, c.samples, c.scans, c.failedScans,
                    )
                },
                discardedSamples = recorder.discarded,
                targets = recorder.targets.toList(),
                devices = recorder.devices.values.filter { it.normalSamples + it.hotspotSamples > 0 }.map {
                    Manifest.DeviceSummary(it.key, it.frequencyMhz, it.normalSamples, it.hotspotSamples, recorder.truthOf(it.key, Phase.HOTSPOT_ON))
                },
            ),
        )
    }
}
