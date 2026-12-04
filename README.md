# Personal Mobile Intelligence System (PMIS)

An open-source, local-first, offline-capable mobile data collection, edge computing, and longitudinal analytics platform built for Android smartphones and desktop Python/QGIS workflows.

## Core Principles

- **S$0 software expenditure**, **100% free and open-source** application stack (Apache-2.0 for PMIS; zero Google Play Services dependencies, zero proprietary SDKs, zero mandatory cloud services).
- **Local data ownership**: All raw sensor observations, SQLite databases, and exports reside locally under user control.
- **Evidence-driven engineering**: Every capability separates officially documented specifications, independently verified behavior, simulated tests, and real field observations.
- **First operational module**: **MRT Travel Time Intelligence (MTTI)** — automated recording and timing of Singapore MRT journeys during ordinary daily commutes.

## Repository Layout

- `android/` — Native Kotlin Android application (pure AOSP `LocationManager` + `SensorManager` foreground service, offline SQLite, zero GMS).
- `python/pmis/` — Core data store, geospatial MRT graph, GPS passage & motion-based station detectors, metrics/statistics, FOSS recorder importers (`phyphox`, GPX), exporters (CSV/JSON/GeoJSON/GPX/SQLite/GeoPackage), and synthetic test generator.
- `tools/device_audit/` — Read-only ADB and Termux scripts for Phase 0 physical hardware & sensor auditing.
- `tools/import_mrt_data/` — Reproducible downloader, builder, and validator for official LTA DataMall and `data.gov.sg` Singapore MRT datasets.
- `data/` — Official raw downloads (`data/raw/`), processed SQLite/GeoJSON/CSV/network graph (`data/processed/`), and clearly labelled synthetic test datasets (`data/synthetic/`).
- `tests/` — Automated unit, synthetic, and integration tests runnable with Python `unittest`.
- `docs/` — Hardware audit, sensor inventory, Android capabilities, architecture, software register, literature review, MRT data documentation, data dictionary, installation, field testing, and benchmarks.

## Quick Start (Windows Python Environment)

```powershell
# 1. Fetch & build official Singapore MRT reference database
python tools/import_mrt_data/fetch_sources.py
python tools/import_mrt_data/build_mrt_database.py
python tools/import_mrt_data/validate_mrt_database.py

# 2. Run automated test suite
$env:PYTHONPATH = "python"
python -m unittest discover -s tests -v
```

See [docs/INSTALLATION.md](docs/INSTALLATION.md) for Android SDK setup and Day-1 FOSS field collection (`phyphox` + `GPSTest`), and [docs/FIELD_TESTING.md](docs/FIELD_TESTING.md) for physical testing procedures.
