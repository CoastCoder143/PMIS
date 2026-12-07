package org.pmis.core

data class MrtLine(
    val lineCode: String,
    val lineName: String,
    val operator: String,
    val isCircular: Boolean,
    val hasBranches: Boolean,
    val operationalStatus: String
)

data class MrtStation(
    val stationId: String,
    val stationName: String,
    val stationCodes: String,
    val latitude: Double,
    val longitude: Double,
    val elevationType: String,
    val operationalStatus: String,
    val isInterchange: Boolean
)

data class MrtEdge(
    val lineCode: String,
    val branchName: String,
    val direction: String,
    val fromStationId: String,
    val toStationId: String,
    val distanceMeters: Double,
    val bearingDeg: Double
)

data class MrtMembership(
    val stationId: String,
    val lineCode: String,
    val stationCode: String,
    val sequenceIndex: Int?,
    val branchName: String
)

data class LocationSample(
    val obsId: Long = 0L,
    val utcEpochMs: Long,
    val elapsedRealtimeNs: Long,
    val fixElapsedNs: Long,
    val fixAgeS: Double,
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double?,
    val accuracyM: Double?,
    val verticalAccuracyM: Double?,
    val speedMps: Double?,
    val speedAccuracyMps: Double?,
    val bearingDeg: Double?,
    val bearingAccuracyDeg: Double?,
    val provider: String,
    val isFresh: Boolean,
    val isGnssAvailable: Boolean
)

data class MotionSample(
    val sensorType: String,
    val utcEpochMs: Long,
    val elapsedRealtimeNs: Long,
    val x: Float,
    val y: Float,
    val z: Float,
    val accuracyStatus: Int
)

data class WifiObservation(
    val utcEpochMs: Long,
    val elapsedRealtimeNs: Long,
    val bssid: String,
    val ssid: String?,
    val rssiDbm: Int,
    val frequencyMhz: Int?,
    val channelWidthMhz: Int?
)

data class CellObservation(
    val utcEpochMs: Long,
    val elapsedRealtimeNs: Long,
    val radioType: String,
    val isRegistered: Boolean,
    val mcc: String?,
    val mnc: String?,
    val ci: Long?,
    val pci: Int?,
    val tac: Int?,
    val earfcn: Int?,
    val rsrpDbm: Int?,
    val rsrqDb: Int?,
    val rssnrDb: Int?,
    val rssiDbm: Int?,
    val timingAdvance: Int?
) {
    /**
     * Rejects Android neighbor-cell placeholders (`ci == 0`, `tac == 65535`/`0`, or missing PLMN).
     */
    fun isValidForFingerprinting(): Boolean {
        val mccStr = mcc?.trim()
        val mncStr = mnc?.trim()
        if (mccStr.isNullOrBlank() || mncStr.isNullOrBlank() || mccStr == "000" || mncStr == "00") {
            return false
        }
        if (tac == 65535 || tac == 0) return false
        if (ci != null) return ci > 0L
        return isRegistered && pci != null && pci >= 0 && earfcn != null && earfcn >= 0
    }

    fun canonicalCellKey(): String? {
        if (!isValidForFingerprinting()) return null
        val mccStr = mcc!!.trim()
        val mncStr = mnc!!.trim()
        return when {
            ci != null && ci > 0L -> "$radioType:$mccStr:$mncStr:ci=$ci"
            pci != null && earfcn != null -> "$radioType:$mccStr:$mncStr:pci=$pci:earfcn=$earfcn"
            else -> null
        }
    }

    companion object {
        /** Validates a previously persisted cell fingerprint key before loading or matching. */
        fun isValidCellKey(key: String): Boolean {
            val parts = key.split(':')
            if (parts.size < 4) return false
            val mcc = parts[1].trim()
            val mnc = parts[2].trim()
            if (mcc.isBlank() || mnc.isBlank() || mcc == "000" || mnc == "00") return false
            val idPart = parts[3]
            return when {
                idPart.startsWith("ci=") -> (idPart.removePrefix("ci=").toLongOrNull() ?: 0L) > 0L
                idPart.startsWith("pci=") -> true
                else -> false
            }
        }
    }
}

data class WifiFingerprintEntry(
    val bssid: String,
    val stationId: String,
    val ssid: String?,
    val sampleCount: Int,
    val avgRssiDbm: Double,
    val maxRssiDbm: Int,
    val isMobileHotspot: Boolean
)

data class CellFingerprintEntry(
    val cellKey: String,
    val stationId: String,
    val radioType: String,
    val sampleCount: Int,
    val avgRsrpDbm: Double,
    val maxRsrpDbm: Int
)

enum class DetectionConfidence {
    CONFIRMED, HIGH, PROBABLE, AMBIGUOUS, MISSING
}

data class DetectedStationEvent(
    val eventId: Long = 0L,
    val stationId: String?,
    val eventType: String,
    val eventUtcMs: Long,
    val eventElapsedNs: Long,
    val timestampUncertaintyS: Double?,
    val detectionMethod: String,
    val supportingEvidenceJson: String,
    val confidenceLevel: DetectionConfidence,
    val confidenceScore: Double,
    val gpsAvailable: Boolean,
    val isManuallyConfirmed: Boolean = false,
    val algorithmVersion: String,
    val detectionStatus: String = "detected"
)
