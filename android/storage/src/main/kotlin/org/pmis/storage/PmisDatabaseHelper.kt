package org.pmis.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.pmis.core.CellFingerprintEntry
import org.pmis.core.CellObservation
import org.pmis.core.DetectedStationEvent
import org.pmis.core.LocationSample
import org.pmis.core.MotionSample
import org.pmis.core.WifiFingerprintEntry
import org.pmis.core.WifiObservation
import org.json.JSONArray
import org.json.JSONObject
import org.pmis.modules.mrt.RadioStationFingerprinter
import java.time.Instant
import java.util.Locale

/**
 * Local SQLite WAL persistence matching PMIS desktop schema (schema_version 2.0.0).
 */
class PmisDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "pmis_local.pmis.sqlite"
        const val DB_VERSION = 2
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
        createRadioTablesV2(db)
    }

    private fun createRadioTablesV2(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wifi_observations (
                wifi_id INTEGER PRIMARY KEY AUTOINCREMENT,
                journey_id TEXT NOT NULL,
                utc_epoch_ms INTEGER NOT NULL,
                elapsed_realtime_ns INTEGER NOT NULL,
                bssid TEXT NOT NULL,
                ssid TEXT,
                rssi_dbm INTEGER NOT NULL,
                frequency_mhz INTEGER,
                channel_width_mhz INTEGER,
                FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cell_observations (
                cell_id INTEGER PRIMARY KEY AUTOINCREMENT,
                journey_id TEXT NOT NULL,
                utc_epoch_ms INTEGER NOT NULL,
                elapsed_realtime_ns INTEGER NOT NULL,
                radio_type TEXT NOT NULL,
                is_registered INTEGER NOT NULL DEFAULT 0,
                mcc TEXT,
                mnc TEXT,
                ci INTEGER,
                pci INTEGER,
                tac INTEGER,
                earfcn INTEGER,
                rsrp_dbm INTEGER,
                rsrq_db INTEGER,
                rssnr_db INTEGER,
                rssi_dbm INTEGER,
                timing_advance INTEGER,
                FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS station_wifi_fingerprints (
                bssid TEXT NOT NULL,
                station_id TEXT NOT NULL,
                ssid TEXT,
                sample_count INTEGER NOT NULL DEFAULT 1,
                avg_rssi_dbm REAL NOT NULL,
                max_rssi_dbm INTEGER NOT NULL,
                first_seen_utc_ms INTEGER NOT NULL,
                last_seen_utc_ms INTEGER NOT NULL,
                is_mobile_hotspot INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (bssid, station_id)
            );
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS station_cell_fingerprints (
                cell_key TEXT NOT NULL,
                station_id TEXT NOT NULL,
                radio_type TEXT NOT NULL,
                mcc TEXT,
                mnc TEXT,
                ci INTEGER,
                pci INTEGER,
                tac INTEGER,
                earfcn INTEGER,
                sample_count INTEGER NOT NULL DEFAULT 1,
                avg_rsrp_dbm REAL NOT NULL,
                max_rsrp_dbm INTEGER NOT NULL,
                first_seen_utc_ms INTEGER NOT NULL,
                last_seen_utc_ms INTEGER NOT NULL,
                PRIMARY KEY (cell_key, station_id)
            );
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_wifi_j_t ON wifi_observations(journey_id, elapsed_realtime_ns);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cell_j_t ON cell_observations(journey_id, elapsed_realtime_ns);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_wifi_fp_bssid ON station_wifi_fingerprints(bssid);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cell_fp_key ON station_cell_fingerprints(cell_key);")
        db.execSQL(
            "INSERT OR IGNORE INTO schema_version VALUES ('2.0.0', ?, 'Added passive Wi-Fi, Cellular CellInfo, and self-learning station fingerprint tables');",
            arrayOf(Instant.now().toString())
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createRadioTablesV2(db)
        }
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

    fun insertWifiBatch(journeyId: String, samples: List<WifiObservation>) {
        if (samples.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (w in samples) {
                val cv = ContentValues().apply {
                    put("journey_id", journeyId)
                    put("utc_epoch_ms", w.utcEpochMs)
                    put("elapsed_realtime_ns", w.elapsedRealtimeNs)
                    put("bssid", w.bssid)
                    w.ssid?.let { put("ssid", it) }
                    put("rssi_dbm", w.rssiDbm)
                    w.frequencyMhz?.let { put("frequency_mhz", it) }
                    w.channelWidthMhz?.let { put("channel_width_mhz", it) }
                }
                db.insert("wifi_observations", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun insertCellBatch(journeyId: String, samples: List<CellObservation>) {
        if (samples.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (c in samples) {
                val cv = ContentValues().apply {
                    put("journey_id", journeyId)
                    put("utc_epoch_ms", c.utcEpochMs)
                    put("elapsed_realtime_ns", c.elapsedRealtimeNs)
                    put("radio_type", c.radioType)
                    put("is_registered", if (c.isRegistered) 1 else 0)
                    c.mcc?.let { put("mcc", it) }
                    c.mnc?.let { put("mnc", it) }
                    c.ci?.let { put("ci", it) }
                    c.pci?.let { put("pci", it) }
                    c.tac?.let { put("tac", it) }
                    c.earfcn?.let { put("earfcn", it) }
                    c.rsrpDbm?.let { put("rsrp_dbm", it) }
                    c.rsrqDb?.let { put("rsrq_db", it) }
                    c.rssnrDb?.let { put("rssnr_db", it) }
                    c.rssiDbm?.let { put("rssi_dbm", it) }
                    c.timingAdvance?.let { put("timing_advance", it) }
                }
                db.insert("cell_observations", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsertWifiFingerprints(stationId: String, observations: List<WifiObservation>) {
        val clean = observations.filter { !RadioStationFingerprinter.isExcludedWifiAp(it.bssid, it.ssid) }
        if (clean.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val byBssid = clean.groupBy { it.bssid.lowercase(Locale.US) }
            for ((bssid, obsList) in byBssid) {
                val ssid = obsList.firstNotNullOfOrNull { it.ssid?.takeIf { s -> s.isNotBlank() } }
                val batchAvg = obsList.map { it.rssiDbm }.average()
                val batchMax = obsList.maxOf { it.rssiDbm }
                val nowUtc = obsList.maxOf { it.utcEpochMs }

                var existingCount = 0
                var existingAvg = 0.0
                var existingMax = -120
                var existingFirst = nowUtc
                var existingHotspot = 0
                db.rawQuery(
                    "SELECT sample_count, avg_rssi_dbm, max_rssi_dbm, first_seen_utc_ms, is_mobile_hotspot FROM station_wifi_fingerprints WHERE bssid = ? AND station_id = ?",
                    arrayOf(bssid, stationId)
                ).use { cur ->
                    if (cur.moveToFirst()) {
                        existingCount = cur.getInt(0)
                        existingAvg = cur.getDouble(1)
                        existingMax = cur.getInt(2)
                        existingFirst = cur.getLong(3)
                        existingHotspot = cur.getInt(4)
                    }
                }
                val newCount = existingCount + 1
                val newAvg = if (existingCount == 0) batchAvg else ((existingAvg * existingCount) + batchAvg) / newCount
                val newMax = maxOf(existingMax, batchMax)
                val cv = ContentValues().apply {
                    put("bssid", bssid)
                    put("station_id", stationId)
                    ssid?.let { put("ssid", it) }
                    put("sample_count", newCount)
                    put("avg_rssi_dbm", newAvg)
                    put("max_rssi_dbm", newMax)
                    put("first_seen_utc_ms", existingFirst)
                    put("last_seen_utc_ms", nowUtc)
                    put("is_mobile_hotspot", existingHotspot)
                }
                db.insertWithOnConflict("station_wifi_fingerprints", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

                // Auto-flag BSSIDs seen across multiple distinct stations as mobile hotspots / train APs
                db.rawQuery(
                    "SELECT COUNT(DISTINCT station_id) FROM station_wifi_fingerprints WHERE bssid = ?",
                    arrayOf(bssid)
                ).use { cur ->
                    if (cur.moveToFirst() && cur.getInt(0) >= 2) {
                        val flag = ContentValues().apply { put("is_mobile_hotspot", 1) }
                        db.update("station_wifi_fingerprints", flag, "bssid = ?", arrayOf(bssid))
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsertCellFingerprints(stationId: String, observations: List<CellObservation>) {
        if (observations.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val keyed = observations.mapNotNull { obs ->
                val key = obs.canonicalCellKey() ?: return@mapNotNull null
                key to obs
            }.groupBy({ it.first }, { it.second })
            if (keyed.isEmpty()) return

            for ((cellKey, obsList) in keyed) {
                val rep = obsList.first()
                val rsrps = obsList.mapNotNull { it.rsrpDbm ?: it.rssiDbm }
                val batchAvg = if (rsrps.isNotEmpty()) rsrps.average() else -110.0
                val batchMax = rsrps.maxOrNull() ?: -110
                val nowUtc = obsList.maxOf { it.utcEpochMs }

                var existingCount = 0
                var existingAvg = 0.0
                var existingMax = -140
                var existingFirst = nowUtc
                db.rawQuery(
                    "SELECT sample_count, avg_rsrp_dbm, max_rsrp_dbm, first_seen_utc_ms FROM station_cell_fingerprints WHERE cell_key = ? AND station_id = ?",
                    arrayOf(cellKey, stationId)
                ).use { cur ->
                    if (cur.moveToFirst()) {
                        existingCount = cur.getInt(0)
                        existingAvg = cur.getDouble(1)
                        existingMax = cur.getInt(2)
                        existingFirst = cur.getLong(3)
                    }
                }
                val newCount = existingCount + 1
                val newAvg = if (existingCount == 0) batchAvg else ((existingAvg * existingCount) + batchAvg) / newCount
                val newMax = maxOf(existingMax, batchMax)
                val cv = ContentValues().apply {
                    put("cell_key", cellKey)
                    put("station_id", stationId)
                    put("radio_type", rep.radioType)
                    rep.mcc?.let { put("mcc", it) }
                    rep.mnc?.let { put("mnc", it) }
                    rep.ci?.let { put("ci", it) }
                    rep.pci?.let { put("pci", it) }
                    rep.tac?.let { put("tac", it) }
                    rep.earfcn?.let { put("earfcn", it) }
                    put("sample_count", newCount)
                    put("avg_rsrp_dbm", newAvg)
                    put("max_rsrp_dbm", newMax)
                    put("first_seen_utc_ms", existingFirst)
                    put("last_seen_utc_ms", nowUtc)
                }
                db.insertWithOnConflict("station_cell_fingerprints", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun loadWifiFingerprints(): List<WifiFingerprintEntry> {
        val out = mutableListOf<WifiFingerprintEntry>()
        readableDatabase.rawQuery(
            "SELECT bssid, station_id, ssid, sample_count, avg_rssi_dbm, max_rssi_dbm, is_mobile_hotspot FROM station_wifi_fingerprints",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    WifiFingerprintEntry(
                        bssid = c.getString(0),
                        stationId = c.getString(1),
                        ssid = if (c.isNull(2)) null else c.getString(2),
                        sampleCount = c.getInt(3),
                        avgRssiDbm = c.getDouble(4),
                        maxRssiDbm = c.getInt(5),
                        isMobileHotspot = c.getInt(6) != 0
                    )
                )
            }
        }
        return out
    }

    fun loadCellFingerprints(): List<CellFingerprintEntry> {
        val out = mutableListOf<CellFingerprintEntry>()
        readableDatabase.rawQuery(
            "SELECT cell_key, station_id, radio_type, sample_count, avg_rsrp_dbm, max_rsrp_dbm FROM station_cell_fingerprints",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    CellFingerprintEntry(
                        cellKey = c.getString(0),
                        stationId = c.getString(1),
                        radioType = c.getString(2),
                        sampleCount = c.getInt(3),
                        avgRsrpDbm = c.getDouble(4),
                        maxRsrpDbm = c.getInt(5)
                    )
                )
            }
        }
        return out
    }

    /**
     * Deletes previously learned invalid cell placeholders (ci=0 / tac=65535 / null PLMN) and
     * excluded Wi-Fi BSSIDs/SSIDs (locally administered MACs, mobile hotspots, dashcams).
     */
    fun pruneInvalidRadioFingerprints(): Pair<Int, Int> {
        val db = writableDatabase
        var removedWifi = 0
        var removedCell = 0
        db.beginTransaction()
        try {
            removedCell = db.delete(
                "station_cell_fingerprints",
                "mcc IS NULL OR mnc IS NULL OR TRIM(mcc) = '' OR TRIM(mnc) = '' OR mcc = '000' OR mnc = '00' OR ci IS NULL OR ci <= 0 OR tac = 65535 OR tac = 0 OR cell_key LIKE '%:000:%' OR cell_key LIKE '%:ci=0'",
                null
            )
            val badBssids = mutableListOf<String>()
            db.rawQuery("SELECT DISTINCT bssid, ssid FROM station_wifi_fingerprints", null).use { cur ->
                while (cur.moveToNext()) {
                    val bssid = cur.getString(0)
                    val ssid = if (cur.isNull(1)) null else cur.getString(1)
                    if (RadioStationFingerprinter.isExcludedWifiAp(bssid, ssid)) {
                        badBssids.add(bssid)
                    }
                }
            }
            for (bssid in badBssids) {
                removedWifi += db.delete("station_wifi_fingerprints", "bssid = ?", arrayOf(bssid))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return removedWifi to removedCell
    }

    fun countCleanWifiFingerprints(): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM station_wifi_fingerprints WHERE is_mobile_hotspot = 0",
            null
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun countCellFingerprints(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM station_cell_fingerprints", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /**
     * Exports all learned Wi-Fi and Cellular station fingerprints to portable JSON so users can
     * back up their radio map or transfer it to another phone (e.g. OnePlus Nord 4).
     */
    fun exportRadioMapJson(): String {
        val db = readableDatabase
        val wifiArr = JSONArray()
        db.rawQuery(
            "SELECT bssid, station_id, ssid, sample_count, avg_rssi_dbm, max_rssi_dbm, first_seen_utc_ms, last_seen_utc_ms, is_mobile_hotspot FROM station_wifi_fingerprints ORDER BY station_id, bssid",
            null
        ).use { c ->
            while (c.moveToNext()) {
                wifiArr.put(
                    JSONObject().apply {
                        put("bssid", c.getString(0))
                        put("station_id", c.getString(1))
                        put("ssid", if (c.isNull(2)) JSONObject.NULL else c.getString(2))
                        put("sample_count", c.getInt(3))
                        put("avg_rssi_dbm", c.getDouble(4))
                        put("max_rssi_dbm", c.getInt(5))
                        put("first_seen_utc_ms", c.getLong(6))
                        put("last_seen_utc_ms", c.getLong(7))
                        put("is_mobile_hotspot", c.getInt(8))
                    }
                )
            }
        }
        val cellArr = JSONArray()
        db.rawQuery(
            "SELECT cell_key, station_id, radio_type, mcc, mnc, ci, pci, tac, earfcn, sample_count, avg_rsrp_dbm, max_rsrp_dbm, first_seen_utc_ms, last_seen_utc_ms FROM station_cell_fingerprints ORDER BY station_id, cell_key",
            null
        ).use { c ->
            while (c.moveToNext()) {
                cellArr.put(
                    JSONObject().apply {
                        put("cell_key", c.getString(0))
                        put("station_id", c.getString(1))
                        put("radio_type", c.getString(2))
                        put("mcc", if (c.isNull(3)) JSONObject.NULL else c.getString(3))
                        put("mnc", if (c.isNull(4)) JSONObject.NULL else c.getString(4))
                        put("ci", if (c.isNull(5)) JSONObject.NULL else c.getInt(5))
                        put("pci", if (c.isNull(6)) JSONObject.NULL else c.getInt(6))
                        put("tac", if (c.isNull(7)) JSONObject.NULL else c.getInt(7))
                        put("earfcn", if (c.isNull(8)) JSONObject.NULL else c.getInt(8))
                        put("sample_count", c.getInt(9))
                        put("avg_rsrp_dbm", c.getDouble(10))
                        put("max_rsrp_dbm", c.getInt(11))
                        put("first_seen_utc_ms", c.getLong(12))
                        put("last_seen_utc_ms", c.getLong(13))
                    }
                )
            }
        }
        return JSONObject().apply {
            put("schema_version", "2.0.0")
            put("exported_at_utc", Instant.now().toString())
            put("wifi_fingerprints", wifiArr)
            put("cell_fingerprints", cellArr)
        }.toString(2)
    }

    /**
     * Merges a JSON radio map backup non-destructively into local SQLite, skipping excluded APs
     * and invalid cell placeholders while preserving highest counts/RSSI and hotspot flags.
     */
    fun importRadioMapJson(jsonText: String): Pair<Int, Int> {
        val root = JSONObject(jsonText)
        val wifiArr = root.optJSONArray("wifi_fingerprints") ?: JSONArray()
        val cellArr = root.optJSONArray("cell_fingerprints") ?: JSONArray()
        val db = writableDatabase
        var wifiImported = 0
        var cellImported = 0
        val touchedBssids = HashSet<String>()
        val nowMs = System.currentTimeMillis()
        db.beginTransaction()
        try {
            for (i in 0 until wifiArr.length()) {
                val obj = wifiArr.optJSONObject(i) ?: continue
                val bssid = obj.optString("bssid", "").trim().lowercase(Locale.US)
                val stationId = obj.optString("station_id", "").trim()
                if (bssid.isEmpty() || stationId.isEmpty()) continue
                val ssid = if (obj.isNull("ssid")) null else obj.optString("ssid", "").takeIf { it.isNotBlank() }
                if (RadioStationFingerprinter.isExcludedWifiAp(bssid, ssid)) continue

                val inCount = obj.optInt("sample_count", 1).coerceAtLeast(1)
                val inAvg = obj.optDouble("avg_rssi_dbm", -70.0)
                val inMax = obj.optInt("max_rssi_dbm", inAvg.toInt())
                val inFirst = obj.optLong("first_seen_utc_ms", nowMs)
                val inLast = obj.optLong("last_seen_utc_ms", nowMs)
                val inHotspot = obj.optInt("is_mobile_hotspot", 0)

                var curCount = 0
                var curAvg = 0.0
                var curMax = -127
                var curFirst = inFirst
                var curLast = inLast
                var curHot = 0
                var curSsid: String? = null
                db.rawQuery(
                    "SELECT sample_count, avg_rssi_dbm, max_rssi_dbm, first_seen_utc_ms, last_seen_utc_ms, is_mobile_hotspot, ssid FROM station_wifi_fingerprints WHERE bssid = ? AND station_id = ?",
                    arrayOf(bssid, stationId)
                ).use { cur ->
                    if (cur.moveToFirst()) {
                        curCount = cur.getInt(0)
                        curAvg = cur.getDouble(1)
                        curMax = cur.getInt(2)
                        curFirst = cur.getLong(3)
                        curLast = cur.getLong(4)
                        curHot = cur.getInt(5)
                        curSsid = if (cur.isNull(6)) null else cur.getString(6)
                    }
                }
                val newCount = curCount + inCount
                val newAvg = ((curAvg * curCount) + (inAvg * inCount)) / newCount
                val cv = ContentValues().apply {
                    put("bssid", bssid)
                    put("station_id", stationId)
                    put("ssid", ssid ?: curSsid)
                    put("sample_count", newCount)
                    put("avg_rssi_dbm", newAvg)
                    put("max_rssi_dbm", maxOf(curMax, inMax))
                    put("first_seen_utc_ms", minOf(curFirst, inFirst))
                    put("last_seen_utc_ms", maxOf(curLast, inLast))
                    put("is_mobile_hotspot", if (curHot != 0 || inHotspot != 0) 1 else 0)
                }
                db.insertWithOnConflict("station_wifi_fingerprints", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                touchedBssids.add(bssid)
                wifiImported++
            }
            for (bssid in touchedBssids) {
                db.rawQuery(
                    "SELECT COUNT(DISTINCT station_id) FROM station_wifi_fingerprints WHERE bssid = ?",
                    arrayOf(bssid)
                ).use { cur ->
                    if (cur.moveToFirst() && cur.getInt(0) >= 2) {
                        val flag = ContentValues().apply { put("is_mobile_hotspot", 1) }
                        db.update("station_wifi_fingerprints", flag, "bssid = ?", arrayOf(bssid))
                    }
                }
            }
            for (i in 0 until cellArr.length()) {
                val obj = cellArr.optJSONObject(i) ?: continue
                val cellKey = obj.optString("cell_key", "").trim()
                val stationId = obj.optString("station_id", "").trim()
                if (cellKey.isEmpty() || stationId.isEmpty() || !CellObservation.isValidCellKey(cellKey)) continue
                val radioType = obj.optString("radio_type", "LTE")
                val inCount = obj.optInt("sample_count", 1).coerceAtLeast(1)
                val inAvg = obj.optDouble("avg_rsrp_dbm", -100.0)
                val inMax = obj.optInt("max_rsrp_dbm", inAvg.toInt())
                val inFirst = obj.optLong("first_seen_utc_ms", nowMs)
                val inLast = obj.optLong("last_seen_utc_ms", nowMs)

                var curCount = 0
                var curAvg = 0.0
                var curMax = -140
                var curFirst = inFirst
                var curLast = inLast
                db.rawQuery(
                    "SELECT sample_count, avg_rsrp_dbm, max_rsrp_dbm, first_seen_utc_ms, last_seen_utc_ms FROM station_cell_fingerprints WHERE cell_key = ? AND station_id = ?",
                    arrayOf(cellKey, stationId)
                ).use { cur ->
                    if (cur.moveToFirst()) {
                        curCount = cur.getInt(0)
                        curAvg = cur.getDouble(1)
                        curMax = cur.getInt(2)
                        curFirst = cur.getLong(3)
                        curLast = cur.getLong(4)
                    }
                }
                val newCount = curCount + inCount
                val newAvg = ((curAvg * curCount) + (inAvg * inCount)) / newCount
                val cv = ContentValues().apply {
                    put("cell_key", cellKey)
                    put("station_id", stationId)
                    put("radio_type", radioType)
                    if (!obj.isNull("mcc")) put("mcc", obj.optString("mcc"))
                    if (!obj.isNull("mnc")) put("mnc", obj.optString("mnc"))
                    if (!obj.isNull("ci")) put("ci", obj.optInt("ci"))
                    if (!obj.isNull("pci")) put("pci", obj.optInt("pci"))
                    if (!obj.isNull("tac")) put("tac", obj.optInt("tac"))
                    if (!obj.isNull("earfcn")) put("earfcn", obj.optInt("earfcn"))
                    put("sample_count", newCount)
                    put("avg_rsrp_dbm", newAvg)
                    put("max_rsrp_dbm", maxOf(curMax, inMax))
                    put("first_seen_utc_ms", minOf(curFirst, inFirst))
                    put("last_seen_utc_ms", maxOf(curLast, inLast))
                }
                db.insertWithOnConflict("station_cell_fingerprints", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                cellImported++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return wifiImported to cellImported
    }

    /**
     * Deletes all recorded journeys (and cascades raw sensor/GPS/radio tables) to reclaim phone
     * storage after transferring to PC, while keeping learned Wi-Fi + Cell fingerprints intact.
     */
    fun deleteJourneysKeepRadioMap(): Int {
        val db = writableDatabase
        val deleted: Int
        db.beginTransaction()
        try {
            deleted = db.delete("journeys", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        runCatching {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c -> c.moveToFirst() }
            db.execSQL("VACUUM")
        }
        return deleted
    }

    fun deleteAllData() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("journeys", null, null)
            db.delete("devices", null, null)
            db.delete("station_wifi_fingerprints", null, null)
            db.delete("station_cell_fingerprints", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
