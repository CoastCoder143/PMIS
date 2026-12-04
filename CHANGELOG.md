# Changelog (CHANGELOG.md)

## [0.1.0] - 2026-12-03
### Added
- Initialized PMIS repository structure, Apache-2.0 `LICENSE`, `AGENTS.md`, `DECISIONS.md`, `ROADMAP.md`, `PROJECT_STATUS.md`, `KNOWN_ISSUES.md`.
- Phase 0 hardware audit documentation and reproducible ADB/Termux diagnostic scripts (`tools/device_audit/`).
- Open-source software register (`docs/SOFTWARE_REGISTER.md`) and literature review (`docs/LITERATURE_REVIEW.md`).
- Official Singapore MRT reference data importer, builder, and validator (`tools/import_mrt_data/`).
- Python PMIS core package (`python/pmis/`): 21-table SQLite WAL store, MRT network graph, GPS passage detector (`gps_passage_v1.0.0`), orientation-independent motion FSM (`motion_fsm_v0.1.0`), journey metrics & statistics, FOSS recorder importers (`phyphox`, GPX), exporters (CSV/JSON/GeoJSON/GPX/SQLite/GeoPackage), and 14-scenario synthetic generator.
- Native zero-GMS Android Kotlin project (`android/`) implementing `LocationManager` + `SensorManager` foreground recording, offline `mrt_network.json` matching, SQLite WAL storage, review UI, hardware diagnostics, and export.
- Automated Python `unittest` suite (`tests/`).
