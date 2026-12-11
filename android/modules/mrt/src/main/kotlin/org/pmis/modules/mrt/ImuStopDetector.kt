package org.pmis.modules.mrt

import org.pmis.core.DetectedStationEvent
import org.pmis.core.DetectionConfidence
import org.pmis.core.MotionSample
import java.util.ArrayDeque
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
    val mergeGapSeconds: Int = 30,
    val lpfGravityAlpha: Double = 0.92,
    val walkingAccelFallbackMps2: Double = 1.15,
    val handlingGyroThresholdRadS: Double = 0.35,
    val handlingMaxMagStdUt: Double = 4.5,
    val maxHandlingHoldSeconds: Int = 40,
    val magBrakingBlockStdUt: Double = 5.0,
    val magDepartureSingleStdUt: Double = 10.0,
    val magDepartureSustainedStdUt: Double = 6.5,
    val quietMagMaxStdUt: Double = 2.5,
    val quietMagExitBoostMps2: Double = 0.18,
    val maxQuietVibHoldSeconds: Int = 12
)

data class LiveImuSummary(
    val motionState: String = "INITIALIZING",
    val roughnessRmsMps2: Double = 0.0,
    val roughnessLabel: String = "Smooth",
    val magFieldUt: Double = 0.0,
    val magStdUt: Double = 0.0,
    val magTractionLabel: String = "Idle",
    val stepCount: Long = 0L
)

/**
 * Adaptive field-calibrated streaming 50 Hz IMU stop/dwell detector + live multi-stream interpreter.
 *
 * Algorithm ID: imu_dwell_v2.3.0
 * - Stop/dwell detection uses causal 240 s trailing p15-p75 adaptive hysteresis on 1 s bucketed
 *   5 s moving-median |linear_acceleration|, excluding WALKING/TRANSFER and HANDLING seconds from
 *   the trailing baseline.
 * - Cross-checks gyroscope (device handling without traction surge) to avoid splitting station stops
 *   when the user shifts or checks the phone, and uses magnetometer traction surges to block early
 *   braking entry and pinpoint departures on smooth departures.
 * - Live multi-stream summary combines linear_acceleration (roughness RMS), gyroscope (handling),
 *   magnetometer (traction motor magnetic load), and hardware step_detector (walking/transfer).
 *
 * Note: confidenceScore (0.70) is an uncalibrated heuristic score, not a calibrated probability.
 */
class ImuStopDetector(
    private val config: ImuDwellConfig = ImuDwellConfig()
) {
    companion object {
        const val ALGORITHM_VERSION = "imu_dwell_v2.3.0"
        const val DETECTION_METHOD = "imu_adaptive_linear_accel_hysteresis"
        private const val WALKING_WINDOW_NS = 5_000_000_000L
        private const val WALKING_MIN_STEPS = 2
    }

    private data class SecBucket(
        val secIdx: Long,
        val startUtcMs: Long,
        val startElapsedNs: Long,
        val endUtcMs: Long,
        val endElapsedNs: Long,
        val meanMag: Double,
        val stdMag: Double,
        val gyroMean: Double,
        val magStd: Double,
        val isWalking: Boolean,
        val isHandling: Boolean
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

    // Current open 1-second linear_acceleration accumulator
    private var curSecIdx: Long? = null
    private var curStartUtcMs = 0L
    private var curStartElapsedNs = 0L
    private var curEndUtcMs = 0L
    private var curEndElapsedNs = 0L
    private var curMagSum = 0.0
    private var curMagSqSum = 0.0
    private var curCount = 0

    // Live 1-second gyroscope & magnetometer accumulators
    private var gyroSecIdx: Long? = null
    private var gyroMagSum = 0.0
    private var gyroCount = 0
    private var lastGyroMeanRadS = 0.0
    private val gyroBySec = HashMap<Long, Double>()

    private var magSecIdx: Long? = null
    private var magSum = 0.0
    private var magSqSum = 0.0
    private var magCount = 0
    private var lastMagMeanUt = 0.0
    private var lastMagStdUt = 0.0
    private val magStdBySec = HashMap<Long, Double>()

    // Hardware step_detector tracking (for walking / interchange transfer detection)
    private val recentStepTimestampsNs = ArrayDeque<Long>()
    private var totalSteps = 0L
    private var latestElapsedNs = 0L

    // Completed 1-second buckets and smoothed series for causal rolling baseline
    private val buckets = ArrayList<SecBucket>()
    private val smoothed = ArrayList<Double>()
    private var nextEvalIdx = 0

    // Hysteresis dwell tracking
    private var inDwell = false
    private var dwellStartIdx = 0
    private var handlingHoldStreak = 0
    private var quietVibHoldStreak = 0
    private var magHighStreak = 0
    private var hasSeenMagnetometer = false
    private var pendingStop: DwellWindow? = null

    private var lastEnterTh = config.warmupEnterMps2
    private var lastExitTh = config.warmupExitMps2
    private var lastRoughnessRms = 0.0

    @Volatile
    var detectedStopCount: Int = 0
        private set

    @Volatile
    var liveSummary: LiveImuSummary = LiveImuSummary()
        private set

    val isCurrentlyStationary: Boolean
        get() = inDwell

    fun processBatch(samples: List<MotionSample>): List<DetectedStationEvent> {
        if (samples.isEmpty()) return emptyList()
        val emitted = mutableListOf<DetectedStationEvent>()
        for (sample in samples) {
            if (sample.elapsedRealtimeNs > latestElapsedNs) {
                latestElapsedNs = sample.elapsedRealtimeNs
            }
            when (sample.sensorType) {
                "step_detector" -> {
                    totalSteps++
                    recentStepTimestampsNs.addLast(sample.elapsedRealtimeNs)
                    pruneOldSteps(sample.elapsedRealtimeNs)
                    refreshLiveSummary(lastMeanMag = buckets.lastOrNull()?.meanMag ?: 0.0)
                }
                "gyroscope" -> ingestGyro(sample)
                "magnetometer" -> ingestMag(sample)
                "linear_acceleration" -> {
                    hasSeenLinearAccel = true
                    emitted.addAll(ingestVector(sample, sample.x.toDouble(), sample.y.toDouble(), sample.z.toDouble()))
                }
                "accelerometer" -> if (!hasSeenLinearAccel) {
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
        }
        return emitted
    }

    fun flush(): List<DetectedStationEvent> {
        val emitted = mutableListOf<DetectedStationEvent>()
        gyroSecIdx?.let { sec ->
            if (gyroCount > 0) {
                lastGyroMeanRadS = gyroMagSum / gyroCount
                gyroBySec[sec] = lastGyroMeanRadS
            }
        }
        magSecIdx?.let { sec ->
            if (magCount > 0) {
                val mean = magSum / magCount
                val variance = (magSqSum / magCount - mean * mean).coerceAtLeast(0.0)
                lastMagMeanUt = mean
                lastMagStdUt = sqrt(variance)
                magStdBySec[sec] = lastMagStdUt
            }
        }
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

    private fun pruneOldSteps(nowNs: Long) {
        while (recentStepTimestampsNs.isNotEmpty() && nowNs - recentStepTimestampsNs.peekFirst() > WALKING_WINDOW_NS) {
            recentStepTimestampsNs.removeFirst()
        }
    }

    private fun isWalkingAt(nowNs: Long): Boolean {
        pruneOldSteps(nowNs)
        return recentStepTimestampsNs.size >= WALKING_MIN_STEPS
    }

    private fun ingestGyro(sample: MotionSample) {
        val origin = originElapsedNs ?: sample.elapsedRealtimeNs.also { originElapsedNs = it }
        if (sample.elapsedRealtimeNs < origin) return
        val secIdx = (sample.elapsedRealtimeNs - origin) / 1_000_000_000L
        val mag = sqrt(
            sample.x.toDouble() * sample.x.toDouble() +
                sample.y.toDouble() * sample.y.toDouble() +
                sample.z.toDouble() * sample.z.toDouble()
        )
        val open = gyroSecIdx
        if (open == null) {
            gyroSecIdx = secIdx
            gyroMagSum = mag
            gyroCount = 1
        } else if (secIdx == open) {
            gyroMagSum += mag
            gyroCount++
        } else if (secIdx > open) {
            if (gyroCount > 0) {
                lastGyroMeanRadS = gyroMagSum / gyroCount
                gyroBySec[open] = lastGyroMeanRadS
                val cutoff = open - 60L
                if (gyroBySec.size > 120) gyroBySec.keys.removeAll { it < cutoff }
            }
            gyroSecIdx = secIdx
            gyroMagSum = mag
            gyroCount = 1
        }
    }

    private fun ingestMag(sample: MotionSample) {
        hasSeenMagnetometer = true
        val origin = originElapsedNs ?: sample.elapsedRealtimeNs.also { originElapsedNs = it }
        if (sample.elapsedRealtimeNs < origin) return
        val secIdx = (sample.elapsedRealtimeNs - origin) / 1_000_000_000L
        val mag = sqrt(
            sample.x.toDouble() * sample.x.toDouble() +
                sample.y.toDouble() * sample.y.toDouble() +
                sample.z.toDouble() * sample.z.toDouble()
        )
        val open = magSecIdx
        if (open == null) {
            magSecIdx = secIdx
            magSum = mag
            magSqSum = mag * mag
            magCount = 1
        } else if (secIdx == open) {
            magSum += mag
            magSqSum += mag * mag
            magCount++
        } else if (secIdx > open) {
            if (magCount > 0) {
                val mean = magSum / magCount
                val variance = (magSqSum / magCount - mean * mean).coerceAtLeast(0.0)
                lastMagMeanUt = mean
                lastMagStdUt = sqrt(variance)
                magStdBySec[open] = lastMagStdUt
                val cutoff = open - 60L
                if (magStdBySec.size > 120) magStdBySec.keys.removeAll { it < cutoff }
            }
            magSecIdx = secIdx
            magSum = mag
            magSqSum = mag * mag
            magCount = 1
        }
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
            curMagSqSum += mag * mag
            curCount++
        } else if (secIdx > openSec) {
            finalizeCurrentBucket()
            startNewBucket(secIdx, sample.utcEpochMs, sample.elapsedRealtimeNs, mag)
            val half = config.medianWindowSeconds / 2
            while (nextEvalIdx + half < buckets.size) {
                emitted.addAll(evaluateBucket(nextEvalIdx))
                nextEvalIdx++
            }
            buckets.lastOrNull()?.let { b ->
                lastRoughnessRms = b.stdMag
                refreshLiveSummary(lastMeanMag = b.meanMag)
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
        curMagSqSum = mag * mag
        curCount = 1
    }

    private fun finalizeCurrentBucket() {
        val sec = curSecIdx ?: return
        if (curCount > 0) {
            val mean = curMagSum / curCount
            val variance = (curMagSqSum / curCount - mean * mean).coerceAtLeast(0.0)
            val gyroVal = gyroBySec[sec] ?: if (gyroSecIdx == sec && gyroCount > 0) gyroMagSum / gyroCount else lastGyroMeanRadS
            val magStdVal = magStdBySec[sec] ?: if (magSecIdx == sec && magCount > 0) {
                val m = magSum / magCount
                sqrt((magSqSum / magCount - m * m).coerceAtLeast(0.0))
            } else {
                lastMagStdUt
            }
            val walkingBucket = isWalkingAt(curEndElapsedNs) ||
                (mean >= config.walkingAccelFallbackMps2 && gyroVal < config.handlingGyroThresholdRadS)
            val handlingBucket = !walkingBucket &&
                gyroVal >= config.handlingGyroThresholdRadS &&
                magStdVal < config.handlingMaxMagStdUt
            buckets.add(
                SecBucket(
                    secIdx = sec,
                    startUtcMs = curStartUtcMs,
                    startElapsedNs = curStartElapsedNs,
                    endUtcMs = curEndUtcMs,
                    endElapsedNs = curEndElapsedNs,
                    meanMag = mean,
                    stdMag = sqrt(variance),
                    gyroMean = gyroVal,
                    magStd = magStdVal,
                    isWalking = walkingBucket,
                    isHandling = handlingBucket
                )
            )
        }
        curSecIdx = null
        curCount = 0
        curMagSum = 0.0
        curMagSqSum = 0.0
    }

    private fun refreshLiveSummary(lastMeanMag: Double) {
        val walking = isWalkingAt(latestElapsedNs)
        val motionState = when {
            walking -> "WALKING / TRANSFER"
            lastGyroMeanRadS >= 0.40 -> "HANDLING"
            inDwell -> "STOPPED"
            lastMeanMag >= lastExitTh + 0.12 || lastMagStdUt >= 4.5 -> "ACCEL / BRAKE"
            else -> "CRUISING"
        }
        val roughLabel = when {
            lastRoughnessRms < 0.07 -> "Smooth"
            lastRoughnessRms < 0.16 -> "Moderate"
            else -> "Rough"
        }
        val magLabel = when {
            lastMagStdUt < 1.5 -> "Idle"
            lastMagStdUt < 4.5 -> "Cruising"
            else -> "Traction Surge"
        }
        liveSummary = LiveImuSummary(
            motionState = motionState,
            roughnessRmsMps2 = lastRoughnessRms,
            roughnessLabel = roughLabel,
            magFieldUt = lastMagMeanUt,
            magStdUt = lastMagStdUt,
            magTractionLabel = magLabel,
            stepCount = totalSteps
        )
    }

    private fun adaptiveThresholds(idx: Int): Pair<Double, Double> {
        val wLo = maxOf(0, idx - config.baselineWindowSeconds + 1)
        val nonWalking = ArrayList<Double>(idx - wLo + 1)
        for (k in wLo..idx) {
            if (!buckets[k].isWalking && !buckets[k].isHandling) {
                nonWalking.add(smoothed[k])
            }
        }
        val count = nonWalking.size
        if (count < config.warmupSeconds) {
            return config.warmupEnterMps2 to config.warmupExitMps2
        }
        nonWalking.sort()
        val p15 = nonWalking[(count * 0.15).toInt().coerceIn(0, count - 1)]
        val p75 = nonWalking[(count * 0.75).toInt().coerceIn(0, count - 1)]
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
        lastEnterTh = enterTh
        lastExitTh = exitTh

        val b = buckets[idx]
        val walkingNow = b.isWalking || isWalkingAt(b.endElapsedNs)
        val ms = b.magStd
        if (ms >= config.magDepartureSustainedStdUt && !b.isHandling) {
            magHighStreak++
        } else {
            magHighStreak = 0
        }
        val magSurgeDep = (ms >= config.magDepartureSingleStdUt && !b.isHandling) || magHighStreak >= 2
        val magActiveBraking = ms >= config.magBrakingBlockStdUt

        val emitted = mutableListOf<DetectedStationEvent>()
        if (!inDwell) {
            if (!walkingNow && !b.isHandling && !magActiveBraking && med <= enterTh) {
                inDwell = true
                dwellStartIdx = idx
                handlingHoldStreak = 0
                quietVibHoldStreak = 0
            }
        } else {
            val durSoFar = (b.endElapsedNs - buckets[dwellStartIdx].startElapsedNs) / 1e9
            if (b.isHandling) handlingHoldStreak++ else handlingHoldStreak = 0
            val quietVib = hasSeenMagnetometer &&
                !b.isHandling &&
                ms < config.quietMagMaxStdUt &&
                med <= exitTh + config.quietMagExitBoostMps2
            if (quietVib && med > exitTh) quietVibHoldStreak++ else quietVibHoldStreak = 0
            val accelExit = med > exitTh &&
                (!b.isHandling || handlingHoldStreak > config.maxHandlingHoldSeconds) &&
                (!quietVib || quietVibHoldStreak > config.maxQuietVibHoldSeconds)
            val shouldExit = walkingNow ||
                (durSoFar >= config.minDwellSeconds && magSurgeDep) ||
                accelExit
            if (shouldExit) {
                closeActiveDwell(idx - 1)?.let { emitted.addAll(acceptDwell(it)) }
                inDwell = false
                handlingHoldStreak = 0
                quietVibHoldStreak = 0
            }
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
