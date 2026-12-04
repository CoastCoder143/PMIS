"""Export PMIS journeys to CSV, JSON, GeoJSON, GPX, SQLite snapshot, and QGIS GeoPackage."""

from __future__ import annotations

import csv
import datetime as dt
import json
import shutil
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

import geopandas as gpd
from shapely.geometry import Point

from pmis.db.store import PmisStore


def _iso_utc(utc_ms: int | None) -> str | None:
    if utc_ms is None:
        return None
    return dt.datetime.fromtimestamp(utc_ms / 1000.0, tz=dt.timezone.utc).isoformat()


def export_journey_bundle(
    store: PmisStore,
    journey_id: str,
    out_dir: str | Path,
    algorithm_version: str | None = None,
) -> dict[str, Path]:
    """Write CSV, JSON, GeoJSON, GPX, SQLite copy, and QGIS GeoPackage for a journey."""
    journey = store.get_journey(journey_id)
    if journey is None:
        raise ValueError(f"Journey not found: {journey_id}")

    out_path = Path(out_dir)
    out_path.mkdir(parents=True, exist_ok=True)

    locations = store.get_locations(journey_id)
    motion = store.get_motion(journey_id)
    events = store.get_detected_events(journey_id, algorithm_version=algorithm_version)
    segments = store.get_segment_measurements(journey_id, algorithm_version=algorithm_version)

    outputs: dict[str, Path] = {}

    # 1. CSVs (locations + events + segments)
    loc_csv = out_path / f"{journey_id}_locations.csv"
    if locations:
        with loc_csv.open("w", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=list(locations[0].keys()))
            w.writeheader()
            w.writerows(locations)
    else:
        loc_csv.write_text("obs_id,journey_id,utc_epoch_ms,elapsed_realtime_ns,latitude,longitude\n", encoding="utf-8")
    outputs["locations_csv"] = loc_csv

    ev_csv = out_path / f"{journey_id}_events.csv"
    if events:
        with ev_csv.open("w", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=list(events[0].keys()))
            w.writeheader()
            w.writerows(events)
    else:
        ev_csv.write_text("event_id,journey_id,station_id,event_type,event_utc_ms,event_elapsed_ns\n", encoding="utf-8")
    outputs["events_csv"] = ev_csv

    seg_csv = out_path / f"{journey_id}_segments.csv"
    if segments:
        with seg_csv.open("w", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=list(segments[0].keys()))
            w.writeheader()
            w.writerows(segments)
    else:
        seg_csv.write_text("segment_id,journey_id,from_station_id,to_station_id\n", encoding="utf-8")
    outputs["segments_csv"] = seg_csv

    # 2. JSON bundle
    json_path = out_path / f"{journey_id}.json"
    bundle = {
        "journey": journey,
        "location_count": len(locations),
        "motion_count": len(motion),
        "locations": locations,
        "detected_events": events,
        "segment_measurements": segments,
    }
    json_path.write_text(json.dumps(bundle, indent=2) + "\n", encoding="utf-8")
    outputs["json"] = json_path

    # 3. GeoJSON (location track points)
    gj_features = []
    for loc in locations:
        props = {k: v for k, v in loc.items() if k not in {"latitude", "longitude"}}
        props["utc_iso"] = _iso_utc(loc["utc_epoch_ms"])
        gj_features.append(
            {
                "type": "Feature",
                "geometry": {"type": "Point", "coordinates": [loc["longitude"], loc["latitude"]]},
                "properties": props,
            }
        )
    gj_path = out_path / f"{journey_id}.geojson"
    gj_path.write_text(json.dumps({"type": "FeatureCollection", "features": gj_features}, indent=2) + "\n", encoding="utf-8")
    outputs["geojson"] = gj_path

    # 4. GPX 1.1
    gpx_root = ET.Element("gpx", version="1.1", creator="PMIS-0.1.0", xmlns="http://www.topografix.com/GPX/1/1")
    trk = ET.SubElement(gpx_root, "trk")
    ET.SubElement(trk, "name").text = journey_id
    trkseg = ET.SubElement(trk, "trkseg")
    for loc in locations:
        trkpt = ET.SubElement(trkseg, "trkpt", lat=str(loc["latitude"]), lon=str(loc["longitude"]))
        if loc.get("altitude_m") is not None:
            ET.SubElement(trkpt, "ele").text = str(loc["altitude_m"])
        ET.SubElement(trkpt, "time").text = _iso_utc(loc["utc_epoch_ms"]) or ""
    gpx_path = out_path / f"{journey_id}.gpx"
    ET.ElementTree(gpx_root).write(gpx_path, encoding="utf-8", xml_declaration=True)
    outputs["gpx"] = gpx_path

    # 5. GeoPackage (.gpkg) for QGIS
    gpkg_path = out_path / f"{journey_id}.gpkg"
    if gpkg_path.exists():
        gpkg_path.unlink()
    if locations:
        gdf_loc = gpd.GeoDataFrame(
            locations,
            geometry=[Point(l["longitude"], l["latitude"]) for l in locations],
            crs="EPSG:4326",
        )
        gdf_loc.to_file(gpkg_path, layer="location_observations", driver="GPKG")
        outputs["geopackage"] = gpkg_path

    # 6. SQLite snapshot
    sqlite_snap = out_path / f"{journey_id}_snapshot.sqlite"
    shutil.copy2(store.db_path, sqlite_snap)
    outputs["sqlite"] = sqlite_snap

    return outputs
