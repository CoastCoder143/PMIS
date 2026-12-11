#!/usr/bin/env python3
"""Build verified offline Singapore MRT reference outputs from official LTA & data.gov.sg files."""

from __future__ import annotations

import csv
import datetime as dt
import json
import os
import shutil
import sqlite3
import tempfile
import zipfile
from collections import defaultdict
from pathlib import Path

import geopandas as gpd
from pyproj import Geod
from shapely.ops import unary_union

from mrt_topology_spec import (
    EXCLUDED_NON_PASSENGER_CODES,
    LINE_PATTERNS,
    LINES,
    NON_OPERATIONAL_LINE_CODES,
    SHAPEFILE_TO_CANONICAL,
    STATIONS,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
RAW_DIR = REPO_ROOT / "data" / "raw"
OUT_DIR = REPO_ROOT / "data" / "processed"
ANDROID_ASSETS_DIR = REPO_ROOT / "android" / "app" / "src" / "main" / "assets"

GEOD = Geod(ellps="WGS84")

DATASET_VERSION = "2026.12.03-lta-sep2026"
SOURCE_URL = "https://datamall.lta.gov.sg/content/dam/datamall/datasets/Geospatial/TrainStation_Sep2026.zip"
DATA_LICENCE = "Singapore Open Data Licence v1.0"


def canonicalize_shapefile_row(lin_nam: str, stn_nam: str) -> str | None:
    stn_nam = stn_nam.strip()
    lin_nam = lin_nam.strip()
    if stn_nam in EXCLUDED_NON_PASSENGER_CODES:
        return None
    if (lin_nam, stn_nam) in SHAPEFILE_TO_CANONICAL:
        return SHAPEFILE_TO_CANONICAL[(lin_nam, stn_nam)]
    if stn_nam in STATIONS:
        return stn_nam
    raise ValueError(f"Unmapped MRT shapefile row: LIN_NAM={lin_nam!r}, STN_NAM={stn_nam!r}")


def build_database(raw_dir: Path = RAW_DIR, out_dir: Path = OUT_DIR) -> dict:
    out_dir.mkdir(parents=True, exist_ok=True)
    ANDROID_ASSETS_DIR.mkdir(parents=True, exist_ok=True)

    train_zip = raw_dir / "TrainStation_Sep2026.zip"
    exits_geojson_path = raw_dir / "lta_mrt_station_exits_datagovsg.geojson"
    manifest_path = raw_dir / "manifest.json"
    if not train_zip.exists() or not exits_geojson_path.exists():
        raise FileNotFoundError("Missing raw datasets in data/raw/. Run fetch_sources.py first.")

    with tempfile.TemporaryDirectory() as td:
        with zipfile.ZipFile(train_zip) as zf:
            zf.extractall(os.path.join(td, "st"))
        shp_path = Path(td) / "st" / "TrainStation_Sep2026" / "RapidTransitSystemStation.shp"
        gdf_raw = gpd.read_file(shp_path)

    gdf_mrt = gdf_raw[gdf_raw["TYP_CD"] == 34].copy()
    gdf_mrt_wgs84 = gdf_mrt.to_crs("EPSG:4326")

    exits_gdf = gpd.read_file(exits_geojson_path)
    if exits_gdf.crs is None:
        exits_gdf = exits_gdf.set_crs("EPSG:4326")
    elif str(exits_gdf.crs).upper() != "EPSG:4326":
        exits_gdf = exits_gdf.to_crs("EPSG:4326")

    # Group shapefile polygons by canonical station_id
    grouped_svy21 = defaultdict(list)
    grouped_wgs84 = defaultdict(list)
    grouped_svy21_l3 = defaultdict(list)
    grouped_wgs84_l3 = defaultdict(list)
    grouped_levels = defaultdict(set)
    grouped_shp_codes = defaultdict(list)
    excluded_records: list[dict] = []

    for idx, row_svy in gdf_mrt.iterrows():
        lin = str(row_svy["LIN_NAM"]).strip()
        stn = str(row_svy["STN_NAM"]).strip()
        lvl = int(row_svy["RTS_LVL_NU"])
        canon = canonicalize_shapefile_row(lin, stn)
        if canon is None:
            excluded_records.append(
                {
                    "lin_nam": lin,
                    "stn_nam": stn,
                    "rts_lvl_nu": lvl,
                    "shape_area": round(float(row_svy["SHAPE_AREA"]), 2),
                    "reason": EXCLUDED_NON_PASSENGER_CODES[stn],
                }
            )
            continue
        geom_wgs = gdf_mrt_wgs84.loc[idx].geometry
        grouped_svy21[canon].append(row_svy.geometry)
        grouped_wgs84[canon].append(geom_wgs)
        if lvl == 3:
            grouped_svy21_l3[canon].append(row_svy.geometry)
            grouped_wgs84_l3[canon].append(geom_wgs)
        grouped_levels[canon].add(lvl)
        grouped_shp_codes[canon].append(f"{lin}:{stn}")

    # Build membership lookup
    station_lines: dict[str, list[dict]] = defaultdict(list)
    for line_code, entries in LINE_PATTERNS.items():
        for sid, line_stn_code, seq, branch in entries:
            station_lines[sid].append(
                {
                    "line_code": line_code,
                    "station_code": line_stn_code,
                    "sequence_index": seq,
                    "branch_name": branch,
                }
            )
    for sid, (lcode, scode) in NON_OPERATIONAL_LINE_CODES.items():
        station_lines[sid].append(
            {
                "line_code": lcode,
                "station_code": scode,
                "sequence_index": None,
                "branch_name": "non_operational",
            }
        )

    verified_date = dt.datetime.now(dt.timezone.utc).date().isoformat()
    station_records: list[dict] = []
    footprint_features: list[dict] = []
    cross_source_flags: list[dict] = []

    # Build normalized exit name map for cross-validation
    exits_by_name: dict[str, list] = defaultdict(list)
    for _, erow in exits_gdf.iterrows():
        ename = str(erow.get("STATION_NA", "")).upper().replace(" MRT STATION", "").strip()
        exits_by_name[ename].append(erow.geometry)

    for sid, (name, op_status, open_date, notes) in STATIONS.items():
        if sid not in grouped_wgs84:
            raise RuntimeError(f"Canonical station {sid} ({name}) missing from RapidTransitSystemStation.shp")

        poly_svy = unary_union(grouped_svy21[sid])
        poly_wgs = unary_union(grouped_wgs84[sid])

        levels = sorted(grouped_levels[sid])
        if levels == [1]:
            elevation = "underground"
        elif levels == [3]:
            elevation = "above_ground"
        else:
            elevation = "mixed_interchange"

        if elevation == "mixed_interchange" and grouped_wgs84_l3[sid]:
            centroid_svy = unary_union(grouped_svy21_l3[sid]).centroid
            centroid_wgs = unary_union(grouped_wgs84_l3[sid]).centroid
            coord_source = "LTA RapidTransitSystemStation.shp above-ground level-3 platform centroid (reprojected SVY21->WGS84)"
        else:
            centroid_svy = poly_svy.centroid
            centroid_wgs = poly_wgs.centroid
            coord_source = "LTA RapidTransitSystemStation.shp footprint centroid (reprojected SVY21->WGS84)"

        memberships = station_lines[sid]
        unique_lines = sorted({m["line_code"] for m in memberships})
        unique_codes = []
        for m in memberships:
            if m["station_code"] not in unique_codes:
                unique_codes.append(m["station_code"])
        is_interchange = len(unique_lines) > 1

        # Cross-validate against data.gov.sg exits
        upper_name = name.upper()
        matched_exits = exits_by_name.get(upper_name, [])
        nearest_exit_m = None
        if matched_exits:
            dists = []
            for ex_geom in matched_exits:
                _, _, d = GEOD.inv(centroid_wgs.x, centroid_wgs.y, ex_geom.x, ex_geom.y)
                dists.append(d)
            nearest_exit_m = round(min(dists), 2)
            if nearest_exit_m > 350.0:
                cross_source_flags.append(
                    {
                        "station_id": sid,
                        "station_name": name,
                        "issue": f"Nearest data.gov.sg exit is {nearest_exit_m} m from LTA footprint centroid",
                    }
                )
        elif op_status == "operational":
            cross_source_flags.append(
                {
                    "station_id": sid,
                    "station_name": name,
                    "issue": "Operational station has no exact name match in data.gov.sg Exit GeoJSON",
                }
            )

        rec = {
            "station_id": sid,
            "station_name": name,
            "station_codes": "/".join(unique_codes),
            "lines": ",".join(unique_lines),
            "is_interchange": is_interchange,
            "latitude": round(float(centroid_wgs.y), 7),
            "longitude": round(float(centroid_wgs.x), 7),
            "crs": "EPSG:4326",
            "source_crs": "EPSG:3414",
            "svy21_easting": round(float(centroid_svy.x), 3),
            "svy21_northing": round(float(centroid_svy.y), 3),
            "coordinate_source": coord_source,
            "coordinate_accuracy_note": "Station structure footprint centroid; not exact platform train-stopping marker (~20-120 m uncertainty)",
            "footprint_area_m2": round(float(poly_svy.area), 2),
            "elevation_type": elevation,
            "operational_status": op_status,
            "opening_date": open_date,
            "nearest_exit_distance_m": nearest_exit_m,
            "exit_count_datagovsg": len(matched_exits),
            "shapefile_source_codes": ";".join(sorted(set(grouped_shp_codes[sid]))),
            "dataset_version": DATASET_VERSION,
            "source_url": SOURCE_URL,
            "data_licence": DATA_LICENCE,
            "last_verified_date": verified_date,
            "notes": notes,
        }
        station_records.append(rec)

        footprint_features.append(
            {
                "type": "Feature",
                "geometry": json.loads(gpd.GeoSeries([poly_wgs], crs="EPSG:4326").to_json())["features"][0]["geometry"],
                "properties": {
                    "station_id": sid,
                    "station_name": name,
                    "station_codes": rec["station_codes"],
                    "lines": rec["lines"],
                    "elevation_type": elevation,
                    "operational_status": op_status,
                    "footprint_area_m2": rec["footprint_area_m2"],
                },
            }
        )

    # Build directional network edges with WGS84 geodesic distances
    station_by_id = {r["station_id"]: r for r in station_records}
    edges: list[dict] = []
    adjacent_map: dict[str, set[str]] = defaultdict(set)

    for line_code, entries in LINE_PATTERNS.items():
        by_branch: dict[str, list[tuple[str, str, int, str]]] = defaultdict(list)
        for item in entries:
            by_branch[item[3]].append(item)

        for branch_name, seq_list in by_branch.items():
            seq_list_sorted = sorted(seq_list, key=lambda x: x[2])
            pairs = list(zip(seq_list_sorted[:-1], seq_list_sorted[1:]))
            # Circle Line loop closes CC28 -> NE1 (CC29)
            if line_code == "CCL" and branch_name == "loop":
                pairs.append((seq_list_sorted[-1], seq_list_sorted[0]))

            for (sid_a, code_a, seq_a, _), (sid_b, code_b, seq_b, _) in pairs:
                sa = station_by_id[sid_a]
                sb = station_by_id[sid_b]
                fwd_az, _, dist_m = GEOD.inv(sa["longitude"], sa["latitude"], sb["longitude"], sb["latitude"])
                rev_az, _, _ = GEOD.inv(sb["longitude"], sb["latitude"], sa["longitude"], sa["latitude"])
                dist_m = round(float(dist_m), 2)
                adjacent_map[sid_a].add(sid_b)
                adjacent_map[sid_b].add(sid_a)
                edges.append(
                    {
                        "line_code": line_code,
                        "branch_name": branch_name,
                        "direction": "forward",
                        "from_station_id": sid_a,
                        "to_station_id": sid_b,
                        "from_code": code_a,
                        "to_code": code_b,
                        "distance_m": dist_m,
                        "bearing_deg": round(float(fwd_az % 360.0), 2),
                    }
                )
                edges.append(
                    {
                        "line_code": line_code,
                        "branch_name": branch_name,
                        "direction": "reverse",
                        "from_station_id": sid_b,
                        "to_station_id": sid_a,
                        "from_code": code_b,
                        "to_code": code_a,
                        "distance_m": dist_m,
                        "bearing_deg": round(float(rev_az % 360.0), 2),
                    }
                )

    for r in station_records:
        r["adjacent_station_ids"] = ",".join(sorted(adjacent_map[r["station_id"]]))

    # 1. CSV
    csv_path = out_dir / "mrt_stations.csv"
    fieldnames = list(station_records[0].keys())
    with csv_path.open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=fieldnames)
        writer.writeheader()
        writer.writerows(station_records)

    # 2. Point GeoJSON
    pt_features = []
    for r in station_records:
        props = {k: v for k, v in r.items() if k not in {"latitude", "longitude"}}
        pt_features.append(
            {
                "type": "Feature",
                "geometry": {"type": "Point", "coordinates": [r["longitude"], r["latitude"]]},
                "properties": props,
            }
        )
    stations_gj_path = out_dir / "mrt_stations.geojson"
    stations_gj_path.write_text(
        json.dumps({"type": "FeatureCollection", "features": pt_features}, indent=2) + "\n",
        encoding="utf-8",
    )

    # 3. Footprint GeoJSON
    footprints_gj_path = out_dir / "mrt_station_footprints.geojson"
    footprints_gj_path.write_text(
        json.dumps({"type": "FeatureCollection", "features": footprint_features}, indent=2) + "\n",
        encoding="utf-8",
    )

    # 4. Network JSON (also copied to Android assets)
    raw_manifest = json.loads(manifest_path.read_text(encoding="utf-8")) if manifest_path.exists() else {}
    memberships_flat = []
    for sid, mlist in station_lines.items():
        for m in mlist:
            memberships_flat.append({"station_id": sid, **m})

    network_payload = {
        "dataset_version": DATASET_VERSION,
        "generated_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "source_url": SOURCE_URL,
        "data_licence": DATA_LICENCE,
        "crs": "EPSG:4326",
        "lines": [line.__dict__ for line in LINES],
        "stations": station_records,
        "memberships": memberships_flat,
        "edges": edges,
        "excluded_non_passenger_features": excluded_records,
        "cross_source_flags": cross_source_flags,
        "raw_manifest": raw_manifest,
    }
    network_json_path = out_dir / "mrt_network.json"
    network_json_text = json.dumps(network_payload, indent=2) + "\n"
    network_json_path.write_text(network_json_text, encoding="utf-8")
    (ANDROID_ASSETS_DIR / "mrt_network.json").write_text(network_json_text, encoding="utf-8")

    # 5. Reference SQLite DB
    sqlite_path = out_dir / "mrt_reference.sqlite"
    if sqlite_path.exists():
        sqlite_path.unlink()
    conn = sqlite3.connect(sqlite_path)
    try:
        conn.execute("PRAGMA foreign_keys = ON;")
        conn.executescript(
            """
            CREATE TABLE dataset_versions (
                dataset_version TEXT PRIMARY KEY,
                created_at_utc TEXT NOT NULL,
                source_url TEXT NOT NULL,
                data_licence TEXT NOT NULL,
                notes TEXT
            );
            CREATE TABLE mrt_lines (
                line_code TEXT PRIMARY KEY,
                line_name TEXT NOT NULL,
                operator TEXT NOT NULL,
                colour_hex TEXT NOT NULL,
                is_circular INTEGER NOT NULL,
                has_branches INTEGER NOT NULL,
                operational_status TEXT NOT NULL,
                notes TEXT
            );
            CREATE TABLE mrt_stations (
                station_id TEXT PRIMARY KEY,
                station_name TEXT NOT NULL,
                station_codes TEXT NOT NULL,
                is_interchange INTEGER NOT NULL,
                latitude REAL NOT NULL,
                longitude REAL NOT NULL,
                crs TEXT NOT NULL,
                source_crs TEXT NOT NULL,
                svy21_easting REAL NOT NULL,
                svy21_northing REAL NOT NULL,
                coordinate_source TEXT NOT NULL,
                coordinate_accuracy_note TEXT NOT NULL,
                footprint_area_m2 REAL NOT NULL,
                elevation_type TEXT NOT NULL,
                operational_status TEXT NOT NULL,
                opening_date TEXT,
                nearest_exit_distance_m REAL,
                exit_count_datagovsg INTEGER NOT NULL,
                dataset_version TEXT NOT NULL,
                source_url TEXT NOT NULL,
                data_licence TEXT NOT NULL,
                last_verified_date TEXT NOT NULL,
                notes TEXT,
                FOREIGN KEY (dataset_version) REFERENCES dataset_versions(dataset_version)
            );
            CREATE TABLE mrt_station_line_membership (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                station_id TEXT NOT NULL,
                line_code TEXT NOT NULL,
                station_code TEXT NOT NULL,
                sequence_index INTEGER,
                branch_name TEXT NOT NULL,
                FOREIGN KEY (station_id) REFERENCES mrt_stations(station_id),
                FOREIGN KEY (line_code) REFERENCES mrt_lines(line_code),
                UNIQUE (station_id, line_code, branch_name)
            );
            CREATE TABLE mrt_network_edges (
                edge_id INTEGER PRIMARY KEY AUTOINCREMENT,
                line_code TEXT NOT NULL,
                branch_name TEXT NOT NULL,
                direction TEXT NOT NULL,
                from_station_id TEXT NOT NULL,
                to_station_id TEXT NOT NULL,
                from_code TEXT NOT NULL,
                to_code TEXT NOT NULL,
                distance_m REAL NOT NULL,
                bearing_deg REAL NOT NULL,
                FOREIGN KEY (line_code) REFERENCES mrt_lines(line_code),
                FOREIGN KEY (from_station_id) REFERENCES mrt_stations(station_id),
                FOREIGN KEY (to_station_id) REFERENCES mrt_stations(station_id)
            );
            CREATE TABLE data_quality_flags (
                flag_id INTEGER PRIMARY KEY AUTOINCREMENT,
                entity_type TEXT NOT NULL,
                entity_id TEXT NOT NULL,
                severity TEXT NOT NULL,
                description TEXT NOT NULL
            );
            CREATE INDEX idx_membership_line_seq ON mrt_station_line_membership(line_code, branch_name, sequence_index);
            CREATE INDEX idx_edges_lookup ON mrt_network_edges(line_code, from_station_id, direction);
            """
        )
        conn.execute(
            "INSERT INTO dataset_versions VALUES (?, ?, ?, ?, ?)",
            (DATASET_VERSION, dt.datetime.now(dt.timezone.utc).isoformat(), SOURCE_URL, DATA_LICENCE, "Official LTA Sep 2026 + data.gov.sg Oct 2026"),
        )
        conn.executemany(
            "INSERT INTO mrt_lines VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            [
                (l.line_code, l.line_name, l.operator, l.colour_hex, int(l.is_circular), int(l.has_branches), l.operational_status, l.notes)
                for l in LINES
            ],
        )
        conn.executemany(
            "INSERT INTO mrt_stations VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            [
                (
                    r["station_id"],
                    r["station_name"],
                    r["station_codes"],
                    int(r["is_interchange"]),
                    r["latitude"],
                    r["longitude"],
                    r["crs"],
                    r["source_crs"],
                    r["svy21_easting"],
                    r["svy21_northing"],
                    r["coordinate_source"],
                    r["coordinate_accuracy_note"],
                    r["footprint_area_m2"],
                    r["elevation_type"],
                    r["operational_status"],
                    r["opening_date"],
                    r["nearest_exit_distance_m"],
                    r["exit_count_datagovsg"],
                    r["dataset_version"],
                    r["source_url"],
                    r["data_licence"],
                    r["last_verified_date"],
                    r["notes"],
                )
                for r in station_records
            ],
        )
        conn.executemany(
            "INSERT INTO mrt_station_line_membership (station_id, line_code, station_code, sequence_index, branch_name) VALUES (?, ?, ?, ?, ?)",
            [(m["station_id"], m["line_code"], m["station_code"], m["sequence_index"], m["branch_name"]) for m in memberships_flat],
        )
        conn.executemany(
            "INSERT INTO mrt_network_edges (line_code, branch_name, direction, from_station_id, to_station_id, from_code, to_code, distance_m, bearing_deg) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            [
                (e["line_code"], e["branch_name"], e["direction"], e["from_station_id"], e["to_station_id"], e["from_code"], e["to_code"], e["distance_m"], e["bearing_deg"])
                for e in edges
            ],
        )
        conn.executemany(
            "INSERT INTO data_quality_flags (entity_type, entity_id, severity, description) VALUES (?, ?, ?, ?)",
            [("station", f["station_id"], "info", f["issue"]) for f in cross_source_flags],
        )
        conn.commit()
    finally:
        conn.close()

    print(
        f"[OK] Built MRT database: {len(station_records)} stations "
        f"({sum(1 for r in station_records if r['operational_status']=='operational')} operational), "
        f"{len(edges)} directional edges, {len(excluded_records)} excluded non-passenger features, "
        f"{len(cross_source_flags)} cross-source flags."
    )
    return network_payload


if __name__ == "__main__":
    build_database()
