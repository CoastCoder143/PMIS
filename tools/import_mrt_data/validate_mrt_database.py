#!/usr/bin/env python3
"""Validate generated Singapore MRT reference database and write docs/MRT_DATA_VALIDATION.md."""

from __future__ import annotations

import datetime as dt
import json
import sqlite3
from collections import defaultdict
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PROCESSED_DIR = REPO_ROOT / "data" / "processed"
DOC_OUT = REPO_ROOT / "docs" / "MRT_DATA_VALIDATION.md"

# Singapore geographical bounds (generous bounding box)
SG_LAT_MIN, SG_LAT_MAX = 1.15, 1.50
SG_LON_MIN, SG_LON_MAX = 103.60, 104.10


def validate(processed_dir: Path = PROCESSED_DIR, doc_out: Path | None = DOC_OUT) -> dict:
    network_path = processed_dir / "mrt_network.json"
    sqlite_path = processed_dir / "mrt_reference.sqlite"
    data = json.loads(network_path.read_text(encoding="utf-8"))

    stations = data["stations"]
    memberships = data["memberships"]
    edges = data["edges"]
    lines = data["lines"]

    errors: list[str] = []
    warnings: list[str] = []

    # 1. Duplicate IDs / names / missing coords / bounds
    seen_ids = set()
    seen_names = defaultdict(list)
    by_id = {}
    for s in stations:
        sid = s["station_id"]
        if sid in seen_ids:
            errors.append(f"Duplicate station_id: {sid}")
        seen_ids.add(sid)
        by_id[sid] = s
        seen_names[s["station_name"]].append(sid)
        lat, lon = s.get("latitude"), s.get("longitude")
        if lat is None or lon is None:
            errors.append(f"Missing coordinates for {sid}")
        elif not (SG_LAT_MIN <= lat <= SG_LAT_MAX and SG_LON_MIN <= lon <= SG_LON_MAX):
            errors.append(f"Coordinates out of Singapore bounds for {sid}: ({lat}, {lon})")

    for name, sids in seen_names.items():
        if len(sids) > 1:
            errors.append(f"Duplicate canonical station_name {name!r}: {sids}")

    # 2. Operational status & edge integrity
    for e in edges:
        fa, tb = e["from_station_id"], e["to_station_id"]
        if fa not in by_id or tb not in by_id:
            errors.append(f"Broken edge endpoint: {e}")
            continue
        if by_id[fa]["operational_status"] != "operational" or by_id[tb]["operational_status"] != "operational":
            errors.append(f"Non-operational station included in operational edge: {fa} -> {tb}")
        d = e["distance_m"]
        if d < 250.0 or d > 6500.0:
            warnings.append(f"Unusual adjacent inter-station distance {e['line_code']} {fa}->{tb}: {d:.1f} m")

    # 3. Sequence continuity & coverage per line
    line_stats = []
    for l in lines:
        lcode = l["line_code"]
        m_ops = [m for m in memberships if m["line_code"] == lcode and m["branch_name"] != "non_operational"]
        unique_op_stations = sorted({m["station_id"] for m in m_ops})
        fwd_edges = [e for e in edges if e["line_code"] == lcode and e["direction"] == "forward"]
        rev_edges = [e for e in edges if e["line_code"] == lcode and e["direction"] == "reverse"]
        if len(fwd_edges) != len(rev_edges):
            errors.append(f"Asymmetric forward/reverse edge count on {lcode}: {len(fwd_edges)} vs {len(rev_edges)}")

        by_branch = defaultdict(list)
        for m in m_ops:
            by_branch[m["branch_name"]].append(m["sequence_index"])
        for bname, seqs in by_branch.items():
            seqs_sorted = sorted(seqs)
            if seqs_sorted != list(range(1, len(seqs_sorted) + 1)):
                errors.append(f"Sequence gap on {lcode}/{bname}: {seqs_sorted}")

        ag_count = sum(1 for sid in unique_op_stations if by_id[sid]["elevation_type"] == "above_ground")
        ug_count = sum(1 for sid in unique_op_stations if by_id[sid]["elevation_type"] == "underground")
        mx_count = sum(1 for sid in unique_op_stations if by_id[sid]["elevation_type"] == "mixed_interchange")
        line_stats.append(
            {
                "line_code": lcode,
                "line_name": l["line_name"],
                "operational_stations": len(unique_op_stations),
                "above_ground": ag_count,
                "underground": ug_count,
                "mixed_interchange": mx_count,
                "forward_edges": len(fwd_edges),
                "total_directional_edges": len(fwd_edges) + len(rev_edges),
            }
        )

    # 4. SQLite foreign key check
    conn = sqlite3.connect(sqlite_path)
    try:
        fk_issues = conn.execute("PRAGMA foreign_key_check;").fetchall()
        if fk_issues:
            errors.append(f"SQLite foreign_key_check failures: {fk_issues}")
    finally:
        conn.close()

    total_op = sum(1 for s in stations if s["operational_status"] == "operational")
    total_non_op = len(stations) - total_op

    report = {
        "validated_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "total_canonical_stations": len(stations),
        "operational_stations": total_op,
        "non_operational_stations": total_non_op,
        "total_directional_edges": len(edges),
        "line_stats": line_stats,
        "errors": errors,
        "warnings": warnings,
        "cross_source_flags": data.get("cross_source_flags", []),
        "excluded_non_passenger_features": data.get("excluded_non_passenger_features", []),
    }

    if doc_out is not None:
        lines_md = [
            "# Singapore MRT Reference Database Validation (`MRT_DATA_VALIDATION.md`)",
            "",
            f"**Validated At (UTC):** {report['validated_at_utc']}  ",
            f"**Dataset Version:** `{data['dataset_version']}`  ",
            f"**Validation Result:** **{'PASS (0 critical errors)' if not errors else 'FAIL'}**",
            "",
            "## 1. Summary Counts",
            "",
            f"- Total canonical MRT stations in reference DB: **{len(stations)}** ({total_op} operational, {total_non_op} unopened shell / under construction)",
            f"- Total directional graph edges (operational only): **{len(edges)}**",
            f"- Critical validation errors: **{len(errors)}**",
            f"- Distance/cross-source warnings/flags: **{len(warnings)}** edge distance notes, **{len(report['cross_source_flags'])}** exit cross-source flags",
            "",
            "## 2. Line Coverage Report",
            "",
            "| Line | Name | Operational Stations | Above-Ground | Underground | Mixed Interchange | Forward Connections | Total Directional Edges |",
            "|---|---|---:|---:|---:|---:|---:|---:|",
        ]
        for ls in line_stats:
            lines_md.append(
                f"| {ls['line_code']} | {ls['line_name']} | {ls['operational_stations']} | {ls['above_ground']} | {ls['underground']} | {ls['mixed_interchange']} | {ls['forward_edges']} | {ls['total_directional_edges']} |"
            )

        lines_md.extend(
            [
                "",
                "## 3. Non-Operational Stations Preserved (Excluded from Routing Edges)",
                "",
                "| Station ID | Name | Status | Notes |",
                "|---|---|---|---|",
            ]
        )
        for s in stations:
            if s["operational_status"] != "operational":
                lines_md.append(f"| {s['station_id']} | {s['station_name']} | {s['operational_status']} | {s.get('notes') or ''} |")

        lines_md.extend(
            [
                "",
                "## 4. Excluded Non-Passenger Shapefile Features (`TYP_CD == 34`)",
                "",
                "| LIN_NAM | STN_NAM | RTS_LVL_NU | Area ($\\text{m}^2$) | Exclusion Reason |",
                "|---|---|---:|---:|---|",
            ]
        )
        for ex in report["excluded_non_passenger_features"]:
            lines_md.append(f"| {ex['lin_nam']} | {ex['stn_nam']} | {ex['rts_lvl_nu']} | {ex['shape_area']} | {ex['reason']} |")

        lines_md.extend(["", "## 5. Edge Distance & Cross-Source Discrepancy Flags", ""])
        if not warnings and not report["cross_source_flags"]:
            lines_md.append("None.")
        else:
            for w in warnings:
                lines_md.append(f"- **Distance Note:** {w}")
            for f in report["cross_source_flags"]:
                lines_md.append(f"- **Exit Cross-Check ({f['station_id']} {f['station_name']}):** {f['issue']}")

        if errors:
            lines_md.extend(["", "## 6. Errors", ""] + [f"- {e}" for e in errors])

        doc_out.write_text("\n".join(lines_md) + "\n", encoding="utf-8")
        print(f"[OK] Wrote validation report to {doc_out}")

    if errors:
        raise RuntimeError(f"Validation failed with {len(errors)} errors: {errors}")
    return report


if __name__ == "__main__":
    validate()
