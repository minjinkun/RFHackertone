package com.nyangi.proctor.capture

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos

/** 시각은 SystemClock.elapsedRealtimeNanos 기준이다. */
class RotationSample(val at: Long, val rotation: FloatArray)

/**
 * 휴대폰 방향을 최근 몇 초 동안 기억한다.
 *
 * 나침반이 섞이지 않은 센서를 쓴다. 철제 책상이 많은 교실에서는 나침반이 틀어진다.
 * 센서를 껐다 켜면 기준 방위가 바뀌어 앞서 찍은 사진과 맞지 않으므로 [stop]까지 계속 켜 둔다.
 */
class RotationTrack(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val samples = ArrayDeque<RotationSample>()
    private var running = false

    val available get() = sensor != null
    val latest get() = synchronized(samples) { samples.lastOrNull() }

    /** 새로 켰으면 true, 이미 켜져 있거나 켤 수 없으면 false다. */
    fun start(): Boolean {
        if (running || sensor == null) return false
        running = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        return running
    }

    fun stop() {
        manager.unregisterListener(this)
        running = false
        synchronized(samples) { samples.clear() }
    }

    fun nearest(at: Long) = synchronized(samples) { samples.minByOrNull { abs(it.at - at) } }

    /** 그때 휴대폰이 돌던 빠르기(도/초). */
    fun speed(at: Long): Double {
        val before = nearest(at - 60_000_000) ?: return 0.0
        val after = nearest(at + 60_000_000) ?: return 0.0
        if (after.at == before.at) return 0.0
        // 두 회전 사이의 각도는 상대 회전 행렬의 대각합에서 나온다.
        val trace = (0 until 9).sumOf { before.rotation[it].toDouble() * after.rotation[it] }
        val angle = acos(((trace - 1) / 2).coerceIn(-1.0, 1.0)) * 180 / PI
        return angle / ((after.at - before.at) / 1e9)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val rotation = FloatArray(9)
        // 어떤 기기는 값을 5개 넘게 주는데, 그러면 아래 함수가 멈춘다.
        SensorManager.getRotationMatrixFromVector(rotation, event.values.copyOf(4))
        synchronized(samples) {
            samples += RotationSample(event.timestamp, rotation)
            while (samples.first().at < event.timestamp - KEEP_NANOS) samples.removeFirst()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    private companion object {
        const val KEEP_NANOS = 5_000_000_000
    }
}
