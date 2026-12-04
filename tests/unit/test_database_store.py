"""Tests for 21-table SQLite WAL store, crash recovery, reprocessing, audit trail & deletion."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from pmis.db.store import PmisStore

REPO_ROOT = Path(__file__).resolve().parents[2]
NET_JSON = REPO_ROOT / "data" / "processed" / "mrt_network.json"

EXPECTED_21_TABLES = {
    "schema_version",
    "devices",
    "device_capabilities",
    "sensor_definitions",
    "collection_profiles",
    "algorithm_versions",
    "dataset_versions",
    "mrt_lines",
    "mrt_stations",
    "mrt_station_line_membership",
    "mrt_service_patterns",
    "mrt_network_edges",
    "journeys",
    "location_observations",
    "motion_observations",
    "network_observations",
    "system_telemetry",
    "detected_events",
    "manual_confirmations",
    "segment_measurements",
    "journey_summaries",
    "data_quality_flags",
}


class DatabaseStoreTest(unittest.TestCase):
    def test_all_tables_and_lifecycle_and_privacy_deletion(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db_path = Path(td) / "test.pmis.sqlite"
            with PmisStore(db_path) as store:
                tables = {
                    r[0]
                    for r in store.conn.execute(
                        "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
                    ).fetchall()
                }
                self.assertTrue(EXPECTED_21_TABLES.issubset(tables))
                store.seed_mrt_reference_from_json(NET_JSON)
                store.register_device("dev1", "OnePlus", "Nord 4")
                store.register_algorithm("alg_v1", "gps", "test", {})
                store.register_algorithm("alg_v2", "gps", "test2", {})

                store.create_journey("j1", "dev1", 1764720000000, 1_000_000_000, line_code="EWL", status="recording")
                store.add_location_observations(
                    "j1",
                    [
                        {
                            "utc_epoch_ms": 1764720005000,
                            "elapsed_realtime_ns": 6_000_000_000,
                            "latitude": 1.33315,
                            "longitude": 103.74229,
                        }
                    ],
                )
                # Simulate crash recovery
                recovered = store.recover_interrupted_journeys()
                self.assertEqual(recovered, ["j1"])
                j1 = store.get_journey("j1")
                self.assertEqual(j1["status"], "recovered")
                self.assertEqual(j1["end_elapsed_ns"], 6_000_000_000)

                # Reprocess with alg_v2 without touching raw location observations
                eids = store.save_detected_events(
                    "j1",
                    "alg_v1",
                    [
                        {
                            "station_id": "EW24",
                            "event_type": "coordinate_passage",
                            "event_utc_ms": 1764720005000,
                            "event_elapsed_ns": 6_000_000_000,
                            "detection_method": "gps",
                            "confidence_level": "high",
                            "confidence_score": 0.9,
                            "gps_available": True,
                        }
                    ],
                )
                store.record_manual_confirmation("j1", "EW24", "manual_confirm", 1764720005000, 6_000_000_000, target_event_id=eids[0])
                store.save_detected_events("j1", "alg_v2", [])
                self.assertEqual(len(store.get_locations("j1")), 1)
                self.assertEqual(len(store.get_detected_events("j1", "alg_v1")), 1)

                # Delete individual journey cascades cleanly
                store.delete_journey("j1")
                self.assertIsNone(store.get_journey("j1"))
                self.assertEqual(len(store.get_locations("j1")), 0)


if __name__ == "__main__":
    unittest.main()
