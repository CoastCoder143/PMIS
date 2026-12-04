#!/usr/bin/env python3
"""Download official Singapore MRT reference datasets to data/raw/ with SHA-256 manifest."""

from __future__ import annotations

import datetime as dt
import hashlib
import json
from pathlib import Path
import httpx

REPO_ROOT = Path(__file__).resolve().parents[2]
RAW_DIR = REPO_ROOT / "data" / "raw"

HEADERS = {
    "User-Agent": "PMIS-DataResearch/0.1 (Mozilla/5.0)",
    "Accept": "*/*",
}

LTA_DATAMALL_SOURCES = [
    {
        "id": "lta_train_station_shp",
        "name": "LTA Rapid Transit System Station Polygon Shapefile (Sep 2026)",
        "url": "https://datamall.lta.gov.sg/content/dam/datamall/datasets/Geospatial/TrainStation_Sep2026.zip",
        "filename": "TrainStation_Sep2026.zip",
        "source_org": "Land Transport Authority (LTA DataMall)",
        "licence": "Singapore Open Data Licence v1.0 / LTA DataMall Terms",
    },
    {
        "id": "lta_train_station_exit_shp",
        "name": "LTA Train Station Exit Point Shapefile (Jul 2026)",
        "url": "https://datamall.lta.gov.sg/content/dam/datamall/datasets/Geospatial/TrainStationExit.zip",
        "filename": "TrainStationExit.zip",
        "source_org": "Land Transport Authority (LTA DataMall)",
        "licence": "Singapore Open Data Licence v1.0 / LTA DataMall Terms",
    },
    {
        "id": "lta_train_line_codes_xlsx",
        "name": "LTA Train Line Codes and Directions",
        "url": "https://datamall.lta.gov.sg/content/dam/datamall/datasets/PublicTransportRelated/Train%20Line%20Codes.xlsx",
        "filename": "Train_Line_Codes.xlsx",
        "source_org": "Land Transport Authority (LTA DataMall)",
        "licence": "Singapore Open Data Licence v1.0 / LTA DataMall Terms",
    },
    {
        "id": "lta_train_station_codes_xls",
        "name": "LTA Train Station Codes and Chinese Names",
        "url": "https://datamall.lta.gov.sg/content/dam/datamall/datasets/Geospatial/Train%20Station%20Codes%20and%20Chinese%20Names.zip",
        "filename": "Train_Station_Codes_and_Chinese_Names.zip",
        "source_org": "Land Transport Authority (LTA DataMall)",
        "licence": "Singapore Open Data Licence v1.0 / LTA DataMall Terms",
    },
]

DATAGOV_EXIT_DATASET_ID = "d_b39d3a0871985372d7e1637193335da5"


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def fetch_all(raw_dir: Path = RAW_DIR) -> dict:
    raw_dir.mkdir(parents=True, exist_ok=True)
    records = []

    with httpx.Client(headers=HEADERS, timeout=30.0, follow_redirects=True) as client:
        for item in LTA_DATAMALL_SOURCES:
            resp = client.get(item["url"])
            resp.raise_for_status()
            out_path = raw_dir / item["filename"]
            out_path.write_bytes(resp.content)
            records.append(
                {
                    "id": item["id"],
                    "name": item["name"],
                    "url": item["url"],
                    "filename": item["filename"],
                    "bytes": len(resp.content),
                    "sha256": sha256_bytes(resp.content),
                    "last_modified": resp.headers.get("last-modified"),
                    "source_org": item["source_org"],
                    "licence": item["licence"],
                }
            )
            print(f"[OK] {item['filename']} ({len(resp.content):,} bytes)")

        # Fetch data.gov.sg metadata + GeoJSON
        meta_url = f"https://api-production.data.gov.sg/v2/public/api/datasets/{DATAGOV_EXIT_DATASET_ID}/metadata"
        meta_resp = client.get(meta_url)
        meta_resp.raise_for_status()
        meta_json = meta_resp.json()
        meta_path = raw_dir / "datagovsg_mrt_exit_metadata.json"
        meta_path.write_text(json.dumps(meta_json, indent=2), encoding="utf-8")

        poll_url = f"https://api-open.data.gov.sg/v1/public/api/datasets/{DATAGOV_EXIT_DATASET_ID}/poll-download"
        poll_resp = client.get(poll_url)
        poll_resp.raise_for_status()
        dl_url = poll_resp.json()["data"]["url"]

        gj_resp = client.get(dl_url)
        gj_resp.raise_for_status()
        gj_path = raw_dir / "lta_mrt_station_exits_datagovsg.geojson"
        gj_path.write_bytes(gj_resp.content)

        ds_meta = meta_json.get("data", {})
        records.append(
            {
                "id": "datagovsg_mrt_station_exits",
                "name": ds_meta.get("name", "LTA MRT Station Exit (GEOJSON)"),
                "url": f"https://data.gov.sg/datasets/{DATAGOV_EXIT_DATASET_ID}/view",
                "filename": gj_path.name,
                "bytes": len(gj_resp.content),
                "sha256": sha256_bytes(gj_resp.content),
                "last_updated_at": ds_meta.get("lastUpdatedAt"),
                "source_org": ds_meta.get("managedBy", "Land Transport Authority"),
                "licence": "Singapore Open Data Licence v1.0",
            }
        )
        print(f"[OK] {gj_path.name} ({len(gj_resp.content):,} bytes, updated {ds_meta.get('lastUpdatedAt')})")

    manifest = {
        "fetched_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "sources": records,
    }
    manifest_path = raw_dir / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"[OK] Wrote {manifest_path}")
    return manifest


if __name__ == "__main__":
    fetch_all()
