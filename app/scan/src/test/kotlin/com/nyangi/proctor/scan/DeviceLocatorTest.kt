package com.nyangi.proctor.scan

import java.time.Instant
import java.util.Random
import java.util.stream.IntStream
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 합성 신호로 잰 값이다. 실제 교실의 정확도가 아니다. */
class DeviceLocatorTest {
    private val positions = mapOf(
        "1" to PositionM(0.0, 0.0), "2" to PositionM(7.0, 0.0), "3" to PositionM(7.0, 6.0),
        "4" to PositionM(0.0, 6.0), "5" to PositionM(3.5, 0.0), "6" to PositionM(3.5, 6.0),
    )

    private fun rssi(from: PositionM, x: Double, y: Double, power: Double = -45.0, decay: Double = 2.5) =
        power - 10 * decay * log10(hypot(hypot(from.x - x, from.y - y), 0.4))

    private fun device(key: String, rssi: Double, kind: SignalKind = SignalKind.BLE) = DeviceReading(key, kind, "name-$key", rssi, rssi.toInt(), 10, emptyList())

    private fun zone(id: String, vararg devices: DeviceReading, unmeasured: Set<SignalKind> = emptySet()) =
        ZoneMeasurement(id, Instant.EPOCH, 10_000, 2, unmeasured, devices.toList())

    @Test
    fun locatesEveryDeviceHeardInThreeZones() {
        val zones = positions.map { (id, at) ->
            val heard = listOf(device("left", rssi(at, 1.0, 3.0)), device("right", rssi(at, 6.0, 3.0)))
            zone(id, *(if (id in setOf("1", "2")) heard + device("rare", -80.0) else heard).toTypedArray())
        }
        val desks = listOf(DeskSpot("A1", 1.0, 3.0), DeskSpot("A2", 3.5, 3.0), DeskSpot("A3", 6.0, 3.0))
        val found = locateDevices(zones, positions, desks).associateBy { it.deviceKey }
        assertEquals("두 곳에서만 들린 기기는 빼야 한다", setOf("left", "right"), found.keys)
        assertTrue(found.getValue("left").position.x < 3.0 && found.getValue("right").position.x > 4.0)
        assertEquals("A1", found.getValue("left").likelyDesks.first().deskId)
        assertEquals("A3", found.getValue("right").likelyDesks.first().deskId)
        assertEquals(positions.keys, found.getValue("left").heardZoneIds.toSet())
    }

    /** 먼저 재어 저장하고, 나중에 구조도에서 좌표를 받아 계산한다. */
    @Test
    fun savedMeasurementsCanBeLocatedLater() {
        val saved = positions.map { (id, at) -> zone(id, device("a", rssi(at, 2.0, 2.0))).toJson() }
        val zones = saved.map(::zoneMeasurementFromJson)
        assertTrue("좌표가 없으면 추정하지 않는다", locateDevices(zones, emptyMap()).isEmpty())
        assertTrue(locateDevices(zones, positions.filterKeys { it in setOf("1", "2") }).isEmpty())
        val json = locateDevices(zones, positions).toJson()
        for (field in listOf("\"position\":{\"x_m\":", "\"y_m\":", "\"confidence\":0.95", "\"major_axis_m\":", "\"minor_axis_m\":", "\"angle_deg\":", "\"likely_desks\":[]")) {
            assertTrue("$field $json", field in json)
        }
    }

    @Test
    fun unmeasuredZoneIsNotUsedAndLastMeasurementWins() {
        fun zones(last: ZoneMeasurement) = positions.filterKeys { it != "6" }.map { (id, at) -> zone(id, device("a", rssi(at, 2.0, 2.0))) } + last
        val without = locateDevices(zones(zone("6", unmeasured = setOf(SignalKind.BLE))), positions).single().position
        assertEquals(locateDevices(zones(zone("7")), positions).single().position, without)
        val again = positions.map { (id, _) -> zone(id, device("a", -90.0)) } + positions.map { (id, at) -> zone(id, device("a", rssi(at, 2.0, 2.0))) }
        assertEquals(locateDevices(again.drop(6), positions), locateDevices(again, positions))
    }

    @Test
    fun randomRooms() {
        for (count in listOf(3, 4, 6, 9)) {
            val trials = IntStream.range(0, 400).parallel().mapToObj { seed ->
                val random = Random(seed * 7919L + count)
                fun between(a: Double, b: Double) = a + random.nextDouble() * (b - a)
                val w = between(5.0, 10.0)
                val d = between(5.0, 9.0)
                val x = between(0.5, w - 0.5)
                val y = between(0.5, d - 0.5)
                val power = between(-65.0, -35.0)
                val decay = between(1.8, 3.4)
                val stops = List(count) {
                    // 3x3 칸을 고르게 도는 순서
                    val cell = intArrayOf(0, 5, 6, 2, 8, 3, 1, 7, 4)[it]
                    val at = PositionM((cell % 3 + between(0.2, 0.8)) * w / 3, (cell / 3 + between(0.2, 0.8)) * d / 3)
                    val stood = PositionM(at.x + random.nextGaussian() * 0.3, at.y + random.nextGaussian() * 0.3)
                    StopReading(at.x, at.y, (rssi(stood, x, y, power, decay) + random.nextGaussian() * 5).takeIf { r -> r > -95 })
                }
                locateArea(stops)?.let { a ->
                    val dx = x - a.position.x
                    val dy = y - a.position.y
                    val t = Math.toRadians(a.uncertainty.angleDeg)
                    val u = (dx * cos(t) + dy * sin(t)) / (a.uncertainty.majorAxis / 2)
                    val v = (-dx * sin(t) + dy * cos(t)) / (a.uncertainty.minorAxis / 2)
                    hypot(dx, dy) to (u * u + v * v <= 1)
                }
            }.toList().filterNotNull()
            val errors = trials.map { it.first }.sorted()
            val covered = trials.count { it.second } * 100 / trials.size
            println("지점 ${count}곳, 흔들림 5dB: 오차 중앙값 %.1fm, 90%% %.1fm, 95%% 타원 안 $covered%%, 계산 ${trials.size}/400".format(errors[errors.size / 2], errors[errors.size * 9 / 10]))
            assertTrue("타원이 실제로 기기를 담아야 한다", covered >= 88)
        }
    }

    /** 원의 가장자리 세기는 실제로 그 거리에서 들리는 세기와 비슷하고, 큰 원일수록 약해야 한다. */
    @Test
    fun circlesGrowWithChanceAndKnowTheirEdgeStrength() {
        val zones = positions.map { (id, at) -> zone(id, device("a", rssi(at, 3.5, 3.0))) }
        val found = locateDevices(zones, positions).single()
        val (small, large) = found.circles
        assertEquals(CIRCLE_CHANCES, found.circles.map { it.chance })
        assertTrue(small.radius < large.radius && small.edgeRssiDbm > large.edgeRssiDbm)
        for (circle in found.circles) assertEquals(rssi(PositionM(3.5 + circle.radius, 3.0), 3.5, 3.0), circle.edgeRssiDbm, 4.0)
        assertTrue("\"circles\":[{\"chance\":0.5,\"radius_m\":" in listOf(found).toJson())
    }

    @Test
    fun manyDevicesFinishInReasonableTime() {
        val zones = positions.map { (id, at) -> zone(id, *Array(200) { device("d$it", rssi(at, it % 7.0, it % 6.0)) }) }
        val start = System.nanoTime()
        assertEquals(200, locateDevices(zones, positions).size)
        println("기기 200대: ${(System.nanoTime() - start) / 1_000_000}ms (PC)")
    }
}
