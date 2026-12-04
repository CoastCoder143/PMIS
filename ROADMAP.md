# PMIS Implementation Roadmap (ROADMAP.md)

| Phase | Title | Status | Completion Criteria |
|---|---|---|---|
| 0 | Repository initialisation & governance | **Done** | Directory structure, `LICENSE`, `AGENTS.md`, continuity docs, `.gitignore` |
| 1 | Hardware capability research & diagnostic toolkit | **In Progress (Host Ready, Physical Audit Pending)** | `HARDWARE_AUDIT.md`, `SENSOR_INVENTORY.md`, `ANDROID_CAPABILITIES.md`, `adb_device_audit.py` + `termux_device_audit.sh` tested; pending physical OnePlus Nord 4 execution |
| 2 | Open-source software & literature review | **Done (Baseline)** | `SOFTWARE_REGISTER.md` and `LITERATURE_REVIEW.md` documented with licenses & relevance |
| 3 | Verified Singapore MRT reference database | **In Progress -> Executing** | Automated LTA + data.gov.sg fetch, build, validation (`MRT_DATA_VALIDATION.md`), SQLite + GeoJSON + CSV + `mrt_network.json` |
| 4 | Android application foundation | **Implemented (Uncompiled)** | Zero-GMS Kotlin Gradle project (`core`, `storage`, `collectors`, `modules/mrt`, `app`); blocked on host JDK/Android SDK |
| 5 | Raw GPS & motion sensor recorder | **Implemented (Uncompiled)** | `GpsLocationCollector`, `MotionSensorCollector`, `SystemTelemetryCollector` + Day-1 `phyphox`/GPX importers |
| 6 | Reliable screen-off recording | **Implemented (Physically Untested)** | `MrtRecordingService` (`FOREGROUND_SERVICE_TYPE_LOCATION`, `PARTIAL_WAKE_LOCK`, OxygenOS instructions) |
| 7 | GPS coordinate passage detection | **Implemented & Synthetically Tested** | `gps_passage_v1.0.0` in Python & Kotlin with CPA interpolation, hysteresis, accuracy/age gating |
| 8 | MRT line & sequence matching | **Implemented & Synthetically Tested** | Directional graph matching supporting branches (`CG1`/`CG2`) & loops (`CCL6`) |
| 9 | Journey event storage & export | **Implemented & Tested (Python)** | 21-table SQLite WAL store + CSV/JSON/GeoJSON/GPX/SQLite/GeoPackage exports |
| 10 | Motion-based arrival/departure detection | **Experimental Baseline** | `motion_fsm_v0.1.0` orientation-independent FSM implemented & synthetically tested; awaits field calibration |
| 11 | Initial physical field testing | **Pending User Action** | Stage A above-ground EWL recording via `phyphox`+`GPSTest` or compiled PMIS APK |
| 12 | Underground station sequence reconstruction | **Planned** | HMM/DP sequence matcher tuned on Stage B underground recordings |
| 13 | Detection confidence & quality controls | **Baseline Implemented** | Structured confidence levels & uncertainty; empirical calibration pending field ground truth |
| 14 | Statistical travel time analysis | **Implemented (Python)** | Descriptive stats, quantiles (p90/p95/p99), peak/off-peak, directional comparisons |
| 15 | QGIS interoperability | **Implemented & Tested** | WGS84 GeoPackage (`.gpkg`), GeoJSON footprints & station layers |
| 16 | Historical journey dashboard | **Planned** | Desktop/mobile journey browser & reliability dashboard |
| 17 | Battery & storage optimisation | **Planned** | Field benchmarks on OnePlus Nord 4, batching & compressed chunk evaluation |
| 18 | Stable MRT module release | **Planned** | Validated APK release + benchmarks meeting Section 20.6 targets |
| 19 | Additional mobile intelligence modules | **Future** | Cycling, Telecom, Cross-border, Environmental, Engineering Field, External BLE/USB instruments |
| 20 | Optional local LLM & Linux integration | **Future** | Benchmarked `llama.cpp` / `LiteRT-LM` + Termux/Oracle VM optional sync |
