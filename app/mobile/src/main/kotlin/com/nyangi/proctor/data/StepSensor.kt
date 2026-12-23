package com.nyangi.proctor.data

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.nyangi.proctor.route.Step
import kotlin.math.sqrt
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/** 걸음을 세는 장치. 시험에서는 가짜로 바꾼다. */
interface StepSource {
    val available: Boolean
    val steps: Flow<Step>
}

/** 휴대폰의 가속도와 회전 센서로 센다. 권한이 필요 없고 첫걸음부터 센다. */
class StepSensor(context: Context) : StepSource {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val acceleration = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val rotation = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    override val available = acceleration != null && rotation != null

    override val steps = callbackFlow {
        val counter = StepCounter()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val (x, y, z) = event.values
                if (event.sensor.type == Sensor.TYPE_GYROSCOPE) counter.turn(event.timestamp, x, y, z)
                else counter.push(event.timestamp, x, y, z)?.let { trySend(it) }
            }

            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
        }
        val thread = HandlerThread("steps").apply { start() }
        val handler = Handler(thread.looper)
        for (sensor in listOfNotNull(acceleration, rotation)) manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME, handler)
        awaitClose {
            manager.unregisterListener(listener)
            thread.quitSafely()
        }
    }
}

/** 휴대폰을 어떻게 들었든 중력 방향만 보므로 기울기가 달라도 된다. 시각은 나노초다. */
internal class StepCounter {
    private var gravity: DoubleArray? = null
    private var bounce = 0.0
    private var low = false
    private var lastPush = 0L
    private var lastTurn = 0L
    private var lastStep = 0L
    private var yaw = 0.0

    /** 가속도(m/s²). 걸음이 끝난 순간이면 돌려준다. */
    fun push(at: Long, x: Float, y: Float, z: Float): Step? {
        val now = doubleArrayOf(x.toDouble(), y.toDouble(), z.toDouble())
        val g = gravity ?: now.also { gravity = it; lastPush = at; return null }
        val dt = ((at - lastPush) / 1e9).coerceIn(0.0, .2)
        lastPush = at
        for (i in 0..2) g[i] += (now[i] - g[i]) * dt / (GRAVITY_S + dt)
        val size = sqrt(g.sumOf { it * it }).coerceAtLeast(1.0)
        // 위아래로 흔들린 만큼. 손떨림은 걸음보다 빨라서 걸러진다.
        val up = (0..2).sumOf { now[it] * g[it] } / size - size
        bounce += (up - bounce) * dt / (BOUNCE_S + dt)
        if (bounce < -SWING) low = true
        if (!low || bounce < SWING || at - lastStep < SHORTEST) return null
        low = false
        lastStep = at
        return Step(at / 1_000_000, yaw)
    }

    /** 회전 속도(rad/s). 중력 방향을 축으로 돈 것만 더한다. */
    fun turn(at: Long, x: Float, y: Float, z: Float) {
        val g = gravity ?: return
        val dt = if (lastTurn == 0L) 0.0 else ((at - lastTurn) / 1e9).coerceIn(0.0, .2)
        lastTurn = at
        val size = sqrt(g.sumOf { it * it }).coerceAtLeast(1.0)
        yaw += Math.toDegrees((x * g[0] + y * g[1] + z * g[2]) / size * dt)
    }

    private companion object {
        const val GRAVITY_S = .6
        const val BOUNCE_S = .05

        /** 천천히 걸을 때도 위아래로 이보다는 흔들린다(m/s²). 실제로 걸어 보고 맞춘 값은 아니다. */
        const val SWING = .45
        const val SHORTEST = 300_000_000L
    }
}
