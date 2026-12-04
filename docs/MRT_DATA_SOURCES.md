# Singapore MRT Data Sources & Provenance (`MRT_DATA_SOURCES.md`)

## 1. Official Authoritative Sources

| Dataset | Publisher | Access URL | Format | Coordinate Reference System | Licence |
|---|---|---|---|---|---|
| **LTA Rapid Transit System Station (`TrainStation_Sep2026.zip`)** | Land Transport Authority (LTA DataMall) | https://datamall.lta.gov.sg/content/dam/datamall/datasets/Geospatial/TrainStation_Sep2026.zip | ESRI Shapefile (Polygon) | SVY21 (`EPSG:3414`) | Singapore Open Data Licence v1.0 / LTA DataMall Static Data Terms |
| **LTA Train Station Exit (`TrainStationExit.zip`)** | Land Transport Authority (LTA DataMall) | https://datamall.lta.gov.sg/content/dam/datamall/datasets/Geospatial/TrainStationExit.zip | ESRI Shapefile (Point) | SVY21 (`EPSG:3414`) | Singapore Open Data Licence v1.0 / LTA DataMall Static Data Terms |
| **LTA Train Line Codes (`Train Line Codes.xlsx`)** | Land Transport Authority (LTA DataMall) | https://datamall.lta.gov.sg/content/dam/datamall/datasets/PublicTransportRelated/Train%20Line%20Codes.xlsx | Excel (`.xlsx`) | N/A | Singapore Open Data Licence v1.0 |
| **LTA Train Station Codes & Chinese Names** | Land Transport Authority (LTA DataMall) | https://datamall.lta.gov.sg/content/dam/datamall/datasets/Geospatial/Train%20Station%20Codes%20and%20Chinese%20Names.zip | Legacy `.xls` (BIFF8) | N/A | Singapore Open Data Licence v1.0 |
| **LTA MRT Station Exit GeoJSON (`d_b39d3a0871985372d7e1637193335da5`)** | LTA via Data.gov.sg | https://data.gov.sg/datasets/d_b39d3a0871985372d7e1637193335da5/view | GeoJSON (Point) | WGS84 (`EPSG:4326`) | Singapore Open Data Licence v1.0 |

Exact download timestamps, byte sizes, and SHA-256 digests are recorded in [data/raw/manifest.json](../data/raw/manifest.json).

## 2. Coordinate Reference System & Geometric Limitations

1. **Projection Conversion:** LTA station footprints are distributed in **SVY21 (`EPSG:3414`)** (metres). `build_mrt_database.py` reprojects geometries to **WGS84 (`EPSG:4326`)** using `geopandas` / `pyproj` and retains both original SVY21 Easting/Northing centroids and WGS84 latitude/longitude centroids.
2. **Station Centroid vs. Platform Stopping Location:** `RapidTransitSystemStation.shp` represents the structural station box/footprint polygon, NOT exact train stopping markers along the platform. For large interchange stations or elongated underground boxes, the footprint centroid may differ by ~20–120 m from the user's car position. PMIS preserves the full polygon footprints (`mrt_station_footprints.geojson`) alongside centroids so future algorithms can match against station footprints directly.
3. **OpenStreetMap Fallback Policy:** Official LTA DataMall + Data.gov.sg datasets covered 100% of operational MRT station geometries (including Hume `DT4`, Punggol Coast `NE18`, TEL4 `TE23`–`TE29`, and CCL6 `CC30`–`CC32`), so OSM geometries were not needed.

## 3. Reproducible Rebuild

```powershell
python tools/import_mrt_data/fetch_sources.py
python tools/import_mrt_data/build_mrt_database.py
python tools/import_mrt_data/validate_mrt_database.py
```
