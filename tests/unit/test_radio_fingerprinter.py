"""Tests for Wi-Fi/Cell radio fingerprinting (radio_fp_v1.2.0) and SQLite v2 radio tables."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from pmis.algorithms.radio_fingerprinter import (
    ALGORITHM_VERSION,
    build_station_fingerprints,
    match_radio_snapshot,
)
from pmis.db.store import PmisStore


class RadioFingerprinterAndStoreTest(unittest.TestCase):
    def test_hotspot_rejection_and_station_matching(self) -> None:
        fps = build_station_fingerprints(
            anchored_wifi=[
                (
                    "EW26",
                    [
                        {"bssid": "2c:4f:52:00:00:01", "ssid": "Wireless@SGx", "rssi_dbm": -62},
                        {"bssid": "2c:4f:52:00:00:02", "ssid": "SMRT-EW26", "rssi_dbm": -67},
                        {"bssid": "00:11:22:99:99:99", "ssid": "Commuter-Router", "rssi_dbm": -55},
                        {"bssid": "ae:6d:ac:3b:65:5b", "ssid": None, "rssi_dbm": -51},
                        {"bssid": "00:25:42:eb:5a:3e", "ssid": "BlackVue590X", "rssi_dbm": -75},
                    ],
                ),
                (
                    "EW25",
                    [
                        {"bssid": "6c:ab:05:00:00:01", "ssid": "Wireless@SGx", "rssi_dbm": -63},
                        {"bssid": "00:11:22:99:99:99", "ssid": "Commuter-Router", "rssi_dbm": -56},
                    ],
                ),
            ],
            anchored_cell=[
                (
                    "EW26",
                    [{"radio_type": "LTE", "mcc": "525", "mnc": "10", "ci": 123456, "pci": 11, "rsrp_dbm": -98}],
                )
            ],
        )
        self.assertEqual(fps["algorithm_version"], ALGORITHM_VERSION)

        # Locally-administered MACs & dashcams must never be stored
        stored_bssids = {r["bssid"] for r in fps["wifi_fingerprints"]}
        self.assertNotIn("ae:6d:ac:3b:65:5b", stored_bssids)
        self.assertNotIn("00:25:42:eb:5a:3e", stored_bssids)

        # Moving hotspot seen at both EW26 & EW25 must be flagged
        hotspot_rows = [r for r in fps["wifi_fingerprints"] if r["bssid"] == "00:11:22:99:99:99"]
        self.assertTrue(all(r["is_mobile_hotspot"] for r in hotspot_rows))

        # Hotspot alone must not match
        no_match = match_radio_snapshot(
            wifi_obs=[{"bssid": "00:11:22:99:99:99", "ssid": "Commuter-Router", "rssi_dbm": -52}],
            cell_obs=[],
            wifi_fingerprints=fps["wifi_fingerprints"],
            cell_fingerprints=fps["cell_fingerprints"],
        )
        self.assertIsNone(no_match)

        # Stationary APs + Cell tower cleanly match EW26
        hit = match_radio_snapshot(
            wifi_obs=[
                {"bssid": "2c:4f:52:00:00:01", "ssid": "Wireless@SGx", "rssi_dbm": -63},
                {"bssid": "2c:4f:52:00:00:02", "ssid": "SMRT-EW26", "rssi_dbm": -68},
            ],
            cell_obs=[
                {"radio_type": "LTE", "is_registered": True, "mcc": "525", "mnc": "10", "ci": 123456, "pci": 11, "rsrp_dbm": -99}
            ],
            wifi_fingerprints=fps["wifi_fingerprints"],
            cell_fingerprints=fps["cell_fingerprints"],
            is_imu_stopped=True,
        )
        self.assertIsNotNone(hit)
        self.assertEqual(hit["station_id"], "EW26")
        self.assertEqual(hit["wifi_matched_aps"], 2)
        self.assertEqual(hit["cell_matched_towers"], 1)

    def test_store_wifi_and_cell_observations_cascade(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db_path = Path(td) / "v2.pmis.sqlite"
            with PmisStore(db_path) as store:
                store.register_device("dev_a32", "Samsung", "SM-A326B")
                store.create_journey("j_radio", "dev_a32", 1765000000000, 1_000_000_000)
                n_w = store.add_wifi_observations(
                    "j_radio",
                    [
                        {
                            "utc_epoch_ms": 1765000001000,
                            "elapsed_realtime_ns": 2_000_000_000,
                            "bssid": "AA:BB:CC:DD:EE:FF",
                            "ssid": "Wireless@SGx",
                            "rssi_dbm": -65,
                            "frequency_mhz": 5180,
                        }
                    ],
                )
                n_c = store.add_cell_observations(
                    "j_radio",
                    [
                        {
                            "utc_epoch_ms": 1765000001000,
                            "elapsed_realtime_ns": 2_000_000_000,
                            "radio_type": "LTE",
                            "is_registered": True,
                            "mcc": "525",
                            "mnc": "10",
                            "ci": 123456,
                            "pci": 11,
                            "tac": 4013,
                            "earfcn": 3650,
                            "rsrp_dbm": -100,
                        }
                    ],
                )
                self.assertEqual(n_w, 1)
                self.assertEqual(n_c, 1)
                self.assertEqual(store.get_wifi_observations("j_radio")[0]["bssid"], "aa:bb:cc:dd:ee:ff")
                self.assertEqual(store.get_cell_observations("j_radio")[0]["pci"], 11)
                store.delete_journey("j_radio")
                self.assertEqual(store.get_wifi_observations("j_radio"), [])
                self.assertEqual(store.get_cell_observations("j_radio"), [])

    def test_singapore_offline_cell_tower_asset_exists_and_valid(self) -> None:
        import gzip
        import json

        repo_root = Path(__file__).resolve().parents[2]
        gz_asset = repo_root / "android" / "app" / "src" / "main" / "assets" / "sg_cell_towers_mcc525.csv.gz"
        manifest_path = repo_root / "data" / "processed" / "sg_cell_towers_manifest.json"
        self.assertTrue(gz_asset.exists())
        self.assertTrue(manifest_path.exists())
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        self.assertGreater(manifest["sg_towers_count"], 10_000)
        self.assertEqual(manifest["licence"], "CC BY-SA 4.0")
        with gzip.open(gz_asset, "rt", encoding="utf-8") as f:
            header = f.readline().strip()
            first = f.readline().strip()
        self.assertIn("radio,mnc,tac,ci,pci,lat,lon", header)
        self.assertTrue(len(first.split(",")) >= 9)


if __name__ == "__main__":
    unittest.main()
