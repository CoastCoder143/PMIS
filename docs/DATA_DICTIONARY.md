# PMIS Data Dictionary (`DATA_DICTIONARY.md`)

## 1. Units & Conventions
- **Latitude / Longitude:** Decimal degrees in WGS84 (`EPSG:4326`).
- **SVY21 Easting / Northing:** Metres in Singapore SVY21 (`EPSG:3414`) for reference stations.
- **Speed:** Metres per second ($\text{m/s}$).
- **Horizontal / Vertical Accuracy:** Metres ($\text{m}$, 68% confidence radius per Android `Location`).
- **Acceleration (`ax`, `ay`, `az`):** $\text{m/s}^2$ (Android SensorManager convention).
- **Gyroscope (`gx`, `gy`, `gz`):** $\text{rad/s}$.
- **Magnetometer (`mx`, `my`, `mz`):** $\mu\text{T}$.
- **UTC Timestamps:** Integer milliseconds since `1970-01-01T00:00:00Z` (`utc_epoch_ms`), displayed in `Asia/Singapore` (UTC+08:00).
- **Monotonic Timestamps:** Integer nanoseconds since boot including sleep (`elapsed_realtime_ns`).
- **Durations:** Seconds ($\text{s}$), derived strictly from `(end_elapsed_ns - start_elapsed_ns) / 1e9`.

## 2. Core SQLite Tables (21 Tables)

1. `schema_version` — Schema version & applied migration history.
2. `devices` — Registered physical/synthetic device metadata (`device_id`, manufacturer, model, OS).
3. `device_capabilities` — JSON capability snapshots linked to Phase 0 audit runs.
4. `sensor_definitions` — Observed hardware/virtual sensor parameters per device.
5. `collection_profiles` — Configurable target sampling rates and retention rules.
6. `algorithm_versions` — Versioned algorithm identifiers, descriptions, and parameters JSON.
7. `dataset_versions` — MRT reference dataset versions, source URLs, and licences.
8. `mrt_lines`, `mrt_stations`, `mrt_station_line_membership`, `mrt_service_patterns`, `mrt_network_edges` — Offline Singapore MRT network reference tables.
9. `journeys` — Recording sessions (`journey_id`, `line_code`, `direction`, `boarding_station_id`, `mode` [`automatic`|`calibration`|`synthetic`|`imported`], `status` [`recording`|`completed`|`interrupted`|`recovered`], `start/end` UTC & monotonic timestamps).
10. `location_observations` — Raw GNSS fixes (`lat`, `lon`, `altitude_m`, `accuracy_m`, `vertical_accuracy_m`, `speed_mps`, `speed_accuracy_mps`, `bearing_deg`, `bearing_accuracy_deg`, `provider`, `fix_age_s`, `is_fresh`, `is_gnss_available`).
11. `motion_observations` — Raw IMU samples (`sensor_type`, `x`, `y`, `z`, `accuracy_status`, `utc_epoch_ms`, `elapsed_realtime_ns`).
12. `network_observations` — Optional cellular/Wi-Fi metadata (`obs_type`, `network_type`, `signal_dbm`, `quality_metric`, `pseudonymised_id`, `frequency_mhz`).
13. `system_telemetry` — Battery %, temperature ($^\circ\text{C}$), available RAM (MB), free storage (MB), dropped sample counts, lifecycle event tags.
14. `detected_events` — Versioned algorithm outputs (`event_type`, `station_id`, `event_utc_ms`, `event_elapsed_ns`, `timestamp_uncertainty_s`, `detection_method`, `supporting_evidence_json`, `confidence_level`, `confidence_score`, `gps_available`, `is_manually_confirmed`, `algorithm_version`, `detection_status`, `source_observation_ids_json`).
15. `manual_confirmations` — User ground-truth/corrections preserving audit trail (`target_event_id`, `original_station_id`, `confirmed_station_id`, `confirmed_event_type`, `confirmed_utc_ms`, `confirmed_elapsed_ns`, `notes`).
16. `segment_measurements` — Derived station-to-station metrics (`from_station_id`, `to_station_id`, `segment_running_s`, `arrival_to_arrival_s`, `departure_to_departure_s`, `passage_to_passage_s`, `unexpected_stop_s`, `algorithm_version`).
17. `journey_summaries` — Aggregate journey metrics (`total_recorded_s`, `in_train_s`, `expected_stations_count`, `detected_stations_count`, `detection_coverage`, `unexpected_stop_total_s`, `algorithm_version`).
18. `data_quality_flags` — Explicit anomaly, stale-data, crash-recovery, and discrepancy flags.

## 3. Missing Data Policy
Missing derived timestamps (`station_arrival`, `station_departure`, `station_passage`) MUST remain `NULL` / `None`. Dependent metrics (`dwell_time_s`, `segment_running_s`, etc.) MUST remain `NULL` / `None` rather than substituting estimated or interpolated placeholders without explicit algorithm flagging.
