# Literature & Prior Art Review (`LITERATURE_REVIEW.md`)

> [!NOTE]
> Published accuracy figures below reflect the original authors' specific experimental cities, devices, and protocols (`[Published Research]`). They MUST NOT be assumed as expected accuracy for PMIS on the Singapore MRT prior to local field validation.

## 1. Core Subway & Underground Transit Positioning Studies

### 1.1 MetroEye: Smart Tracking Your Metro Trips Underground
- **Citation:** Gu, W., Jin, M., Zhou, Z., Spanos, C. J., & Zhang, L. (2016). *MetroEye: Smart Tracking Your Metro Trips Underground*. EAI MobiQuitous 2016.
- **Objective:** Track passenger states (Stopped, Running, Interchange) and provide underground arrival alarms without GPS.
- **Sensors:** Low-power accelerometer, barometer (where available), magnetometer, ambient cues.
- **Methodology:** Captures motion/context features over sliding windows and models sequential state transitions across the metro topology using a Conditional Random Field (CRF).
- **Reported Results:** High station-level tracking accuracy in tested Chinese metro networks (`[Published Research]` — exact metrics depend on line geometry and calibration corpus).
- **Limitations & Source Code:** Relied partly on city-specific calibration and barometric/ambient signals; no turnkey Singapore dataset or public maintained Android APK.
- **Relevance to Singapore MRT & Nord 4:** Strong architectural blueprint for Phase 12 sequence reconstruction, but PMIS cannot depend on a barometer (OnePlus Nord 4 spec omits it) and must start with deterministic segmentation before CRF/HMM fitting.

### 1.2 SubTrack: Enabling Real-Time Tracking of Subway Riding on Mobile Devices
- **Citation:** Liu, G., Liu, J., Li, F., Ma, X., Chen, Y., & Liu, H. (2017). *SubTrack: Enabling Real-Time Tracking of Subway Riding on Mobile Devices*. IEEE MASS 2017.
- **Objective:** Real-time underground subway tracking using commodity smartphone inertial sensors without station infrastructure.
- **Sensors:** Accelerometer and gyroscope.
- **Methodology:** Identifies characteristic train acceleration, cruising, deceleration, and stationary phases, matching observed inter-station durations and kinematic profiles to known railway schedules/topologies.
- **Limitations:** Sensitive to passenger walking/handling noise and unexpected tunnel stops if stop-duration thresholds are naive.
- **Relevance to Singapore MRT & Nord 4:** Directly informs PMIS's `motion_fsm_v0.1.0` segmentation (Section 11.3) and validates focusing on 3-axis accelerometer + gyroscope at 25–50 Hz rather than requiring barometric hardware.

### 1.3 SubwayPS: Towards Enabling Smartphone Positioning in Underground Public Transportation Systems
- **Citation:** Hecht, B., et al. *SubwayPS*.
- **Objective:** Early proof-of-concept using smartphone accelerometers to detect underground station-to-station intervals.
- **Methodology:** Gravity-compensated acceleration magnitude variance thresholding + inter-station travel time priors.
- **Limitations:** Thresholds vary across rolling stock (e.g., older C151 vs newer R151/T251 MRT trains) and unexpected mid-tunnel signal holds cause single-step count drift if treated as deterministic station advances.
- **PMIS Design Response:** PMIS explicitly forbids blindly advancing station index on every stationary event (Section 11.5) and distinguishes `unexpected_stop` from `station_arrival` once topology + historical dwell/segment priors are introduced in Phase 12.

### 1.4 M-Loc: Crowdsourced Smartphone Sensing for Localization in Metro Trains
- **Citation:** *M-Loc: Crowdsourced smartphone sensing for localization in metro trains* (arXiv).
- **Sensors:** Accelerometer, magnetometer, **barometer**.
- **Methodology:** Dynamic Time Warping (DTW) matching of inertial + barometric pressure signatures against crowdsourced tunnel profiles.
- **Feasibility on OnePlus Nord 4:** **Partially blocked** — OnePlus Nord 4 lacks a barometer (`[Manufacturer Claim]`), so barometric tunnel-piston signatures cannot be used. Magnetometer + accelerometer DTW remains a candidate for future Phase 12 evaluation after Stage B data collection.

### 1.5 Accelerometer-Based Metro Trajectory Inference (Side-Channel Literature)
- **Citation:** *Tracking Metro Riders Using Accelerometers on Smartphones* (arXiv / ESET analysis).
- **Findings:** Each inter-station track segment has reproducible curvature, switch/turnout vibration, grade, and speed-profile macro-features detectable by a 3-axis accelerometer even inside a pocket.
- **Relevance:** Confirms that raw 25–50 Hz accelerometer + gyroscope preservation (Section 12) retains high long-term scientific value for retrospective signature matching.

## 2. Supporting Domains & Key Engineering Takeaways

1. **Orientation Independence:** Fixed-axis assumptions fail in pockets/bags. PMIS uses rotation-invariant vector magnitude $\|\mathbf{a}_{dyn}\| = \|\mathbf{a} - \mathbf{g}\|$ (using `TYPE_GRAVITY` or low-pass filtering when unavailable) rather than assuming phone Z-axis = train forward axis.
2. **Walking vs. Train Vibration Discrimination:** Human walking exhibits strong periodic energy at ~1.5–2.5 Hz (step cadence), whereas MRT train cruising/braking exhibits low-frequency longitudinal acceleration (<0.5 Hz) superimposed on broadband rail vibration (>5 Hz). PMIS `motion_fsm_v0.1.0` incorporates a spectral gait-energy ratio check to flag `HANDLING_OR_WALKING`.
3. **Above-Ground GPS Passage Interpolation:** Discrete 1 Hz GNSS fixes rarely land exactly on a station reference point. Projecting consecutive valid fixes into a local tangent plane and solving Closest Point of Approach (CPA) along the segment yields sub-second passage estimates with explicit uncertainty bounded by $\Delta t_{\text{fix}}$ and horizontal accuracy $\sigma_h / v$.
4. **Underground Wireless Fingerprinting (Cellular / Wi-Fi):** Singapore MRT underground stations (NEL, CCL, DTL, TEL, central EWL/NSL) generally have 4G/5G cellular repeater coverage per station complex, whereas deep tunnel mid-points show distinct signal transitions. Android Wi-Fi scan throttling (4 scans / 2 min) limits high-rate Wi-Fi fingerprinting without Developer Options, making passive `TelephonyManager.allCellInfo` a more practical future supplement in Phase 12+.
