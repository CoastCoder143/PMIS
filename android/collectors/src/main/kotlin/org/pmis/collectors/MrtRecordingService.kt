package org.pmis.collectors

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import org.pmis.core.GeoMath
import org.pmis.modules.mrt.ActiveCollectionAdvisor
import org.pmis.modules.mrt.GpsStationPassageDetector
import org.pmis.modules.mrt.ImuStopDetector
import org.pmis.modules.mrt.MrtNetworkGraph
import org.pmis.modules.mrt.OfflineCellEstimate
import org.pmis.modules.mrt.OfflineCellTowerLookup
import org.pmis.modules.mrt.RadioStationFingerprinter
import org.pmis.storage.ImuMlAssetRepository
import org.pmis.storage.MrtAssetRepository
import org.pmis.storage.PmisDatabaseHelper
import org.pmis.storage.SgCellAssetRepository
import java.util.UUID

/**
 * Foreground service (type=location) with PARTIAL_WAKE_LOCK for screen-off pocket MRT recording.
 */
class MrtRecordingService : Service() {

    companion object {
        const val ACTION_START = "org.pmis.action.START_MRT_RECORDING"
        const val ACTION_STOP = "org.pmis.action.STOP_MRT_RECORDING"
        const val ACTION_MANUAL_CONFIRM = "org.pmis.action.MANUAL_CONFIRM"
        const val ACTION_REQUEST_STATUS = "org.pmis.action.REQUEST_STATUS"
        const val ACTION_STATUS_BROADCAST = "org.pmis.broadcast.RECORDING_STATUS"

        const val EXTRA_LINE_CODE = "line_code"
        const val EXTRA_DIRECTION = "direction_hint"
        const val EXTRA_BOARDING_ID = "boarding_station_id"
        const val EXTRA_MODE = "mode"
        const val EXTRA_STATION_ID = "station_id"

        const val CHANNEL_ID = "pmis_mrt_recording"
        const val NOTIF_ID = 1001

        @Volatile
        var isRecording: Boolean = false
            private set

        @Volatile
        var currentJourneyId: String? = null
            private set
    }

    private lateinit var db: PmisDatabaseHelper
    private var gpsCollector: GpsLocationCollector? = null
    private var motionCollector: MotionSensorCollector? = null
    private var wifiCollector: WifiScanCollector? = null
    private var cellCollector: CellSignalCollector? = null
    private var detector: GpsStationPassageDetector? = null
    private var imuStopDetector: ImuStopDetector? = null
    private var radioFingerprinter: RadioStationFingerprinter? = null
    private var activeAdvisor: ActiveCollectionAdvisor? = null
    private var lastActiveScanTargetId: String? = null
    private var networkGraph: MrtNetworkGraph? = null
    private var stationaryNearStationId: String? = null
    private var stationaryNearSinceNs: Long = 0L
    private var lastDwellAnchorNs: Long = 0L
    private var wasImuStationary: Boolean = false
    private var walkBurstSteps: Int = 0
    private var walkBurstStationId: String? = null
    private var walkBurstLastStepNs: Long = 0L
    private var offlineCellLookup: OfflineCellTowerLookup? = null
    private var lastCellEstimate: OfflineCellEstimate? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var startElapsedNs: Long = 0L
    private var recordedStationsCount: Int = 0
    private var gpsFixCount: Int = 0
    private var networkFixCount: Int = 0
    private var gpsAvailable: Boolean = false
    private var lastProvider: String? = null
    private var lastLat: Double? = null
    private var lastLon: Double? = null
    private var lastAccuracyM: Double? = null
    private var lastSpeedMps: Double? = null
    private var lastBatteryPct: Float? = null
    private var lastGnssStatus: GnssStatusSnapshot = GnssStatusSnapshot()
    private val handler = Handler(Looper.getMainLooper())

    private val uiTicker = object : Runnable {
        override fun run() {
            if (!isRecording) return
            updateNotification(lastBatteryPct)
            broadcastStatus()
            handler.postDelayed(this, 1000L)
        }
    }

    private val telemetryTicker = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val jid = currentJourneyId ?: return
            val snap = SystemTelemetryCollector.capture(this@MrtRecordingService)
            lastBatteryPct = snap.batteryPct
            val live = imuStopDetector?.liveSummary
            val gnss = lastGnssStatus
            val telNotes = "sats=${gnss.satellitesUsed}/${gnss.satellitesVisible} cn0=${"%.1f".format(gnss.avgCn0DbHz)} " +
                "wifi=${wifiCollector?.lastApCount ?: 0}AP cell=${cellCollector?.lastCellCount ?: 0}T " +
                "state=${live?.motionState ?: "-"} rough=${"%.3f".format(live?.roughnessRmsMps2 ?: 0.0)} " +
                "mag=${"%.1f".format(live?.magFieldUt ?: 0.0)}uT steps=${motionCollector?.stepCount ?: 0L} " +
                "line=${detector?.activeLineCode ?: "AUTO"}"
            db.insertTelemetry(
                journeyId = jid,
                utcMs = System.currentTimeMillis(),
                elapsedNs = SystemClock.elapsedRealtimeNanos(),
                batteryPct = snap.batteryPct,
                tempC = snap.tempC,
                availMemMb = snap.availMemMb,
                availStorageMb = snap.availStorageMb,
                droppedSamples = motionCollector?.droppedCount ?: 0,
                lifecycleEvent = "periodic_telemetry",
                notes = telNotes
            )
            handler.postDelayed(this, 10_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        db = PmisDatabaseHelper(this)
        db.recoverInterruptedJourneys()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val line = intent.getStringExtra(EXTRA_LINE_CODE) ?: "AUTO"
                val dir = intent.getStringExtra(EXTRA_DIRECTION)
                val board = intent.getStringExtra(EXTRA_BOARDING_ID)
                val mode = intent.getStringExtra(EXTRA_MODE) ?: "automatic"
                startRecordingSession(line, dir, board, mode)
            }
            ACTION_STOP -> stopRecordingSession()
            ACTION_REQUEST_STATUS -> broadcastStatus()
            ACTION_MANUAL_CONFIRM -> {
                val jid = currentJourneyId
                val stn = intent.getStringExtra(EXTRA_STATION_ID)
                if (jid != null) {
                    val nowUtc = System.currentTimeMillis()
                    val nowElapsed = SystemClock.elapsedRealtimeNanos()
                    db.recordManualConfirmation(
                        journeyId = jid,
                        stationId = stn,
                        eventType = "manual_station_mark",
                        utcMs = nowUtc,
                        elapsedNs = nowElapsed,
                        notes = "User calibration / station override"
                    )
                    if (!stn.isNullOrBlank()) {
                        val stnObj = networkGraph?.stations?.get(stn)
                        val canAnchor = if (gpsAvailable && lastLat != null && lastLon != null && (lastAccuracyM ?: 99.0) <= 35.0 && stnObj != null) {
                            val distM = GeoMath.haversineMeters(lastLat!!, lastLon!!, stnObj.latitude, stnObj.longitude)
                            distM <= 140.0 && (lastSpeedMps == null || lastSpeedMps!! <= 2.5 || imuStopDetector?.isCurrentlyStationary == true)
                        } else {
                            imuStopDetector?.isCurrentlyStationary == true || imuStopDetector?.liveSummary?.motionState != "MOVING"
                        }
                        if (canAnchor) {
                            radioFingerprinter?.anchorStation(stn, nowElapsed)
                            wifiCollector?.triggerOpportunisticScan()
                        }
                        val overrideEvents = detector?.onManualStationOverride(stn, nowUtc, nowElapsed).orEmpty()
                        if (overrideEvents.isNotEmpty()) {
                            db.insertEvents(jid, overrideEvents)
                            recordedStationsCount += overrideEvents.count { it.eventType == "manual_station_override" }
                            if (overrideEvents.any { it.eventType == "line_switch" }) {
                                imuStopDetector?.resetTrainBaseline()
                            }
                        }
                    }
                    broadcastStatus()
                }
            }
        }
        return START_STICKY
    }

    private fun startRecordingSession(lineCode: String, direction: String?, boardingId: String?, mode: String) {
        if (isRecording) return
        val nowUtc = System.currentTimeMillis()
        startElapsedNs = SystemClock.elapsedRealtimeNanos()
        val jid = "mrt_${lineCode.lowercase()}_${nowUtc}_${UUID.randomUUID().toString().take(6)}"
        val devId = "${Build.MANUFACTURER}_${Build.MODEL}".replace(" ", "_")

        db.ensureDeviceRegistered(
            devId,
            Build.MANUFACTURER,
            Build.MODEL,
            Build.DEVICE,
            Build.VERSION.RELEASE,
            Build.VERSION.SDK_INT
        )
        db.startJourney(jid, devId, lineCode, direction, boardingId, mode, nowUtc, startElapsedNs)
        db.insertTelemetry(jid, nowUtc, startElapsedNs, null, null, null, null, 0, "service_started")

        currentJourneyId = jid
        isRecording = true
        recordedStationsCount = 0
        gpsFixCount = 0
        networkFixCount = 0
        gpsAvailable = false
        lastProvider = null
        lastCellEstimate = null
        lastLat = null
        lastLon = null
        lastAccuracyM = null
        lastSpeedMps = null
        lastGnssStatus = GnssStatusSnapshot()
        lastBatteryPct = SystemTelemetryCollector.capture(this).batteryPct
        stationaryNearStationId = null
        stationaryNearSinceNs = 0L
        lastDwellAnchorNs = 0L
        lastActiveScanTargetId = null
        wasImuStationary = false
        walkBurstSteps = 0
        walkBurstStationId = null
        walkBurstLastStepNs = 0L

        val notif = buildNotification("Starting $lineCode recording...", lastBatteryPct)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PMIS::MrtRecordingLock").apply {
            acquire(6 * 60 * 60 * 1000L)
        }

        val net = MrtAssetRepository.loadNetwork(this)
        networkGraph = net
        offlineCellLookup = SgCellAssetRepository.loadLookup(this, net)
        val mlModel = ImuMlAssetRepository.loadModel(this)
        detector = GpsStationPassageDetector(net, lineCode, direction, boardingId)
        imuStopDetector = ImuStopDetector(mlModel = mlModel)
        activeAdvisor = ActiveCollectionAdvisor(net)
        db.pruneInvalidRadioFingerprints()
        radioFingerprinter = RadioStationFingerprinter(
            network = net,
            initialWifiFingerprints = db.loadWifiFingerprints(),
            initialCellFingerprints = db.loadCellFingerprints(),
            onPersistWifi = { sid, obs -> db.upsertWifiFingerprints(sid, obs) },
            onPersistCell = { sid, obs -> db.upsertCellFingerprints(sid, obs) }
        )

        gpsCollector = GpsLocationCollector(
            context = this,
            enableNetworkFallback = true,
            onGnssStatus = { snap -> lastGnssStatus = snap }
        ) { fix ->
            if (fix.isGnssAvailable) {
                gpsFixCount++
                gpsAvailable = fix.isFresh
            } else {
                networkFixCount++
            }
            lastProvider = fix.provider
            lastLat = fix.latitude
            lastLon = fix.longitude
            lastAccuracyM = fix.accuracyM
            lastSpeedMps = fix.speedMps
            db.insertLocation(jid, fix)

            if (fix.isFresh && fix.isGnssAvailable && (fix.accuracyM ?: 99.0) <= 25.0) {
                val near = networkGraph?.nearestStationAnyLine(fix.latitude, fix.longitude)
                val spd = fix.speedMps
                if (near != null && near.second <= 125.0 && spd != null && spd <= 1.2) {
                    if (stationaryNearStationId != near.first.stationId) {
                        stationaryNearStationId = near.first.stationId
                        stationaryNearSinceNs = fix.elapsedRealtimeNs
                    } else if ((fix.elapsedRealtimeNs - stationaryNearSinceNs) >= 8_000_000_000L &&
                        (fix.elapsedRealtimeNs - lastDwellAnchorNs) >= 20_000_000_000L
                    ) {
                        lastDwellAnchorNs = fix.elapsedRealtimeNs
                        radioFingerprinter?.anchorStation(near.first.stationId, fix.elapsedRealtimeNs)
                        wifiCollector?.triggerOpportunisticScan()
                    }
                } else if ((spd != null && spd > 2.5) || (near != null && near.second > 145.0)) {
                    stationaryNearStationId = null
                    stationaryNearSinceNs = 0L
                    radioFingerprinter?.clearActiveAnchor()
                }
            }

            val events = detector?.processSample(fix).orEmpty()
            if (events.isNotEmpty()) {
                db.insertEvents(jid, events)
                recordedStationsCount += events.count { it.eventType == "coordinate_passage" || it.eventType == "station_arrival" }
                for (ev in events) {
                    val sid = ev.stationId ?: continue
                    if (ev.eventType != "station_arrival") continue
                    val stnObj = networkGraph?.stations?.get(sid) ?: continue
                    val distM = GeoMath.haversineMeters(fix.latitude, fix.longitude, stnObj.latitude, stnObj.longitude)
                    val accOkForLearn = fix.isGnssAvailable &&
                        (fix.accuracyM == null || fix.accuracyM!! <= 25.0) &&
                        (fix.speedMps == null || fix.speedMps!! <= 1.5) &&
                        distM <= 125.0
                    if (accOkForLearn) {
                        lastDwellAnchorNs = ev.eventElapsedNs
                        radioFingerprinter?.anchorStation(sid, ev.eventElapsedNs)
                        wifiCollector?.triggerOpportunisticScan()
                    }
                }
            }
            broadcastStatus()
        }.also { it.start() }

        motionCollector = MotionSensorCollector(this, targetHz = 50) { batch ->
            db.insertMotionBatch(jid, batch)
            val imuEvents = imuStopDetector?.processBatch(batch).orEmpty()
            if (imuEvents.isNotEmpty()) {
                db.insertEvents(jid, imuEvents)
            }
            for (sample in batch) {
                if (sample.sensorType != "step_detector") continue
                val curStn = detector?.lastStationId
                if (curStn != walkBurstStationId ||
                    (walkBurstLastStepNs > 0L && (sample.elapsedRealtimeNs - walkBurstLastStepNs) > 30_000_000_000L)
                ) {
                    walkBurstSteps = 0
                    walkBurstStationId = curStn
                }
                walkBurstSteps++
                walkBurstLastStepNs = sample.elapsedRealtimeNs
                val stepSwitchEvents = detector?.onInterchangeWalkSteps(
                    stepsSinceArrival = walkBurstSteps,
                    utcMs = sample.utcEpochMs,
                    elapsedNs = sample.elapsedRealtimeNs
                ).orEmpty()
                if (stepSwitchEvents.isNotEmpty()) {
                    db.insertEvents(jid, stepSwitchEvents)
                    imuStopDetector?.resetTrainBaseline()
                    curStn?.let { radioFingerprinter?.anchorStation(it, sample.elapsedRealtimeNs) }
                    wifiCollector?.triggerOpportunisticScan()
                    walkBurstSteps = 0
                    broadcastStatus()
                }
            }
            val nowImuStat = imuStopDetector?.isCurrentlyStationary == true
            if (!wasImuStationary && nowImuStat) {
                wifiCollector?.triggerOpportunisticScan()
            } else if (wasImuStationary && !nowImuStat) {
                radioFingerprinter?.clearActiveAnchor()
            }
            wasImuStationary = nowImuStat
        }.also { it.start() }

        wifiCollector = WifiScanCollector(this, throttledScanIntervalMs = 31_000L, unthrottledScanIntervalMs = 12_000L) { batch ->
            db.insertWifiBatch(jid, batch)
            val match = radioFingerprinter?.ingestWifi(
                batch = batch,
                activeLineCode = detector?.activeLineCode,
                lastStationId = detector?.lastStationId,
                isImuStopped = imuStopDetector?.isCurrentlyStationary == true
            )
            if (match != null) {
                db.insertEvents(jid, listOf(match.event))
                val switchEvents = detector?.onRadioStationMatch(
                    match.stationId,
                    match.event.eventUtcMs,
                    match.event.eventElapsedNs
                ).orEmpty()
                if (switchEvents.isNotEmpty()) {
                    db.insertEvents(jid, switchEvents)
                    if (switchEvents.any { it.eventType == "line_switch" }) {
                        imuStopDetector?.resetTrainBaseline()
                    }
                }
                broadcastStatus()
            }
        }.also { it.start() }

        cellCollector = CellSignalCollector(this, pollIntervalMs = 5_000L) { batch ->
            db.insertCellBatch(jid, batch)
            offlineCellLookup?.locate(batch)?.let { est ->
                lastCellEstimate = est
            }
            val match = radioFingerprinter?.ingestCell(
                batch = batch,
                activeLineCode = detector?.activeLineCode,
                lastStationId = detector?.lastStationId,
                isImuStopped = imuStopDetector?.isCurrentlyStationary == true
            )
            if (match != null) {
                db.insertEvents(jid, listOf(match.event))
                val switchEvents = detector?.onRadioStationMatch(
                    match.stationId,
                    match.event.eventUtcMs,
                    match.event.eventElapsedNs
                ).orEmpty()
                if (switchEvents.isNotEmpty()) {
                    db.insertEvents(jid, switchEvents)
                    if (switchEvents.any { it.eventType == "line_switch" }) {
                        imuStopDetector?.resetTrainBaseline()
                    }
                }
                broadcastStatus()
            }
        }.also { it.start() }

        broadcastStatus()
        handler.post(uiTicker)
        handler.post(telemetryTicker)
    }

    private fun stopRecordingSession() {
        val jid = currentJourneyId
        handler.removeCallbacks(uiTicker)
        handler.removeCallbacks(telemetryTicker)
        gpsCollector?.stop()
        motionCollector?.stop()
        wifiCollector?.stop()
        cellCollector?.stop()
        val flushedGps = detector?.flush().orEmpty()
        val flushedImu = imuStopDetector?.flush().orEmpty()
        val flushed = flushedGps + flushedImu
        if (jid != null) {
            if (flushed.isNotEmpty()) db.insertEvents(jid, flushed)
            val nowUtc = System.currentTimeMillis()
            val nowElapsed = SystemClock.elapsedRealtimeNanos()
            db.insertTelemetry(jid, nowUtc, nowElapsed, lastBatteryPct, null, null, null, motionCollector?.droppedCount ?: 0, "service_stopped")
            db.stopJourney(jid, nowUtc, nowElapsed)
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        isRecording = false
        currentJourneyId = null
        broadcastStatus()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (isRecording) {
            val jid = currentJourneyId
            if (jid != null) {
                db.insertTelemetry(
                    jid,
                    System.currentTimeMillis(),
                    SystemClock.elapsedRealtimeNanos(),
                    lastBatteryPct, null, null, null, 0,
                    "service_destroyed_unexpectedly"
                )
            }
            stopRecordingSession()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "PMIS MRT Recording", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String, batteryPct: Float?): Notification {
        val stopIntent = Intent(this, MrtRecordingService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val batStr = batteryPct?.let { " | Bat ${"%.0f".format(it)}%" } ?: ""
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PMIS Recording Active$batStr")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPi)
            .build()
    }

    private fun updateNotification(batteryPct: Float?) {
        val elapsedS = ((SystemClock.elapsedRealtimeNanos() - startElapsedNs) / 1_000_000_000L).coerceAtLeast(0L)
        val lineStr = detector?.activeLineCode ?: "AUTO"
        val stn = detector?.latestStationName ?: radioFingerprinter?.lastMatchedStationName ?: if (gpsAvailable) "GPS OK" else "${wifiCollector?.lastApCount ?: 0}AP/${cellCollector?.lastCellCount ?: 0}T"
        val state = imuStopDetector?.liveSummary?.motionState ?: "RUN"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification("[$lineStr] $stn | $state | ${elapsedS}s | ${imuStopDetector?.detectedStopCount ?: 0} stops", batteryPct))
    }

    private fun broadcastStatus() {
        val elapsedS = if (isRecording) ((SystemClock.elapsedRealtimeNanos() - startElapsedNs) / 1_000_000_000L).coerceAtLeast(0L) else 0L
        val live = imuStopDetector?.liveSummary
        val gnss = lastGnssStatus
        sendBroadcast(Intent(ACTION_STATUS_BROADCAST).apply {
            setPackage(packageName)
            putExtra("is_recording", isRecording)
            putExtra("journey_id", currentJourneyId)
            putExtra("elapsed_s", elapsedS)
            putExtra("active_line", detector?.activeLineCode ?: "AUTO")
            putExtra("latest_station", detector?.latestStationName ?: radioFingerprinter?.lastMatchedStationName ?: "-")
            putExtra("next_station", detector?.nextExpectedStationName() ?: "-")
            putExtra("next_station_id", detector?.nextExpectedStationId() ?: "")
            putExtra("gps_available", gpsAvailable)
            putExtra("gps_fix_count", gpsFixCount)
            putExtra("network_fix_count", networkFixCount)
            lastProvider?.let { putExtra("last_provider", it) }
            putExtra("gnss_sats_visible", gnss.satellitesVisible)
            putExtra("gnss_sats_used", gnss.satellitesUsed)
            putExtra("gnss_avg_cn0", gnss.avgCn0DbHz)
            putExtra("cell_db_towers", offlineCellLookup?.towerCount ?: 0)
            lastCellEstimate?.let { est ->
                putExtra("cell_db_lat", est.latitude)
                putExtra("cell_db_lon", est.longitude)
                putExtra("cell_db_radius_m", est.estimatedRadiusM)
                est.nearestStationId?.let { putExtra("cell_db_nearest_id", it) }
                est.nearestStationName?.let { putExtra("cell_db_nearest_name", it) }
                est.nearestStationDistM?.let { putExtra("cell_db_nearest_dist_m", it) }
            }
            putExtra("wifi_scans", wifiCollector?.scanCount ?: 0)
            putExtra("wifi_last_aps", wifiCollector?.lastApCount ?: 0)
            putExtra("wifi_total_obs", wifiCollector?.totalObsCount ?: 0L)
            wifiCollector?.lastStrongestSsid?.let { putExtra("wifi_strongest_ssid", it) }
            wifiCollector?.lastStrongestRssiDbm?.let { putExtra("wifi_strongest_rssi", it) }
            putExtra("cell_polls", cellCollector?.pollCount ?: 0)
            putExtra("cell_last_count", cellCollector?.lastCellCount ?: 0)
            putExtra("cell_total_obs", cellCollector?.totalObsCount ?: 0L)
            putExtra("cell_status", cellCollector?.lastStatusNote ?: "Idle")
            putExtra("radio_learned_stations", radioFingerprinter?.learnedStationCount ?: 0)
            putExtra("radio_learned_aps", radioFingerprinter?.learnedWifiApCount ?: 0)
            putExtra("radio_learned_cells", radioFingerprinter?.learnedCellTowerCount ?: 0)
            putExtra("radio_matches", radioFingerprinter?.radioMatchCount ?: 0)
            radioFingerprinter?.lastMatchedStationName?.let { putExtra("radio_last_station", it) }
            lastLat?.let { putExtra("last_lat", it) }
            lastLon?.let { putExtra("last_lon", it) }
            lastAccuracyM?.let { putExtra("last_accuracy_m", it) }
            lastSpeedMps?.let { putExtra("last_speed_mps", it) }
            putExtra("sample_count", motionCollector?.sampleCount ?: 0L)
            putExtra("accel_hz", motionCollector?.achievedAccelHz() ?: 0.0)
            putExtra("step_count", motionCollector?.stepCount ?: 0L)
            putExtra("recorded_stations", recordedStationsCount)
            putExtra("imu_stops", imuStopDetector?.detectedStopCount ?: 0)
            if (live != null) {
                putExtra("motion_state", live.motionState)
                putExtra("roughness_rms", live.roughnessRmsMps2)
                putExtra("roughness_label", live.roughnessLabel)
                putExtra("mag_ut", live.magFieldUt)
                putExtra("mag_std_ut", live.magStdUt)
                putExtra("mag_vec_std_ut", live.magVecStdUt)
                putExtra("mag_delta_ut", live.magDeltaUt)
                putExtra("mag_traction_label", live.magTractionLabel)
                live.mlStopProbability?.let { putExtra("ml_stop_prob", it) }
            }
            val adv = activeAdvisor?.evaluate(
                activeLineCode = detector?.activeLineCode,
                currentOrNextStationId = detector?.nextExpectedStationId() ?: detector?.lastStationId,
                apCountLookup = { sid -> radioFingerprinter?.wifiApCountForStation(sid) ?: 0 },
                cellTowerLookup = { sid -> radioFingerprinter?.cellTowerCountForStation(sid) ?: 0 },
                cellMaxSamplesLookup = { sid -> radioFingerprinter?.cellMaxSamplesForStation(sid) ?: 0 }
            )
            if (adv != null) {
                putExtra("active_line_mapped", adv.mappedStations)
                putExtra("active_line_total", adv.totalLineStations)
                putExtra("active_under_preview", adv.underMappedPreview.joinToString(", "))
                putExtra("active_needs_data", adv.nextStationNeedsData)
                adv.promptMessage?.let { putExtra("active_prompt", it) }
                val tgtId = adv.targetStationId
                if (adv.nextStationNeedsData && tgtId != null && tgtId != lastActiveScanTargetId &&
                    (imuStopDetector?.isCurrentlyStationary == true || lastSpeedMps == null || lastSpeedMps!! <= 4.0)
                ) {
                    lastActiveScanTargetId = tgtId
                    wifiCollector?.triggerOpportunisticScan()
                }
            }
            lastBatteryPct?.let { putExtra("battery_pct", it) }
        })
    }
}
