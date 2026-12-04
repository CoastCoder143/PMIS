package org.pmis.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Dual-clock timestamp pairing wall-clock UTC with monotonic elapsedRealtimeNanos.
 * All duration calculations MUST use elapsedRealtimeNs rather than utcEpochMs.
 */
data class DualTimestamp(
    val utcEpochMs: Long,
    val elapsedRealtimeNs: Long
) {
    companion object {
        private val SGT_ZONE: ZoneId = ZoneId.of("Asia/Singapore")
        private val SGT_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(SGT_ZONE)

        fun durationSeconds(startElapsedNs: Long, endElapsedNs: Long): Double? {
            if (endElapsedNs < startElapsedNs) return null
            return (endElapsedNs - startElapsedNs) / 1_000_000_000.0
        }

        fun formatSgt(utcEpochMs: Long): String {
            return SGT_FORMATTER.format(Instant.ofEpochMilli(utcEpochMs))
        }
    }
}
