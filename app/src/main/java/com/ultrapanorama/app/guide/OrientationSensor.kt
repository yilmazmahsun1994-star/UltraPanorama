package com.ultrapanorama.app.guide

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/** Reports the phone's orientation, as a rotation matrix from device to world axes, and the time in seconds, on the main thread. */
class OrientationSensor(context: Context, private val onChange: (rotation: FloatArray, time: Double) -> Unit) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    // The "game" sensor combines gyroscope and accelerometer but not the compass, which jumps near metal.
    private val sensor = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val matrix = FloatArray(9)

    fun start() {
        if (sensor != null) manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() = manager.unregisterListener(this)

    override fun onSensorChanged(event: SensorEvent) {
        // Some phones append an accuracy value that older Android versions refuse.
        SensorManager.getRotationMatrixFromVector(matrix, event.values.copyOf(minOf(4, event.values.size)))
        onChange(matrix, event.timestamp / 1e9)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
