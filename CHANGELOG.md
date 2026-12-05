# Changelog (CHANGELOG.md)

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
