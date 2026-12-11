"""Tests for stale-fix filtering, post-gap departure guard, IMU dwell detection, and GPS+IMU fusion."""

from __future__ import annotations

import unittest
from pathlib import Path

from pmis.algorithms.gps_station_detector import detect_stations_gps
from pmis.algorithms.motion_analyzer import detect_imu_dwells, fuse_gps_and_imu_dwells
from pmis.mrt.network import MrtNetwork

REPO_ROOT = Path(__file__).resolve().parents[2]
NET_JSON = REPO_ROOT / "data" / "processed" / "mrt_network.json"


class FieldFixesAndImuDwellTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.net = MrtNetwork.from_json(NET_JSON)

    def test_rejects_restamped_cached_fix_and_blocks_false_departure_after_gap(self) -> None:
        locs = []
        t_ns = 1_000_000_000
        utc = 1_796_308_480_000
        ew23 = self.net.stations["EW23"]
        ew26 = self.net.stations["EW26"]

        # 10s dwell at EW23 Clementi
        for i in range(10):
            locs.append({
                "obs_id": i + 1,
                "utc_epoch_ms": utc,
                "elapsed_realtime_ns": t_ns,
                "fix_age_s": 0.1,
                "latitude": ew23.latitude,
                "longitude": ew23.longitude,
                "accuracy_m": 2.5,
                "speed_mps": 0.0,
                "provider": "gps",
                "is_fresh": True,
                "is_gnss_available": True,
            })
            t_ns += 1_000_000_000
            utc += 1000

        # 122s blackout + Samsung re-stamped cached fix (same coord, speed=None)
        t_ns += 122_000_000_000
        utc += 122_000
        locs.append({
            "obs_id": 11,
            "utc_epoch_ms": utc,
            "elapsed_realtime_ns": t_ns,
            "fix_age_s": 0.0,
            "latitude": ew23.latitude,
            "longitude": ew23.longitude,
            "accuracy_m": 2.5,
            "speed_mps": None,
            "provider": "gps",
            "is_fresh": True,
            "is_gnss_available": True,
        })

        # 3s later, re-lock 1.5 km past EW23 with speed=0.0
        t_ns += 3_000_000_000
        utc += 3000
        locs.append({
            "obs_id": 12,
            "utc_epoch_ms": utc,
            "elapsed_realtime_ns": t_ns,
            "fix_age_s": 0.1,
            "latitude": 1.32693,
            "longitude": 103.75739,
            "accuracy_m": 12.0,
            "speed_mps": 0.0,
            "provider": "gps",
            "is_fresh": True,
            "is_gnss_available": True,
        })

        # 400s later, arrive at EW26 Lakeside (skipping EW24 & EW25)
        t_ns += 400_000_000_000
        utc += 400_000
        for i in range(10):
            locs.append({
                "obs_id": 13 + i,
                "utc_epoch_ms": utc,
                "elapsed_realtime_ns": t_ns,
                "fix_age_s": 0.1,
                "latitude": ew26.latitude,
                "longitude": ew26.longitude,
                "accuracy_m": 2.5,
                "speed_mps": 0.0,
                "provider": "gps",
                "is_fresh": True,
                "is_gnss_available": True,
            })
            t_ns += 1_000_000_000
            utc += 1000

        res = detect_stations_gps(self.net, "EWL", locs, direction_hint="forward")
        self.assertEqual(res["rejected_fix_count"], 1)
        events = res["events"]
        self.assertTrue(any(e["station_id"] == "EW23" and e["event_type"] == "station_arrival" for e in events))
        self.assertFalse(any(e["station_id"] == "EW23" and e["event_type"] == "station_departure" for e in events))
        missing = [e["station_id"] for e in events if e["event_type"] == "missing_station"]
        self.assertEqual(missing, ["EW24", "EW25"])

        # Now fuse with synthetic IMU dwells covering EW23 departure + EW24 & EW25 blackout stops
        imu_dwells = [
            {
                "stop_index": 1,
                "start_utc_ms": 1_796_308_479_000,
                "start_elapsed_ns": 1_000_000_000,
                "end_utc_ms": 1_796_308_520_000,
                "end_elapsed_ns": 41_000_000_000,
                "dwell_s": 40.0,
                "mean_linear_accel_mps2": 0.14,
            },
            {
                "stop_index": 2,
                "start_utc_ms": 1_796_308_760_000,
                "start_elapsed_ns": 281_000_000_000,
                "end_utc_ms": 1_796_308_785_000,
                "end_elapsed_ns": 306_000_000_000,
                "dwell_s": 25.0,
                "mean_linear_accel_mps2": 0.13,
            },
            {
                "stop_index": 3,
                "start_utc_ms": 1_796_308_910_000,
                "start_elapsed_ns": 431_000_000_000,
                "end_utc_ms": 1_796_308_940_000,
                "end_elapsed_ns": 461_000_000_000,
                "dwell_s": 30.0,
                "mean_linear_accel_mps2": 0.15,
            },
        ]
        fused = fuse_gps_and_imu_dwells(events, imu_dwells)
        self.assertTrue(any(e["station_id"] == "EW23" and e["event_type"] == "station_departure" for e in fused))
        self.assertTrue(any(e["station_id"] == "EW24" and e["event_type"] == "station_arrival" for e in fused))
        self.assertTrue(any(e["station_id"] == "EW25" and e["event_type"] == "station_arrival" for e in fused))

    def test_imu_dwell_detector_merges_phone_handling_burst(self) -> None:
        rows = []
        t_ns = 1_000_000_000
        utc = 1_796_308_224_000

        def append_secs(seconds: int, mag: float) -> None:
            nonlocal t_ns, utc
            for _ in range(seconds * 50):
                rows.append({
                    "sensor_type": "linear_acceleration",
                    "utc_epoch_ms": utc,
                    "elapsed_realtime_ns": t_ns,
                    "x": mag,
                    "y": 0.0,
                    "z": 0.0,
                })
                t_ns += 20_000_000
                utc += 20

        append_secs(50, 0.50)
        append_secs(18, 0.12)
        append_secs(10, 1.40)  # phone-handling burst during stop
        append_secs(16, 0.13)
        append_secs(120, 0.55)
        append_secs(25, 0.14)
        append_secs(50, 0.48)

        res = detect_imu_dwells(rows)
        self.assertEqual(len(res["dwells"]), 2)
        self.assertGreaterEqual(res["dwells"][0]["dwell_s"], 35.0)
        self.assertGreaterEqual(res["dwells"][1]["dwell_s"], 20.0)

    def test_imu_dwell_v2_separates_smooth_seated_train_stops(self) -> None:
        rows = []
        t_ns = 1_000_000_000
        utc = 1_796_483_369_000

        def append_secs(seconds: int, mag: float) -> None:
            nonlocal t_ns, utc
            for _ in range(seconds * 50):
                rows.append({
                    "sensor_type": "linear_acceleration",
                    "utc_epoch_ms": utc,
                    "elapsed_realtime_ns": t_ns,
                    "x": mag,
                    "y": 0.0,
                    "z": 0.0,
                })
                t_ns += 20_000_000
                utc += 20

        # Smooth seated ride: cruising 0.22 m/s^2, stopped 0.08 m/s^2 (broke v1.0.0 fixed 0.26 exit)
        for _ in range(4):
            append_secs(80, 0.22)
            append_secs(25, 0.08)
        append_secs(60, 0.22)

        res = detect_imu_dwells(rows)
        self.assertEqual(res["algorithm_version"], "imu_dwell_v2.3.0")
        self.assertEqual(len(res["dwells"]), 4)

    def test_auto_line_detection_and_interchange_switch(self) -> None:
        ew23 = self.net.stations["EW23"]
        ew24 = self.net.stations["EW24"]
        ns2 = self.net.stations["NS2"]
        locs = []
        t_ns = 1_000_000_000
        utc = 1_796_500_000_000
        obs_id = 1

        def add_dwell(lat: float, lon: float) -> None:
            nonlocal t_ns, utc, obs_id
            for _ in range(10):
                locs.append({
                    "obs_id": obs_id,
                    "utc_epoch_ms": utc,
                    "elapsed_realtime_ns": t_ns,
                    "fix_age_s": 0.1,
                    "latitude": lat,
                    "longitude": lon,
                    "accuracy_m": 3.0,
                    "speed_mps": 0.0,
                    "provider": "gps",
                    "is_fresh": True,
                    "is_gnss_available": True,
                })
                obs_id += 1
                t_ns += 1_000_000_000
                utc += 1000
            t_ns += 2_000_000_000
            utc += 2000
            locs.append({
                "obs_id": obs_id,
                "utc_epoch_ms": utc,
                "elapsed_realtime_ns": t_ns,
                "fix_age_s": 0.1,
                "latitude": lat + 0.004,
                "longitude": lon + 0.004,
                "accuracy_m": 3.0,
                "speed_mps": 12.0,
                "provider": "gps",
                "is_fresh": True,
                "is_gnss_available": True,
            })
            obs_id += 1
            t_ns += 2_000_000_000
            utc += 2000

        add_dwell(ew23.latitude, ew23.longitude)
        add_dwell(ew24.latitude, ew24.longitude)
        add_dwell(ns2.latitude, ns2.longitude)

        res = detect_stations_gps(self.net, "AUTO", locs)
        self.assertEqual(res["active_line_code"], "NSL")
        switches = [e for e in res["events"] if e["event_type"] == "line_switch"]
        self.assertEqual(len(switches), 1)
        self.assertEqual(switches[0]["supporting_evidence"]["from_line"], "EWL")
        self.assertEqual(switches[0]["supporting_evidence"]["to_line"], "NSL")

    def test_gps_v14_116m_capture_and_multipath_departure_guard(self) -> None:
        ew2 = self.net.stations["EW2"]
        lat_116m = ew2.latitude + 0.00104
        lon = ew2.longitude
        locs = []
        t_ns = 10_000_000_000
        utc = 1_765_000_000_000
        obs_id = 1

        def add_fix(spd: float, acc: float = 5.0) -> None:
            nonlocal t_ns, utc, obs_id
            locs.append({
                "obs_id": obs_id,
                "utc_epoch_ms": utc,
                "elapsed_realtime_ns": t_ns,
                "fix_age_s": 0.1,
                "latitude": lat_116m,
                "longitude": lon,
                "accuracy_m": acc,
                "speed_mps": spd,
                "provider": "gps",
                "is_fresh": True,
                "is_gnss_available": True,
            })
            obs_id += 1
            t_ns += 1_000_000_000
            utc += 1000

        for _ in range(10):
            add_fix(0.0)
        # Canopy multipath 2-fix spike then back to 0.0 m/s
        add_fix(4.5, 5.0)
        add_fix(3.2, 5.0)
        for _ in range(10):
            add_fix(0.0)
        expected_dep_ns = t_ns
        add_fix(2.1, 5.0)
        add_fix(4.0, 5.0)
        add_fix(6.5, 5.0)

        res = detect_stations_gps(self.net, "EWL", locs)
        self.assertEqual(res["algorithm_version"], "gps_passage_v1.5.0")
        deps = [e for e in res["events"] if e["station_id"] == "EW2" and e["event_type"] == "station_departure"]
        self.assertEqual(len(deps), 1)
        self.assertEqual(deps[0]["event_elapsed_ns"], expected_dep_ns)

    def test_imu_v22_gyro_handling_hold_and_mag_surge_departure(self) -> None:
        rows = []
        base_ns = 10_000_000_000
        base_utc = 1_765_000_000_000

        def add_sec(sec: int, lin_mag: float, gyro_mag: float, mag_amp: float) -> None:
            for k in range(20):
                ns = base_ns + sec * 1_000_000_000 + k * 50_000_000
                utc = base_utc + sec * 1000 + k * 50
                mag_val = 45.0 - mag_amp if k % 2 == 0 else 45.0 + mag_amp
                rows.append({"sensor_type": "linear_acceleration", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": lin_mag, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "gyroscope", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": gyro_mag, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "magnetometer", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": mag_val, "y": 0.0, "z": 0.0})

        for s in range(0, 50):
            add_sec(s, 0.45, 0.05, 1.5)
        for s in range(50, 64):
            add_sec(s, 0.12, 0.03, 0.8)
        for s in range(64, 76):
            add_sec(s, 0.90, 0.80, 0.9)
        for s in range(76, 90):
            add_sec(s, 0.12, 0.03, 0.8)
        for s in range(90, 95):
            add_sec(s, 0.18, 0.05, 25.0)
        for s in range(95, 140):
            add_sec(s, 0.45, 0.05, 2.0)

        res = detect_imu_dwells(rows)
        self.assertEqual(res["algorithm_version"], "imu_dwell_v2.3.0")
        self.assertEqual(len(res["dwells"]), 1)
        self.assertGreaterEqual(res["dwells"][0]["dwell_s"], 35.0)
        self.assertLessEqual(res["dwells"][0]["dwell_s"], 45.0)

    def test_gps_v15_cold_start_zero_speed_displacement_fallback(self) -> None:
        ew8 = self.net.stations["EW8"]
        locs = []
        t_ns = 10_000_000_000
        utc = 1_765_000_000_000
        # Start mid-segment >200 m east of EW8, moving ~14 m/s while GPS chipset falsely reports speed_mps=0.0
        for i in range(18):
            lon = ew8.longitude + 0.0020 + i * 0.000125  # ~13.9 m/s east
            locs.append({
                "obs_id": i + 1,
                "utc_epoch_ms": utc,
                "elapsed_realtime_ns": t_ns,
                "fix_age_s": 0.1,
                "latitude": ew8.latitude,
                "longitude": lon,
                "accuracy_m": 6.5,
                "speed_mps": 0.0,
                "provider": "gps",
                "is_fresh": True,
                "is_gnss_available": True,
            })
            t_ns += 1_000_000_000
            utc += 1000

        res = detect_stations_gps(self.net, "EWL", locs)
        unexpected = [e for e in res["events"] if e["event_type"] == "unexpected_stop"]
        self.assertEqual(unexpected, [])

    def test_imu_v23_quiet_mag_vibration_hold(self) -> None:
        rows = []
        base_ns = 10_000_000_000
        base_utc = 1_765_000_000_000

        def add_sec(sec: int, lin_mag: float, mag_amp: float) -> None:
            for k in range(20):
                ns = base_ns + sec * 1_000_000_000 + k * 50_000_000
                utc = base_utc + sec * 1000 + k * 50
                mag_val = 45.0 - mag_amp if k % 2 == 0 else 45.0 + mag_amp
                rows.append({"sensor_type": "linear_acceleration", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": lin_mag, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "gyroscope", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": 0.05, "y": 0.0, "z": 0.0})
                rows.append({"sensor_type": "magnetometer", "utc_epoch_ms": utc, "elapsed_realtime_ns": ns, "x": mag_val, "y": 0.0, "z": 0.0})

        # 50 s cruise -> 16 s quiet stop -> 10 s boarding vibration (0.36 m/s^2, quiet mag std=1.2 uT) -> 16 s quiet -> 45 s cruise
        for s in range(0, 50):
            add_sec(s, 0.45, 3.0)
        for s in range(50, 66):
            add_sec(s, 0.12, 0.8)
        for s in range(66, 76):
            add_sec(s, 0.36, 1.2)
        for s in range(76, 92):
            add_sec(s, 0.12, 0.8)
        for s in range(92, 137):
            add_sec(s, 0.45, 3.5)

        res = detect_imu_dwells(rows)
        self.assertEqual(len(res["dwells"]), 1)
        self.assertGreaterEqual(res["dwells"][0]["dwell_s"], 38.0)


if __name__ == "__main__":
    unittest.main()
