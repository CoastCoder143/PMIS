"""End-to-end integration tests: SQLite -> detection -> metrics -> statistics -> exports + importers."""

from __future__ import annotations

import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

import geopandas as gpd

from pmis.algorithms.gps_station_detector import ALGORITHM_VERSION, detect_stations_gps
from pmis.analysis.metrics import compute_journey_metrics
from pmis.analysis.statistics import summarize_segment_corpus
from pmis.db.store import PmisStore
from pmis.export.exporters import export_journey_bundle
from pmis.importers.foss_recorders import import_gpx_to_journey, import_phyphox_zip_to_journey
from pmis.mrt.network import MrtNetwork
from pmis.validation.synthetic_generator import generate_all_scenarios

REPO_ROOT = Path(__file__).resolve().parents[2]
NET_JSON = REPO_ROOT / "data" / "processed" / "mrt_network.json"


class EndToEndExportAndImporterTest(unittest.TestCase):
    def test_full_pipeline_and_all_export_formats(self) -> None:
        net = MrtNetwork.from_json(NET_JSON)
        sc = generate_all_scenarios(net)["01_normal_above_ground_ewl"]

        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            db_path = td_path / "pmis.sqlite"
            with PmisStore(db_path) as store:
                store.seed_mrt_reference_from_json(NET_JSON)
                store.register_device("syn_dev", is_synthetic=True)
                store.register_algorithm(ALGORITHM_VERSION, "gps", "GPS detector", {})
                store.create_journey(
                    "j_e2e",
                    "syn_dev",
                    sc["locations"][0]["utc_epoch_ms"],
                    sc["locations"][0]["elapsed_realtime_ns"],
                    line_code="EWL",
                    is_synthetic=True,
                )
                store.add_location_observations("j_e2e", sc["locations"])
                store.complete_journey("j_e2e", sc["locations"][-1]["utc_epoch_ms"], sc["locations"][-1]["elapsed_realtime_ns"])

                res = detect_stations_gps(net, "EWL", store.get_locations("j_e2e"))
                store.save_detected_events("j_e2e", ALGORITHM_VERSION, res["events"])
                metrics = compute_journey_metrics(store.get_journey("j_e2e"), res["events"], net)
                store.save_journey_metrics("j_e2e", ALGORITHM_VERSION, metrics["segments"], metrics["summary"])

                stats = summarize_segment_corpus(
                    [{**s, "start_utc_ms": sc["locations"][0]["utc_epoch_ms"]} for s in metrics["segments"]]
                )
                self.assertGreater(stats["total_observations"], 0)
                self.assertIn("EW24->EW23", stats["by_segment"])

                bundle = export_journey_bundle(store, "j_e2e", td_path / "exports", algorithm_version=ALGORITHM_VERSION)
                for key in ("locations_csv", "events_csv", "segments_csv", "json", "geojson", "gpx", "geopackage", "sqlite"):
                    self.assertTrue(bundle[key].exists(), msg=f"Missing export {key}")

                # Verify GeoPackage is QGIS-readable via GeoPandas/Pyogrio
                gdf = gpd.read_file(bundle["geopackage"], layer="location_observations")
                self.assertEqual(len(gdf), len(sc["locations"]))
                self.assertEqual(gdf.crs.to_epsg(), 4326)

                # Test GPX round-trip importer
                n_gpx = import_gpx_to_journey(store, bundle["gpx"], "j_gpx_reimport", line_code="EWL")
                self.assertEqual(n_gpx, len(sc["locations"]))

                # Test phyphox ZIP importer
                phy_zip = td_path / "phyphox_sample.zip"
                with zipfile.ZipFile(phy_zip, "w") as zf:
                    zf.writestr(
                        "Location.csv",
                        "Time (s),Latitude (°),Longitude (°),Velocity (m/s),Horizontal Accuracy (m)\n"
                        "0.0,1.33315,103.74229,0.0,6.0\n"
                        "1.0,1.33200,103.74400,18.0,6.0\n",
                    )
                    zf.writestr(
                        "Accelerometer.csv",
                        "Time (s),Acceleration x (m/s^2),Acceleration y (m/s^2),Acceleration z (m/s^2)\n"
                        "0.0,0.1,0.2,9.8\n"
                        "0.02,0.15,0.2,9.81\n",
                    )
                n_loc, n_mot = import_phyphox_zip_to_journey(store, phy_zip, "j_phyphox", line_code="EWL")
                self.assertEqual(n_loc, 2)
                self.assertEqual(n_mot, 2)
                loaded_bundle = json.loads(bundle["json"].read_text(encoding="utf-8"))
                self.assertEqual(loaded_bundle["journey"]["journey_id"], "j_e2e")


if __name__ == "__main__":
    unittest.main()
