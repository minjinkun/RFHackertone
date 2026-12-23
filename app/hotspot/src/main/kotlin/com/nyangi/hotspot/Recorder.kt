package com.nyangi.hotspot

import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.WifiEvent
import com.nyangi.proctor.scan.ZoneMeasurement
import java.time.Instant

const val WINDOW_MS = 10_000L
const val MIN_NORMAL_WINDOWS = 18

/** 검색 하나가 결과를 내기까지 최대 10초가 걸린다. 그보다 조금 더 기다린 뒤 윈도우를 마감한다. */
private const val LATE_MS = 12_000L
private val VALID_RSSI = -126..0

/** 기기 하나를 지금까지 들은 기록. [name]은 화면에만 쓰고 파일에 쓰지 않는다. */
class Heard(val key: String) {
    var name: String? = null
    var frequencyMhz = 0
    var normalSamples = 0
    var hotspotSamples = 0
    /** 그래프에 그릴 (들은 시각, 세기). 전환 대기 중에 들은 것도 들어간다. */
    val recent = ArrayDeque<Pair<Long, Int>>()
    var lastRow: FeatureRow? = null
    val inNormal get() = normalSamples > 0
}

class PhaseCount {
    val segments = ArrayList<Pair<Long, Long>>()
    var valid = 0
    var partial = 0
    var failed = 0
    var samples = 0
    var scans = 0
    var failedScans = 0
}

/**
 * 검색 결과를 10초 윈도우로 나눠 기기별 특징과 라벨을 만든다. 시각은 모두 부팅 후 흐른 시간(ms)이다.
 *
 * 단계가 돌고 있을 때([start]부터 끝날 때까지) 실제로 들은 표본만 쓴다. 그 밖의 표본은 버린다.
 */
class Recorder(
    private val sessionId: String,
    private val zoneId: String,
    private val wall: (Long) -> Instant,
    private val onRaw: (RawRow) -> Unit = {},
    private val onWindow: (ZoneMeasurement, List<FeatureRow>) -> Unit = { _, _ -> },
    /** 이미 내보낸 줄의 라벨이 바뀌었다. */
    private val onRelabel: () -> Unit = {},
) {
    private class Segment(val phase: Phase, val start: Long, var end: Long, val firstId: Int) {
        var closed = 0
        val nextStart get() = start + closed * WINDOW_MS
    }

    private class Sample(val key: String, val rssi: Int, val at: Long)

    private var segment: Segment? = null
    private var usedIds = 0
    private val pending = ArrayList<Sample>()
    private val seen = HashSet<Pair<String, Long>>()
    private val sweeps = ArrayList<WifiEvent.Swept>()
    /** 이 구간의 마지막 유효 윈도우에서 들린 기기별 평균 */
    private var previous: Map<String, Double> = emptyMap()

    val rows = ArrayList<FeatureRow>()
    val devices = LinkedHashMap<String, Heard>()
    val counts = Phase.entries.associateWith { PhaseCount() }
    val targets = LinkedHashSet<String>()
    var rawCount = 0
        private set
    var discarded = 0
        private set

    val running: Phase? get() = segment?.phase
    val startedAt: Long? get() = segment?.start
    val endsAt: Long? get() = segment?.end

    fun start(phase: Phase, at: Long, lengthMs: Long) {
        check(segment == null) { "이미 측정 중" }
        segment = Segment(phase, at, at + lengthMs, usedIds)
        previous = emptyMap()
        pending.clear()
        sweeps.clear()
    }

    fun extend(ms: Long) {
        checkNotNull(segment) { "측정 중이 아님" }.end += ms
    }

    /** 바로 멈춘다. 다 채우지 못한 마지막 윈도우는 특징을 만들지 않는다. 남은 시간을 돌려준다. */
    fun stop(now: Long): Long {
        val s = segment ?: return 0
        val planned = s.end
        val whole = ((now - s.start) / WINDOW_MS).coerceAtLeast(s.closed.toLong())
        s.end = minOf(planned, s.start + whole * WINDOW_MS)
        while (s.nextStart < s.end) close(s)
        finish(s)
        return planned - s.end
    }

    fun onEvent(event: WifiEvent, now: Long) {
        when (event) {
            is WifiEvent.Heard -> hear(event)
            is WifiEvent.Swept -> {
                val s = segment
                if (s != null && event.endedAt >= s.start && event.startedAt < s.end) {
                    counts.getValue(s.phase).let { if (event.ok) it.scans++ else it.failedScans++ }
                    if (event.ok) sweeps += event
                }
                closeReady(event.endedAt, now)
            }
        }
    }

    /** 검색이 멈춰 결과가 오지 않아도 윈도우를 마감한다. */
    fun onTick(now: Long) = closeReady(Long.MIN_VALUE, now)

    fun setTarget(key: String, on: Boolean) {
        val heard = devices[key] ?: return
        if (on && heard.inNormal) return
        if (if (on) targets.add(key) else targets.remove(key)) relabel()
    }

    fun truthOf(key: String, phase: Phase): Truth = when {
        phase == Phase.HOTSPOT_OFF -> Truth.NORMAL
        key in targets -> Truth.ANOMALY
        devices[key]?.inNormal == true -> Truth.NORMAL
        else -> Truth.UNKNOWN
    }

    private fun hear(e: WifiEvent.Heard) {
        if (e.rssiDbm !in VALID_RSSI || !seen.add(e.deviceKey to e.at)) {
            discarded++
            return
        }
        val device = devices.getOrPut(e.deviceKey) { Heard(e.deviceKey) }
        if (e.name != null) device.name = e.name
        device.frequencyMhz = e.frequencyMhz
        device.recent += e.at to e.rssiDbm
        if (device.recent.size > 120) device.recent.removeFirst()

        val s = segment
        if (s == null || e.at < s.start || e.at >= s.end) {
            discarded++
            return
        }
        when (s.phase) {
            Phase.HOTSPOT_OFF -> {
                device.normalSamples++
                // 정상 측정에서 들렸으면 시험용 핫스팟일 수 없다.
                if (targets.remove(e.deviceKey)) relabel()
            }
            Phase.HOTSPOT_ON -> device.hotspotSamples++
        }
        val window = ((e.at - s.start) / WINDOW_MS).toInt()
        val late = window < s.closed
        if (!late) {
            pending += Sample(e.deviceKey, e.rssiDbm, e.at)
            counts.getValue(s.phase).samples++
            usedIds = maxOf(usedIds, s.firstId + window + 1)
        }
        rawCount++
        onRaw(
            RawRow(
                sessionId, wall(e.at).toString(), if (late) null else s.firstId + window, zoneId,
                e.deviceKey, e.frequencyMhz, e.rssiDbm, s.phase,
            ),
        )
    }

    private fun closeReady(sweptUntil: Long, now: Long) {
        val s = segment ?: return
        // 표본은 검색이 끝나야 도착하므로, 윈도우보다 늦게 끝난 검색을 받은 뒤에 마감한다.
        while (s.nextStart < s.end) {
            val end = s.nextStart + WINDOW_MS
            if (sweptUntil < end && now < end + LATE_MS) return
            close(s)
        }
        finish(s)
    }

    private fun finish(s: Segment) {
        if (s.end > s.start) counts.getValue(s.phase).segments += s.start to s.end
        segment = null
    }

    private fun close(s: Segment) {
        val from = s.nextStart
        val until = from + WINDOW_MS
        val id = s.firstId + s.closed
        s.closed++
        usedIds = maxOf(usedIds, id + 1)
        val heard = pending.filter { it.at < until }.groupBy { it.key }
        pending.removeAll { it.at < until }

        // 검색은 채널을 차례로 훑는다. 한 번 도는 시간만큼은 훑어야 모든 채널을 본 것이다.
        val touching = sweeps.filter { it.startedAt < until && it.endedAt > from }
        val covered = touching.sumOf { minOf(it.endedAt, until) - maxOf(it.startedAt, from) }
        val scans = touching.count { it.endedAt in from + 1..until }
        val whole = scans > 0 && covered >= touching.maxOf { it.endedAt - it.startedAt }
        sweeps.removeAll { it.endedAt <= until }

        val at = wall(from).toString()
        val means = HashMap<String, Double>()
        val made = devices.values.filter { it.normalSamples + it.hotspotSamples > 0 }.mapNotNull { device ->
            val levels = heard[device.key]?.map { it.rssi }?.sorted()
            // 뒤 윈도우에서 처음 들린 기기는 아직 모르는 기기다.
            if (levels == null && device.lastRow == null) return@mapNotNull null
            val mean = levels?.average()
            if (mean != null) means[device.key] = mean
            FeatureRow(
                sessionId, id, at, zoneId, device.key, device.frequencyMhz,
                mean = mean?.rounded(),
                max = levels?.last(),
                median = levels?.median(),
                delta = if (mean != null && whole) previous[device.key]?.let { (mean - it).rounded() } else null,
                sampleCount = levels?.size ?: 0,
                scanCount = scans,
                windowSeconds = (WINDOW_MS / 1000).toInt(),
                status = when {
                    levels != null -> if (whole) Status.VALID else Status.PARTIAL
                    whole -> Status.NOT_DETECTED
                    else -> Status.FAILED
                },
                phase = s.phase,
                truth = truthOf(device.key, s.phase),
                isTarget = device.key in targets,
            ).also { device.lastRow = it }
        }
        counts.getValue(s.phase).let { if (whole) it.valid++ else if (heard.isNotEmpty()) it.partial++ else it.failed++ }
        if (whole) previous = means
        rows += made
        onWindow(zone(from, scans, whole, made), made)
    }

    /** E의 형식 그대로다. 블루투스는 재지 않았고, 이름은 저장하지 않으므로 비운다. */
    private fun zone(from: Long, scans: Int, whole: Boolean, made: List<FeatureRow>) = ZoneMeasurement(
        zoneId, wall(from), WINDOW_MS, scans,
        if (whole) setOf(SignalKind.BLE) else setOf(SignalKind.BLE, SignalKind.WIFI_AP),
        made.filter { it.sampleCount > 0 }.sortedByDescending { it.median }.map {
            DeviceReading(it.deviceKey, SignalKind.WIFI_AP, null, it.median!!, it.max!!, it.sampleCount, emptyList())
        },
    )

    private fun relabel() {
        rows.replaceAll { it.copy(truth = truthOf(it.deviceKey, it.phase), isTarget = it.deviceKey in targets) }
        onRelabel()
    }
}

private fun List<Int>.median(): Double = if (size % 2 == 1) this[size / 2].toDouble() else (this[size / 2 - 1] + this[size / 2]) / 2.0
