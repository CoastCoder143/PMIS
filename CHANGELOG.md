# Changelog (CHANGELOG.md)

## [0.12.0] - 2026-12-13
### Added
- **Multi-Line HMM Segmentation (`fuse_multiline_journey_hmm`, `hmm_multiline_v1.0.0`):** `fuse_journey_hmm.py` now defaults to `--line AUTO`, automatically splitting multi-line journeys at `>= 60`-step interchange walk bursts and `line_switch` events, scoring each leg's MRT line using manual confirmations, fresh GPS, and Wi-Fi fingerprints, running per-leg Viterbi HMM, and stitching end-to-end timetables with transfer walk durations.
- **Cross-Line Train Baseline Reset & ML Phone-Check Hold (`ImuStopDetector.kt`, `imu_ml_classifier.py`, `MrtRecordingService.kt`):** Resets causal rolling sensor quantiles (`resetTrainBaseline()`) on `line_switch` events and post-`25+ s` transfer walks so different rolling stock (e.g., EWL vs. CCL vs. NEL) start with a clean baseline, and holds active ML dwells up to `12 s` across brief phone handling (`gyro` with idle motor) without splitting or dropping stops.
- **Lean 3-Stream 50 Hz IMU Persistence (`MotionSensorCollector.kt`):** Skips redundant 50 Hz `TYPE_ACCELEROMETER` and `TYPE_GRAVITY` logging when hardware `TYPE_LINEAR_ACCELERATION` is available (retaining `linear_acceleration`, `gyroscope`, `magnetometer`, and `step_detector`), cutting SQLite growth and USB transfer volume by ~40% with zero analytical loss.

## [0.11.0] - 2026-12-13
### Added
- **Pedometer-Triggered 2-Line Interchange Auto-Switcher (`GpsStationPassageDetector.kt`, `MrtRecordingService.kt`):** Uses verified step-burst telemetry (`270–318` steps during `Buona Vista` & `Serangoon` transfers vs. `0–11` steps in-carriage) to automatically switch `activeLineCode` to the opposite line (`pedometer_2line_interchange_switch`) after `>= 60` continuous walking steps at any **2-line** interchange (`EW21/CC22`, `NE12/CC13`, `EW12/DT14`, etc.) and re-anchor `RadioStationFingerprinter` for Platform B — while intentionally keeping `3+`-line interchanges (`EW16`, `CC1`, `NS27`) unchanged.
- **Smarter `ActiveCollectionAdvisor` for Wi-Fi-Dead Tunnels:** Marks stations as mapped when they have `>= 3` clean Wi-Fi APs **or** `>= 2` repeat-verified Cell towers (`cellMaxSamples >= 2`), preventing endless prompts at Wi-Fi-dead underground stations such as `EW16 Outram Park` (`0` APs, `2` Cell towers verified over `4` scans).
- **Onset/Offset Braking & Launch Edge Snapping (`ImuStopDetector.kt`, `imu_ml_classifier.py`):** Refines ML dwell boundaries past early coast-braking shifts into the first `3 s` settled low-traction window and trims trailing active magnetic traction launch seconds (tightening Dec 12 arrival MAE `7.5 s → 6.0 s` and departure MAE `4.3 s → 3.4 s`).
- **1-Tap Radio Map JSON Export/Import & Raw-Journey Cleanup (`PmisDatabaseHelper.kt`, `JourneyExporter.kt`, `MainActivity.kt`):** Added non-destructive JSON export/import (`Downloads/PMIS/radio_map/`) plus **Clear Recorded Journeys (Keep Radio Map)** (`DELETE FROM journeys` + `VACUUM`), enabling phone storage compaction after archiving raw recordings to PC while preserving all learned Wi-Fi + Cell fingerprints.

### Verified (Field Data — `2026-12-13` Outbound `EWL → CCL → NEL → NE18` & Return `NEL → CCL → EWL`)
- Verified outbound (`60.7 min`, `831` steps, `-8%` battery, `0` drops) and return (`53.9 min`, `599` steps, `-5%` battery, `0` drops) across `SM-A326B`: Platform A vs. Platform B Wi-Fi showed **`0.0%` BSSID overlap** at both `Buona Vista` and `Serangoon`, validating dual-platform fingerprinting; radio map grew from **`457 → 722` clean Wi-Fi APs across `39` stations + `94` Cell towers across `40` stations**.

## [0.10.0] - 2026-12-13
### Added
- **GPS-Calibrated 3D Magnetic Traction Classifier (`ImuStopDetector.kt`, `MrtRecordingService.kt`, `MrtRecordingActivity.kt`):** Added full 3D magnetometer vector variance (`magVecStdUt = sqrt(var_x + var_y + var_z)`) and 1 s total-field shift (`magDeltaUt`) tracking alongside scalar `magStdUt`, calibrated directly against `2,958` fresh GPS fixes (`3.3 m` avg accuracy) on the `2026-12-12` `EW26 → EW1` ride (`Idle` `< 1.4 / 3.0 / 3.5 µT` vs. `Cruising` `>= 1.4 / 3.0 / 3.5 µT` vs. `Traction Surge` `>= 4.0 / 7.5 / 12.0 µT`). Live status now displays `Magnetics: <µT> (σ=..., 3D=..., Δ=... — <label>)`.
- **Per-Ride Balanced 6-Ride 18-Feature IMU ML Retrain (`imu_ml_gbdt_v1.1.0`):** Retrained the causal GBDT stop classifier across `6,398` GPS-labeled 1 s buckets spanning all 6 `SM-A326B` EWL rides (adding `2,807 s` from `2026-12-12`, including `EW3 → EW1` pocket mode) with 4 new 3D magnetic features (`mag_vec_std_med5`, `mag_vec_std_max5`, `mag_vec_std_ratio`, `mag_delta_med5`) and equal per-ride class-balanced sample weighting (`17,766 bytes` pure JSON; **6-ride LORO mean ROC-AUC `0.9296`**, `Dec12` hold-out AUC **`0.9488`**; zero regressions: **`24/24`** Dec 8, **`23/23`** Dec 10, **`26/26`** Dec 12).
- **Unit Tests:** Updated ML parity assertions to `imu_ml_gbdt_v1.1.0` (`18` features) and added `liveImuSummaryClassifies3dMagneticTractionStates` testing constant-norm 3D vector swings and `Δ >= 12 µT` traction surges.

### Verified (Field Data — `2026-12-12` `EW26 → EW1`, 70.80 min + Pocket Test `EW3 → EW1`)
- Verified `v0.9.0` live on `SM-A326B` (`2,958` fresh GPS fixes at `3.3 m` avg acc, `17/17` above-ground GPS stations including `EW2 Tampines` L3 centroid at `22.17 m` even inside pocket, `26/26` consecutive ML stops, `26` automatic radio matches with only `3` manual confirms vs. `12` previously, offline `station_wifi_fingerprints` expanded `216 → 457` clean APs across `25` EWL stations).
- Verified `EW3 → EW1` **pocket mode** (`328` GPS fixes down to `1.7 m` at `EW1`, `3/3` ML stops, `3/3` radio matches) and exported fused HMM timetable (`26/26`, `Missing=0`).

## [0.9.0] - 2026-12-12
### Added
- **Tiny On-Device GBDT IMU Stop Classifier (`imu_ml_gbdt_v1.0.0`):** Trained a 40-tree depth-3 gradient boosted model (`tools/train_imu_ml/train_imu_stop_classifier.py`) across `3,591` GPS-labeled 1 s sensor windows from 5 real `SM-A326B` EWL rides using 14 causal ride-normalized accel/gyro/mag/step features (**mean LORO ROC-AUC `0.9153`, F1 `0.7451`**; `17,288 bytes` pure JSON asset `imu_stop_gbdt_v1.json`). Implemented zero-dependency evaluators in Kotlin (`ImuStopMlModel.kt` + `ImuMlAssetRepository.kt` + `ImuStopDetector.kt`) and Python (`imu_ml_classifier.py`).
- **Offline Viterbi / HMM Multi-Sensor Fusion (`hmm_fusion_v1.0.0`):** Added `python/pmis/algorithms/hmm_station_matcher.py` and Termux-friendly CLI `tools/export/fuse_journey_hmm.py` jointly fusing ML IMU stops, GPS, Wi-Fi BSSID fingerprints, CellInfo, manual confirmations, and inter-station cycle-time priors (with `step=0` split-dwell self-healing & exact forward-backward confidence margins) — generating `<jid>_hmm_timetable.csv` and PocketPal-ready `<jid>_ride_brief.txt` (`100%` station alignment verified on Dec 8 & Dec 10 rides).
- **Smart Active Learning Collection (`ActiveCollectionAdvisor`):** Counts learned stationary Wi-Fi APs per station (`RadioStationFingerprinter.wifiApCountForStation`) and keeps prompts silent at well-mapped stations (`>= 3` APs) while triggering opportunistic Wi-Fi scans and an on-screen nudge only at under-mapped stops (`EW16`, `EW4`).

## [0.8.0] - 2026-12-12
### Added
- **Level-3 Platform Centroids for Mixed-Elevation Interchanges:** `build_mrt_database.py` now uses LTA `RTS_LVL_NU == 3` elevated platform centroids for mixed-elevation interchanges (`EW2`, `EW8`, `EW21`, `CG1`, `NS9`), moving `EW2 Tampines` `171 m` southeast directly onto the EWL platform (`33 m` from Dec 10 stop, `61 m` from Dec 8 stop) while keeping full complex footprints in `mrt_station_footprints.geojson`.
- **Radio Fingerprinter Learning & Cooldown Hardening (`radio_fp_v1.2.0`):** Widened anchor learning window (`[-10 s, +12 s]` → `[-25 s, +30 s]`) to span Samsung `31 s` Wi-Fi scan cadence, cleared active anchor immediately on IMU departure transition (`wasImuStationary && !nowImuStat`), widened GPS/manual anchor distance gates (`55 m` / `80 m` → `125 m` / `140 m` matching `138 m` 6-car train length), prevented post-departure double-fires (`matchCooldownNs` `45 s` → `120 s` + fresh-observation check), and guarded empty manual confirms in `MrtRecordingActivity`.
- **GNSS Cold-Start Displacement Speed Fallback (`gps_passage_v1.5.0`):** Computes displacement speed (`haversine / dt`) whenever `dt in 0.5..5.0 s`, `accuracy <= 15 m`, raw `speed_mps < 0.5`, and displacement velocity `>= 3.0 m/s`, preventing false `unexpected_stop` events when MediaTek GNSS emits `0.0 m/s` on post-tunnel acquisition (`EW8`).
- **Magnetometer-Aware Quiet-Vibration Dwell Hold (`imu_dwell_v2.3.0`):** Holds stationary dwells across up to `12 s` of modest boarding/HVAC vibration (`exitTh < med <= exitTh + 0.18 m/s²`) when magnetometer confirms idle motor variance (`mag_std < 2.5 µT`), preventing premature departure cuts like `EW4 Tanah Merah`.

### Verified (Field Data — `2026-12-10` `EW24 → EW1`, 60.29 min)
- Verified `imu_dwell_v2.2.0` detected `22 / 22` consecutive stops (`EW22–EW1`) with zero splits, and `radio_fp_v1.1.0` matched `12` stations (`100%` precision) despite a 42-minute offline GNSS cold start (`18:22–19:03`).

## [0.7.0] - 2026-12-09
### Added
- **Canopy-Multipath Departure Guard & 125 m Platform Radius (`gps_passage_v1.4.0`):** Kotlin & Python GPS detectors now widen `proximity_radius_m` to `125.0 m` (`exit_hysteresis_radius_m = 175.0 m`) to capture large interchange platforms like `EW2 Tampines` (`116 m`), and require `3` consecutive moving fixes (`>= 1.6 m/s`, `accuracy <= 25 m`) inside the station zone (resetting if speed drops `<= 1.1 m/s`) so elevated station canopy multipath blips (observed at `EW3–EW6`) never trigger false departures.
- **Magnetometer-Verified & Gyro-Handling-Tolerant Dwell Detector (`imu_dwell_v2.2.0`):** Kotlin `ImuStopDetector` & Python `detect_imu_dwells` now exclude device-handling seconds (`gyro >= 0.35 rad/s` without traction surge) from the trailing 240 s baseline, hold dwells across up to `40 s` of stationary phone handling without splitting stops (`EW22`, `EW18`, `EW11`), block premature entry during braking (`mag_std >= 5.0 µT`), and cut departures sharply on `10+ µT` magnetometer traction surges.
- **Unit Tests:** Added Kotlin & Python tests covering 116 m platform capture, canopy multipath departure suppression, gyro-handling hold, and magnetometer traction-surge departure cutting.

### Verified (Field Data — `2026-12-08` `EW24 → EW1`, 63.16 min)
- Verified `Wireless@SGx` AP BSSID uniqueness across `24` EWL stations (`111 / 111` unique factory MACs with `0` cross-station overlap, `0` randomized MACs, captured across `21 / 24` stations including underground CBD platforms).
- Verified expired-SIM cellular logger (`1,276` rows, `25` unique CIs across Singtel `525-1`, M1 `525-3`, StarHub `525-5`, SIMBA `525-10`, `13` unique CIs matched to offline OpenCelliD `MCC 525` DB including underground `EW17` & `EW11`).

## [0.6.0] - 2026-12-07
### Added
- **Bundled Offline Singapore Cell Tower Table (`MCC 525`):** Reproducible builder [build_sg_cell_database.py](tools/import_cell_data/build_sg_cell_database.py) filtering OpenCelliD (`2026-10-06`, CC BY-SA 4.0) to `40,117` Singapore towers (`14,037` within 500 m of an MRT station; `2,830` LTE + `2,912` NR 5G + `34,280` UMTS + `95` GSM) packaged into a `645 KB` offline Android asset (`sg_cell_towers_mcc525.csv.gz`) with `O(1)` `OfflineCellTowerLookup` displaying live approximate location & nearest MRT station on screen.
- **Optional AOSP `LocationManager.NETWORK_PROVIDER` Fallback (`gps_passage_v1.3.0`):** Pure-AOSP network location fallback (zero Play Services SDK) active only when GPS is absent for `>= 6 s` and accuracy `<= 85 m` — supports hotspot-tethered rides (e.g. sharing hotspot from another phone to the expired-SIM A32) and automatically trains local offline Wi-Fi + Cell station fingerprints on sharp (`<= 65 m`) station passages.

## [0.5.0] - 2026-12-06
### Added
- **Passive Wi-Fi BSSID Scanner (`WifiScanCollector`):** Pure-AOSP `WifiManager` periodic scanner (`12 s` cadence, works even with Wi-Fi OFF when Wi-Fi scanning is enabled) writing raw BSSID/SSID/RSSI/frequency observations to `wifi_observations` and exporting `*_wifi.csv`.
- **Cellular Tower Logger (`CellSignalCollector`):** Pure-AOSP `TelephonyManager.requestCellInfoUpdate` (`5 s` cadence, `allCellInfo` fallback) logging LTE/NR/WCDMA/GSM `CI`, `PCI`, `TAC`, `EARFCN`, `MCC/MNC`, `RSRP`, `RSRQ`, `RSSNR`, and `TA` to `cell_observations` and exporting `*_cell.csv` — verified working with an expired SIM card (`emergencyOnly` LTE camp, zero mobile plan).
- **Self-Learning Offline Radio Station Fingerprinter (`radio_fp_v1.0.0`):** Kotlin (`RadioStationFingerprinter`) & Python (`radio_fingerprinter.py`) engine that learns stationary Wi-Fi APs & Cell towers whenever anchored by GPS arrival, boarding station, or manual confirmation, automatically rejects moving mobile hotspots seen across ≥ 2 stations, emits `radio_station_match` events, and drives automatic interchange `line_switch` without GPS.
- **Safe SQLite Schema `v1 → v2` (`schema_version 2.0.0`):** Additive `onUpgrade` migration in `PmisDatabaseHelper` & Python `schema.py`/`store.py` adding `wifi_observations`, `cell_observations`, `station_wifi_fingerprints`, and `station_cell_fingerprints` without altering existing journeys.
- **1-Tap Next-Station Confirm & Track-Order Station Picker:** Dynamic line-ordered station dropdown across all `145` operational Singapore MRT stations (natural code sort in `AUTO`, track sequence order per line) plus 1-tap `Confirm Next: <Station>` button and live Wi-Fi / Cellular / Radio Map readouts in `MrtRecordingActivity` and `JourneyReviewActivity`.

### Changed
- Upgraded Kotlin `ImuStopDetector` and Python `detect_imu_dwells` to **`imu_dwell_v2.1.0`**, excluding `WALKING / TRANSFER` seconds (`step_detector` or `meanMag >= 1.15 m/s²`) from the 240 s trailing `p15`–`p75` adaptive baseline so pre-boarding platform walks do not inflate train dwell thresholds.

## [0.4.0] - 2026-12-06
### Added
- **Raw Satellite Status (`GnssStatus.Callback`)** in `GpsLocationCollector` & `MrtRecordingService`: live used/visible satellite counts and `CN0 (dB-Hz)` readout (`tunnel / no sky` vs `locking` vs `OK`), logged in `system_telemetry.notes` at zero extra radio power.
- **Hardware Step Detector (`Sensor.TYPE_STEP_DETECTOR`)** in `MotionSensorCollector` (`ACTIVITY_RECOGNITION`): logs discrete step events to `motion_observations`, classifies live `WALKING / TRANSFER` state, and prevents walking transfers from triggering false train dwells.
- **Live & Post-Ride Human-Readable IMU Summary:** live `Motion State` (`STOPPED`, `CRUISING`, `ACCEL / BRAKE`, `WALKING / TRANSFER`, `HANDLING`), `Ride Roughness` RMS (`Smooth`/`Moderate`/`Rough`), and `Magnetic Traction Load` (`µT` + `σ` traction surge) in `MrtRecordingActivity`; journey selector + IMU summary + monospace **Per-Segment Run & Dwell Table** (GPS & IMU backup) in `JourneyReviewActivity`.
- **Multi-Line Auto-Detect & Interchange Switching (`gps_passage_v1.2.0`)** in both Kotlin and Python: default `AUTO (Multi-Line)` mode, automatic `line_switch` detection across interchanges, and live `onManualStationOverride()` when confirming a station mid-ride.

## [0.3.0] - 2026-12-06
### Added
- `PowerManager.isPowerSaveMode` check in `MrtRecordingActivity` screen-off GPS readiness banner with one-tap redirect to Battery Saver settings (since Power Saving Mode forces `GPS_DISABLED_WHEN_SCREEN_OFF` even when battery-whitelisted).
- Unit tests in Kotlin and Python verifying smooth seated train stop separation (`0.08 m/s²` stopped vs `0.22 m/s²` cruising).

### Changed
- Upgraded Kotlin `ImuStopDetector` and Python `detect_imu_dwells` from fixed thresholds (`imu_dwell_v1.0.0`) to causal adaptive rolling-quantile baseline **`imu_dwell_v2.0.0`** (240 s trailing `p15`–`p75` contrast), calibrated across 4 real `SM-A326B` EWL and TEL field rides (`16/16` stops recovered on 41-min zero-GPS night EWL ride; `12/12` on morning EWL; `5/5` on Dec 3 EWL).

## [0.2.0] - 2026-12-05
### Added
- On-device streaming 50 Hz IMU stop/dwell detector `ImuStopDetector` (`imu_dwell_v1.0.0`) wired into `MrtRecordingService` and live status UI, calibrated from Stage A Samsung `SM-A326B` EWL field observations.
- Python `detect_imu_dwells` (`imu_dwell_v1.0.0`) and `fuse_gps_and_imu_dwells` in `python/pmis/algorithms/motion_analyzer.py` to recover GPS-blackout stations and interrupted departures.
- `ACCESS_BACKGROUND_LOCATION` and `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` declarations plus in-app screen-off GPS & Unrestricted Battery readiness indicator/button in `MrtRecordingActivity`.
- Kotlin and Python unit tests covering re-stamped cached GPS fixes, post-gap `0.0 m/s` departure suppression, `missing_station` detection, IMU phone-handling burst merging, and GPS+IMU fusion.

### Fixed
- Upgraded Kotlin `GpsStationPassageDetector` and Python `gps_station_detector.py` to `gps_passage_v1.1.0`: filters post-gap re-stamped cached fixes (`dt > 5 s` with `< 1 m` movement or `gps` `speed_mps == null`), prevents bogus `0.0 m/s` departures after GPS blackouts, avoids CPA interpolation across gaps, and adds Kotlin `missing_station` parity.

## [0.1.0] - 2026-12-03
### Added
- Initialized PMIS repository structure, Apache-2.0 `LICENSE`, `AGENTS.md`, `DECISIONS.md`, `ROADMAP.md`, `PROJECT_STATUS.md`, `KNOWN_ISSUES.md`.
- Phase 0 hardware audit documentation and reproducible ADB/Termux diagnostic scripts (`tools/device_audit/`).
- Open-source software register (`docs/SOFTWARE_REGISTER.md`) and literature review (`docs/LITERATURE_REVIEW.md`).
- Official Singapore MRT reference data importer, builder, and validator (`tools/import_mrt_data/`).
- Python PMIS core package (`python/pmis/`): 21-table SQLite WAL store, MRT network graph, GPS passage detector (`gps_passage_v1.0.0`), orientation-independent motion FSM (`motion_fsm_v0.1.0`), journey metrics & statistics, FOSS recorder importers (`phyphox`, GPX), exporters (CSV/JSON/GeoJSON/GPX/SQLite/GeoPackage), and 14-scenario synthetic generator.
- Native zero-GMS Android Kotlin project (`android/`) implementing `LocationManager` + `SensorManager` foreground recording, offline `mrt_network.json` matching, SQLite WAL storage, review UI, hardware diagnostics, and export.
- Automated Python `unittest` suite (`tests/`).
