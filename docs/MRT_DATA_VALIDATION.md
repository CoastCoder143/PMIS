# Singapore MRT Reference Database Validation (`MRT_DATA_VALIDATION.md`)

**Validated At (UTC):** 2026-12-11T17:05:17.581211+00:00  
**Dataset Version:** `2026.12.03-lta-sep2026`  
**Validation Result:** **PASS (0 critical errors)**

## 1. Summary Counts

- Total canonical MRT stations in reference DB: **150** (145 operational, 5 unopened shell / under construction)
- Total directional graph edges (operational only): **336**
- Critical validation errors: **0**
- Distance/cross-source warnings/flags: **0** edge distance notes, **0** exit cross-source flags

## 2. Line Coverage Report

| Line | Name | Operational Stations | Above-Ground | Underground | Mixed Interchange | Forward Connections | Total Directional Edges |
|---|---|---:|---:|---:|---:|---:|---:|
| EWL | East West Line | 35 | 23 | 8 | 4 | 34 | 68 |
| NSL | North South Line | 27 | 14 | 12 | 1 | 26 | 52 |
| NEL | North East Line | 17 | 0 | 17 | 0 | 16 | 32 |
| CCL | Circle Line | 33 | 0 | 31 | 2 | 33 | 66 |
| DTL | Downtown Line | 35 | 0 | 33 | 2 | 34 | 68 |
| TEL | Thomson-East Coast Line | 26 | 0 | 25 | 1 | 25 | 50 |

## 3. Non-Operational Stations Preserved (Excluded from Routing Edges)

| Station ID | Name | Status | Notes |
|---|---|---|---|
| CC18 | Bukit Brown | unopened_shell | Shell station; not operational for passenger service |
| TE10 | Mount Pleasant | unopened_shell | Shell station; not operational for passenger service |
| TE21 | Marina South | unopened_shell | Shell station; not operational for passenger service |
| TE22 | Founders' Memorial | under_construction | Infill station; not yet opened |
| TE22A | Founders' Memorial North Facility | under_construction | Non-operational TEL structure |

## 4. Excluded Non-Passenger Shapefile Features (`TYP_CD == 34`)

| LIN_NAM | STN_NAM | RTS_LVL_NU | Area ($\text{m}^2$) | Exclusion Reason |
|---|---|---:|---:|---|
| NEL | SMD | 2 | 276721.05 | Depot (Sengkang / NEL Depot, RTS_LVL_NU=2) |
| EWL | UPD | 2 | 169945.17 | Depot (Ulu Pandan Depot, RTS_LVL_NU=2) |
| TEC | MD | 2 | 297385.74 | Depot (Mandai Depot, RTS_LVL_NU=2) |
| TWE | TD | 2 | 255776.16 | Depot (Tuas Depot, RTS_LVL_NU=2) |
| CCL | TSCDTFB | 1 | 3897.92 | Ancillary facility (Kim Chuan/Tai Seng Facility Building) |
| DTL | TSFB | 1 | 14158.39 | Ancillary facility (Kim Chuan Train Staff/Facility Building) |
| CCL | KCD | 1 | 115418.8 | Depot (Kim Chuan Depot) |
| DTL | ST | 1 | 4086.33 | Ancillary facility (Expo/Changi Depot facility) |
| DTL | HSSCT | 1 | 658.62 | Ancillary facility (Substation/facility near Little India) |
| EWL | CD | 2 | 164551.1 | Depot (Changi Depot, RTS_LVL_NU=2) |
| DTL | BOCC | 1 | 7470.34 | Ancillary facility (Back-up Operations Control Centre) |
| DTL | GBD | 1 | 256695.15 | Depot (Gali Batu Depot) |
| NSL | BD | 2 | 311932.9 | Depot (Bishan Depot, RTS_LVL_NU=2) |

## 5. Edge Distance & Cross-Source Discrepancy Flags

None.
