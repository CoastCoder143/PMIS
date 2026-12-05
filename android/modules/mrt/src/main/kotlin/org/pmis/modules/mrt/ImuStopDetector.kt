package org.pmis.modules.mrt

import org.pmis.core.DetectedStationEvent
import org.pmis.core.DetectionConfidence
import org.pmis.core.MotionSample
import java.util.Locale
import kotlin.math.sqrt

data class ImuDwellConfig(
    val enterThresholdMps2: Double = 0.22,
    val exitThresholdMps2: Double = 0.26,
    val medianWindowSeconds: Int = 5,
    val minDwellSeconds: Int = 12,
    val mergeGapSeconds: Int = 45,
    val lpfGravityAlpha: Double = 0.92
)

/**
 * Field-calibrated streaming 50 Hz IMU stop/dwell detector for MRT journeys.
 *
 * Algorithm ID: imu_dwell_v1.0.0
 * Calibrated from Stage A SM-A326B East-West Line field observations:
 *   - Aggregates rotation-invariant |linear_acceleration| into 1-second buckets
 *     using monotonic elapsedRealtimeNs (falling back to LPF gravity-subtracted
 *     accelerometer if linear_acceleration is absent).
 *   - Smooths with a centered 5-second moving median to suppress single-second jolts.
 *   - Applies hysteresis (enter <= 0.22 m/s^2, exit > 0.26 m/s^2) and minimum dwell >= 12 s.
 *   - Merges sub-dwells separated by < 45 s so passenger phone-handling bursts during a
 *     station stop do not split one dwell into two (no Singapore MRT stations are <45 s apart).
 *
 * Note: confidenceScore (0.70) is an uncalibrated heuristic score, not a calibrated probability.
 * Emits stationId = null to avoid fabricating station IDs without GPS or HMM sequence alignment.
 */
class ImuStopDetector(
    private val config: ImuDwellConfig = ImuDwellConfig()
) {
    companion object {
        const val ALGORITHM_VERSION = "imu_dwell_v1.0.0"
        const val DETECTION_METHOD = "imu_linear_accel_hysteresis"
    }

    private data class SecBucket(
        val secIdx: Long,
        val startUtcMs: Long,
        val startElapsedNs: Long,
        val endUtcMs: Long,
        val endElapsedNs: Long,
        val meanMag: Double
    )

    private data class DwellWindow(
        val startSecIdx: Long,
        val endSecIdx: Long,
        val startUtcMs: Long,
        val startElapsedNs: Long,
        val endUtcMs: Long,
        val endElapsedNs: Long,
        val magSum: Double,
        val bucketCount: Int
    )

    private var hasSeenLinearAccel = false
    private var originElapsedNs: Long? = null

    // Fallback LPF gravity state when only raw accelerometer is available
    private var gravInit = false
    private var gx = 0.0
    private var gy = 0.0
    private var gz = 0.0

    // Current open 1-second accumulator
    private var curSecIdx: Long? = null
    private var curStartUtcMs = 0L
    private var curStartElapsedNs = 0L
    private var curEndUtcMs = 0L
    private var curEndElapsedNs = 0L
    private var curMagSum = 0.0
    private var curCount = 0

    // Completed 1-second buckets for rolling median evaluation
    private val buckets = ArrayList<SecBucket>()
    private var nextEvalIdx = 0

    // Hysteresis dwell tracking
    private var inDwell = false
    private var dwellStartIdx = 0
    private var pendingStop: DwellWindow? = null

    var detectedStopCount: Int = 0
        private set

    val isCurrentlyStationary: Boolean
        get() = inDwell

    fun processBatch(samples: List<MotionSample>): List<DetectedStationEvent> {
        if (samples.isEmpty()) return emptyList()
        val emitted = mutableListOf<DetectedStationEvent>()
        for (sample in samples) {
            if (sample.sensorType == "linear_acceleration") {
                hasSeenLinearAccel = true
                emitted.addAll(ingestVector(sample, sample.x.toDouble(), sample.y.toDouble(), sample.z.toDouble()))
            } else if (!hasSeenLinearAccel && sample.sensorType == "accelerometer") {
                val ax = sample.x.toDouble()
                val ay = sample.y.toDouble()
                val az = sample.z.toDouble()
                if (!gravInit) {
                    gx = ax
                    gy = ay
                    gz = az
                    gravInit = true
                } else {
                    val a = config.lpfGravityAlpha
                    gx = a * gx + (1.0 - a) * ax
                    gy = a * gy + (1.0 - a) * ay
                    gz = a * gz + (1.0 - a) * az
                }
                emitted.addAll(ingestVector(sample, ax - gx, ay - gy, az - gz))
            }
        }
        return emitted
    }

    fun flush(): List<DetectedStationEvent> {
        val emitted = mutableListOf<DetectedStationEvent>()
        finalizeCurrentBucket()
        // Evaluate all remaining buffered buckets (edge windows shrink naturally)
        while (nextEvalIdx < buckets.size) {
            emitted.addAll(evaluateBucket(nextEvalIdx))
            nextEvalIdx++
        }
        if (inDwell) {
            closeActiveDwell(buckets.size - 1)?.let { emitted.addAll(acceptDwell(it)) }
            inDwell = false
        }
        pendingStop?.let {
            emitted.addAll(emitDwellEvents(it))
            pendingStop = null
        }
        return emitted
    }

    private fun ingestVector(sample: MotionSample, dx: Double, dy: Double, dz: Double): List<DetectedStationEvent> {
        val origin = originElapsedNs ?: sample.elapsedRealtimeNs.also { originElapsedNs = it }
        if (sample.elapsedRealtimeNs < origin) return emptyList()
        val secIdx = (sample.elapsedRealtimeNs - origin) / 1_000_000_000L
        val mag = sqrt(dx * dx + dy * dy + dz * dz)

        val emitted = mutableListOf<DetectedStationEvent>()
        val openSec = curSecIdx
        if (openSec == null) {
            startNewBucket(secIdx, sample.utcEpochMs, sample.elapsedRealtimeNs, mag)
        } else if (secIdx == openSec) {
            curEndUtcMs = sample.utcEpochMs
            curEndElapsedNs = sample.elapsedRealtimeNs
            curMagSum += mag
            curCount++
        } else if (secIdx > openSec) {
            finalizeCurrentBucket()
            startNewBucket(secIdx, sample.utcEpochMs, sample.elapsedRealtimeNs, mag)
            val half = config.medianWindowSeconds / 2
            while (nextEvalIdx + half < buckets.size) {
                emitted.addAll(evaluateBucket(nextEvalIdx))
                nextEvalIdx++
            }
        }
        return emitted
    }

    private fun startNewBucket(secIdx: Long, utcMs: Long, elapsedNs: Long, mag: Double) {
        curSecIdx = secIdx
        curStartUtcMs = utcMs
        curStartElapsedNs = elapsedNs
        curEndUtcMs = utcMs
        curEndElapsedNs = elapsedNs
        curMagSum = mag
        curCount = 1
    }

    private fun finalizeCurrentBucket() {
        val sec = curSecIdx ?: return
        if (curCount > 0) {
            buckets.add(
                SecBucket(
                    secIdx = sec,
                    startUtcMs = curStartUtcMs,
                    startElapsedNs = curStartElapsedNs,
                    endUtcMs = curEndUtcMs,
                    endElapsedNs = curEndElapsedNs,
                    meanMag = curMagSum / curCount
                )
            )
        }
        curSecIdx = null
        curCount = 0
        curMagSum = 0.0
    }

    private fun evaluateBucket(idx: Int): List<DetectedStationEvent> {
        val half = config.medianWindowSeconds / 2
        val lo = maxOf(0, idx - half)
        val hi = minOf(buckets.size - 1, idx + half)
        val window = DoubleArray(hi - lo + 1) { k -> buckets[lo + k].meanMag }
        window.sort()
        val med = window[window.size / 2]

        val emitted = mutableListOf<DetectedStationEvent>()
        if (!inDwell && med <= config.enterThresholdMps2) {
            inDwell = true
            dwellStartIdx = idx
        } else if (inDwell && med > config.exitThresholdMps2) {
            closeActiveDwell(idx - 1)?.let { emitted.addAll(acceptDwell(it)) }
            inDwell = false
        }

        // Flush a pending stop once enough time has elapsed that no merge is possible
        val pending = pendingStop
        if (pending != null && !inDwell) {
            val gapS = buckets[idx].secIdx - pending.endSecIdx
            if (gapS >= config.mergeGapSeconds) {
                emitted.addAll(emitDwellEvents(pending))
                pendingStop = null
            }
        }
        return emitted
    }

    private fun closeActiveDwell(endIdx: Int): DwellWindow? {
        if (endIdx < dwellStartIdx || dwellStartIdx < 0 || endIdx >= buckets.size) return null
        val first = buckets[dwellStartIdx]
        val last = buckets[endIdx]
        val durS = (last.endElapsedNs - first.startElapsedNs) / 1_000_000_000.0
        if (durS < config.minDwellSeconds) return null
        var sum = 0.0
        for (i in dwellStartIdx..endIdx) sum += buckets[i].meanMag
        return DwellWindow(
            startSecIdx = first.secIdx,
            endSecIdx = last.secIdx,
            startUtcMs = first.startUtcMs,
            startElapsedNs = first.startElapsedNs,
            endUtcMs = last.endUtcMs,
            endElapsedNs = last.endElapsedNs,
            magSum = sum,
            bucketCount = endIdx - dwellStartIdx + 1
        )
    }

    private fun acceptDwell(dwell: DwellWindow): List<DetectedStationEvent> {
        val prev = pendingStop
        if (prev == null) {
            pendingStop = dwell
            return emptyList()
        }
        val gapS = dwell.startSecIdx - prev.endSecIdx
        if (gapS < config.mergeGapSeconds) {
            pendingStop = DwellWindow(
                startSecIdx = prev.startSecIdx,
                endSecIdx = dwell.endSecIdx,
                startUtcMs = prev.startUtcMs,
                startElapsedNs = prev.startElapsedNs,
                endUtcMs = dwell.endUtcMs,
                endElapsedNs = dwell.endElapsedNs,
                magSum = prev.magSum + dwell.magSum,
                bucketCount = prev.bucketCount + dwell.bucketCount
            )
            return emptyList()
        }
        pendingStop = dwell
        return emitDwellEvents(prev)
    }

    private fun emitDwellEvents(dwell: DwellWindow): List<DetectedStationEvent> {
        detectedStopCount++
        val dwellS = (dwell.endElapsedNs - dwell.startElapsedNs) / 1_000_000_000.0
        val meanAccel = dwell.magSum / maxOf(1, dwell.bucketCount)
        val evidence = String.format(
            Locale.US,
            """{"dwell_s":%.2f,"mean_linear_accel_mps2":%.3f,"stop_index":%d}""",
            dwellS,
            meanAccel,
            detectedStopCount
        )
        return listOf(
            DetectedStationEvent(
                stationId = null,
                eventType = "imu_stop_arrival",
                eventUtcMs = dwell.startUtcMs,
                eventElapsedNs = dwell.startElapsedNs,
                timestampUncertaintyS = 2.0,
                detectionMethod = DETECTION_METHOD,
                supportingEvidenceJson = evidence,
                confidenceLevel = DetectionConfidence.PROBABLE,
                confidenceScore = 0.70,
                gpsAvailable = false,
                algorithmVersion = ALGORITHM_VERSION
            ),
            DetectedStationEvent(
                stationId = null,
                eventType = "imu_stop_departure",
                eventUtcMs = dwell.endUtcMs,
                eventElapsedNs = dwell.endElapsedNs,
                timestampUncertaintyS = 2.0,
                detectionMethod = DETECTION_METHOD,
                supportingEvidenceJson = evidence,
                confidenceLevel = DetectionConfidence.PROBABLE,
                confidenceScore = 0.70,
                gpsAvailable = false,
                algorithmVersion = ALGORITHM_VERSION
            )
        )
    }
}
