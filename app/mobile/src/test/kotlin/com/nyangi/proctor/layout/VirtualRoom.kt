package com.nyangi.proctor.layout

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** tools/layout_sim.mjs와 같은 난수. 같은 씨앗이면 같은 교실이 나온다. */
class Random(private var state: Int) {
    fun next(): Double {
        state += 0x6D2B79F5
        var t = (state xor (state ushr 15)) * (1 or state)
        t = (t + (t xor (t ushr 7)) * (61 or t)) xor t
        return (t xor (t ushr 14)).toUInt().toDouble() / 4294967296.0
    }

    fun normal(sigma: Double) = sigma * sqrt(-2 * ln(next() + 1e-12)) * cos(2 * PI * next())

    fun uniform(from: Double, to: Double) = from + (to - from) * next()
}

class RealDesk(val cell: Cell, val x: Double, val y: Double, val z: Double)

/** tools/layout_sim.mjs의 room. slope는 뒤로 갈수록 바닥이 올라가는 정도다. */
enum class RoomKind(val rows: Int, val xs: List<Double>, val rowGap: Double, val deskWidth: Double, val slope: Double) {
    SMALL(3, listOf(-1.5, -.5, .5, 1.5), 1.1, .6, .0),
    FLAT(6, listOf(-3.1, -2.3, -1.5, -.7, .7, 1.5, 2.3, 3.1), 1.1, .6, .0),
    LONG(5, listOf(-3.0, .0, 3.0), 1.3, 1.8, .0),

    /** 두 명씩 앉는 책상. */
    PAIR(5, listOf(-2.85, -.95, .95, 2.85), 1.2, 1.2, .0),

    /** 네 명씩 앉는 긴 책상. */
    WIDE(7, listOf(-3.2, .0, 3.2), 1.2, 2.4, .0),
    STAIRS(7, listOf(-3.2, -2.4, -.8, .0, .8, 2.4, 3.2), .95, .5, .25),
}

/** 책상 하나를 찍은 것. desk가 null이면 잘못 찾은 상자다. */
class Shot(val sighting: Sighting, val desk: RealDesk?)

class VirtualPhotos(val rotations: List<FloatArray>, val shots: List<Shot>, val desks: List<RealDesk>) {
    val sightings get() = shots.map(Shot::sighting)
    val seen get() = shots.mapNotNull(Shot::desk).toSet()

    /** 맨 뒤 [rows]줄이 사진에 하나도 안 나온 경우. */
    fun without(rows: Int): VirtualPhotos {
        val last = desks.maxOf { it.cell.row } - rows
        return VirtualPhotos(rotations, shots.filter { it.desk == null || it.desk.cell.row <= last }, desks)
    }

    /** 교실을 수백 개 풀어야 해서 한 번씩만 푼다. */
    fun solve(rows: Int?, cols: Int?) = LayoutSolver.solve(rotations.map(::photoPose), sightings, rows, cols, tries = 1)

    /** 사진에 찍힌 책상 가운데 제자리에 놓인 비율. */
    fun placed(solution: LayoutSolution?): Double {
        val right = shots.indices.filter { shots[it].desk != null && shots[it].desk?.cell == solution?.cells?.get(it) }
        return right.map { shots[it].desk }.toSet().size.toDouble() / seen.size
    }
}

private const val W = 4000.0
private const val H = 3000.0
private val F = .5 * W / tan(rad(34.5))

fun rad(deg: Double) = deg * PI / 180

/** 사진의 오른쪽, 아래, 앞 방향. */
fun axes(yaw: Double, pitch: Double, roll: Double): List<DoubleArray> {
    val f = doubleArrayOf(sin(yaw) * cos(pitch), cos(yaw) * cos(pitch), sin(pitch))
    val x = doubleArrayOf(cos(yaw), -sin(yaw), .0)
    val d = doubleArrayOf(f[1] * x[2] - f[2] * x[1], f[2] * x[0] - f[0] * x[2], f[0] * x[1] - f[1] * x[0])
    val c = cos(roll)
    val s = sin(roll)
    return listOf(DoubleArray(3) { c * x[it] + s * d[it] }, DoubleArray(3) { -s * x[it] + c * d[it] }, f)
}

/** 오른쪽 옆면이 위로 가게 가로로 든 휴대폰의 회전 행렬. */
private fun landscapeRotation(axes: List<DoubleArray>): FloatArray {
    val (right, down, forward) = axes
    return FloatArray(9) { i -> (when (i % 3) { 0 -> -down[i / 3]; 1 -> -right[i / 3]; else -> -forward[i / 3] }).toFloat() }
}

/**
 * tools/layout_sim.mjs의 room과 shoot. 교탁에서 왼쪽, 가운데, 오른쪽을 한 장씩 찍는다.
 * misplaced는 책상이 줄과 칸에서 어긋나게 놓이는 정도(m)이고, wander는 찍는 사람이 사진마다 움직이는 정도(m)다.
 * north는 회전 센서의 기준 방위다. 실제 센서는 이 값이 켤 때마다 제멋대로다.
 */
fun Random.photograph(
    kind: RoomKind,
    detectionRate: Double,
    north: Double = .0,
    misplaced: Double = .07,
    wander: Double = .05,
): VirtualPhotos {
    val desks = List(kind.rows * kind.xs.size) { i ->
        val cell = Cell(i / kind.xs.size, i % kind.xs.size)
        val y = 2.6 + cell.row * kind.rowGap
        RealDesk(cell, kind.xs[cell.col] + normal(misplaced), y + normal(misplaced), .72 + kind.slope * (y - 2.6))
    }
    val height = 1.5 + normal(.08)
    val tilt = rad(uniform(-12.0, 12.0))
    val pitchBias = rad(normal(.8))
    val rollBias = rad(normal(.5))
    val arm = uniform(.3, .6)
    val shots = mutableListOf<Shot>()
    val rotations = listOf(-32.0, .0, 32.0).mapIndexed { photo, direction ->
        val yaw = rad(direction + normal(3.0))
        val pitch = rad(-11 + normal(2.0))
        val roll = rad(normal(2.0))
        val camera = doubleArrayOf(arm * sin(yaw + tilt) + normal(wander), arm * cos(yaw + tilt) + normal(wander), height + normal(.3 * wander))
        val real = axes(yaw + tilt, pitch, roll)
        val measured = axes(north + yaw + rad(normal(.7)), pitch + pitchBias + rad(normal(.25)), roll + rollBias)
        fun pixel(x: Double, y: Double, z: Double): DoubleArray? {
            val w = doubleArrayOf(x - camera[0], y - camera[1], z - camera[2])
            val c = real.map { it[0] * w[0] + it[1] * w[1] + it[2] * w[2] }
            return if (c[2] < .5) null else doubleArrayOf(F * c[0] / c[2] + W / 2, F * c[1] / c[2] + H / 2, c[2])
        }
        fun add(u: Double, v: Double, width: Double, desk: RealDesk?) {
            val left = u - width / 2
            val right = u + width / 2
            val cut = if (left <= 0) Cut.LEFT else if (right >= W) Cut.RIGHT else Cut.NONE
            if (v < 20 || v > H - 20 || right < 60 || left > W - 60 || left <= 0 && right >= W) return
            fun x(pixel: Double) = (pixel.coerceIn(.0, W) - W / 2) / F
            shots += Shot(Sighting(photo, x(left), x(right), (v - H / 2) / F, cut), desk)
        }
        for (d in desks) {
            val far = pixel(d.x, d.y + .22, d.z) ?: continue
            val corners = listOf(-1, 1).flatMap { side ->
                val x = d.x + side * kind.deskWidth / 2
                listOf(pixel(x, d.y + .22, d.z), pixel(x, d.y - .22, d.z))
            }
            if (null in corners) continue
            val left = corners.minOf { it!![0] }
            val right = corners.maxOf { it!![0] }
            if (right < 0 || left > W) continue
            if (next() > min(.98, max(.1, detectionRate + .1 - (far[2] - 2.6) * .035))) continue
            val width = right - left
            val u = (left + right) / 2
            val v = corners.minOf { it!![1] }
            add(u + normal(max(4.0, .03 * width)), v + normal(max(4.0, .04 * F * .6 / far[2])), width * (1 + normal(.06)), d)
        }
        repeat(3) {
            val width = uniform(60.0, if (kind.deskWidth > 1) 1200.0 else 500.0)
            add(uniform(.0, W), uniform(H * .4, H), width, null)
        }
        landscapeRotation(measured)
    }
    return VirtualPhotos(rotations, shots, desks)
}
