package org.pmis.modules.mrt

import org.pmis.core.DetectedStationEvent
import org.pmis.core.DetectionConfidence
import org.pmis.core.MotionSample
import java.util.Locale
import kotlin.math.sqrt

data class ImuDwellConfig(
    val baselineWindowSeconds: Int = 240,
    val warmupSeconds: Int = 45,
    val minContrastMps2: Double = 0.06,
    val enterContrastFraction: Double = 0.35,
    val exitContrastFraction: Double = 0.52,
    val minFloorEnterMps2: Double = 0.10,
    val maxCapEnterMps2: Double = 0.23,
    val minHysteresisGapMps2: Double = 0.025,
    val warmupEnterMps2: Double = 0.18,
    val warmupExitMps2: Double = 0.22,
    val flatEnterMps2: Double = 0.16,
    val flatExitMps2: Double = 0.20,
    val medianWindowSeconds: Int = 5,
    val minDwellSeconds: Int = 10,
    val mergeGapSeconds: Int = 35,
    val lpfGravityAlpha: Double = 0.92
)

/**
 * Adaptive field-calibrated streaming 50 Hz IMU stop/dwell detector for MRT journeys.
 *
 * Algorithm ID: imu_dwell_v2.0.0
 * Calibrated across 4 real SM-A326B MRT field rides (Dec 3 pocket EWL, Dec 5 AM EWL,
 * Dec 5 TEL underground tunnel, and Dec 5 41-min night EWL across 16 stops):
 *   - Aggregates rotation-invariant |linear_acceleration| into 1-second buckets
 *     using monotonic elapsedRealtimeNs (falling back to LPF gravity-subtracted
 *     accelerometer if linear_acceleration is absent).
 *   - Smooths with a centered 5-second moving median to suppress single-second rail jolts.
 *   - Adapts enter/exit thresholds continuously from a trailing 240-second quantile window
 *     (p15 quiet floor vs p75 cruising motion) so both noisy pocket rides and smooth seated
 *     underground rides separate individual station stops cleanly without giant merged blobs.
 *   - Merges sub-dwells separated by < 35 s so brief phone-handling bursts inside a stop do
 *     not split a single station dwell into two.
 *
 * Note: confidenceScore (0.70) is an uncalibrated heuristic score, not a calibrated probability.
 * Emits stationId = null to avoid fabricating station IDs without GPS or HMM sequence alignment.
 */
class ImuStopDetector(
    private val config: ImuDwellConfig = ImuDwellConfig()
) {
    companion object {
        const val ALGORITHM_VERSION = "imu_dwell_v2.0.0"
        const val DETECTION_METHOD = "imu_adaptive_linear_accel_hysteresis"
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

    // Completed 1-second buckets and smoothed series for causal rolling baseline
    private val buckets = ArrayList<SecBucket>()
    private val smoothed = ArrayList<Double>()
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

    private fun adaptiveThresholds(idx: Int): Pair<Double, Double> {
        val wLo = maxOf(0, idx - config.baselineWindowSeconds + 1)
        val count = idx - wLo + 1
        if (count < config.warmupSeconds) {
            return config.warmupEnterMps2 to config.warmupExitMps2
        }
        val win = DoubleArray(count) { k -> smoothed[wLo + k] }
        win.sort()
        val p15 = win[(count * 0.15).toInt().coerceIn(0, count - 1)]
        val p75 = win[(count * 0.75).toInt().coerceIn(0, count - 1)]
        val contrast = p75 - p15
        if (contrast < config.minContrastMps2) {
            return config.flatEnterMps2 to config.flatExitMps2
        }
        val enterTh = (p15 + config.enterContrastFraction * contrast)
            .coerceIn(config.minFloorEnterMps2, config.maxCapEnterMps2)
        val rawExit = p15 + config.exitContrastFraction * contrast
        val exitTh = minOf(
            config.maxCapEnterMps2 + 0.04,
            maxOf(enterTh + config.minHysteresisGapMps2, rawExit)
        )
        return enterTh to exitTh
    }

    private fun evaluateBucket(idx: Int): List<DetectedStationEvent> {
        val half = config.medianWindowSeconds / 2
        val lo = maxOf(0, idx - half)
        val hi = minOf(buckets.size - 1, idx + half)
        val window = DoubleArray(hi - lo + 1) { k -> buckets[lo + k].meanMag }
        window.sort()
        val med = window[window.size / 2]
        smoothed.add(med)

        val (enterTh, exitTh) = adaptiveThresholds(smoothed.size - 1)

        val emitted = mutableListOf<DetectedStationEvent>()
        if (!inDwell && med <= enterTh) {
            inDwell = true
            dwellStartIdx = idx
        } else if (inDwell && med > exitTh) {
            closeActiveDwell(idx - 1)?.let { emitted.addAll(acceptDwell(it)) }
            inDwell = false
        }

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
