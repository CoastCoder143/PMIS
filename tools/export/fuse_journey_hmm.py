#!/usr/bin/env python3
"""Offline Viterbi HMM + ML IMU fusion CLI for PMIS SQLite recordings.

Runs identically on Windows/Linux PC or inside Termux Python on the Android device.

Usage:
  python tools/export/fuse_journey_hmm.py \
    --db data/field_recordings/.../pmis_local.pmis.sqlite \
    --journey mrt_auto_1796898149390_85cb87 \
    --line EWL \
    --ref-db data/reference/telegram_mrt_bot_vm/mrt_route.sqlite
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
import json
import sqlite3
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "python"))

from pmis.algorithms.hmm_station_matcher import fuse_journey_hmm, fuse_multiline_journey_hmm
from pmis.algorithms.imu_ml_classifier import ImuStopGbdtModel, detect_imu_dwells_ml
from pmis.algorithms.motion_analyzer import detect_imu_dwells
from pmis.algorithms.radio_fingerprinter import canonical_cell_key
from pmis.mrt.network import MrtEdge, MrtNetwork, MrtStation

SGT = dt.timezone(dt.timedelta(hours=8))


def _load_network_no_pyproj(json_path: Path) -> MrtNetwork:
    data = json.loads(json_path.read_text(encoding="utf-8"))
    lines = {l["line_code"]: l for l in data["lines"]}
    stations = {
        s["station_id"]: MrtStation(
            station_id=s["station_id"],
            station_name=s["station_name"],
            station_codes=s["station_codes"],
            latitude=float(s["latitude"]),
            longitude=float(s["longitude"]),
            elevation_type=s["elevation_type"],
            operational_status=s["operational_status"],
            is_interchange=bool(s["is_interchange"]),
            footprint_area_m2=s.get("footprint_area_m2"),
        )
        for s in data["stations"]
    }
    edges = [
        MrtEdge(
            line_code=e["line_code"],
            branch_name=e["branch_name"],
            direction=e["direction"],
            from_station_id=e["from_station_id"],
            to_station_id=e["to_station_id"],
            distance_m=float(e["distance_m"]),
            bearing_deg=float(e["bearing_deg"]),
        )
        for e in data["edges"]
    ]
    return MrtNetwork(lines=lines, stations=stations, edges=edges, memberships=data["memberships"])


def _load_ref_edge_priors(ref_db: Path | None, network: MrtNetwork, line_code: str) -> dict[tuple[str, str], float]:
    if not ref_db or not ref_db.exists():
        return {}
    by_name = {s.station_name.lower(): s.station_id for s in network.stations.values()}
    conn = sqlite3.connect(f"file:{ref_db}?mode=ro", uri=True)
    priors: dict[tuple[str, str], float] = {}
    try:
        if line_code.upper() == "AUTO":
            rows = conn.execute("SELECT from_station, to_station, seconds FROM ride_edges")
        else:
            rows = conn.execute("SELECT from_station, to_station, seconds FROM ride_edges WHERE line=?", (line_code,))
        for fr, to, sec in rows:
            s1 = by_name.get(fr.lower())
            s2 = by_name.get(to.lower())
            if s1 and s2:
                priors[(s1, s2)] = float(sec)
    finally:
        conn.close()
    return priors


def _fmt_sgt(ms: int | None) -> str:
    if ms is None:
        return ""
    return dt.datetime.fromtimestamp(ms / 1000.0, tz=SGT).strftime("%H:%M:%S")


def main() -> None:
    parser = argparse.ArgumentParser(description="Fuse a PMIS SQLite journey via ML IMU + Viterbi HMM")
    parser.add_argument("--db", required=True, help="Path to pmis_local.pmis.sqlite")
    parser.add_argument("--journey", default=None, help="Journey ID (defaults to latest journey)")
    parser.add_argument("--line", default="AUTO", help="Target MRT line code or AUTO for multi-line segmentation (default: AUTO)")
    parser.add_argument("--ref-db", default=str(REPO_ROOT / "data/reference/telegram_mrt_bot_vm/mrt_route.sqlite"))
    parser.add_argument("--network-json", default=str(REPO_ROOT / "android/app/src/main/assets/mrt_network.json"))
    parser.add_argument("--ml-model", default=str(REPO_ROOT / "android/app/src/main/assets/imu_stop_gbdt_v1.json"))
    parser.add_argument("--use-heuristic-imu", action="store_true", help="Force heuristic imu_dwell_v2.3.0 instead of ML GBDT")
    parser.add_argument("--out-dir", default=None, help="Optional directory to write CSV + PocketPal ride_brief.txt")
    args = parser.parse_args()

    network = _load_network_no_pyproj(Path(args.network_json))
    priors = _load_ref_edge_priors(Path(args.ref_db), network, args.line)

    conn = sqlite3.connect(f"file:{args.db}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    try:
        jid = args.journey
        if not jid:
            row = conn.execute("SELECT journey_id FROM journeys ORDER BY start_utc_ms DESC LIMIT 1").fetchone()
            if not row:
                raise RuntimeError("No journeys found in database")
            jid = row[0]

        motion = [dict(r) for r in conn.execute("SELECT * FROM motion_observations WHERE journey_id=? ORDER BY elapsed_realtime_ns", (jid,))]
        locs = [dict(r) for r in conn.execute("SELECT * FROM location_observations WHERE journey_id=? ORDER BY elapsed_realtime_ns", (jid,))]
        wifi = [dict(r) for r in conn.execute("SELECT * FROM wifi_observations WHERE journey_id=? ORDER BY elapsed_realtime_ns", (jid,))]
        cell = [dict(r) for r in conn.execute("SELECT * FROM cell_observations WHERE journey_id=? ORDER BY elapsed_realtime_ns", (jid,))]
        manuals = [dict(r) for r in conn.execute("SELECT * FROM manual_confirmations WHERE journey_id=? ORDER BY confirmed_elapsed_ns", (jid,))]
        line_switches = [dict(r) for r in conn.execute("SELECT * FROM detected_events WHERE journey_id=? AND event_type='line_switch' ORDER BY event_elapsed_ns", (jid,))]
        step_ns = [int(r["elapsed_realtime_ns"]) for r in motion if r.get("sensor_type") == "step_detector"]
        wifi_fps = [dict(r) for r in conn.execute("SELECT * FROM station_wifi_fingerprints")]
        cell_fps = [dict(r) for r in conn.execute("SELECT * FROM station_cell_fingerprints")]
        for c in cell_fps:
            if "cell_key" not in c or not c["cell_key"]:
                c["cell_key"] = canonical_cell_key(c)
    finally:
        conn.close()

    reset_ns = [int(e["event_elapsed_ns"]) for e in line_switches]
    ml_path = Path(args.ml_model)
    if not args.use_heuristic_imu and ml_path.exists():
        imu_res = detect_imu_dwells_ml(motion, ImuStopGbdtModel.from_json(ml_path), reset_elapsed_ns=reset_ns)
    else:
        imu_res = detect_imu_dwells(motion)

    if args.line.upper() == "AUTO":
        result = fuse_multiline_journey_hmm(
            network=network,
            stops=imu_res["dwells"],
            locations=locs,
            wifi_obs=wifi,
            cell_obs=cell,
            wifi_fps=wifi_fps,
            cell_fps=cell_fps,
            manual_confirmations=manuals,
            line_switch_events=line_switches,
            step_timestamps_ns=step_ns,
            prior_edge_seconds=priors,
        )
    else:
        result = fuse_journey_hmm(
            network=network,
            line_code=args.line,
            stops=imu_res["dwells"],
            locations=locs,
            wifi_obs=wifi,
            cell_obs=cell,
            wifi_fps=wifi_fps,
            cell_fps=cell_fps,
            manual_confirmations=manuals,
            prior_edge_seconds=priors,
        )

    matched = result["matched_stops"]
    print(f"Journey: {jid} | Line: {result['line_code']} ({result['direction']}) | IMU={imu_res['algorithm_version']} | Stops={len(matched)} | Missing={len(result['missing_stations'])}")
    if result.get("transfers"):
        for tr in result["transfers"]:
            print(f"  [Transfer after Leg {tr['after_leg']}] -> walk={tr['walk_steps']} steps ({tr['duration_s']}s)")
    rows_csv = []
    prev_end_ns = None
    prev_start_ns = None
    prev_leg = None
    for idx, m in enumerate(matched, start=1):
        cur_leg = m.get("leg_index", 1)
        is_transfer_gap = prev_leg is not None and cur_leg != prev_leg
        run_s = None if is_transfer_gap or not prev_end_ns else round((m["start_elapsed_ns"] - prev_end_ns) / 1e9, 1)
        a2a_s = None if is_transfer_gap or not prev_start_ns else round((m["start_elapsed_ns"] - prev_start_ns) / 1e9, 1)
        prev_leg = cur_leg
        prev_end_ns = m["end_elapsed_ns"]
        prev_start_ns = m["start_elapsed_ns"]
        row = {
            "stop_index": idx,
            "leg_index": cur_leg,
            "line_code": m.get("line_code", args.line),
            "station_id": m["station_id"],
            "station_name": m["station_name"],
            "arrive_sgt": _fmt_sgt(m["start_utc_ms"]),
            "depart_sgt": _fmt_sgt(m["end_utc_ms"]),
            "dwell_s": m["dwell_s"],
            "run_s": run_s if run_s is not None else "",
            "arr_to_arr_s": a2a_s if a2a_s is not None else "",
            "confidence": m["confidence"],
            "margin": m["margin"],
            "evidence": m["evidence"],
        }
        rows_csv.append(row)
        print(f"  {idx:2d}. [{row['line_code']:3s}] {m['station_id']:4s} {m['station_name']:14s} | {row['arrive_sgt']} -> {row['depart_sgt']} | dwell={m['dwell_s']:4.1f}s | run={str(run_s or '-'):>5s}s | {m['confidence']:9s} (margin={m['margin']:4.1f}) | {m['evidence']}")

    if result["missing_stations"]:
        print("Skipped/missing intermediate stations:", result["missing_stations"])

    if args.out_dir:
        out_dir = Path(args.out_dir)
        out_dir.mkdir(parents=True, exist_ok=True)
        csv_p = out_dir / f"{jid}_hmm_timetable.csv"
        with csv_p.open("w", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=list(rows_csv[0].keys()) if rows_csv else ["station_id"])
            w.writeheader()
            w.writerows(rows_csv)
        brief_p = out_dir / f"{jid}_ride_brief.txt"
        brief_lines = [
            f"PMIS Ride Brief — {jid}",
            f"Line: {result['line_code']} ({result['direction']}), IMU: {imu_res['algorithm_version']}, HMM: {result['algorithm_version']}",
            f"Matched Stops: {len(matched)} | Skipped/Missing: {[x['station_id'] for x in result['missing_stations']]}",
            "",
        ]
        for r in rows_csv:
            brief_lines.append(
                f"[{r['line_code']}] {r['station_id']} {r['station_name']}: arr {r['arrive_sgt']}, dep {r['depart_sgt']}, "
                f"dwell {r['dwell_s']}s, run {r['run_s'] or '-'}s [{r['confidence']} | {r['evidence']}]"
            )
        brief_p.write_text("\n".join(brief_lines) + "\n", encoding="utf-8")
        print(f"[OK] Wrote {csv_p} and {brief_p}")


if __name__ == "__main__":
    main()
