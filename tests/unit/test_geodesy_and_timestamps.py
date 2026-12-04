"""Unit tests for geodesy, CPA passage interpolation, and monotonic timestamp integrity."""

from __future__ import annotations

import unittest

from pyproj import Transformer

from pmis.analysis.metrics import compute_journey_metrics
from pmis.mrt.network import cpa_passage_fraction, geodesic_m, haversine_m


class GeodesyAndTimestampsTest(unittest.TestCase):
    def test_haversine_agrees_with_wgs84_geodesic(self) -> None:
        # Jurong East (EW24) -> Clementi (EW23)
        lat1, lon1 = 1.33315, 103.74229
        lat2, lon2 = 1.31512, 103.76524
        hav = haversine_m(lat1, lon1, lat2, lon2)
        geo = geodesic_m(lat1, lon1, lat2, lon2)
        rel_err = abs(hav - geo) / geo
        self.assertLess(rel_err, 0.005)

    def test_svy21_to_wgs84_round_trip(self) -> None:
        tr = Transformer.from_crs("EPSG:3414", "EPSG:4326", always_xy=True)
        inv = Transformer.from_crs("EPSG:4326", "EPSG:3414", always_xy=True)
        lon, lat = tr.transform(28001.642, 38744.572)  # SVY21 origin
        self.assertAlmostEqual(lat, 1.36666667, places=5)
        self.assertAlmostEqual(lon, 103.83333333, places=5)
        e, n = inv.transform(lon, lat)
        self.assertAlmostEqual(e, 28001.642, places=2)
        self.assertAlmostEqual(n, 38744.572, places=2)

    def test_cpa_interpolation(self) -> None:
        frac, dist = cpa_passage_fraction(1.300, 103.800, 1.300, 103.802, 1.300, 103.801)
        self.assertAlmostEqual(frac, 0.5, places=2)
        self.assertLess(dist, 2.0)

    def test_monotonic_duration_immune_to_wall_clock_jumps(self) -> None:
        # Simulate NTP backward wall-clock jump while elapsed_realtime_ns advances cleanly by 32.0s
        journey = {
            "journey_id": "j_clock",
            "line_code": "EWL",
            "start_utc_ms": 1764720500000,
            "start_elapsed_ns": 100_000_000_000,
            "end_utc_ms": 1764720100000,  # wall clock jumped backwards!
            "end_elapsed_ns": 132_000_000_000,
        }
        events = [
            {"station_id": "EW24", "event_type": "station_arrival", "event_elapsed_ns": 102_000_000_000},
            {"station_id": "EW24", "event_type": "station_departure", "event_elapsed_ns": 122_000_000_000},
        ]
        m = compute_journey_metrics(journey, events)
        self.assertEqual(m["summary"]["total_recorded_s"], 32.0)
        self.assertEqual(m["stations"][0]["dwell_s"], 20.0)


if __name__ == "__main__":
    unittest.main()
