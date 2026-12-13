package org.pmis.collectors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import org.pmis.core.MotionSample
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Configurable 25-50 Hz AOSP SensorManager collector with per-sensor rate limiting,
 * FIFO batching, and achieved-rate telemetry.
 */
class MotionSensorCollector(
    context: Context,
    private val targetHz: Int = 50,
    private val maxReportLatencyUs: Int = 1_000_000,
    private val onFlushBatch: (List<MotionSample>) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val buffer = ConcurrentLinkedQueue<MotionSample>()
    private val lastAcceptedNs = ConcurrentHashMap<String, Long>()
    private val minIntervalNs: Long = (1_000_000_000L / targetHz.coerceIn(1, 200))
    private var started = false
    private var startElapsedNs: Long = 0L
    private var primaryAccelLabel: String = "linear_acceleration"

    @Volatile
    var sampleCount: Long = 0L
        private set

    @Volatile
    var accelCount: Long = 0L
        private set

    @Volatile
    var droppedCount: Int = 0
        private set

    @Volatile
    var stepCount: Long = 0L
        private set

    @Volatile
    var lastStepElapsedNs: Long = 0L
        private set

    fun start() {
        if (started) return
        startElapsedNs = SystemClock.elapsedRealtimeNanos()
        lastAcceptedNs.clear()
        sampleCount = 0L
        accelCount = 0L
        droppedCount = 0
        stepCount = 0L
        lastStepElapsedNs = 0L
        val periodUs = (1_000_000 / targetHz.coerceIn(1, 200))
        val hasLinear = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) != null
        primaryAccelLabel = if (hasLinear) "linear_acceleration" else "accelerometer"
        val types = if (hasLinear) {
            listOf(
                Sensor.TYPE_LINEAR_ACCELERATION,
                Sensor.TYPE_GYROSCOPE,
                Sensor.TYPE_MAGNETIC_FIELD
            )
        } else {
            listOf(
                Sensor.TYPE_ACCELEROMETER,
                Sensor.TYPE_GYROSCOPE,
                Sensor.TYPE_MAGNETIC_FIELD
            )
        }
        for (t in types) {
            sensorManager.getDefaultSensor(t)?.let { sensor ->
                sensorManager.registerListener(this, sensor, periodUs, maxReportLatencyUs)
            }
        }
        // Register hardware Step Detector (ultra-low-power sensor hub) when permitted
        try {
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let { stepSensor ->
                sensorManager.registerListener(this, stepSensor, SensorManager.SENSOR_DELAY_NORMAL)
            }
        } catch (_: SecurityException) {
            // ACTIVITY_RECOGNITION not granted; continue cleanly with 5-stream IMU
        }
        started = true
    }

    fun stop() {
        if (!started) return
        sensorManager.unregisterListener(this)
        flush()
        started = false
    }

    fun achievedAccelHz(): Double {
        if (!started || startElapsedNs == 0L) return 0.0
        val elapsedS = (SystemClock.elapsedRealtimeNanos() - startElapsedNs) / 1_000_000_000.0
        return if (elapsedS > 0.5) accelCount / elapsedS else 0.0
    }

    fun flush() {
        if (buffer.isEmpty()) return
        val drained = mutableListOf<MotionSample>()
        while (true) {
            val item = buffer.poll() ?: break
            drained.add(item)
        }
        if (drained.isNotEmpty()) {
            onFlushBatch(drained)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val label = when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> "accelerometer"
            Sensor.TYPE_LINEAR_ACCELERATION -> "linear_acceleration"
            Sensor.TYPE_GYROSCOPE -> "gyroscope"
            Sensor.TYPE_GRAVITY -> "gravity"
            Sensor.TYPE_MAGNETIC_FIELD -> "magnetometer"
            Sensor.TYPE_STEP_DETECTOR -> "step_detector"
            else -> return
        }
        val eventElapsedNs = event.timestamp
        if (label != "step_detector") {
            if (event.values.size < 3) return
            val prevNs = lastAcceptedNs[label]
            // Enforce targetHz ceiling so 100-200 Hz OEM sensors do not bloat SQLite storage
            if (prevNs != null && (eventElapsedNs - prevNs) < (minIntervalNs * 9L / 10L)) {
                return
            }
            lastAcceptedNs[label] = eventElapsedNs
        } else {
            stepCount++
            lastStepElapsedNs = eventElapsedNs
        }

        val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
        val nowUtcMs = System.currentTimeMillis()
        val deltaMs = (eventElapsedNs - nowElapsedNs) / 1_000_000L
        val sx = if (event.values.isNotEmpty()) event.values[0] else 1f
        val sy = if (event.values.size > 1) event.values[1] else 0f
        val sz = if (event.values.size > 2) event.values[2] else 0f
        val sample = MotionSample(
            sensorType = label,
            utcEpochMs = nowUtcMs + deltaMs,
            elapsedRealtimeNs = eventElapsedNs,
            x = sx,
            y = sy,
            z = sz,
            accuracyStatus = event.accuracy
        )
        if (buffer.size > 10_000) {
            buffer.poll()
            droppedCount++
        }
        buffer.add(sample)
        sampleCount++
        if (label == primaryAccelLabel) accelCount++
        if (label == "step_detector" || buffer.size >= 100) {
            flush()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
