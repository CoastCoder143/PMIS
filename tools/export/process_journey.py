#!/usr/bin/env python3
"""CLI toolkit for importing FOSS/PMIS recordings, running station detection, and exporting bundles."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from pmis.algorithms.gps_station_detector import ALGORITHM_VERSION, detect_stations_gps
from pmis.analysis.metrics import compute_journey_metrics
from pmis.db.store import PmisStore
from pmis.export.exporters import export_journey_bundle
from pmis.importers.foss_recorders import import_gpx_to_journey, import_phyphox_zip_to_journey
from pmis.mrt.network import MrtNetwork


def main() -> int:
    parser = argparse.ArgumentParser(description="Process PMIS or FOSS recordings on Windows/Linux.")
    parser.add_argument("--db", type=Path, required=True, help="Path to PMIS SQLite database.")
    parser.add_argument("--network", type=Path, default=Path("data/processed/mrt_network.json"), help="Path to mrt_network.json.")
    parser.add_argument("--import-phyphox", type=Path, help="Optional phyphox .zip export to import.")
    parser.add_argument("--import-gpx", type=Path, help="Optional GPX file to import.")
    parser.add_argument("--journey-id", required=True, help="Journey ID to create or reprocess.")
    parser.add_argument("--line", help="MRT line code (e.g. EWL, NSL, CCL).")
    parser.add_argument("--direction", choices=["forward", "reverse"], help="Optional direction hint.")
    parser.add_argument("--export-dir", type=Path, help="Optional directory to write CSV/JSON/GeoJSON/GPX/GPKG.")
    args = parser.parse_args()

    net = MrtNetwork.from_json(args.network)
    with PmisStore(args.db) as store:
        store.seed_mrt_reference_from_json(args.network)
        store.register_algorithm(
            ALGORITHM_VERSION,
            "gps_station_detector",
            "GPS proximity, CPA interpolation, speed dwell & departure detector",
            {"proximity_radius_m": 100.0},
        )
        if args.import_phyphox:
            import_phyphox_zip_to_journey(store, args.import_phyphox, args.journey_id, line_code=args.line)
        elif args.import_gpx:
            import_gpx_to_journey(store, args.import_gpx, args.journey_id, line_code=args.line)

        journey = store.get_journey(args.journey_id)
        if journey is None:
            raise SystemExit(f"Journey not found: {args.journey_id}")
        lcode = args.line or journey.get("line_code")
        if not lcode:
            raise SystemExit("MRT line_code is required (--line).")

        locs = store.get_locations(args.journey_id)
        res = detect_stations_gps(net, lcode, locs, direction_hint=args.direction or journey.get("direction_hint"))
        store.save_detected_events(args.journey_id, ALGORITHM_VERSION, res["events"])
        metrics = compute_journey_metrics(journey, res["events"], network=net)
        store.save_journey_metrics(args.journey_id, ALGORITHM_VERSION, metrics["segments"], metrics["summary"])
        print(json.dumps({"journey_id": args.journey_id, "summary": metrics["summary"], "events": len(res["events"])}, indent=2))

        if args.export_dir:
            outs = export_journey_bundle(store, args.journey_id, args.export_dir, algorithm_version=ALGORITHM_VERSION)
            print("Exported:", {k: str(v) for k, v in outs.items()})
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
