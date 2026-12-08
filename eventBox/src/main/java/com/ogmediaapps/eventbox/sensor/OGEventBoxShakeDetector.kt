package com.ogmediaapps.eventbox.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.ogmediaapps.eventbox.safeOr
import com.ogmediaapps.eventbox.safely

/**
 * Listens to the accelerometer and calls [onShake] on the main thread when the phone is shaken.
 *
 * - Plain `TYPE_ACCELEROMETER` (the cheapest motion sensor, no permission) at `SENSOR_DELAY_GAME`
 *   (about 50 Hz). Never `FASTEST`, and no batching, which would make the gesture feel late.
 * - The owner starts it only while the app is in the foreground and stops it when the app leaves;
 *   Android 9+ does not deliver this sensor to background apps anyway.
 * - A device without an accelerometer, or a failed registration, simply means no shake.
 */
internal class OGEventBoxShakeDetector(private val onShake: () -> Unit) : SensorEventListener {

    private val algorithm = OGEventBoxShakeAlgorithm()
    private var sensorManager: SensorManager? = null

    /** m/s², gravity included. Can change while listening. */
    var thresholdMs2: Float
        get() = algorithm.thresholdMs2
        set(value) {
            algorithm.thresholdMs2 = value
        }

    /** True while the listener is registered. */
    var isListening: Boolean = false
        private set

    /** Registers the listener if it is not registered yet. Returns true when it is listening. */
    fun start(context: Context): Boolean {
        if (isListening) return true
        return safeOr(false) {
            val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val sensor = manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (manager == null || sensor == null) {
                false
            } else {
                algorithm.reset()
                val registered = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
                if (registered) {
                    sensorManager = manager
                    isListening = true
                }
                registered
            }
        }
    }

    /** Unregisters the listener. Safe to call when it is not registered. */
    fun stop() {
        if (!isListening) return
        safely { sensorManager?.unregisterListener(this) }
        sensorManager = null
        isListening = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        safely {
            val values = event.values
            if (values.size >= 3 && algorithm.onSample(event.timestamp, values[0], values[1], values[2])) {
                onShake()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
