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
    val magVecStdUt: Double = 0.0,
    val magDeltaUt: Double = 0.0,
    val magTractionLabel: String = "Idle",
    val stepCount: Long = 0L,
    val mlStopProbability: Double? = null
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
    private val config: ImuDwellConfig = ImuDwellConfig(),
    private val mlModel: ImuStopMlModel? = null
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
        val magMean: Double,
        val magStd: Double,
        val magVecStd: Double,
        val magDelta: Double,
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
    private var magXSum = 0.0
    private var magXSqSum = 0.0
    private var magYSum = 0.0
    private var magYSqSum = 0.0
    private var magZSum = 0.0
    private var magZSqSum = 0.0
    private var magCount = 0
    private var lastMagMeanUt = 0.0
    private var lastMagStdUt = 0.0
    private var lastMagVecStdUt = 0.0
    private var lastMagDeltaUt = 0.0
    private var hasCompletedMagSec = false
    private val magStdBySec = HashMap<Long, Double>()
    private val magVecStdBySec = HashMap<Long, Double>()
    private val magMeanBySec = HashMap<Long, Double>()

    // Hardware step_detector tracking (for walking / interchange transfer detection)
    private val recentStepTimestampsNs = ArrayDeque<Long>()
    private var totalSteps = 0L
    private var latestElapsedNs = 0L

    // Completed 1-second buckets and smoothed series for causal rolling baseline & ML classifier
    private val buckets = ArrayList<SecBucket>()
    private val smoothed = ArrayList<Double>()
    private val mlRawProbs = ArrayList<Double>()
    private val mlNonWalkMed5 = ArrayList<Double>()
    private val mlNonWalkStd5 = ArrayList<Double>()
    private val mlNonWalkMagStd5 = ArrayList<Double>()
    private val mlNonWalkMagVecStd5 = ArrayList<Double>()
    private val mlMed5History = ArrayList<Double>()
    private var lastMlStopProb: Double? = null
    private var nextEvalIdx = 0
    private var mlWalkStreakSec = 0
    private var mlLastWalkSecIdx = -999L
    private var mlHandlingHoldStreak = 0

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

    /**
     * Resets causal rolling quantiles when transferring between trains/lines (different rolling
     * stock has different vibration/traction signatures).
     */
    fun resetTrainBaseline() {
        mlNonWalkMed5.clear()
        mlNonWalkStd5.clear()
        mlNonWalkMagStd5.clear()
        mlNonWalkMagVecStd5.clear()
        mlMed5History.clear()
    }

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
                val magStd = if (magCount > 2) sqrt(variance) else 0.0
                val vecStd = computeMagVecStd(magCount, magXSum, magXSqSum, magYSum, magYSqSum, magZSum, magZSqSum)
                lastMagDeltaUt = if (hasCompletedMagSec) kotlin.math.abs(mean - lastMagMeanUt) else 0.0
                lastMagMeanUt = mean
                lastMagStdUt = magStd
                lastMagVecStdUt = vecStd
                hasCompletedMagSec = true
                magMeanBySec[sec] = lastMagMeanUt
                magStdBySec[sec] = lastMagStdUt
                magVecStdBySec[sec] = lastMagVecStdUt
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

    private fun stepsInWindow(nowNs: Long): Int {
        pruneOldSteps(nowNs)
        return recentStepTimestampsNs.size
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

    private fun computeMagVecStd(
        count: Int,
        xSum: Double,
        xSqSum: Double,
        ySum: Double,
        ySqSum: Double,
        zSum: Double,
        zSqSum: Double
    ): Double {
        if (count <= 2) return 0.0
        val mx = xSum / count
        val my = ySum / count
        val mz = zSum / count
        val vx = (xSqSum / count - mx * mx).coerceAtLeast(0.0)
        val vy = (ySqSum / count - my * my).coerceAtLeast(0.0)
        val vz = (zSqSum / count - mz * mz).coerceAtLeast(0.0)
        return sqrt((vx + vy + vz).coerceAtLeast(0.0))
    }

    private fun ingestMag(sample: MotionSample) {
        hasSeenMagnetometer = true
        val origin = originElapsedNs ?: sample.elapsedRealtimeNs.also { originElapsedNs = it }
        if (sample.elapsedRealtimeNs < origin) return
        val secIdx = (sample.elapsedRealtimeNs - origin) / 1_000_000_000L
        val mx = sample.x.toDouble()
        val my = sample.y.toDouble()
        val mz = sample.z.toDouble()
        val mag = sqrt(mx * mx + my * my + mz * mz)
        val open = magSecIdx
        if (open == null) {
            magSecIdx = secIdx
            magSum = mag
            magSqSum = mag * mag
            magXSum = mx
            magXSqSum = mx * mx
            magYSum = my
            magYSqSum = my * my
            magZSum = mz
            magZSqSum = mz * mz
            magCount = 1
        } else if (secIdx == open) {
            magSum += mag
            magSqSum += mag * mag
            magXSum += mx
            magXSqSum += mx * mx
            magYSum += my
            magYSqSum += my * my
            magZSum += mz
            magZSqSum += mz * mz
            magCount++
        } else if (secIdx > open) {
            if (magCount > 0) {
                val mean = magSum / magCount
                val variance = (magSqSum / magCount - mean * mean).coerceAtLeast(0.0)
                val magStd = if (magCount > 2) sqrt(variance) else 0.0
                val vecStd = computeMagVecStd(magCount, magXSum, magXSqSum, magYSum, magYSqSum, magZSum, magZSqSum)
                lastMagDeltaUt = if (hasCompletedMagSec) kotlin.math.abs(mean - lastMagMeanUt) else 0.0
                lastMagMeanUt = mean
                lastMagStdUt = magStd
                lastMagVecStdUt = vecStd
                hasCompletedMagSec = true
                magMeanBySec[open] = lastMagMeanUt
                magStdBySec[open] = lastMagStdUt
                magVecStdBySec[open] = lastMagVecStdUt
                val cutoff = open - 60L
                if (magStdBySec.size > 120) magStdBySec.keys.removeAll { it < cutoff }
                if (magVecStdBySec.size > 120) magVecStdBySec.keys.removeAll { it < cutoff }
                if (magMeanBySec.size > 120) magMeanBySec.keys.removeAll { it < cutoff }
            }
            magSecIdx = secIdx
            magSum = mag
            magSqSum = mag * mag
            magXSum = mx
            magXSqSum = mx * mx
            magYSum = my
            magYSqSum = my * my
            magZSum = mz
            magZSqSum = mz * mz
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
            val magMeanVal = magMeanBySec[sec] ?: if (magSecIdx == sec && magCount > 0) magSum / magCount else {
                if (hasSeenMagnetometer) lastMagMeanUt else 45.0
            }
            val magStdVal = magStdBySec[sec] ?: if (magSecIdx == sec && magCount > 0) {
                if (magCount > 2) {
                    val m = magSum / magCount
                    sqrt((magSqSum / magCount - m * m).coerceAtLeast(0.0))
                } else {
                    0.0
                }
            } else {
                lastMagStdUt
            }
            val magVecStdVal = magVecStdBySec[sec] ?: if (magSecIdx == sec && magCount > 0) {
                computeMagVecStd(magCount, magXSum, magXSqSum, magYSum, magYSqSum, magZSum, magZSqSum)
            } else {
                lastMagVecStdUt
            }
            val steps5s = stepsInWindow(curEndElapsedNs)
            val magDeltaVal = if (buckets.isNotEmpty()) kotlin.math.abs(magMeanVal - buckets.last().magMean) else 0.0
            if (steps5s >= WALKING_MIN_STEPS) {
                if (sec - mlLastWalkSecIdx > 30L) mlWalkStreakSec = 0
                mlWalkStreakSec++
                mlLastWalkSecIdx = sec
            } else if (mlWalkStreakSec >= 25 && (sec - mlLastWalkSecIdx) in 1L..3L) {
                resetTrainBaseline()
                mlWalkStreakSec = 0
            }
            val walkingBucket = steps5s >= WALKING_MIN_STEPS ||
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
                    magMean = magMeanVal,
                    magStd = magStdVal,
                    magVecStd = magVecStdVal,
                    magDelta = magDeltaVal,
                    isWalking = walkingBucket,
                    isHandling = handlingBucket
                )
            )
            if (mlModel != null) {
                val bIdx = buckets.size - 1
                val feat = buildCausalMlFeatures(bIdx, steps5s, walkingBucket, handlingBucket)
                val pStop = mlModel.predictStopProbability(feat)
                mlRawProbs.add(pStop)
                lastMlStopProb = pStop
            }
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
            lastMeanMag >= lastExitTh + 0.12 ||
                lastMagStdUt >= 4.0 ||
                lastMagVecStdUt >= 7.5 ||
                lastMagDeltaUt >= 12.0 -> "ACCEL / BRAKE"
            else -> "CRUISING"
        }
        val roughLabel = when {
            lastRoughnessRms < 0.07 -> "Smooth"
            lastRoughnessRms < 0.16 -> "Moderate"
            else -> "Rough"
        }
        val magLabel = when {
            lastMagStdUt >= 4.0 || lastMagVecStdUt >= 7.5 || lastMagDeltaUt >= 12.0 -> "Traction Surge"
            lastMagStdUt >= 1.4 || lastMagVecStdUt >= 3.0 || lastMagDeltaUt >= 3.5 -> "Cruising"
            else -> "Idle"
        }
        liveSummary = LiveImuSummary(
            motionState = motionState,
            roughnessRmsMps2 = lastRoughnessRms,
            roughnessLabel = roughLabel,
            magFieldUt = lastMagMeanUt,
            magStdUt = lastMagStdUt,
            magVecStdUt = lastMagVecStdUt,
            magDeltaUt = lastMagDeltaUt,
            magTractionLabel = magLabel,
            stepCount = totalSteps,
            mlStopProbability = lastMlStopProb
        )
    }

    private fun medianSlice(start: Int, endInclusive: Int, selector: (SecBucket) -> Double): Double {
        val len = endInclusive - start + 1
        val arr = DoubleArray(len) { k -> selector(buckets[start + k]) }
        arr.sort()
        val mid = len / 2
        return if (len % 2 == 1) arr[mid] else 0.5 * (arr[mid - 1] + arr[mid])
    }

    private fun percentileTrailing(list: List<Double>, q: Double): Double {
        val lo = maxOf(0, list.size - config.baselineWindowSeconds)
        val n = list.size - lo
        if (n <= 0) return 0.0
        if (n == 1) return list[lo]
        val arr = DoubleArray(n) { k -> list[lo + k] }
        arr.sort()
        val pos = q * (n - 1)
        val iLo = kotlin.math.floor(pos).toInt()
        val iHi = kotlin.math.ceil(pos).toInt()
        if (iLo == iHi) return arr[iLo]
        val frac = pos - iLo
        return arr[iLo] * (1.0 - frac) + arr[iHi] * frac
    }

    private fun buildCausalMlFeatures(
        idx: Int,
        steps5s: Int,
        isWalk: Boolean,
        isHand: Boolean
    ): DoubleArray {
        val lo5 = maxOf(0, idx - 4)
        val lo11 = maxOf(0, idx - 10)
        val lm5 = medianSlice(lo5, idx) { it.meanMag }
        val lm11 = medianSlice(lo11, idx) { it.meanMag }
        val ls5 = medianSlice(lo5, idx) { it.stdMag }
        var lmin5 = Double.POSITIVE_INFINITY
        var msMax5 = 0.0
        var mvsMax5 = 0.0
        for (k in lo5..idx) {
            val bk = buckets[k]
            if (bk.meanMag < lmin5) lmin5 = bk.meanMag
            if (bk.magStd > msMax5) msMax5 = bk.magStd
            if (bk.magVecStd > mvsMax5) mvsMax5 = bk.magVecStd
        }
        val gm5 = medianSlice(lo5, idx) { it.gyroMean }
        val ms5 = medianSlice(lo5, idx) { it.magStd }
        val mvs5 = medianSlice(lo5, idx) { it.magVecStd }
        val deltaStart = maxOf(1, idx - 4)
        var md5 = 0.0
        val mdMed5 = if (deltaStart <= idx) {
            val deltas = DoubleArray(idx - deltaStart + 1)
            for (k in deltaStart..idx) {
                val d = kotlin.math.abs(buckets[k].magMean - buckets[k - 1].magMean)
                deltas[k - deltaStart] = d
                if (d > md5) md5 = d
            }
            deltas.sort()
            val mid = deltas.size / 2
            if (deltas.size % 2 == 1) deltas[mid] else 0.5 * (deltas[mid - 1] + deltas[mid])
        } else {
            0.0
        }

        if (!isWalk && !isHand) {
            mlNonWalkMed5.add(lm5)
            mlNonWalkStd5.add(ls5)
            mlNonWalkMagStd5.add(ms5)
            mlNonWalkMagVecStd5.add(mvs5)
            if (mlNonWalkMed5.size > 480) {
                mlNonWalkMed5.removeAt(0)
                mlNonWalkStd5.removeAt(0)
                mlNonWalkMagStd5.removeAt(0)
                mlNonWalkMagVecStd5.removeAt(0)
            }
        }
        val p15: Double
        val p75: Double
        val sp75: Double
        val mp75: Double
        val mvp75: Double
        if (mlNonWalkMed5.size >= 30) {
            p15 = percentileTrailing(mlNonWalkMed5, 0.15)
            p75 = percentileTrailing(mlNonWalkMed5, 0.75)
            sp75 = percentileTrailing(mlNonWalkStd5, 0.75)
            mp75 = percentileTrailing(mlNonWalkMagStd5, 0.75)
            mvp75 = percentileTrailing(mlNonWalkMagVecStd5, 0.75)
        } else {
            p15 = 0.12
            p75 = 0.38
            sp75 = 0.20
            mp75 = 2.5
            mvp75 = 4.5
        }
        val prev5 = if (mlMed5History.size >= 5) mlMed5History[mlMed5History.size - 5] else lm5
        mlMed5History.add(lm5)
        if (mlMed5History.size > 16) mlMed5History.removeAt(0)

        return doubleArrayOf(
            (lm5 - p15) / maxOf(0.05, p75 - p15),
            lm5 / maxOf(0.05, p75),
            (lm11 - p15) / maxOf(0.05, p75 - p15),
            lm5,
            ls5 / maxOf(0.03, sp75),
            lmin5 / maxOf(0.05, p75),
            (lm5 - prev5) / maxOf(0.05, p75),
            gm5,
            if (isHand) 1.0 else 0.0,
            ms5,
            msMax5,
            ms5 / maxOf(0.5, mp75),
            md5,
            steps5s.toDouble(),
            mvs5,
            mvsMax5,
            mvs5 / maxOf(0.5, mvp75),
            mdMed5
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
        val emitted = mutableListOf<DetectedStationEvent>()

        if (mlModel != null && idx < mlRawProbs.size) {
            val pLo = maxOf(0, idx - half)
            val pHi = minOf(mlRawProbs.size - 1, idx + half)
            val pWin = DoubleArray(pHi - pLo + 1) { k -> mlRawProbs[pLo + k] }
            pWin.sort()
            val pSmooth = if (pWin.size % 2 == 1) pWin[pWin.size / 2] else 0.5 * (pWin[pWin.size / 2 - 1] + pWin[pWin.size / 2])

            if (!inDwell) {
                if (!walkingNow && pSmooth >= mlModel.enterProb) {
                    inDwell = true
                    dwellStartIdx = idx
                    handlingHoldStreak = 0
                    quietVibHoldStreak = 0
                    mlHandlingHoldStreak = 0
                }
            } else {
                val lo5 = maxOf(0, idx - 4)
                val recentGyroMed = medianSlice(lo5, idx) { it.gyroMean }
                val recentMagMed = medianSlice(lo5, idx) { it.magStd }
                var anyHandling5 = false
                for (k in lo5..idx) {
                    if (buckets[k].isHandling) {
                        anyHandling5 = true
                        break
                    }
                }
                val recentHandling = anyHandling5 || recentGyroMed >= 0.22
                val motorStillIdle = b.magStd < 3.5 && recentMagMed < 2.8
                val holdAcrossHandling = !walkingNow &&
                    pSmooth < mlModel.exitProb &&
                    recentHandling &&
                    motorStillIdle &&
                    mlHandlingHoldStreak < 12
                if (holdAcrossHandling) {
                    mlHandlingHoldStreak++
                } else {
                    mlHandlingHoldStreak = 0
                    if (walkingNow || pSmooth < mlModel.exitProb) {
                        closeActiveDwell(idx - 1)?.let { emitted.addAll(acceptDwell(it)) }
                        inDwell = false
                        handlingHoldStreak = 0
                        quietVibHoldStreak = 0
                    }
                }
            }

            val pending = pendingStop
            if (pending != null && !inDwell) {
                val gapS = buckets[idx].secIdx - pending.endSecIdx
                if (gapS >= mlModel.mergeGapSeconds) {
                    emitted.addAll(emitDwellEvents(pending))
                    pendingStop = null
                }
            }
            return emitted
        }

        val ms = b.magStd
        if (ms >= config.magDepartureSustainedStdUt && !b.isHandling) {
            magHighStreak++
        } else {
            magHighStreak = 0
        }
        val magSurgeDep = (ms >= config.magDepartureSingleStdUt && !b.isHandling) || magHighStreak >= 2
        val magActiveBraking = ms >= config.magBrakingBlockStdUt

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
        val minS = mlModel?.minDwellSeconds ?: config.minDwellSeconds
        var sIdx = dwellStartIdx
        var eIdx = endIdx
        if ((buckets[eIdx].endElapsedNs - buckets[sIdx].startElapsedNs) / 1_000_000_000.0 < minS) return null

        if (mlModel != null && eIdx < mlRawProbs.size && (eIdx - sIdx) >= minS) {
            val maxS = minOf(eIdx - minS, sIdx + 24)
            for (k in sIdx..maxS) {
                val wEnd = minOf(eIdx, k + 2)
                val wLen = wEnd - k + 1
                var hasBrake = false
                var dmSum = 0.0
                for (j in k..wEnd) {
                    val bj = buckets[j]
                    dmSum += bj.magDelta
                    if (bj.magStd >= 3.2 || bj.magVecStd >= 6.0 || bj.magDelta >= 7.5) {
                        hasBrake = true
                    }
                }
                val meanDm = dmSum / wLen
                if (mlRawProbs[k] >= 0.65 && !hasBrake && meanDm < 4.5 && buckets[k].meanMag < 0.24) {
                    sIdx = k
                    break
                }
            }
            val minE = maxOf(sIdx + minS, eIdx - 12)
            while (eIdx > minE) {
                val be = buckets[eIdx]
                val magLaunch = be.magStd >= 3.2 || be.magVecStd >= 6.0 || be.magDelta >= 7.5
                if (mlRawProbs[eIdx] < 0.72 && (magLaunch || be.meanMag >= 0.24)) {
                    eIdx--
                } else {
                    break
                }
            }
        }

        val first = buckets[sIdx]
        val last = buckets[eIdx]
        val durS = (last.endElapsedNs - first.startElapsedNs) / 1_000_000_000.0
        if (durS < minS) return null
        var sum = 0.0
        for (i in sIdx..eIdx) sum += buckets[i].meanMag
        return DwellWindow(
            startSecIdx = first.secIdx,
            endSecIdx = last.secIdx,
            startUtcMs = first.startUtcMs,
            startElapsedNs = first.startElapsedNs,
            endUtcMs = last.endUtcMs,
            endElapsedNs = last.endElapsedNs,
            magSum = sum,
            bucketCount = eIdx - sIdx + 1
        )
    }

    private fun acceptDwell(dwell: DwellWindow): List<DetectedStationEvent> {
        val prev = pendingStop
        if (prev == null) {
            pendingStop = dwell
            return emptyList()
        }
        val gapS = dwell.startSecIdx - prev.endSecIdx
        val mergeS = mlModel?.mergeGapSeconds ?: config.mergeGapSeconds
        if (gapS < mergeS) {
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
        val algoVer = mlModel?.modelVersion ?: ALGORITHM_VERSION
        val method = if (mlModel != null) "imu_ml_gbdt_hysteresis" else DETECTION_METHOD
        val evidence = String.format(
            Locale.US,
            """{"dwell_s":%.2f,"mean_linear_accel_mps2":%.3f,"stop_index":%d,"mode":"%s"}""",
            dwellS,
            meanAccel,
            detectedStopCount,
            if (mlModel != null) "ml_gbdt" else "heuristic"
        )
        return listOf(
            DetectedStationEvent(
                stationId = null,
                eventType = "imu_stop_arrival",
                eventUtcMs = dwell.startUtcMs,
                eventElapsedNs = dwell.startElapsedNs,
                timestampUncertaintyS = 2.0,
                detectionMethod = method,
                supportingEvidenceJson = evidence,
                confidenceLevel = DetectionConfidence.PROBABLE,
                confidenceScore = if (mlModel != null) 0.78 else 0.70,
                gpsAvailable = false,
                algorithmVersion = algoVer
            ),
            DetectedStationEvent(
                stationId = null,
                eventType = "imu_stop_departure",
                eventUtcMs = dwell.endUtcMs,
                eventElapsedNs = dwell.endElapsedNs,
                timestampUncertaintyS = 2.0,
                detectionMethod = method,
                supportingEvidenceJson = evidence,
                confidenceLevel = DetectionConfidence.PROBABLE,
                confidenceScore = if (mlModel != null) 0.78 else 0.70,
                gpsAvailable = false,
                algorithmVersion = algoVer
            )
        )
    }
}
