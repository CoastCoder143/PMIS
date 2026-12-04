"""Tests verifying the built Singapore MRT reference database and network topology."""

from __future__ import annotations

import json
import sqlite3
import unittest
from pathlib import Path

from pmis.mrt.network import MrtNetwork

REPO_ROOT = Path(__file__).resolve().parents[2]
PROCESSED = REPO_ROOT / "data" / "processed"


class MrtReferenceDatabaseTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.net = MrtNetwork.from_json(PROCESSED / "mrt_network.json")
        cls.sqlite_net = MrtNetwork.from_sqlite(PROCESSED / "mrt_reference.sqlite")

    def test_six_operational_lines_present(self) -> None:
        self.assertEqual(set(self.net.lines.keys()), {"EWL", "NSL", "NEL", "CCL", "DTL", "TEL"})

    def test_recent_stations_operational_and_shells_non_operational(self) -> None:
        for sid in ("DT4", "NE18", "TE23", "TE29", "CC30", "CC31", "CC32"):
            self.assertEqual(self.net.stations[sid].operational_status, "operational", msg=sid)
        for sid in ("CC18", "TE10", "TE21", "TE22"):
            self.assertNotEqual(self.net.stations[sid].operational_status, "operational", msg=sid)

    def test_depots_excluded_from_stations(self) -> None:
        for bad in ("SMD", "UPD", "MD", "TD", "CD", "BD", "KCD", "GBD", "BOCC"):
            self.assertNotIn(bad, self.net.stations)

    def test_changi_branch_and_ccl_closed_loop_paths(self) -> None:
        changi_fwd = self.net.shortest_line_path("EWL", "EW3", "CG2", direction="forward")
        self.assertEqual(changi_fwd, ["EW3", "EW4", "CG1", "CG2"])
        changi_transfer = self.net.shortest_line_path("EWL", "EW5", "CG2")
        self.assertEqual(changi_transfer, ["EW5", "EW4", "CG1", "CG2"])

        loop = self.net.shortest_line_path("CCL", "CC28", "CC31", direction="forward")
        self.assertEqual(loop, ["CC28", "NE1", "CC30", "CC31"])

    def test_sqlite_matches_json_counts_and_fk_clean(self) -> None:
        self.assertEqual(len(self.net.stations), len(self.sqlite_net.stations))
        self.assertEqual(len(self.net.edges), len(self.sqlite_net.edges))
        conn = sqlite3.connect(PROCESSED / "mrt_reference.sqlite")
        try:
            self.assertEqual(conn.execute("PRAGMA foreign_key_check;").fetchall(), [])
        finally:
            conn.close()

    def test_geojson_and_csv_and_android_asset_exist(self) -> None:
        self.assertTrue((PROCESSED / "mrt_stations.csv").exists())
        self.assertTrue((PROCESSED / "mrt_stations.geojson").exists())
        self.assertTrue((PROCESSED / "mrt_station_footprints.geojson").exists())
        android_asset = REPO_ROOT / "android" / "app" / "src" / "main" / "assets" / "mrt_network.json"
        self.assertTrue(android_asset.exists())
        gj = json.loads((PROCESSED / "mrt_stations.geojson").read_text(encoding="utf-8"))
        self.assertEqual(len(gj["features"]), len(self.net.stations))


if __name__ == "__main__":
    unittest.main()
