"""Tests for trained on-device GBDT IMU classifier and Viterbi HMM fusion."""

from __future__ import annotations

import unittest
from pathlib import Path

from pmis.algorithms.hmm_station_matcher import fuse_journey_hmm, fuse_multiline_journey_hmm
from pmis.algorithms.imu_ml_classifier import IMU_ML_ALGORITHM_VERSION, ImuStopGbdtModel, detect_imu_dwells_ml
from pmis.mrt.network import MrtNetwork

REPO_ROOT = Path(__file__).resolve().parents[2]
MODEL_JSON = REPO_ROOT / "data" / "processed" / "imu_stop_gbdt_v1.json"
ASSET_JSON = REPO_ROOT / "android" / "app" / "src" / "main" / "assets" / "imu_stop_gbdt_v1.json"
NET_JSON = REPO_ROOT / "data" / "processed" / "mrt_network.json"


class ImuMlAndHmmTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.net = MrtNetwork.from_json(NET_JSON)
        cls.model = ImuStopGbdtModel.from_json(MODEL_JSON)

    def test_ml_model_asset_parity_and_synthetic_stop_detection(self) -> None:
        self.assertTrue(MODEL_JSON.exists())
        self.assertTrue(ASSET_JSON.exists())
        self.assertEqual(MODEL_JSON.read_text(encoding="utf-8"), ASSET_JSON.read_text(encoding="utf-8"))
        self.assertEqual(self.model.model_version, IMU_ML_ALGORITHM_VERSION)
        self.assertEqual(self.model.model_version, "imu_ml_gbdt_v1.1.0")
        self.assertEqual(len(self.model.feature_names), 18)

        rows = []
        base_ns = 10_000_000_000
        base_utc = 1_765_000_000_000

        def add_sec(sec: int, lin_mag: float, mag_amp: float, gyro: float = 0.04) -> None:
            for k in range(20):
                ns = base_ns + sec * 1_000_000_000 + k * 50_000_000
                utc = base_utc + sec * 1000 + k * 50
                mag_val = 45.0 - mag_amp if k % 2 == 0 else 45.0 + mag_amp
                rows.append({"sensor_type": "linear_acceleration", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": lin_mag, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "gyroscope", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": gyro, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "magnetometer", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": mag_val, "y": 0.0, "z": 0.0})

        # 60s cruise -> 28s station dwell -> 60s cruise -> 26s station dwell -> 50s cruise
        for s in range(0, 60):
            add_sec(s, 0.48, 4.0)
        for s in range(60, 88):
            add_sec(s, 0.11, 0.7)
        for s in range(88, 148):
            add_sec(s, 0.50, 4.5)
        for s in range(148, 174):
            add_sec(s, 0.10, 0.6)
        for s in range(174, 224):
            add_sec(s, 0.47, 3.8)

        res = detect_imu_dwells_ml(rows, self.model)
        self.assertEqual(res["algorithm_version"], IMU_ML_ALGORITHM_VERSION)
        self.assertEqual(len(res["dwells"]), 2)
        for d in res["dwells"]:
            self.assertGreaterEqual(d["dwell_s"], 20.0)
            self.assertLessEqual(d["dwell_s"], 35.0)
            self.assertGreaterEqual(d["mean_stop_probability"], 0.60)

    def test_hmm_bridges_silent_intermediate_stops_using_wifi_and_priors(self) -> None:
        # 5-stop sequence EW24 -> EW23 -> EW22 -> EW21 -> EW20
        # Anchors ONLY at EW24 (WiFi), EW22 (silent), EW21 (silent), EW20 (GPS) + EW23 (silent)
        base_ns = 100_000_000_000
        base_utc = 1_765_000_000_000
        stops = []
        t = 0
        # Realistic cycle times (EW24->EW23 ~3.25km = ~240s; EW23->EW22->EW21->EW20 ~145s)
        cycles = [235, 155, 145, 140, 0]
        for idx, dwell in enumerate((40, 35, 38, 36, 40)):
            stops.append({
                "start_utc_ms": base_utc + t * 1000,
                "end_utc_ms": base_utc + (t + dwell) * 1000,
                "start_elapsed_ns": base_ns + t * 1_000_000_000,
                "end_elapsed_ns": base_ns + (t + dwell) * 1_000_000_000,
            })
            t += cycles[idx]

        wifi_fps = [
            {"bssid": "2c:4f:52:10:00:01", "station_id": "EW24", "ssid": "Wireless@SGx", "sample_count": 3, "avg_rssi_dbm": -62.0, "is_mobile_hotspot": 0},
            {"bssid": "2c:4f:52:10:00:02", "station_id": "EW24", "ssid": "Wireless@SGx", "sample_count": 3, "avg_rssi_dbm": -65.0, "is_mobile_hotspot": 0},
        ]
        wifi_obs = [
            {"utc_epoch_ms": stops[0]["start_utc_ms"] + 5000, "elapsed_realtime_ns": stops[0]["start_elapsed_ns"] + 5_000_000_000, "bssid": "2c:4f:52:10:00:01", "ssid": "Wireless@SGx", "rssi_dbm": -63},
            {"utc_epoch_ms": stops[0]["start_utc_ms"] + 5000, "elapsed_realtime_ns": stops[0]["start_elapsed_ns"] + 5_000_000_000, "bssid": "2c:4f:52:10:00:02", "ssid": "Wireless@SGx", "rssi_dbm": -64},
        ]
        ew20 = self.net.stations["EW20"]
        locations = [{
            "utc_epoch_ms": stops[4]["start_utc_ms"] + 5000,
            "elapsed_realtime_ns": stops[4]["start_elapsed_ns"] + 5_000_000_000,
            "latitude": ew20.latitude,
            "longitude": ew20.longitude,
            "accuracy_m": 4.0,
            "provider": "gps",
            "is_fresh": 1,
        }]

        res = fuse_journey_hmm(
            network=self.net,
            line_code="EWL",
            stops=stops,
            locations=locations,
            wifi_obs=wifi_obs,
            cell_obs=[],
            wifi_fps=wifi_fps,
            cell_fps=[],
        )
        self.assertEqual(res["direction"], "reverse")
        self.assertEqual([m["station_id"] for m in res["matched_stops"]], ["EW24", "EW23", "EW22", "EW21", "EW20"])
        self.assertEqual(res["missing_stations"], [])

    def test_edge_snapping_tightens_early_braking_and_late_launch_edges(self) -> None:
        rows = []
        base_ns = 10_000_000_000
        base_utc = 1_765_000_000_000

        def add_sec(sec: int, lin_mag: float, mag_amp: float, base_field: float = 45.0) -> None:
            for k in range(20):
                ns = base_ns + sec * 1_000_000_000 + k * 50_000_000
                utc = base_utc + sec * 1000 + k * 50
                mag_val = base_field - mag_amp if k % 2 == 0 else base_field + mag_amp
                rows.append({"sensor_type": "linear_acceleration", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": lin_mag, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "gyroscope", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": 0.03, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "magnetometer", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": mag_val, "y": 0.0, "z": 0.0})

        for s in range(0, 50):
            add_sec(s, 0.45, 3.5)
        for s in range(50, 56):
            add_sec(s, 0.09, 4.0, base_field=45.0 if s % 2 == 0 else 56.0)
        for s in range(56, 78):
            add_sec(s, 0.09, 0.6, base_field=45.0)
        for s in range(78, 82):
            add_sec(s, 0.28, 4.5, base_field=45.0)
        for s in range(82, 127):
            add_sec(s, 0.48, 4.0, base_field=45.0)

        res = detect_imu_dwells_ml(rows, self.model)
        self.assertEqual(len(res["dwells"]), 1)
        d = res["dwells"][0]
        arr_s = (d["start_elapsed_ns"] - base_ns) / 1e9
        dep_s = (d["end_elapsed_ns"] - base_ns) / 1e9
        self.assertGreaterEqual(arr_s, 53.0)
        self.assertLessEqual(dep_s, 83.0)

    def test_ml_gyro_handling_hold_preserves_stop_during_phone_check(self) -> None:
        rows = []
        base_ns = 10_000_000_000
        base_utc = 1_765_000_000_000

        def add_sec(sec: int, lin_mag: float, mag_amp: float, gyro: float = 0.04) -> None:
            for k in range(20):
                ns = base_ns + sec * 1_000_000_000 + k * 50_000_000
                utc = base_utc + sec * 1000 + k * 50
                mag_val = 45.0 - mag_amp if k % 2 == 0 else 45.0 + mag_amp
                rows.append({"sensor_type": "linear_acceleration", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": lin_mag, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "gyroscope", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": gyro, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "magnetometer", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": mag_val, "y": 0.0, "z": 0.0})

        # 50s cruise -> 8s stopped -> 5s phone check (gyro=0.65, idle motor=0.7uT) -> 18s stopped -> 45s cruise
        for s in range(0, 50):
            add_sec(s, 0.48, 4.0)
        for s in range(50, 58):
            add_sec(s, 0.11, 0.7)
        for s in range(58, 63):
            add_sec(s, 0.46, 0.7, gyro=0.65)
        for s in range(63, 81):
            add_sec(s, 0.11, 0.7)
        for s in range(81, 126):
            add_sec(s, 0.48, 4.0)

        res = detect_imu_dwells_ml(rows, self.model)
        self.assertEqual(len(res["dwells"]), 1)
        self.assertGreaterEqual(res["dwells"][0]["dwell_s"], 25.0)

    def test_multiline_hmm_splits_ewl_ccl_journey(self) -> None:
        base_ns = 100_000_000_000
        base_utc = 1_765_000_000_000
        # Leg 1 (EWL reverse): EW22 Dover -> EW21 Buona Vista; Walk 80 steps; Leg 2 (CCL forward/reverse): CC21 Holland Village -> CC20 Farrer Road
        stops = [
            {"start_utc_ms": base_utc + 0, "end_utc_ms": base_utc + 40_000, "start_elapsed_ns": base_ns + 0, "end_elapsed_ns": base_ns + 40_000_000_000},
            {"start_utc_ms": base_utc + 150_000, "end_utc_ms": base_utc + 200_000, "start_elapsed_ns": base_ns + 150_000_000_000, "end_elapsed_ns": base_ns + 200_000_000_000},
            {"start_utc_ms": base_utc + 460_000, "end_utc_ms": base_utc + 510_000, "start_elapsed_ns": base_ns + 460_000_000_000, "end_elapsed_ns": base_ns + 510_000_000_000},
            {"start_utc_ms": base_utc + 620_000, "end_utc_ms": base_utc + 665_000, "start_elapsed_ns": base_ns + 620_000_000_000, "end_elapsed_ns": base_ns + 665_000_000_000},
        ]
        # 80 walking steps between stop 2 (200s) and stop 3 (460s)
        steps = [base_ns + 220_000_000_000 + k * 600_000_000 for k in range(80)]
        ew22 = self.net.stations["EW22"]
        cc21 = self.net.stations["CC21"]
        locations = [
            {"utc_epoch_ms": stops[0]["start_utc_ms"] + 5000, "elapsed_realtime_ns": stops[0]["start_elapsed_ns"] + 5_000_000_000, "latitude": ew22.latitude, "longitude": ew22.longitude, "accuracy_m": 4.0, "provider": "gps", "is_fresh": 1},
        ]
        manuals = [
            {"confirmed_station_id": "CC21", "confirmed_elapsed_ns": stops[2]["start_elapsed_ns"] + 5_000_000_000},
        ]
        # Offline CC21 Wi-Fi hint or manual on CC20/CC21
        res = fuse_multiline_journey_hmm(
            network=self.net,
            stops=stops,
            locations=locations,
            wifi_obs=[],
            cell_obs=[],
            wifi_fps=[],
            cell_fps=[],
            manual_confirmations=manuals,
            step_timestamps_ns=steps,
            fallback_line_code="EWL",
        )
        self.assertEqual(res["algorithm_version"], "hmm_multiline_v1.0.0")
        self.assertEqual(len(res["legs"]), 2)
        self.assertEqual(res["legs"][0]["line_code"], "EWL")
        self.assertEqual(res["legs"][1]["line_code"], "CCL")
        self.assertEqual([m["station_id"] for m in res["matched_stops"][:2]], ["EW22", "EW21"])
        self.assertEqual(res["matched_stops"][2]["station_id"], "CC21")


if __name__ == "__main__":
    unittest.main()
