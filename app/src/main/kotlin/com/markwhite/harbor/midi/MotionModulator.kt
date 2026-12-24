package com.markwhite.harbor.midi

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Turns the phone's gyroscope / game-rotation sensor into smooth, deadzoned MIDI modulation:
 * - Roll (tilt left/right) -> [-1f..+1f] for Pitch Bend
 * - Pitch (tilt forward/back) -> [0f..1f] for Mod Wheel / Filter
 *
 * Automatically captures the current posture as neutral on [start] and can be re-zeroed any time
 * with [recenter].
 */
class MotionModulator(
    context: Context,
    private val onTilt: (rollNorm: Float, pitchNorm: Float) -> Unit,
) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val rotMatrix = FloatArray(9)
    private val orientation = FloatArray(3)

    private var running = false
    private var calibrated = false
    private var refRollDeg = 0f
    private var refPitchDeg = 0f
    private var smoothRoll = 0f
    private var smoothPitch = 0f

    val isAvailable: Boolean
        get() = sensors?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null ||
            sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null

    fun start(): Boolean {
        if (running) return true
        val sm = sensors ?: return false
        val sensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: return false
        calibrated = false
        smoothRoll = 0f
        smoothPitch = 0f
        running = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        return running
    }

    fun stop() {
        if (!running) return
        running = false
        sensors?.unregisterListener(this)
    }

    /** Treat the next sensor reading as the neutral centre posture. */
    fun recenter() {
        calibrated = false
        smoothRoll = 0f
        smoothPitch = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return
        val pitchDeg: Float
        val rollDeg: Float
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                SensorManager.getOrientation(rotMatrix, orientation)
                pitchDeg = (orientation[1] * (180.0 / PI)).toFloat()
                rollDeg = (orientation[2] * (180.0 / PI)).toFloat()
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                rollDeg = (atan2(ax.toDouble(), sqrt((ay * ay + az * az).toDouble())) * (180.0 / PI)).toFloat()
                pitchDeg = (atan2(ay.toDouble(), sqrt((ax * ax + az * az).toDouble())) * (180.0 / PI)).toFloat()
            }
            else -> return
        }

        if (!calibrated) {
            refRollDeg = rollDeg
            refPitchDeg = pitchDeg
            calibrated = true
            return
        }

        val dRoll = wrapDelta(rollDeg - refRollDeg)
        val dPitch = wrapDelta(pitchDeg - refPitchDeg)

        val targetRoll = applyDeadzone(dRoll, DEADZONE_DEG, MAX_ROLL_DEG)
        val targetPitch = applyDeadzone(abs(dPitch), DEADZONE_DEG, MAX_PITCH_DEG).coerceIn(0f, 1f)

        // Exponential smoothing prevents jitter without making bends feel sluggish.
        smoothRoll += (targetRoll - smoothRoll) * 0.30f
        smoothPitch += (targetPitch - smoothPitch) * 0.25f

        onTilt(smoothRoll, smoothPitch)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun wrapDelta(deg: Float): Float {
        var d = deg
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        return d
    }

    private fun applyDeadzone(delta: Float, deadzone: Float, maxDeg: Float): Float {
        val mag = abs(delta)
        if (mag <= deadzone) return 0f
        val norm = ((mag - deadzone) / (maxDeg - deadzone)).coerceIn(0f, 1f)
        return if (delta < 0f) -norm else norm
    }

    companion object {
        private const val DEADZONE_DEG = 4.5f
        private const val MAX_ROLL_DEG = 32f
        private const val MAX_PITCH_DEG = 35f
    }
}
