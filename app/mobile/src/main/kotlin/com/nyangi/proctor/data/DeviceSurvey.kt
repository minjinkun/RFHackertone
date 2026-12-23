package com.nyangi.proctor.data

import com.nyangi.proctor.core.ClassroomLayout
import com.nyangi.proctor.core.FoundDevice
import com.nyangi.proctor.core.GridPoint
import com.nyangi.proctor.core.MeterArea
import com.nyangi.proctor.core.MeterProblem
import com.nyangi.proctor.core.Place
import com.nyangi.proctor.core.RoomScale
import com.nyangi.proctor.core.SurveyState
import com.nyangi.proctor.place.UNKNOWN_PLACE
import com.nyangi.proctor.place.placeOf
import com.nyangi.proctor.route.metersOf
import com.nyangi.proctor.scan.DeskSpot
import com.nyangi.proctor.scan.DeviceReading
import com.nyangi.proctor.scan.PositionM
import com.nyangi.proctor.scan.SignalKind
import com.nyangi.proctor.scan.ZoneMeasurement
import com.nyangi.proctor.scan.locateDevices
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** 신호를 재는 장치. [BoardWatch]가 ESP32로 재고, 시험에서는 가짜로 바꾼다. */
interface SignalMeter {
    val problem: Flow<MeterProblem?>

    /** USB 사용을 거절했을 때 다시 묻는다. */
    fun askPermission()

    /** [SurveyState.SECONDS]초 동안 잰다. 제대로 못 들었으면 [ZoneMeasurement.unmeasured]에 모든 신호가 들어 있다. */
    suspend fun measure(zoneId: String): ZoneMeasurement

    /** 걷는 동안 이어서 듣는 세기. */
    val heard: Flow<Heard> get() = emptyFlow()

    /** 한 구간에서 들은 세기를 하나로 묶는다. */
    fun reading(rssiDbm: List<Int>): DeviceReading? = null
}

/** 기기 하나마다 계산이 길어서 세게 들린 것만 구한다. */
private const val MOST_DEVICES = 12

/** 교실 밖일 확률이 이보다 크면 구조도에 놓지 않는다. */
private const val OUTSIDE = .5

/**
 * 지점마다 잰 신호로 기기의 위치를 구한다. 세게 들린 순서다. [measured]의 열쇠는 [stops]의 번호다.
 * 기기가 많으면 오래 걸리므로 화면 스레드에서 부르지 않는다.
 */
fun ClassroomLayout.findDevices(stops: List<GridPoint>, measured: Map<Int, ZoneMeasurement>, at: Long): List<FoundDevice> {
    val strongest = measured.values.flatMap { it.devices }.groupBy { it.deviceKey }
        .filterValues { it.size >= SurveyState.MIN_STOPS }
        .mapValues { (_, heard) -> heard.maxOf { it.maxRssiDbm } }
        .entries.sortedByDescending { it.value }.take(MOST_DEVICES).associate { it.key to it.value }
    if (strongest.isEmpty()) return emptyList()

    val room = withScale()
    fun meters(p: GridPoint) = room.metersOf(p).let { (x, y) -> PositionM(x, y) }
    val zones = measured.map { (i, zone) -> zone.copy(zoneId = "$i", devices = zone.devices.filter { it.deviceKey in strongest }) }
    val positions = stops.mapIndexed { i, stop -> "$i" to meters(stop) }.toMap()
    val desks = room.desks.filter { it.found }.map { d -> meters(GridPoint(d.col.toFloat(), d.row.toFloat())).let { DeskSpot("${d.row},${d.col}", it.x, it.y) } }
    return locateDevices(zones, positions, desks).map { device ->
        val area = device.run { MeterArea(position.x, position.y, uncertainty.majorAxis, uncertainty.minorAxis, uncertainty.angleDeg) }
        FoundDevice(
            key = device.deviceKey,
            bluetooth = device.kind == SignalKind.BLE,
            name = device.name,
            strongestDbm = strongest.getValue(device.deviceKey),
            place = (if (device.outsideChance > OUTSIDE) null else room.placeOf(area))?.copy(measuredAt = at) ?: Place(UNKNOWN_PLACE),
            outsideChance = device.outsideChance,
        )
    }
}

/** 책상 사이 거리를 재지 않았으면 보통 교실의 간격으로 본다. 구조도 위의 상대 위치만 필요하므로 이걸로 충분하다. */
private fun ClassroomLayout.withScale(): ClassroomLayout {
    if (scale != null) return this
    val (x, y) = metersOf(GridPoint(cols - 1f, rows - 1f))
    return copy(scale = RoomScale(0f, 0f, x.toFloat(), y.toFloat()))
}
