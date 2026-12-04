# AGENTS.md — PMIS Continuity & Engineering Rules

## 1. Project Objectives
Transform the user's Android smartphone (preliminary target: OnePlus Nord 4) into an open-source, offline-capable, local-first mobile data collection and longitudinal intelligence instrument. First operational priority: **MRT Travel Time Intelligence (MTTI)** for Singapore MRT journeys.

## 2. Non-Negotiable Constraints
- **Budget:** S$0 initial and S$0 recurring software expenditure.
- **Licensing:** Free and open-source software only (PMIS code is Apache-2.0). Never introduce proprietary SDKs, Google Play Services (`com.google.android.gms`), paid APIs, analytics, ads, or mandatory cloud dependencies.
- **Offline & Local-First:** Core recording, station matching, storage, and export must operate 100% offline. No silent background collection outside explicit user-started sessions.
- **No Root / No Bootloader Unlock:** Must run on stock unrooted Android unless a future capability demonstrably proves otherwise.
- **Raw Data Immutability:** Never overwrite or discard raw observations when reprocessing journeys. Every derived event must reference an explicit `algorithm_version` and preserve missing values as `NULL`/`None`.

## 3. Evidence Classification Rules
Every factual claim in docs, code comments, and reports must distinguish:
- `[Officially Documented]` (Android API docs, LTA DataMall, data.gov.sg)
- `[Manufacturer Claim]` (OnePlus / Qualcomm spec sheets)
- `[Independently Verified]` (directly observed in repo files, ADB output, or local tests)
- `[Published Research]` (peer-reviewed papers)
- `[Synthetic / Simulated]` (controlled test datasets — never presented as field observations)
- `[Unverified — Physical Audit Required]`

Never fabricate hardware measurements, download results, Gradle builds, APK installs, or field observations.

## 4. Development & Testing Conventions
- **Python:** Python 3.14+, standard library `unittest` (do not assume `pytest` is installed), `PYTHONPATH=python` or editable install. Prefer `pyproj` / `shapely` / `numpy` / `scipy` / `pandas` / `geopandas`.
- **Android:** Pure AOSP APIs (`LocationManager`, `SensorManager`, `SQLiteOpenHelper`, Foreground Service with `FOREGROUND_SERVICE_TYPE_LOCATION`), Kotlin + Gradle Kotlin DSL (`minSdk = 29`, `targetSdk = 35`).
- **Timestamps:** Always record BOTH absolute UTC (`utc_epoch_ms`) AND monotonic `elapsedRealtimeNanos` (`elapsed_realtime_ns`). Compute all durations, segment times, dwell times, and sensor alignments strictly from `elapsed_realtime_ns`. Display local times in `Asia/Singapore` (UTC+08:00).
- **Confidence Scores:** Distinguish heuristic scores from calibrated statistical probabilities. Never label heuristic scores as calibrated probabilities until field calibration exists.
- **Privacy:** Exclude `data/field_recordings/`, personal SQLite databases, GPX traces, signing keys, and `local.properties` from Git.

## 5. Session Startup Checklist
At the beginning of every future session:
1. Inspect repository status (`git status`, directory tree).
2. Read `AGENTS.md`.
3. Read `PROJECT_STATUS.md`.
4. Review `ROADMAP.md`, `DECISIONS.md`, and `KNOWN_ISSUES.md`.
5. Identify the highest-priority unblocked task and continue without repeating already completed research unless sources have changed.
