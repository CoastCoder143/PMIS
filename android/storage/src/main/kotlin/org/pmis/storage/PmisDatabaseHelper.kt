package org.pmis.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.pmis.core.DetectedStationEvent
import org.pmis.core.LocationSample
import org.pmis.core.MotionSample
import java.time.Instant

/**
 * Local SQLite WAL persistence matching PMIS desktop schema (schema_version 1.0.0).
 */
class PmisDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "pmis_local.pmis.sqlite"
        const val DB_VERSION = 1
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS schema_version (
                version TEXT PRIMARY KEY,
                applied_at_utc TEXT NOT NULL,
                notes TEXT
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                manufacturer TEXT,
                model TEXT,
                device_codename TEXT,
                android_release TEXT,
                sdk_int INTEGER,
                is_synthetic INTEGER NOT NULL DEFAULT 0,
                created_at_utc TEXT NOT NULL
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS journeys (
                journey_id TEXT PRIMARY KEY,
                device_id TEXT NOT NULL,
                line_code TEXT,
                direction_hint TEXT,
                boarding_station_id TEXT,
                mode TEXT NOT NULL,
                status TEXT NOT NULL,
                is_synthetic INTEGER NOT NULL DEFAULT 0,
                start_utc_ms INTEGER NOT NULL,
                start_elapsed_ns INTEGER NOT NULL,
                end_utc_ms INTEGER,
                end_elapsed_ns INTEGER,
                notes TEXT,
                FOREIGN KEY (device_id) REFERENCES devices(device_id)
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS location_observations (
                obs_id INTEGER PRIMARY KEY AUTOINCREMENT,
                journey_id TEXT NOT NULL,
                utc_epoch_ms INTEGER NOT NULL,
                elapsed_realtime_ns INTEGER NOT NULL,
                fix_elapsed_ns INTEGER,
                fix_age_s REAL,
                latitude REAL NOT NULL,
                longitude REAL NOT NULL,
                altitude_m REAL,
                accuracy_m REAL,
                vertical_accuracy_m REAL,
                speed_mps REAL,
                speed_accuracy_mps REAL,
                bearing_deg REAL,
                bearing_accuracy_deg REAL,
                provider TEXT NOT NULL,
                is_fresh INTEGER NOT NULL DEFAULT 1,
                is_gnss_available INTEGER NOT NULL DEFAULT 1,
                FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS motion_observations (
                motion_id INTEGER PRIMARY KEY AUTOINCREMENT,
                journey_id TEXT NOT NULL,
                sensor_type TEXT NOT NULL,
                utc_epoch_ms INTEGER NOT NULL,
                elapsed_realtime_ns INTEGER NOT NULL,
                x REAL NOT NULL,
                y REAL NOT NULL,
                z REAL NOT NULL,
                accuracy_status INTEGER,
                FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS system_telemetry (
                telemetry_id INTEGER PRIMARY KEY AUTOINCREMENT,
                journey_id TEXT NOT NULL,
                utc_epoch_ms INTEGER NOT NULL,
                elapsed_realtime_ns INTEGER NOT NULL,
                battery_pct REAL,
                device_temp_c REAL,
                avail_mem_mb REAL,
                avail_storage_mb REAL,
                dropped_samples INTEGER DEFAULT 0,
                lifecycle_event TEXT,
                notes TEXT,
                FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS detected_events (
                event_id INTEGER PRIMARY KEY AUTOINCREMENT,
                journey_id TEXT NOT NULL,
                algorithm_version TEXT NOT NULL,
                station_id TEXT,
                event_type TEXT NOT NULL,
                event_utc_ms INTEGER,
                event_elapsed_ns INTEGER NOT NULL,
                timestamp_uncertainty_s REAL,
                detection_method TEXT NOT NULL,
                supporting_evidence_json TEXT NOT NULL,
                confidence_level TEXT NOT NULL,
                confidence_score REAL,
                gps_available INTEGER NOT NULL,
                is_manually_confirmed INTEGER NOT NULL DEFAULT 0,
                detection_status TEXT NOT NULL,
                FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS manual_confirmations (
                confirmation_id INTEGER PRIMARY KEY AUTOINCREMENT,
                journey_id TEXT NOT NULL,
                target_event_id INTEGER,
                original_station_id TEXT,
                confirmed_station_id TEXT,
                confirmed_event_type TEXT NOT NULL,
                confirmed_utc_ms INTEGER NOT NULL,
                confirmed_elapsed_ns INTEGER NOT NULL,
                created_at_utc TEXT NOT NULL,
                notes TEXT,
                FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE
            );
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_loc_j_t ON location_observations(journey_id, elapsed_realtime_ns);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mot_j_t ON motion_observations(journey_id, elapsed_realtime_ns);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_evt_j_t ON detected_events(journey_id, event_elapsed_ns);")
        db.execSQL(
            "INSERT OR IGNORE INTO schema_version VALUES ('1.0.0', ?, 'Android MVP schema');",
            arrayOf(Instant.now().toString())
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Explicit future migrations go here without dropping user observations.
    }

    fun ensureDeviceRegistered(
        deviceId: String,
        manufacturer: String,
        model: String,
        codename: String,
        androidRelease: String,
        sdkInt: Int
    ) {
        val cv = ContentValues().apply {
            put("device_id", deviceId)
            put("manufacturer", manufacturer)
            put("model", model)
            put("device_codename", codename)
            put("android_release", androidRelease)
            put("sdk_int", sdkInt)
            put("is_synthetic", 0)
            put("created_at_utc", Instant.now().toString())
        }
        writableDatabase.insertWithOnConflict("devices", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun startJourney(
        journeyId: String,
        deviceId: String,
        lineCode: String,
        directionHint: String?,
        boardingStationId: String?,
        mode: String,
        startUtcMs: Long,
        startElapsedNs: Long
    ) {
        val cv = ContentValues().apply {
            put("journey_id", journeyId)
            put("device_id", deviceId)
            put("line_code", lineCode)
            put("direction_hint", directionHint)
            put("boarding_station_id", boardingStationId)
            put("mode", mode)
            put("status", "recording")
            put("is_synthetic", 0)
            put("start_utc_ms", startUtcMs)
            put("start_elapsed_ns", startElapsedNs)
        }
        writableDatabase.insertOrThrow("journeys", null, cv)
    }

    fun stopJourney(journeyId: String, endUtcMs: Long, endElapsedNs: Long) {
        val cv = ContentValues().apply {
            put("end_utc_ms", endUtcMs)
            put("end_elapsed_ns", endElapsedNs)
            put("status", "completed")
        }
        writableDatabase.update("journeys", cv, "journey_id = ?", arrayOf(journeyId))
    }

    fun recoverInterruptedJourneys(): Int {
        val db = writableDatabase
        var recovered = 0
        db.beginTransaction()
        try {
            db.rawQuery("SELECT journey_id FROM journeys WHERE status = 'recording'", null).use { c ->
                while (c.moveToNext()) {
                    val jid = c.getString(0)
                    val cv = ContentValues().apply { put("status", "recovered") }
                    db.update("journeys", cv, "journey_id = ?", arrayOf(jid))
                    recovered++
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return recovered
    }

    fun insertLocation(journeyId: String, sample: LocationSample) {
        val cv = ContentValues().apply {
            put("journey_id", journeyId)
            put("utc_epoch_ms", sample.utcEpochMs)
            put("elapsed_realtime_ns", sample.elapsedRealtimeNs)
            put("fix_elapsed_ns", sample.fixElapsedNs)
            put("fix_age_s", sample.fixAgeS)
            put("latitude", sample.latitude)
            put("longitude", sample.longitude)
            sample.altitudeM?.let { put("altitude_m", it) }
            sample.accuracyM?.let { put("accuracy_m", it) }
            sample.verticalAccuracyM?.let { put("vertical_accuracy_m", it) }
            sample.speedMps?.let { put("speed_mps", it) }
            sample.speedAccuracyMps?.let { put("speed_accuracy_mps", it) }
            sample.bearingDeg?.let { put("bearing_deg", it) }
            sample.bearingAccuracyDeg?.let { put("bearing_accuracy_deg", it) }
            put("provider", sample.provider)
            put("is_fresh", if (sample.isFresh) 1 else 0)
            put("is_gnss_available", if (sample.isGnssAvailable) 1 else 0)
        }
        writableDatabase.insert("location_observations", null, cv)
    }

    fun insertMotionBatch(journeyId: String, samples: List<MotionSample>) {
        if (samples.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (s in samples) {
                val cv = ContentValues().apply {
                    put("journey_id", journeyId)
                    put("sensor_type", s.sensorType)
                    put("utc_epoch_ms", s.utcEpochMs)
                    put("elapsed_realtime_ns", s.elapsedRealtimeNs)
                    put("x", s.x.toDouble())
                    put("y", s.y.toDouble())
                    put("z", s.z.toDouble())
                    put("accuracy_status", s.accuracyStatus)
                }
                db.insert("motion_observations", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun insertEvents(journeyId: String, events: List<DetectedStationEvent>) {
        if (events.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (ev in events) {
                val cv = ContentValues().apply {
                    put("journey_id", journeyId)
                    put("algorithm_version", ev.algorithmVersion)
                    put("station_id", ev.stationId)
                    put("event_type", ev.eventType)
                    put("event_utc_ms", ev.eventUtcMs)
                    put("event_elapsed_ns", ev.eventElapsedNs)
                    ev.timestampUncertaintyS?.let { put("timestamp_uncertainty_s", it) }
                    put("detection_method", ev.detectionMethod)
                    put("supporting_evidence_json", ev.supportingEvidenceJson)
                    put("confidence_level", ev.confidenceLevel.name.lowercase())
                    put("confidence_score", ev.confidenceScore)
                    put("gps_available", if (ev.gpsAvailable) 1 else 0)
                    put("is_manually_confirmed", if (ev.isManuallyConfirmed) 1 else 0)
                    put("detection_status", ev.detectionStatus)
                }
                db.insert("detected_events", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun insertTelemetry(
        journeyId: String,
        utcMs: Long,
        elapsedNs: Long,
        batteryPct: Float?,
        tempC: Float?,
        availMemMb: Float?,
        availStorageMb: Float?,
        droppedSamples: Int,
        lifecycleEvent: String?,
        notes: String? = null
    ) {
        val cv = ContentValues().apply {
            put("journey_id", journeyId)
            put("utc_epoch_ms", utcMs)
            put("elapsed_realtime_ns", elapsedNs)
            batteryPct?.let { put("battery_pct", it.toDouble()) }
            tempC?.let { put("device_temp_c", it.toDouble()) }
            availMemMb?.let { put("avail_mem_mb", it.toDouble()) }
            availStorageMb?.let { put("avail_storage_mb", it.toDouble()) }
            put("dropped_samples", droppedSamples)
            put("lifecycle_event", lifecycleEvent)
            put("notes", notes)
        }
        writableDatabase.insert("system_telemetry", null, cv)
    }

    fun recordManualConfirmation(
        journeyId: String,
        stationId: String?,
        eventType: String,
        utcMs: Long,
        elapsedNs: Long,
        notes: String? = null
    ) {
        val cv = ContentValues().apply {
            put("journey_id", journeyId)
            put("confirmed_station_id", stationId)
            put("confirmed_event_type", eventType)
            put("confirmed_utc_ms", utcMs)
            put("confirmed_elapsed_ns", elapsedNs)
            put("created_at_utc", Instant.now().toString())
            put("notes", notes)
        }
        writableDatabase.insert("manual_confirmations", null, cv)
    }

    fun listJourneyIds(): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT journey_id FROM journeys ORDER BY start_utc_ms DESC",
            null
        ).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun deleteJourney(journeyId: String) {
        writableDatabase.delete("journeys", "journey_id = ?", arrayOf(journeyId))
    }

    fun deleteAllData() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("journeys", null, null)
            db.delete("devices", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
