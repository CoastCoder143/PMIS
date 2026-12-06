"""Transactional SQLite WAL store for PMIS raw & derived journey data."""

from __future__ import annotations

import datetime as dt
import json
import sqlite3
from pathlib import Path
from typing import Any, Iterable

from pmis.db.schema import PMIS_SCHEMA_SQL, SCHEMA_VERSION


class PmisStore:
    """Manages local SQLite persistence with WAL mode, FK enforcement, and raw data immutability."""

    def __init__(self, db_path: str | Path) -> None:
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(self.db_path)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA foreign_keys = ON;")
        self.conn.execute("PRAGMA journal_mode = WAL;")
        self.conn.execute("PRAGMA synchronous = NORMAL;")
        self._init_schema()

    def _init_schema(self) -> None:
        with self.conn:
            self.conn.executescript(PMIS_SCHEMA_SQL)
            existing = self.conn.execute(
                "SELECT version FROM schema_version WHERE version = ?",
                (SCHEMA_VERSION,),
            ).fetchone()
            if not existing:
                self.conn.execute(
                    "INSERT INTO schema_version (version, applied_at_utc, notes) VALUES (?, ?, ?)",
                    (SCHEMA_VERSION, dt.datetime.now(dt.timezone.utc).isoformat(), "Initial PMIS 21-table schema"),
                )

    def close(self) -> None:
        self.conn.close()

    def __enter__(self) -> "PmisStore":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()

    def seed_mrt_reference_from_json(self, network_json_path: str | Path) -> None:
        """Load MRT lines, stations, memberships, service patterns, and edges into this DB."""
        data = json.loads(Path(network_json_path).read_text(encoding="utf-8"))
        dver = data["dataset_version"]
        with self.conn:
            self.conn.execute(
                "INSERT OR IGNORE INTO dataset_versions (dataset_version, created_at_utc, source_url, data_licence, notes) VALUES (?, ?, ?, ?, ?)",
                (dver, data["generated_at_utc"], data["source_url"], data["data_licence"], "Seeded from mrt_network.json"),
            )
            for l in data["lines"]:
                self.conn.execute(
                    "INSERT OR REPLACE INTO mrt_lines VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    (
                        l["line_code"],
                        l["line_name"],
                        l["operator"],
                        l["colour_hex"],
                        int(l["is_circular"]),
                        int(l["has_branches"]),
                        l["operational_status"],
                        l.get("notes"),
                    ),
                )
            for s in data["stations"]:
                self.conn.execute(
                    "INSERT OR REPLACE INTO mrt_stations VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    (
                        s["station_id"],
                        s["station_name"],
                        s["station_codes"],
                        int(s["is_interchange"]),
                        s["latitude"],
                        s["longitude"],
                        s["crs"],
                        s["source_crs"],
                        s.get("svy21_easting"),
                        s.get("svy21_northing"),
                        s["coordinate_source"],
                        s.get("coordinate_accuracy_note"),
                        s.get("footprint_area_m2"),
                        s["elevation_type"],
                        s["operational_status"],
                        s.get("opening_date"),
                        dver,
                    ),
                )
            self.conn.execute("DELETE FROM mrt_station_line_membership")
            self.conn.executemany(
                "INSERT INTO mrt_station_line_membership (station_id, line_code, station_code, sequence_index, branch_name) VALUES (?, ?, ?, ?, ?)",
                [
                    (m["station_id"], m["line_code"], m["station_code"], m["sequence_index"], m["branch_name"])
                    for m in data["memberships"]
                ],
            )
            self.conn.execute("DELETE FROM mrt_network_edges")
            self.conn.executemany(
                "INSERT INTO mrt_network_edges (line_code, branch_name, direction, from_station_id, to_station_id, from_code, to_code, distance_m, bearing_deg) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                [
                    (
                        e["line_code"],
                        e["branch_name"],
                        e["direction"],
                        e["from_station_id"],
                        e["to_station_id"],
                        e["from_code"],
                        e["to_code"],
                        e["distance_m"],
                        e["bearing_deg"],
                    )
                    for e in data["edges"]
                ],
            )
            # Populate service patterns from operational memberships
            by_lb: dict[tuple[str, str], list[dict]] = {}
            for m in data["memberships"]:
                if m["branch_name"] == "non_operational" or m["sequence_index"] is None:
                    continue
                by_lb.setdefault((m["line_code"], m["branch_name"]), []).append(m)
            for (lcode, bname), items in by_lb.items():
                items_sorted = sorted(items, key=lambda x: x["sequence_index"])
                self.conn.execute(
                    "INSERT OR REPLACE INTO mrt_service_patterns VALUES (?, ?, ?, ?, ?, ?, 1)",
                    (
                        f"{lcode}:{bname}",
                        lcode,
                        bname,
                        f"{lcode} {bname} operational service",
                        items_sorted[0]["station_id"],
                        items_sorted[-1]["station_id"],
                    ),
                )

    def register_device(
        self,
        device_id: str,
        manufacturer: str | None = None,
        model: str | None = None,
        device_codename: str | None = None,
        android_release: str | None = None,
        sdk_int: int | None = None,
        is_synthetic: bool = False,
    ) -> None:
        with self.conn:
            self.conn.execute(
                "INSERT OR IGNORE INTO devices (device_id, manufacturer, model, device_codename, android_release, sdk_int, is_synthetic, created_at_utc) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                (
                    device_id,
                    manufacturer,
                    model,
                    device_codename,
                    android_release,
                    sdk_int,
                    int(is_synthetic),
                    dt.datetime.now(dt.timezone.utc).isoformat(),
                ),
            )

    def register_algorithm(
        self,
        algorithm_version: str,
        algorithm_family: str,
        description: str,
        parameters: dict[str, Any],
    ) -> None:
        with self.conn:
            self.conn.execute(
                "INSERT OR IGNORE INTO algorithm_versions (algorithm_version, algorithm_family, description, parameters_json, created_at_utc) VALUES (?, ?, ?, ?, ?)",
                (
                    algorithm_version,
                    algorithm_family,
                    description,
                    json.dumps(parameters, sort_keys=True),
                    dt.datetime.now(dt.timezone.utc).isoformat(),
                ),
            )

    def upsert_collection_profile(
        self,
        profile_id: str,
        name: str,
        location_interval_ms: int = 1000,
        motion_rate_hz: int = 50,
        enable_gyro: bool = True,
        enable_mag: bool = False,
        enable_network: bool = False,
        retention_days: int | None = None,
        notes: str | None = None,
    ) -> None:
        with self.conn:
            self.conn.execute(
                "INSERT OR REPLACE INTO collection_profiles VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                (
                    profile_id,
                    name,
                    location_interval_ms,
                    motion_rate_hz,
                    int(enable_gyro),
                    int(enable_mag),
                    int(enable_network),
                    retention_days,
                    notes,
                ),
            )

    def create_journey(
        self,
        journey_id: str,
        device_id: str,
        start_utc_ms: int,
        start_elapsed_ns: int,
        line_code: str | None = None,
        direction_hint: str | None = None,
        boarding_station_id: str | None = None,
        mode: str = "automatic",
        status: str = "recording",
        is_synthetic: bool = False,
        profile_id: str | None = None,
        notes: str | None = None,
    ) -> None:
        with self.conn:
            self.conn.execute(
                """
                INSERT INTO journeys (
                    journey_id, device_id, profile_id, line_code, direction_hint,
                    boarding_station_id, mode, status, is_synthetic,
                    start_utc_ms, start_elapsed_ns, notes
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    journey_id,
                    device_id,
                    profile_id,
                    line_code,
                    direction_hint,
                    boarding_station_id,
                    mode,
                    status,
                    int(is_synthetic),
                    start_utc_ms,
                    start_elapsed_ns,
                    notes,
                ),
            )

    def complete_journey(
        self,
        journey_id: str,
        end_utc_ms: int,
        end_elapsed_ns: int,
        status: str = "completed",
    ) -> None:
        with self.conn:
            self.conn.execute(
                "UPDATE journeys SET end_utc_ms = ?, end_elapsed_ns = ?, status = ? WHERE journey_id = ?",
                (end_utc_ms, end_elapsed_ns, status, journey_id),
            )

    def recover_interrupted_journeys(self) -> list[str]:
        """Mark journeys stuck in 'recording' state as 'recovered' using last observation timestamps."""
        recovered: list[str] = []
        rows = self.conn.execute("SELECT journey_id, start_utc_ms, start_elapsed_ns FROM journeys WHERE status = 'recording'").fetchall()
        with self.conn:
            for r in rows:
                jid = r["journey_id"]
                last_loc = self.conn.execute(
                    "SELECT MAX(utc_epoch_ms) AS u, MAX(elapsed_realtime_ns) AS e FROM location_observations WHERE journey_id = ?",
                    (jid,),
                ).fetchone()
                last_mot = self.conn.execute(
                    "SELECT MAX(utc_epoch_ms) AS u, MAX(elapsed_realtime_ns) AS e FROM motion_observations WHERE journey_id = ?",
                    (jid,),
                ).fetchone()
                cand_u = [x for x in (r["start_utc_ms"], last_loc["u"], last_mot["u"]) if x is not None]
                cand_e = [x for x in (r["start_elapsed_ns"], last_loc["e"], last_mot["e"]) if x is not None]
                self.conn.execute(
                    "UPDATE journeys SET end_utc_ms = ?, end_elapsed_ns = ?, status = 'recovered' WHERE journey_id = ?",
                    (max(cand_u), max(cand_e), jid),
                )
                self.add_quality_flag(
                    journey_id=jid,
                    entity_type="journey",
                    entity_id=jid,
                    severity="warning",
                    flag_code="CRASH_RECOVERED",
                    description="Journey was still in 'recording' state and recovered from last stored observation.",
                )
                recovered.append(jid)
        return recovered

    def add_location_observations(self, journey_id: str, observations: Iterable[dict[str, Any]]) -> int:
        rows = [
            (
                journey_id,
                o["utc_epoch_ms"],
                o["elapsed_realtime_ns"],
                o.get("fix_elapsed_ns", o["elapsed_realtime_ns"]),
                o.get("fix_age_s", 0.0),
                o["latitude"],
                o["longitude"],
                o.get("altitude_m"),
                o.get("accuracy_m"),
                o.get("vertical_accuracy_m"),
                o.get("speed_mps"),
                o.get("speed_accuracy_mps"),
                o.get("bearing_deg"),
                o.get("bearing_accuracy_deg"),
                o.get("provider", "gps"),
                int(o.get("is_fresh", True)),
                int(o.get("is_gnss_available", True)),
            )
            for o in observations
        ]
        with self.conn:
            self.conn.executemany(
                """
                INSERT INTO location_observations (
                    journey_id, utc_epoch_ms, elapsed_realtime_ns, fix_elapsed_ns, fix_age_s,
                    latitude, longitude, altitude_m, accuracy_m, vertical_accuracy_m,
                    speed_mps, speed_accuracy_mps, bearing_deg, bearing_accuracy_deg,
                    provider, is_fresh, is_gnss_available
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                rows,
            )
        return len(rows)

    def add_motion_observations(self, journey_id: str, observations: Iterable[dict[str, Any]]) -> int:
        rows = [
            (
                journey_id,
                o["sensor_type"],
                o["utc_epoch_ms"],
                o["elapsed_realtime_ns"],
                o["x"],
                o["y"],
                o["z"],
                o.get("accuracy_status"),
            )
            for o in observations
        ]
        with self.conn:
            self.conn.executemany(
                """
                INSERT INTO motion_observations (
                    journey_id, sensor_type, utc_epoch_ms, elapsed_realtime_ns,
                    x, y, z, accuracy_status
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                rows,
            )
        return len(rows)

    def add_wifi_observations(self, journey_id: str, observations: Iterable[dict[str, Any]]) -> int:
        rows = [
            (
                journey_id,
                o["utc_epoch_ms"],
                o["elapsed_realtime_ns"],
                o["bssid"].lower(),
                o.get("ssid"),
                o["rssi_dbm"],
                o.get("frequency_mhz"),
                o.get("channel_width_mhz"),
            )
            for o in observations
        ]
        with self.conn:
            self.conn.executemany(
                """
                INSERT INTO wifi_observations (
                    journey_id, utc_epoch_ms, elapsed_realtime_ns, bssid, ssid,
                    rssi_dbm, frequency_mhz, channel_width_mhz
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                rows,
            )
        return len(rows)

    def add_cell_observations(self, journey_id: str, observations: Iterable[dict[str, Any]]) -> int:
        rows = [
            (
                journey_id,
                o["utc_epoch_ms"],
                o["elapsed_realtime_ns"],
                o["radio_type"],
                int(o.get("is_registered", False)),
                o.get("mcc"),
                o.get("mnc"),
                o.get("ci"),
                o.get("pci"),
                o.get("tac"),
                o.get("earfcn"),
                o.get("rsrp_dbm"),
                o.get("rsrq_db"),
                o.get("rssnr_db"),
                o.get("rssi_dbm"),
                o.get("timing_advance"),
            )
            for o in observations
        ]
        with self.conn:
            self.conn.executemany(
                """
                INSERT INTO cell_observations (
                    journey_id, utc_epoch_ms, elapsed_realtime_ns, radio_type, is_registered,
                    mcc, mnc, ci, pci, tac, earfcn, rsrp_dbm, rsrq_db, rssnr_db, rssi_dbm, timing_advance
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                rows,
            )
        return len(rows)

    def add_system_telemetry(self, journey_id: str, rows_in: Iterable[dict[str, Any]]) -> int:
        rows = [
            (
                journey_id,
                t["utc_epoch_ms"],
                t["elapsed_realtime_ns"],
                t.get("battery_pct"),
                t.get("device_temp_c"),
                t.get("avail_mem_mb"),
                t.get("avail_storage_mb"),
                t.get("dropped_samples", 0),
                t.get("lifecycle_event"),
                t.get("notes"),
            )
            for t in rows_in
        ]
        with self.conn:
            self.conn.executemany(
                """
                INSERT INTO system_telemetry (
                    journey_id, utc_epoch_ms, elapsed_realtime_ns,
                    battery_pct, device_temp_c, avail_mem_mb, avail_storage_mb,
                    dropped_samples, lifecycle_event, notes
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                rows,
            )
        return len(rows)

    def save_detected_events(
        self,
        journey_id: str,
        algorithm_version: str,
        events: Iterable[dict[str, Any]],
        replace_existing_for_algorithm: bool = True,
    ) -> list[int]:
        """Store derived events for an algorithm version without modifying raw sensor rows."""
        inserted_ids: list[int] = []
        with self.conn:
            if replace_existing_for_algorithm:
                self.conn.execute(
                    "DELETE FROM detected_events WHERE journey_id = ? AND algorithm_version = ?",
                    (journey_id, algorithm_version),
                )
            for ev in events:
                cur = self.conn.execute(
                    """
                    INSERT INTO detected_events (
                        journey_id, algorithm_version, station_id, event_type,
                        event_utc_ms, event_elapsed_ns, timestamp_uncertainty_s,
                        detection_method, supporting_evidence_json, confidence_level,
                        confidence_score, gps_available, is_manually_confirmed,
                        detection_status, source_observation_ids_json
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        journey_id,
                        algorithm_version,
                        ev.get("station_id"),
                        ev["event_type"],
                        ev.get("event_utc_ms"),
                        ev["event_elapsed_ns"],
                        ev.get("timestamp_uncertainty_s"),
                        ev["detection_method"],
                        json.dumps(ev.get("supporting_evidence", {}), sort_keys=True),
                        ev["confidence_level"],
                        ev.get("confidence_score"),
                        int(ev.get("gps_available", False)),
                        int(ev.get("is_manually_confirmed", False)),
                        ev.get("detection_status", "detected"),
                        json.dumps(ev.get("source_observation_ids", [])),
                    ),
                )
                inserted_ids.append(int(cur.lastrowid))
        return inserted_ids

    def record_manual_confirmation(
        self,
        journey_id: str,
        confirmed_station_id: str | None,
        confirmed_event_type: str,
        confirmed_utc_ms: int,
        confirmed_elapsed_ns: int,
        target_event_id: int | None = None,
        notes: str | None = None,
    ) -> int:
        """Preserve original detected_events record while recording manual confirmation audit trail."""
        orig_station_id = None
        if target_event_id is not None:
            row = self.conn.execute(
                "SELECT station_id FROM detected_events WHERE event_id = ? AND journey_id = ?",
                (target_event_id, journey_id),
            ).fetchone()
            if row is None:
                raise ValueError(f"target_event_id={target_event_id} not found for journey {journey_id}")
            orig_station_id = row["station_id"]

        with self.conn:
            cur = self.conn.execute(
                """
                INSERT INTO manual_confirmations (
                    journey_id, target_event_id, original_station_id, confirmed_station_id,
                    confirmed_event_type, confirmed_utc_ms, confirmed_elapsed_ns, created_at_utc, notes
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    journey_id,
                    target_event_id,
                    orig_station_id,
                    confirmed_station_id,
                    confirmed_event_type,
                    confirmed_utc_ms,
                    confirmed_elapsed_ns,
                    dt.datetime.now(dt.timezone.utc).isoformat(),
                    notes,
                ),
            )
            if target_event_id is not None and confirmed_station_id == orig_station_id:
                self.conn.execute(
                    "UPDATE detected_events SET is_manually_confirmed = 1 WHERE event_id = ?",
                    (target_event_id,),
                )
            return int(cur.lastrowid)

    def save_journey_metrics(
        self,
        journey_id: str,
        algorithm_version: str,
        segments: Iterable[dict[str, Any]],
        summary: dict[str, Any],
    ) -> None:
        with self.conn:
            self.conn.execute(
                "DELETE FROM segment_measurements WHERE journey_id = ? AND algorithm_version = ?",
                (journey_id, algorithm_version),
            )
            self.conn.executemany(
                """
                INSERT INTO segment_measurements (
                    journey_id, algorithm_version, from_station_id, to_station_id,
                    segment_running_s, arrival_to_arrival_s, departure_to_departure_s,
                    passage_to_passage_s, unexpected_stop_s
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                [
                    (
                        journey_id,
                        algorithm_version,
                        seg["from_station_id"],
                        seg["to_station_id"],
                        seg.get("segment_running_s"),
                        seg.get("arrival_to_arrival_s"),
                        seg.get("departure_to_departure_s"),
                        seg.get("passage_to_passage_s"),
                        seg.get("unexpected_stop_s"),
                    )
                    for seg in segments
                ],
            )
            self.conn.execute(
                """
                INSERT OR REPLACE INTO journey_summaries (
                    journey_id, algorithm_version, total_recorded_s, in_train_s,
                    expected_stations_count, detected_stations_count, detection_coverage,
                    unexpected_stop_total_s, computed_at_utc
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    journey_id,
                    algorithm_version,
                    summary.get("total_recorded_s"),
                    summary.get("in_train_s"),
                    summary.get("expected_stations_count"),
                    summary["detected_stations_count"],
                    summary.get("detection_coverage"),
                    summary.get("unexpected_stop_total_s", 0.0),
                    dt.datetime.now(dt.timezone.utc).isoformat(),
                ),
            )

    def add_quality_flag(
        self,
        entity_type: str,
        severity: str,
        flag_code: str,
        description: str,
        journey_id: str | None = None,
        entity_id: str | None = None,
    ) -> None:
        with self.conn:
            self.conn.execute(
                """
                INSERT INTO data_quality_flags (
                    journey_id, entity_type, entity_id, severity, flag_code, description, created_at_utc
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    journey_id,
                    entity_type,
                    entity_id,
                    severity,
                    flag_code,
                    description,
                    dt.datetime.now(dt.timezone.utc).isoformat(),
                ),
            )

    def get_journey(self, journey_id: str) -> dict[str, Any] | None:
        row = self.conn.execute("SELECT * FROM journeys WHERE journey_id = ?", (journey_id,)).fetchone()
        return dict(row) if row else None

    def get_locations(self, journey_id: str) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT * FROM location_observations WHERE journey_id = ? ORDER BY elapsed_realtime_ns ASC",
            (journey_id,),
        ).fetchall()
        return [dict(r) for r in rows]

    def get_motion(self, journey_id: str, sensor_type: str | None = None) -> list[dict[str, Any]]:
        if sensor_type:
            rows = self.conn.execute(
                "SELECT * FROM motion_observations WHERE journey_id = ? AND sensor_type = ? ORDER BY elapsed_realtime_ns ASC",
                (journey_id, sensor_type),
            ).fetchall()
        else:
            rows = self.conn.execute(
                "SELECT * FROM motion_observations WHERE journey_id = ? ORDER BY elapsed_realtime_ns ASC",
                (journey_id,),
            ).fetchall()
        return [dict(r) for r in rows]

    def get_detected_events(self, journey_id: str, algorithm_version: str | None = None) -> list[dict[str, Any]]:
        if algorithm_version:
            rows = self.conn.execute(
                "SELECT * FROM detected_events WHERE journey_id = ? AND algorithm_version = ? ORDER BY event_elapsed_ns ASC",
                (journey_id, algorithm_version),
            ).fetchall()
        else:
            rows = self.conn.execute(
                "SELECT * FROM detected_events WHERE journey_id = ? ORDER BY event_elapsed_ns ASC",
                (journey_id,),
            ).fetchall()
        return [dict(r) for r in rows]

    def get_segment_measurements(self, journey_id: str, algorithm_version: str | None = None) -> list[dict[str, Any]]:
        if algorithm_version:
            rows = self.conn.execute(
                "SELECT * FROM segment_measurements WHERE journey_id = ? AND algorithm_version = ? ORDER BY segment_id ASC",
                (journey_id, algorithm_version),
            ).fetchall()
        else:
            rows = self.conn.execute(
                "SELECT * FROM segment_measurements WHERE journey_id = ? ORDER BY segment_id ASC",
                (journey_id,),
            ).fetchall()
        return [dict(r) for r in rows]

    def get_wifi_observations(self, journey_id: str) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT * FROM wifi_observations WHERE journey_id = ? ORDER BY elapsed_realtime_ns ASC",
            (journey_id,),
        ).fetchall()
        return [dict(r) for r in rows]

    def get_cell_observations(self, journey_id: str) -> list[dict[str, Any]]:
        rows = self.conn.execute(
            "SELECT * FROM cell_observations WHERE journey_id = ? ORDER BY elapsed_realtime_ns ASC",
            (journey_id,),
        ).fetchall()
        return [dict(r) for r in rows]

    def delete_journey(self, journey_id: str) -> None:
        """Delete an individual journey and all cascading raw/derived rows."""
        with self.conn:
            self.conn.execute("DELETE FROM journeys WHERE journey_id = ?", (journey_id,))

    def delete_all_user_data(self) -> None:
        """Erase all personal journeys and observations while keeping reference MRT tables intact."""
        with self.conn:
            self.conn.execute("DELETE FROM data_quality_flags")
            self.conn.execute("DELETE FROM journeys")
            self.conn.execute("DELETE FROM device_capabilities")
            self.conn.execute("DELETE FROM sensor_definitions")
            self.conn.execute("DELETE FROM devices")
            self.conn.execute("DELETE FROM station_wifi_fingerprints")
            self.conn.execute("DELETE FROM station_cell_fingerprints")
