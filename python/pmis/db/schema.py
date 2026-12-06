"""SQLite schema definition for PMIS (25 tables: core 21 + Wi-Fi/Cell radio observations & station fingerprints)."""

from __future__ import annotations

SCHEMA_VERSION = "2.0.0"

PMIS_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS schema_version (
    version TEXT PRIMARY KEY,
    applied_at_utc TEXT NOT NULL,
    notes TEXT
);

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

CREATE TABLE IF NOT EXISTS device_capabilities (
    capability_id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id TEXT NOT NULL,
    collected_at_utc TEXT NOT NULL,
    collection_method TEXT NOT NULL,
    capabilities_json TEXT NOT NULL,
    FOREIGN KEY (device_id) REFERENCES devices(device_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS sensor_definitions (
    sensor_def_id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id TEXT NOT NULL,
    sensor_name TEXT NOT NULL,
    vendor TEXT,
    sensor_type_id INTEGER,
    sensor_type_name TEXT,
    max_rate_hz REAL,
    power_ma REAL,
    wake_up INTEGER,
    FOREIGN KEY (device_id) REFERENCES devices(device_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS collection_profiles (
    profile_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    location_interval_ms INTEGER NOT NULL,
    motion_rate_hz INTEGER NOT NULL,
    enable_gyro INTEGER NOT NULL DEFAULT 1,
    enable_mag INTEGER NOT NULL DEFAULT 0,
    enable_network INTEGER NOT NULL DEFAULT 0,
    retention_days INTEGER,
    notes TEXT
);

CREATE TABLE IF NOT EXISTS algorithm_versions (
    algorithm_version TEXT PRIMARY KEY,
    algorithm_family TEXT NOT NULL,
    description TEXT NOT NULL,
    parameters_json TEXT NOT NULL,
    created_at_utc TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS dataset_versions (
    dataset_version TEXT PRIMARY KEY,
    created_at_utc TEXT NOT NULL,
    source_url TEXT NOT NULL,
    data_licence TEXT NOT NULL,
    notes TEXT
);

CREATE TABLE IF NOT EXISTS mrt_lines (
    line_code TEXT PRIMARY KEY,
    line_name TEXT NOT NULL,
    operator TEXT NOT NULL,
    colour_hex TEXT NOT NULL,
    is_circular INTEGER NOT NULL,
    has_branches INTEGER NOT NULL,
    operational_status TEXT NOT NULL,
    notes TEXT
);

CREATE TABLE IF NOT EXISTS mrt_stations (
    station_id TEXT PRIMARY KEY,
    station_name TEXT NOT NULL,
    station_codes TEXT NOT NULL,
    is_interchange INTEGER NOT NULL,
    latitude REAL NOT NULL,
    longitude REAL NOT NULL,
    crs TEXT NOT NULL,
    source_crs TEXT NOT NULL,
    svy21_easting REAL,
    svy21_northing REAL,
    coordinate_source TEXT NOT NULL,
    coordinate_accuracy_note TEXT,
    footprint_area_m2 REAL,
    elevation_type TEXT NOT NULL,
    operational_status TEXT NOT NULL,
    opening_date TEXT,
    dataset_version TEXT NOT NULL,
    FOREIGN KEY (dataset_version) REFERENCES dataset_versions(dataset_version)
);

CREATE TABLE IF NOT EXISTS mrt_station_line_membership (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    station_id TEXT NOT NULL,
    line_code TEXT NOT NULL,
    station_code TEXT NOT NULL,
    sequence_index INTEGER,
    branch_name TEXT NOT NULL,
    FOREIGN KEY (station_id) REFERENCES mrt_stations(station_id),
    FOREIGN KEY (line_code) REFERENCES mrt_lines(line_code),
    UNIQUE (station_id, line_code, branch_name)
);

CREATE TABLE IF NOT EXISTS mrt_service_patterns (
    pattern_id TEXT PRIMARY KEY,
    line_code TEXT NOT NULL,
    branch_name TEXT NOT NULL,
    description TEXT NOT NULL,
    terminal_start_station_id TEXT NOT NULL,
    terminal_end_station_id TEXT NOT NULL,
    is_active INTEGER NOT NULL DEFAULT 1,
    FOREIGN KEY (line_code) REFERENCES mrt_lines(line_code),
    FOREIGN KEY (terminal_start_station_id) REFERENCES mrt_stations(station_id),
    FOREIGN KEY (terminal_end_station_id) REFERENCES mrt_stations(station_id)
);

CREATE TABLE IF NOT EXISTS mrt_network_edges (
    edge_id INTEGER PRIMARY KEY AUTOINCREMENT,
    line_code TEXT NOT NULL,
    branch_name TEXT NOT NULL,
    direction TEXT NOT NULL,
    from_station_id TEXT NOT NULL,
    to_station_id TEXT NOT NULL,
    from_code TEXT NOT NULL,
    to_code TEXT NOT NULL,
    distance_m REAL NOT NULL,
    bearing_deg REAL NOT NULL,
    FOREIGN KEY (line_code) REFERENCES mrt_lines(line_code),
    FOREIGN KEY (from_station_id) REFERENCES mrt_stations(station_id),
    FOREIGN KEY (to_station_id) REFERENCES mrt_stations(station_id)
);

CREATE TABLE IF NOT EXISTS journeys (
    journey_id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    profile_id TEXT,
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
    FOREIGN KEY (device_id) REFERENCES devices(device_id),
    FOREIGN KEY (profile_id) REFERENCES collection_profiles(profile_id),
    FOREIGN KEY (line_code) REFERENCES mrt_lines(line_code)
);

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

CREATE TABLE IF NOT EXISTS network_observations (
    net_id INTEGER PRIMARY KEY AUTOINCREMENT,
    journey_id TEXT NOT NULL,
    utc_epoch_ms INTEGER NOT NULL,
    elapsed_realtime_ns INTEGER NOT NULL,
    obs_type TEXT NOT NULL,
    network_type TEXT,
    signal_dbm REAL,
    quality_metric REAL,
    frequency_mhz INTEGER,
    pseudonymised_id TEXT,
    FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE
);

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
    source_observation_ids_json TEXT,
    FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE,
    FOREIGN KEY (algorithm_version) REFERENCES algorithm_versions(algorithm_version),
    FOREIGN KEY (station_id) REFERENCES mrt_stations(station_id)
);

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
    FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE,
    FOREIGN KEY (target_event_id) REFERENCES detected_events(event_id) ON DELETE SET NULL,
    FOREIGN KEY (confirmed_station_id) REFERENCES mrt_stations(station_id)
);

CREATE TABLE IF NOT EXISTS segment_measurements (
    segment_id INTEGER PRIMARY KEY AUTOINCREMENT,
    journey_id TEXT NOT NULL,
    algorithm_version TEXT NOT NULL,
    from_station_id TEXT NOT NULL,
    to_station_id TEXT NOT NULL,
    segment_running_s REAL,
    arrival_to_arrival_s REAL,
    departure_to_departure_s REAL,
    passage_to_passage_s REAL,
    unexpected_stop_s REAL,
    FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE,
    FOREIGN KEY (algorithm_version) REFERENCES algorithm_versions(algorithm_version),
    FOREIGN KEY (from_station_id) REFERENCES mrt_stations(station_id),
    FOREIGN KEY (to_station_id) REFERENCES mrt_stations(station_id)
);

CREATE TABLE IF NOT EXISTS journey_summaries (
    summary_id INTEGER PRIMARY KEY AUTOINCREMENT,
    journey_id TEXT NOT NULL,
    algorithm_version TEXT NOT NULL,
    total_recorded_s REAL,
    in_train_s REAL,
    expected_stations_count INTEGER,
    detected_stations_count INTEGER NOT NULL,
    detection_coverage REAL,
    unexpected_stop_total_s REAL NOT NULL DEFAULT 0.0,
    computed_at_utc TEXT NOT NULL,
    FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE,
    FOREIGN KEY (algorithm_version) REFERENCES algorithm_versions(algorithm_version),
    UNIQUE (journey_id, algorithm_version)
);

CREATE TABLE IF NOT EXISTS data_quality_flags (
    flag_id INTEGER PRIMARY KEY AUTOINCREMENT,
    journey_id TEXT,
    entity_type TEXT NOT NULL,
    entity_id TEXT,
    severity TEXT NOT NULL,
    flag_code TEXT NOT NULL,
    description TEXT NOT NULL,
    created_at_utc TEXT NOT NULL,
    FOREIGN KEY (journey_id) REFERENCES journeys(journey_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_loc_journey_time ON location_observations(journey_id, elapsed_realtime_ns);
CREATE INDEX IF NOT EXISTS idx_motion_journey_time ON motion_observations(journey_id, elapsed_realtime_ns);
CREATE INDEX IF NOT EXISTS idx_wifi_journey_time ON wifi_observations(journey_id, elapsed_realtime_ns);
CREATE INDEX IF NOT EXISTS idx_cell_journey_time ON cell_observations(journey_id, elapsed_realtime_ns);
CREATE INDEX IF NOT EXISTS idx_wifi_fp_bssid ON station_wifi_fingerprints(bssid);
CREATE INDEX IF NOT EXISTS idx_cell_fp_key ON station_cell_fingerprints(cell_key);
CREATE INDEX IF NOT EXISTS idx_events_journey_alg ON detected_events(journey_id, algorithm_version, event_elapsed_ns);
CREATE INDEX IF NOT EXISTS idx_seg_journey_alg ON segment_measurements(journey_id, algorithm_version);
CREATE INDEX IF NOT EXISTS idx_flags_journey ON data_quality_flags(journey_id);
"""
