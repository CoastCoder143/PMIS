# Architecture Decision Records (DECISIONS.md)

## ADR-001: Repository Software Licence — Apache License 2.0
- **Status:** Accepted
- **Context:** PMIS must be 100% free and open-source with minimal friction for both Android (Kotlin) and Python data tooling, and compatible with permissive FOSS libraries (`GPSTest`, `Network Survey`, `SciPy`, `GeoPandas`).
- **Decision:** License all PMIS original source code under **Apache-2.0**.
- **Consequences:** Allows commercial/non-commercial reuse, modification, and explicit patent grant; avoids viral copyleft conflicts with third-party permissive libraries while keeping all PMIS code open. When integrating GPLv3 tools (e.g., `phyphox` or `Termux`), invoke them as external companion tools/file-exchange workflows rather than linking GPL code into Apache-2.0 binaries.

## ADR-002: Hybrid Architecture (Native AOSP Android Collector + Desktop/Termux Python Analytics) + FOSS Day-1 Bridge
- **Status:** Accepted
- **Context:** Evaluate Native Android vs Termux-only vs PRoot Linux vs Hybrid vs FOSS recorder integration.
  - Termux + `Termux:API` (`termux-location`, `termux-sensor`) uses IPC over `termux-api` helper binaries and is subject to OxygenOS background throttling and high overhead for continuous 25–50 Hz accelerometer + 1 Hz GNSS recording with screen off.
  - PRoot-Distro adds syscall interception overhead and lacks reliable direct foreground-service lifecycle control on Android 14/15.
  - Pure native Android guarantees AOSP `ForegroundService` (`location` type), `PARTIAL_WAKE_LOCK`, `SensorManager` hardware FIFO batching, and immediate UI controls, while Python provides unmatched geospatial (`geopandas`, `pyproj`, `shapely`) and signal-processing (`scipy`, `numpy`) productivity.
- **Decision:** Use a **hybrid architecture**:
  1. **Native Android (Kotlin)** for reliable hardware access, screen-off foreground recording, offline SQLite persistence, and real-time above-ground station detection.
  2. **Python** for reference database pipelines, retrospective reprocessing, statistical analysis, QGIS GeoPackage export, and algorithm R&D.
  3. **FOSS Day-1 Bridge**: Provide importers for `phyphox` (GPLv3) and `GPX` (`GPSTest` / OpenTracks) so field data collection can start immediately even before the user builds/installs the PMIS APK.
- **Reversibility:** High; Android and Python share a documented SQLite/JSON/GeoJSON schema (`docs/DATA_DICTIONARY.md`).

## ADR-003: Pure AOSP Location & Sensor APIs (Zero Google Play Services)
- **Status:** Accepted
- **Context:** Google Play Services (`FusedLocationProviderClient`) is proprietary, creates vendor lock-in, and fails on de-Googled devices.
- **Decision:** Use AOSP `android.location.LocationManager` (`GPS_PROVIDER`, optionally `NETWORK_PROVIDER` tagged distinctly) and `android.hardware.SensorManager`.
- **Consequences:** 100% FOSS and Play-Services-independent. Trade-off: underground network/Wi-Fi fusion from GMS is unavailable; PMIS compensates using raw `LocationManager`, explicit location freshness checks (`elapsedRealtimeNanos`), and deterministic motion-sensor analysis.

## ADR-004: Structured SQLite + Optional Compressed Raw Motion Storage Strategy
- **Status:** Accepted (SQLite WAL with batched transactions for MVP; chunked gzip-JSON/binary archival planned if needed)
- **Context:** Continuous 50 Hz 3-axis accelerometer + gyroscope generates ~300,000 samples/hour.
- **Decision:** Use SQLite in **WAL mode** with foreign keys enabled and batched transactions (flushing every 1–2 s or 100 samples) for all 21 schema tables in MVP so every journey is self-contained, queryable, and crash-resilient. Keep `motion_observations` indexed by `(journey_id, elapsed_realtime_ns)` and prepare `collection_profiles` + retention/deletion policies for future high-rate chunk compression if field storage benchmarks warrant it.

## ADR-005: Authoritative MRT Reference Pipeline (LTA DataMall + data.gov.sg)
- **Status:** Accepted
- **Context:** Unverified station coordinates or sequential station-code assumptions break on interchanges, Changi branch (`CG1`/`CG2`), and Circle Line Stage 6 closed-loop topology.
- **Decision:** Build `mrt_reference.sqlite` and `mrt_network.json` directly from official LTA DataMall `TrainStation_Sep2026.zip` (SVY21 footprints reprojected to WGS84), `TrainStationExit.zip`, `Train Line Codes.xlsx`, and `data.gov.sg` dataset `d_b39d3a0871985372d7e1637193335da5`, combined with an explicit, audited topological specification (`mrt_topology_spec.py`) separating operational stations, unopened shells (`CC18`, `TE21`), under-construction stations (`TE22`, `TE22A`), depots, and ancillary structures.
- **Known Limitation:** Footprint polygons represent station structures, not exact platform stopping markers; recorded explicitly in metadata.

## ADR-006: Dual-Timestamp Integrity (`utc_epoch_ms` + `elapsed_realtime_ns`)
- **Status:** Accepted
- **Context:** Wall clocks shift due to NTP/cellular sync, DST/timezone changes, or manual adjustment.
- **Decision:** Every observation and event stores both `utc_epoch_ms` (for human reporting in `Asia/Singapore`) and `elapsed_realtime_ns` (monotonic clock including deep sleep). All duration, speed, interpolation, dwell, and segment calculations MUST use `elapsed_realtime_ns`.

## ADR-007: Interpretable Deterministic Detection Before ML or Local LLM
- **Status:** Accepted
- **Context:** No labelled Singapore MRT field recordings exist yet. Training ML or relying on a local LLM without ground truth risks overfitting and unreliable timing.
- **Decision:** Implement deterministic, versioned algorithms first (`gps_passage_v1.0.0` with CPA passage interpolation + hysteresis; `motion_fsm_v0.1.0` orientation-independent gravity-compensated RMS/gait-rejection FSM). Introduce HMM/ML/local-LLM only after empirical field validation warrants it.

## ADR-008: Post-Gap Stale GPS Rejection & Field-Calibrated IMU Dwell Detection (`gps_passage_v1.1.0`, `imu_dwell_v1.0.0`)
- **Status:** Accepted (2026-12-05)
- **Context:** Stage A outdoor EWL field recording on Samsung `SM-A326B` (`EW21` → `EW26`, `2026-12-03`) revealed three real-world behaviors `[Independently Verified]`:
  1. Samsung One UI paused `LocationManager` GPS updates during screen-off intervals (`122.6 s` and `321.5 s` gaps) when the app lacked Unrestricted battery exemption and `ACCESS_BACKGROUND_LOCATION`, while the 50 Hz IMU foreground service ran continuously with `0` dropped samples.
  2. Upon GPS resume after each blackout, Android delivered a re-stamped cached fix (`fix_age_s ≈ 0.0 s`, `speed_mps = null`, identical pre-gap coordinates), followed 3.4 s later by a `0.0 m/s` re-lock fix far outside the prior station — triggering a false `137 s` departure at `EW23`.
  3. The 50 Hz `linear_acceleration` stream clearly isolated every train dwell (`median = 0.202 m/s²` stopped vs `0.355 m/s²` moving ≥5 m/s), including `EW24` Jurong East and `EW25` Chinese Garden inside the GPS blackout.
- **Decision:**
  1. Declare `ACCESS_BACKGROUND_LOCATION` and `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (pure AOSP) with an in-app screen-off readiness check & guided setup in `MrtRecordingActivity`.
  2. Upgrade both Kotlin and Python GPS detectors to `gps_passage_v1.1.0`: preserve raw fixes in SQLite (immutability), reject re-stamped post-gap cached fixes (`dt > 5 s` with identical coordinates `< 1 m` or `gps` `speed_mps == null`), block `0.0 m/s` / post-gap exit departures, and emit `missing_station` events in Kotlin matching Python.
  3. Implement `imu_dwell_v1.0.0` (1-second bucketed `|linear_acceleration|`, 5-second centered median, hysteresis `enter <= 0.22 m/s²` / `exit > 0.26 m/s²`, `min_dwell >= 12 s`, `45 s` inter-station merge window) in Kotlin (`ImuStopDetector`, wired into `MrtRecordingService`) and Python (`detect_imu_dwells` + `fuse_gps_and_imu_dwells`).
- **Consequences:** Raw data remains immutable; on-device recording logs unlabelled IMU dwells (`station_id = null`) without fabricating station IDs, while offline fusion recovers blackout stations and true departures with explicit `probable` confidence and `gps_available = false`.

## ADR-009: Power-Saving Mode Detection & Adaptive Rolling IMU Dwell Baseline (`imu_dwell_v2.0.0`)
- **Status:** Accepted (2026-12-06)
- **Context:** Multi-ride field trials on Samsung `SM-A326B` (`2026-12-05`, 5 trials / `177 MB` SQLite / `1.22M` 50 Hz IMU samples, `0` drops) revealed two root causes `[Independently Verified]`:
  1. Android Power Saving Mode (`low_power = 1`) sets `LocationManager` policy to `GPS_DISABLED_WHEN_SCREEN_OFF`, overriding both `ACCESS_BACKGROUND_LOCATION` and `deviceidle whitelist`. Combined with Airplane Mode (no A-GPS after 12.5 h), the 41-min night EWL ride (`EW10` → `EW26`) never completed a cold GPS lock (`0` GPS fixes).
  2. On smooth seated rides (`Dec 5` night EWL & TEL tunnel), cruising `|linear_acceleration|` dropped to `0.21–0.25 m/s²` (below `imu_dwell_v1.0.0`'s fixed `0.26 m/s²` exit threshold), merging 16 distinct stops into 4 giant dwells up to `1,309 s`.
- **Decision:**
  1. Check `PowerManager.isPowerSaveMode` in `MrtRecordingActivity`'s screen-off readiness banner and direct the user to `Settings.ACTION_BATTERY_SAVER_SETTINGS` if enabled.
  2. Upgrade Kotlin `ImuStopDetector` and Python `detect_imu_dwells` to `imu_dwell_v2.0.0`: causal trailing 240-second quantile baseline (`p15` quiet floor vs `p75` cruising, `enter = p15 + 0.35 * contrast` clamped `[0.10, 0.23]`, `exit = p15 + 0.52 * contrast`, `min_dwell = 10 s`, `merge_gap = 35 s`).
- **Consequences:** Validated across all 4 real MRT rides (`Dec 3` EWL: `5/5`, `Dec 5 AM` EWL: `12/12`, `Dec 5 Night` EWL: `16/16` stops across `EW11`–`EW26` with `0` GPS, `Dec 5` TEL tunnel: `4/5`) while remaining 100% causal, streaming, and O(1) per sample on-device.

## ADR-010: GNSS Satellite Diagnostics, Hardware Step Detection, Live/Post-Ride IMU Summaries & Multi-Line Auto-Switching (`v0.4.0`)
- **Status:** Accepted (2026-12-06)
- **Context:** Field trials showed two usability and multi-line needs:
  1. Users could not tell whether missing GPS fixes were due to an underground tunnel (`0/0 sats`) vs a slow offline cold start (`0/19 sats locking`), nor interpret the 5 raw 50 Hz IMU streams directly on the phone.
  2. Real commutes routinely cross multiple MRT lines via interchanges (e.g., EWL → NSL at Jurong East, EWL → CCL at Buona Vista, CCL → TEL at Caldecott).
- **Decision:**
  1. Register AOSP `GnssStatus.Callback` in `GpsLocationCollector` (zero extra GPS radio power) to surface live used/visible satellite counts and average `CN0 (dB-Hz)` on screen and in `system_telemetry.notes`.
  2. Register AOSP `Sensor.TYPE_STEP_DETECTOR` (`ACTIVITY_RECOGNITION`) in `MotionSensorCollector` (stored as `sensor_type='step_detector'` in `motion_observations`, zero schema break) to separate `WALKING / TRANSFER` from train dwells.
  3. Compute live and post-ride summaries (`Motion State`, `Ride Roughness RMS`, `Magnetic Traction Load µT`, `Steps`, and a monospace `Per-Segment Run & Dwell Table`) directly from the existing SQLite observations without extra storage.
  4. Upgrade `GpsStationPassageDetector` and `gps_station_detector.py` to `gps_passage_v1.2.0` supporting `AUTO` multi-line detection, automatic interchange `line_switch` events, and live `onManualStationOverride()` when the user confirms a station mid-ride.
- **Consequences:** Zero Play Services, zero schema migration needed (`schema_version` stays `1.0.0`), backward-compatible with all existing SQLite recordings.

## ADR-011: GPS-Free Passive Wi-Fi + Cellular Tower Logging, Self-Learning Radio Fingerprinting (`radio_fp_v1.0.0`), & Walking-Filtered `imu_dwell_v2.1.0` (`v0.5.0`)
- **Status:** Accepted (2026-12-06)
- **Context:** Field trial on Samsung `SM-A326B` (`2026-12-06`, EWL `EW26 Lakeside → EW18 Redhill`, `63 MB` SQLite) revealed two critical real-world facts `[Independently Verified]`:
  1. On Lakeside's open platform, GPS locked `28–31/49` satellites (`35.8 dB-Hz`, `516` fixes); the instant the user boarded the metallic MRT carriage (`12:07:15`), locked satellites collapsed to `0/46` for the entire 19-minute above-ground viaduct ride. Modern MRT carriages heavily attenuate `1.575 GHz` L1 GNSS.
  2. Two zero-cost, offline radio signals work inside MRT carriages and tunnels on `SM-A326B` `[Independently Verified]`: (a) passive Wi-Fi BSSID scanning (`WifiManager` with `wifi_scan_always_enabled=1` + `wifi_scan_throttle_enabled=0`) detects 19+ nearby APs even with Wi-Fi OFF; (b) inserting an expired SIM card (`gsm.sim.state=LOADED,ABSENT`, `emergencyOnly=true`) unlocks `TelephonyManager` `CellInfoLte` on 900 MHz LTE Band 8 (`MCC 525`, `CI`, `PCI`, `TAC`, `EARFCN`, `RSRP`, `RSRQ`) with zero mobile plan.
  3. Pre-boarding platform walking (`330` steps, `roughness = 1.2–1.6 m/s²`) remained inside `imu_dwell_v2.0.0`'s 240 s trailing baseline after boarding.
- **Decision:**
  1. Upgrade SQLite schema safely to `DB_VERSION = 2` / `schema_version = 2.0.0` (additive migration preserving all existing user recordings) with 4 new tables: `wifi_observations`, `cell_observations`, `station_wifi_fingerprints`, and `station_cell_fingerprints`.
  2. Add pure-AOSP `WifiScanCollector` (12 s passive scan cadence) and `CellSignalCollector` (5 s `TelephonyManager.requestCellInfoUpdate` with `allCellInfo` fallback, supporting active or expired SIMs).
  3. Add offline `RadioStationFingerprinter` (`radio_fp_v1.0.0`) in Kotlin & Python: learns station Wi-Fi APs & Cell towers on any GPS arrival, manual confirmation, or boarding anchor; automatically flags & excludes moving hotspots/train APs seen across ≥ 2 distinct stations; emits `radio_station_match` events and drives automatic interchange `line_switch` even at `0` GPS satellites.
  4. Upgrade `ImuStopDetector` & `motion_analyzer.py` to `imu_dwell_v2.1.0`: exclude `WALKING / TRANSFER` seconds (`step_detector` or `meanMag >= 1.15 m/s²`) from the trailing 240 s adaptive quantile baseline.
  5. Improve `MrtRecordingActivity` with natural/track-sequence station sorting across all `145` completed operational Singapore MRT stations and a 1-tap `Confirm Next: <Station>` button for effortless ride-1 radio map training.
- **Consequences:** Enables 100% offline, GPS-free MRT station identification and self-improving local radio maps on both viaducts and underground lines with zero Play Services and zero mobile plan cost.

## ADR-012: Bundled Offline Singapore Cell Tower Table (OpenCelliD `MCC 525`, CC BY-SA 4.0) & Optional AOSP `NETWORK_PROVIDER` Fallback (`v0.6.0`)
- **Status:** Accepted (2026-12-07)
- **Context:** Before ride #1 seeds local station Wi-Fi/Cell fingerprints, an offline phone inside an MRT carriage has `0` GPS satellites and an empty local radio map. Additionally, users may tether a secondary recording phone (such as an expired-SIM `SM-A326B`) to a primary phone's mobile hotspot to bootstrap station anchoring effortlessly on ride #1.
- **Decision:**
  1. Stream-filter the `2026-10-06` OpenCelliD global export (CC BY-SA 4.0, mirrored via `yuiseki/opencellid`) to Singapore (`MCC 525`, `40,117` towers across Singtel/M1/StarHub/SIMBA, `14,037` within 500 m of an operational MRT station) via `tools/import_cell_data/build_sg_cell_database.py` and bundle a compact `645 KB` gzip asset (`android/app/src/main/assets/sg_cell_towers_mcc525.csv.gz`) loaded by `OfflineCellTowerLookup` (`O(1)` lookup by `mnc:ci` with `mnc:tac:pci` fallback).
  2. Enable pure-AOSP `LocationManager.NETWORK_PROVIDER` (`3 s` interval, zero Google Play Services SDK in PMIS) in `GpsLocationCollector` as an optional fallback in `GpsStationPassageDetector` (`gps_passage_v1.3.0`), accepted **only** when GPS has been absent for `>= 6 s` and accuracy `<= 85 m`, tagged transparently with `provider='network'` and `gps_available=0`.
  3. Allow sharp `network` station fixes (`accuracy <= 65 m`) to auto-anchor `RadioStationFingerprinter` so a single ride tethered to a hotspot automatically teaches PMIS's local offline Wi-Fi + Cell fingerprint map for future offline rides.
- **Attribution:** Cell tower data from OpenCellID (`https://opencellid.org`), licensed under CC BY-SA 4.0 (`https://creativecommons.org/licenses/by-sa/4.0/`). Changes: filtered to Singapore (`MCC 525`) and packaged as a compact offline lookup CSV.
- **Consequences:** Immediate offline macro cell-tower positioning (~150–500 m) anywhere in Singapore from first launch, plus effortless hotspot-assisted ride-1 radio map bootstrapping while preserving strict zero-GMS-SDK and raw-data-provenance rules.

## ADR-013: Magnetometer/Gyro IMU Dwell Fusion (`imu_dwell_v2.2.0`), Canopy-Multipath GPS Guard (`gps_passage_v1.4.0`), & `Wireless@SGx` BSSID Uniqueness Verification (`v0.7.0`)
- **Status:** Accepted (2026-12-09)
- **Context:** Forensic analysis of the full `2026-12-08` evening-peak East West Line field recording (`EW24 Jurong East → EW1 Pasir Ris`, `63.16 min`, `162 MB` SQLite, `189,473` 50 Hz IMU rows, `1,632` GPS fixes, `498` Wi-Fi rows, `1,276` Cell rows) revealed four concrete findings `[Independently Verified]`:
  1. **`Wireless@SGx` BSSID Uniqueness:** Across all `111` unique `Wireless@SGx` BSSIDs captured at `21 / 24` stations (including underground CBD platforms `EW17–EW11`), **`0 / 111`** overlapped between stations and **`0 / 111`** used randomized locally-administered MACs (all fixed enterprise ceiling APs, `0` overlap with Dec 7 `EW26–EW24` APs). `Wireless@SGx` BSSIDs are 100% station-unique offline landmarks.
  2. **Interchange Footprint Distance (`EW2`):** The train stopped `116 m` from the LTA Tampines footprint centroid, just outside `proximityRadiusM = 100 m`.
  3. **Elevated Roof Canopy Multipath (`EW3`, `EW4`, `EW5`, `EW6`):** MediaTek GNSS exhibited a brief Kalman speed/position overshoot under metal station canopies followed by snapping back to `0.0 m/s` on the platform (triggering a premature `station_departure` at `EW3 Simei`).
  4. **Phone Handling vs. Traction Surges:** Checking/shifting the phone inside a stopped train produced `gyro >= 0.35 rad/s` with flat `mag_std < 4.5 µT` (splitting `EW22`, `EW18`, `EW11` dwells and masking `EW10`), whereas real departures across viaducts and tunnels produced crisp `10–383 µT` `mag_std` traction motor spikes within `±2 s`.
- **Decision:**
  1. Upgrade `GpsStationPassageDetector` & `gps_station_detector.py` to `gps_passage_v1.4.0`: widen `proximity_radius_m` to `125 m` (`exit_hysteresis_radius_m = 175 m`) and require `3` consecutive moving fixes (`>= 1.6 m/s`, `acc <= 25 m`) inside the station zone to confirm departure (resetting immediately if speed returns `<= 1.1 m/s`).
  2. Upgrade `ImuStopDetector` & `motion_analyzer.py` to `imu_dwell_v2.2.0`: exclude `HANDLING` seconds (`gyro >= 0.35 rad/s`, `mag_std < 4.5 µT`) alongside `WALKING` seconds from the 240 s rolling baseline, hold stationary dwells across up to `40 s` of gyro-handling without traction surge, block braking entry when `mag_std >= 5.0 µT`, and cut departure cleanly on magnetometer traction surges (`mag_std >= 10.0 µT` or `>= 6.5 µT` for `2 s`).
- **Consequences:** Resolves large-interchange GPS misses (`EW2`), canopy multipath false departures (`EW3`), and phone-handling dwell splits while preserving real-ride stop counts across all 2026-12-03 through 2026-12-08 field recordings.

## ADR-014: Level-3 Interchange Centroids, 31s-Safe Radio Learning (`radio_fp_v1.2.0`), GNSS Cold-Start Displacement Speed (`gps_passage_v1.5.0`), & Quiet-Mag IMU Hold (`imu_dwell_v2.3.0`)
- **Status:** Accepted (2026-12-12)
- **Context:** Analysis of the `2026-12-10` `SM-A326B` `EW24 → EW1` field ride (`60.29 min`, `296 MB` SQLite, `903,328` motion rows, `1,096` Wi-Fi, `1,133` Cell) showed: (1) mixed-level complex centroids skewed `EW2 Tampines` `162 m` away toward underground DTL, (2) `55 m` / `[-10s,+12s]` radio learning missed 6-car train ends and `31 s` Wi-Fi scans (`EW17`, `EW6`, `EW4`, `EW2`, `EW1`) while `45 s` cooldown allowed post-departure double-fires at `7` stations, (3) GNSS post-tunnel cold start at `EW8` emitted `0.0 m/s` for `20 s` across `237 m` movement, and (4) quiet-magnetometer (`1.1–2.3 µT`) boarding vibration clipped `EW4` dwell early.
- **Decision:** Use LTA `RTS_LVL_NU == 3` elevated centroids for mixed-elevation interchanges (`EW2`, `EW8`, `EW21`, `CG1`, `NS9`), upgrade to `radio_fp_v1.2.0` (`[-25s,+30s]` + `125 m` gate + departure anchor clear + `120 s` fresh-obs cooldown), upgrade to `gps_passage_v1.5.0` (derived displacement speed fallback when `acc <= 15 m`), and upgrade to `imu_dwell_v2.3.0` (`12 s` quiet-mag vibration hold).
- **Consequences:** Enables full EWL offline Wi-Fi seeding across verified `2026-12-08` + `2026-12-10` rides, fixes `EW2` pin geometry to `33–61 m`, eliminates post-departure radio duplicates, and prevents post-tunnel false stops.

## ADR-015: Pure-JSON On-Device GBDT IMU Stop Classifier (`imu_ml_gbdt_v1.0.0`), Viterbi HMM Sequence Fusion (`hmm_fusion_v1.0.0`), & Smart Active Collection (`v0.9.0`)
- **Status:** Accepted (2026-12-12)
- **Context:** Hand-tuned IMU thresholds require ongoing manual retuning across different carriages and boarding vibrations, while independent per-stop matchers leave gaps when 1–2 underground stations miss a Wi-Fi scan (`EW16`, `EW4`). Conversely, prompting the user at every stop adds unnecessary friction once most of a line's stations have been fingerprinted.
- **Decision:**
  1. Train an offline binary `GradientBoostingClassifier(40 trees, max_depth=3)` on 14 causal ride-normalized accel/gyro/mag/step features labeled by fresh `acc <= 15 m` GNSS speeds (`train_imu_stop_classifier.py`, mean LORO ROC-AUC `0.9153`), export as a `17.3 KB` pure JSON asset (`imu_stop_gbdt_v1.json`) requiring zero native/TFLite runtime, and integrate it directly into Kotlin `ImuStopDetector` and Python `imu_ml_classifier.py`.
  2. Add a pure-Python/Termux-compatible Viterbi HMM fusion engine (`hmm_station_matcher.py`, `fuse_journey_hmm.py`) combining IMU stops, GPS, Wi-Fi/Cell fingerprints, manual confirmations, and edge timing priors (with `step=0` split-dwell resilience and counterfactual max-marginal confidence margins).
  3. Add `ActiveCollectionAdvisor` to silently skip stations with `>= 3` learned Wi-Fi APs while automatically boosting Wi-Fi scans and flagging under-mapped stations (`< 3` APs).
- **Consequences:** Replaces brittle threshold tuning with a `17.3 KB` offline ML model + `imu_dwell_v2.3.0` fallback, recovers 100% consistent station sequences across both Dec 8 and Dec 10 EWL rides, and turns PMIS into an active-learning collector.

## ADR-016: GPS-Calibrated 3D Magnetic Traction Classification & Per-Ride Balanced 6-Ride `imu_ml_gbdt_v1.1.0` (`v0.10.0`)
- **Status:** Accepted (2026-12-13)
- **Context:** The `2026-12-12` `EW26 → EW1` field ride (`70.80 min`, `1,062,170` IMU rows) yielded `2,958` fresh `acc <= 15 m` GPS fixes (`avg_acc = 3.3 m`) plus a dedicated `EW3 → EW1` pocket-mode segment (`328` GPS fixes). Kinematic grouping against GPS speed/acceleration (`STOPPED`, `CRUISE`, `LAUNCH_ACCEL`, `BRAKING`) showed that 3D magnetic vector dispersion (`vec_std = sqrt(var_x + var_y + var_z)`, medians `1.62` / `3.82` / `4.62` / `4.22 µT`) and 1 s total-field deltas (`m_delta`, `p90 = 7.97` / `14.22` / `33.15` / `20.28 µT`) separate station idle from train cruising and traction surges far more cleanly than scalar `|B|` variance alone (`mag_std`). Meanwhile, retraining uniformly by second across `6,398 s` let `Dec12` (`2,807 s`) outweigh `Dec08` (`1,366 s`) and clip `2` stops (`EW10`, `EW1`) on `Dec08`.
- **Decision:**
  1. Compute live 3D magnetic `magVecStdUt` and 1 s delta `magDeltaUt` in `ImuStopDetector.kt`, upgrading `LiveImuSummary.magTractionLabel` to GPS-calibrated 3D thresholds (`Traction Surge` at `mag_std >= 4.0 || vec_std >= 7.5 || delta >= 12.0`, `Cruising` at `1.4 / 3.0 / 3.5`, `Idle` below) and surfacing them over `MrtRecordingService` → `MrtRecordingActivity`.
  2. Expand `imu_stop_gbdt_v1.json` (`imu_ml_gbdt_v1.1.0`) from 14 to 18 causal features (`+mag_vec_std_med5`, `+mag_vec_std_max5`, `+mag_vec_std_ratio`, `+mag_delta_med5`) mirrored across Kotlin (`ImuStopDetector.kt`) and Python (`imu_ml_classifier.py`, `train_imu_stop_classifier.py`), trained with **equal total sample weight per ride** so long recordings enrich pocket/carriage generalization without erasing earlier rides.
- **Consequences:** Improves 6-ride LORO mean ROC-AUC from `0.9153` (`v1.0.0`) to `0.9296` (`Dec12` hold-out `0.9488`) while recovering `100%` of stops across all three full-line benchmarks simultaneously (`24/24` Dec 8, `23/23` Dec 10, `26/26` Dec 12).

## ADR-017: Step-Triggered 2-Line Interchange Switch, Wi-Fi-Dead Cell Fallback Advisor, Edge Snapping, & Radio Map Backup (`v0.11.0`)
- **Status:** Accepted (2026-12-13)
- **Context:** Multi-line `SM-A326B` field runs (`2026-12-13`: `EWL ↔ CCL ↔ NEL ↔ NE18`) revealed `[Independently Verified]`:
  1. Interchange Platform A vs. Platform B have **`0.0%` fixed Wi-Fi BSSID overlap** (`Buona Vista` `32` vs. `17` and `40` vs. `22` APs; `Serangoon` `21` vs. `10` APs), making platform-change re-anchoring essential.
  2. All four interchange walks generated clean bursts of **`270–318` hardware steps (`132.7–165.0 s`)** versus `0–11` steps inside trains or platform exits, while manually re-confirming `NE12` or `EW21` stayed on the old line until reaching the next stop.
  3. Wi-Fi-dead underground stations like `EW16 Outram Park` (`0` non-hotspot APs, `2` verified Cell towers) stayed permanently under `wifi >= 3` prompts in `ActiveCollectionAdvisor`.
  4. Phone SQLite reached `676 MB` (`708.6 MB`) across `6` stored rides while holding `722` valuable clean Wi-Fi APs + `94` Cell towers.
- **Decision:**
  1. Add `onInterchangeWalkSteps` (`interchangeAutoSwitchMinSteps = 60`, `interchangeAutoSwitchCooldownS = 240.0 s`) strictly gated to **2-line** interchanges (`lines.size == 2`); leave `3+`-line interchanges (`EW16`, `CC1`, etc.) untouched so users choose their target line explicitly. Re-anchor `RadioStationFingerprinter` upon switching so Platform B learns cleanly.
  2. Extend `ActiveCollectionAdvisor` to accept `cellTowerCount >= 2 && cellMaxSamples >= 2` alongside `wifiApCount >= 3`.
  3. Add braking/launch edge snapping in `ImuStopDetector.kt` and `imu_ml_classifier.py` (advancing early braking onset to the first `3 s` settled low-traction window and trimming trailing launch traction spikes).
  4. Add portable Radio Map JSON export/import and non-destructive `deleteJourneysKeepRadioMap()` + `VACUUM` in `PmisDatabaseHelper` / `MainActivity`, archiving historical raw recordings to PC while keeping phones lightweight (`< 1 MB`) with full offline radio maps preserved.
- **Consequences:** Automates 2-line interchange transitions without false switches on 3-line hubs, silences `EW16` false prompts, tightens pocket-mode stop boundaries, and protects learned radio maps across devices/cleanups.

## ADR-018: Multi-Line HMM Leg Segmentation, Cross-Line Train Baseline Reset, & Lean 3-Stream 50 Hz IMU Persistence (`v0.12.0`)
- **Status:** Accepted (2026-12-13)
- **Context:** Full-day multi-line rides (`2026-12-13` Outbound `EWL ↔ CCL ↔ NEL` & Return `NEL ↔ CCL ↔ EWL`) showed: (1) a 19-stop 3-line ride cannot fit a single 17-station `--line NEL` HMM chain; (2) EWL (`mag_std med 2.76 µT`), CCL C830 (`1.08 µT`), and NEL C751/851 (`3.86 µT`) exhibit distinct rolling-stock baselines, while tapping/checking a phone right on platform arrival (`NE13 Kovan @ 10:34:09–14`, `gyro 0.38–0.71 rad/s`, idle motor) could clear an active stop; and (3) logging all 5 50 Hz IMU streams added `243 MB` in `2 h` because `accelerometer` and `gravity` duplicate `linear_acceleration`.
- **Decision:**
  1. Add `fuse_multiline_journey_hmm` (`--line AUTO` default in `fuse_journey_hmm.py`) to split journeys at transfer walk bursts (`>= 60` steps) and `line_switch` events, identify each leg's line automatically, and output one stitched multi-leg CSV + PocketPal brief.
  2. Reset causal ML rolling quantiles (`resetTrainBaseline()`) after `>= 25 s` transfer walks and on `line_switch`, and hold active ML dwells up to `12 s` during brief quiet-motor phone handling (`imu_ml_classifier.py` + `ImuStopDetector.kt` parity).
  3. Record `linear_acceleration` + `gyroscope` + `magnetometer` + `step_detector` (falling back to raw `accelerometer` only if hardware `linear_acceleration` is absent) in `MotionSensorCollector.kt`.
- **Consequences:** Enables 1-command end-to-end HMM reconstruction across multi-line commutes, isolates each train line's vibration/magnetic baseline cleanly, and cuts phone storage growth by ~40% ahead of PC-based analysis.



