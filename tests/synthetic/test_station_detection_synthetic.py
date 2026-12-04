"""Synthetic test suite covering all 14 Section 20.2 controlled scenarios."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from pmis.algorithms.gps_station_detector import detect_stations_gps
from pmis.algorithms.motion_analyzer import analyze_motion_segments
from pmis.analysis.metrics import compute_journey_metrics
from pmis.db.store import PmisStore
from pmis.mrt.network import MrtNetwork
from pmis.validation.synthetic_generator import BASE_ELAPSED_NS, generate_all_scenarios

REPO_ROOT = Path(__file__).resolve().parents[2]
NET_JSON = REPO_ROOT / "data" / "processed" / "mrt_network.json"


class SyntheticStationDetectionTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.net = MrtNetwork.from_json(NET_JSON)
        cls.scenarios = generate_all_scenarios(cls.net)

    def test_01_normal_above_ground_ewl_accuracy_and_timing(self) -> None:
        sc = self.scenarios["01_normal_above_ground_ewl"]
        res = detect_stations_gps(self.net, sc["line_code"], sc["locations"], direction_hint=sc["direction_hint"])
        passages = {e["station_id"]: e for e in res["events"] if e["event_type"] == "coordinate_passage"}
        self.assertEqual(set(passages.keys()), set(sc["station_sequence"]))
        for gt in sc["ground_truth"]:
            sid = gt["station_id"]
            if sid == sc["station_sequence"][0] or sid == sc["station_sequence"][-1]:
                continue
            det_s = (passages[sid]["event_elapsed_ns"] - BASE_ELAPSED_NS) / 1e9
            err_s = abs(det_s - gt["passage_s"])
            self.assertLess(err_s, 15.0, msg=f"{sid} passage error {err_s}s")

    def test_02_underground_refuses_to_fabricate_stations(self) -> None:
        sc = self.scenarios["02_underground_no_gps_nel"]
        res = detect_stations_gps(self.net, sc["line_code"], sc["locations"], direction_hint=sc["direction_hint"])
        self.assertFalse(res["gps_available"])
        self.assertEqual(res["events"], [])

        # Motion FSM still segments stationary stops underground
        mot_res = analyze_motion_segments(sc["motions"])
        self.assertGreaterEqual(len(mot_res["candidate_stops"]), 5)

    def test_03_04_gps_drift_and_stale_fix_rejection(self) -> None:
        s3 = self.scenarios["03_gps_drift"]
        r3 = detect_stations_gps(self.net, s3["line_code"], s3["locations"], direction_hint=s3["direction_hint"])
        pass3 = {e["station_id"] for e in r3["events"] if e["event_type"] == "coordinate_passage"}
        self.assertEqual(pass3, set(s3["station_sequence"]))

        s4 = self.scenarios["04_stale_gps_readings"]
        r4 = detect_stations_gps(self.net, s4["line_code"], s4["locations"], direction_hint=s4["direction_hint"])
        self.assertGreater(r4["rejected_fix_count"], 0)
        pass4 = {e["station_id"] for e in r4["events"] if e["event_type"] == "coordinate_passage"}
        self.assertEqual(pass4, set(s4["station_sequence"]))

    def test_05_missing_observation_gap_flags_missing_station(self) -> None:
        sc = self.scenarios["05_missing_observations_gap"]
        res = detect_stations_gps(self.net, sc["line_code"], sc["locations"], direction_hint=sc["direction_hint"])
        missing = [e["station_id"] for e in res["events"] if e["event_type"] == "missing_station"]
        self.assertIn("EW22", missing)

    def test_06_07_delays_and_unexpected_midsegment_stop(self) -> None:
        s6 = self.scenarios["06_train_delays"]
        r6 = detect_stations_gps(self.net, s6["line_code"], s6["locations"], direction_hint=s6["direction_hint"])
        m6 = compute_journey_metrics({"start_elapsed_ns": BASE_ELAPSED_NS, "end_elapsed_ns": s6["locations"][-1]["elapsed_realtime_ns"]}, r6["events"], self.net)
        self.assertGreater(m6["stations"][1]["dwell_s"], 30.0)

        s7 = self.scenarios["07_unexpected_stop"]
        r7 = detect_stations_gps(self.net, s7["line_code"], s7["locations"], direction_hint=s7["direction_hint"])
        unexp = [e for e in r7["events"] if e["event_type"] == "unexpected_stop"]
        self.assertEqual(len(unexp), 1)
        self.assertGreaterEqual(unexp[0]["supporting_evidence"]["duration_s"], 15.0)

    def test_08_09_orientation_independence_and_walking_rejection(self) -> None:
        s8 = self.scenarios["08_phone_rotation"]
        r8 = analyze_motion_segments(s8["motions"])
        self.assertGreaterEqual(len(r8["candidate_stops"]), 2)

        s9 = self.scenarios["09_passenger_walking"]
        r9 = analyze_motion_segments(s9["motions"])
        walking_windows = [w for w in r9["states"] if w["state"] == "HANDLING_OR_WALKING"]
        self.assertGreater(len(walking_windows), 5)
        self.assertEqual(len(r9["candidate_stops"]), 0)

    def test_10_11_12_wrong_direction_changi_branch_and_ccl_loop(self) -> None:
        s10 = self.scenarios["10_wrong_direction_hint"]
        r10 = detect_stations_gps(self.net, s10["line_code"], s10["locations"], direction_hint="forward")
        self.assertEqual(r10["inferred_direction"], "reverse")
        pass10 = {e["station_id"] for e in r10["events"] if e["event_type"] == "coordinate_passage"}
        self.assertEqual(pass10, set(s10["station_sequence"]))

        s11 = self.scenarios["11_branch_line_ewl_changi"]
        r11 = detect_stations_gps(self.net, s11["line_code"], s11["locations"], direction_hint="forward")
        pass11 = [e["station_id"] for e in r11["events"] if e["event_type"] == "coordinate_passage"]
        self.assertEqual(pass11, s11["station_sequence"])

        s12 = self.scenarios["12_circular_ccl6_loop"]
        r12 = detect_stations_gps(self.net, s12["line_code"], s12["locations"], direction_hint="forward")
        pass12 = [e["station_id"] for e in r12["events"] if e["event_type"] == "coordinate_passage"]
        self.assertEqual(pass12, s12["station_sequence"])

    def test_13_14_crash_recovery_and_incomplete_journey(self) -> None:
        s13 = self.scenarios["13_app_termination_recovery"]
        with tempfile.TemporaryDirectory() as td:
            with PmisStore(Path(td) / "crash.sqlite") as store:
                store.seed_mrt_reference_from_json(NET_JSON)
                store.register_device("syn", is_synthetic=True)
                store.create_journey("j13", "syn", s13["locations"][0]["utc_epoch_ms"], s13["locations"][0]["elapsed_realtime_ns"], line_code="EWL", status="recording", is_synthetic=True)
                store.add_location_observations("j13", s13["locations"])
                self.assertEqual(store.recover_interrupted_journeys(), ["j13"])
                self.assertEqual(store.get_journey("j13")["status"], "recovered")

        s14 = self.scenarios["14_incomplete_journey"]
        r14 = detect_stations_gps(self.net, s14["line_code"], s14["locations"], direction_hint="reverse")
        pass14 = [e["station_id"] for e in r14["events"] if e["event_type"] == "coordinate_passage"]
        self.assertEqual(pass14, ["EW24", "EW23"])


if __name__ == "__main__":
    unittest.main()
