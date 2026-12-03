# OSCAR Predictive Subsystem Health Developer Guide ("Long-Term Status of Health")

This guide is the canonical developer reference for extending, tuning, and integrating detectors with OSCAR's **Predictive Subsystem Health ("Long-Term Status of Health")** architecture introduced in v4.1.0.

## Architecture Overview

Predictive Subsystem Health runs as a three-layer pipeline inside `com.botts.impl.service.oscar.diagnostics.health`:

1. **Layer 0 — Passive `O(1)` Ingestion & Bounded Historical Backfill:**
   - [`SubsystemHealthManager`](../services/sensorhub-service-oscar/src/main/java/com/botts/impl/service/oscar/diagnostics/health/SubsystemHealthManager.java) passively subscribes to live OpenSensorHub `DataEvent` topics on each `LaneSystem` and `MobileDetectorSystem` in bounded `O(1)` RAM using streaming Welford variance (`OnlineWelfordAccumulator`) and `P²` quantile estimators (`P2QuantileEstimator`).
   - Hourly rollups are flushed atomically to compressed monthly NDJSON shards (`<stateDir>/subsystem-health/rollups/{lanes,mobile,host}/YYYY-MM.ndjson.gz`) with a bounded hot RAM ring (`hotRingDays`, default `90` days; evaluation queries up to `180` days of lane rollups for multi-month aging drift).
   - [`SubsystemHealthBackfillWorker`](../services/sensorhub-service-oscar/src/main/java/com/botts/impl/service/oscar/diagnostics/health/SubsystemHealthBackfillWorker.java) backfills historical months newest-first from sealed Parquet archives on a single dedicated background thread using a single read-only DuckDB connection (`SET threads = 1; SET memory_limit = '256MB';`), yielding to interactive DuckDB queries and honoring the 2-session concurrency cap.
2. **Layer 1 — Pluggable Statistical & Physics Assessment Rules (`SubsystemAssessmentRule` SPI):**
   - [`SubsystemAssessmentRegistry`](../services/sensorhub-service-oscar/src/main/java/com/botts/impl/service/oscar/diagnostics/health/rule/SubsystemAssessmentRegistry.java) loads all 19 built-in calibrated OSCAR rules (`priority = 100`) plus any external `SubsystemAssessmentRule` implementations discovered via `java.util.ServiceLoader`.
   - External rules with `priority() < 100` override built-in rules for matching `(targetDtc, EquipmentProfile)` combinations while allowing distinct rules for non-overlapping equipment families to coexist.
   - Operators can inspect active rules, defaults, bounds, and effective values via `GET /sensorhub/oscar/diagnostics/rules` and adjust them at runtime via `SubsystemDiagnosticsConfig.disabledRuleIds` and `SubsystemDiagnosticsConfig.ruleParameterOverridesJson`.
3. **Layer 2 — Pluggable Hardware-Aware Diagnostic Advisors (`EquipmentDiagnosticAdvisor` SPI):**
   - [`EquipmentDiagnosticAdvisorRegistry`](../services/sensorhub-service-oscar/src/main/java/com/botts/impl/service/oscar/diagnostics/health/advisor/EquipmentDiagnosticAdvisorRegistry.java) enriches every Layer 1 `TriggeredAssessment` with equipment-specific operator impact, possible causes, step-by-step field checks, and reachback notes via `ServiceLoader`.
   - Operators can inspect loaded advisors via `GET /sensorhub/oscar/diagnostics/advisors`.

---

## Non-Negotiable Operational Invariants

All custom drivers, Layer 1 rules, and Layer 2 advisors must honor OSCAR's 10-year 50-lane operational constraints:

- **Zero growing SQL indexes & zero PostgreSQL DDL/schema changes:** Predictive Subsystem Health persists exclusively to atomic JSON state and monthly gzipped NDJSON rollup shards under `<stateDir>/subsystem-health/`.
- **Zero DuckDB queries on HTTP request threads:** All `/sensorhub/oscar/diagnostics/*` endpoints, `SUBSYSTEM_HEALTH` reports (PDF/CSV/JSON/XLSX), and support bundles read exclusively from in-memory snapshots and compressed NDJSON rollup shards.
- **Strict DuckDB 2-session cap:** Only `SubsystemHealthBackfillWorker` opens read-only DuckDB sessions, strictly capped to 1 background permit (`summary-backfill`) so an interactive slot remains reserved.
- **Non-blocking EventBus ingestion:** Live ingestion handlers must never block, perform disk I/O, or throw onto OpenSensorHub publisher threads.
- **Privacy Redaction Gate compliance:** Custom `ruleId()` identifiers should use lowercase ASCII reverse-identifier tokens without hostnames, URLs, IP addresses, URNs, or `.com`/`.org`/`.local`/`.internal` suffixes (for example `acme.spectral.gamma.fft-diurnal`) so anonymous provenance passes [`FleetReliabilityExporter.verifyPrivacyGate`](../services/sensorhub-service-oscar/src/main/java/com/botts/impl/service/oscar/diagnostics/health/FleetReliabilityExporter.java) unmodified.

---

## SWE Output, Field, Unit & Cadence Telemetry Contract

`SubsystemHealthManager` (live EventBus) and `SubsystemHealthBackfillWorker` (Parquet V2 archives) recognize the following OpenSensorHub SWE output names and fields automatically on every registered `LaneSystem` and `MobileDetectorSystem`:

### Fixed Portal & Lane Subsystem Streams (`LaneSystem`)

| SWE Output Name | Primary Producer(s) | Required / Consumed Fields (Live DataBlock Index / Archive JSON Key) | Units / Semantics | Nominal Cadence | Feeds DTCs |
| --- | --- | --- | --- | --- | --- |
| `gammaCounts` | `sensorhub-driver-rapiscan`, `sensorhub-driver-aspect` | `samplingTime` (`0`), `alarmState` (`1`: `Background`, `Alarm`, `Fault - Gamma High`, `Fault - Gamma Low`), `gammaGrossCount` (`2`), optional 4-channel `gammaCount1..4` or `gammaCountPerInterval1..4` (`3..6`) | `counts/interval` (`cps` at 1 Hz) | 1 Hz (typical) or 0.2–5 Hz | `DIAG-WEATHER-RAINFALL`, `DIAG-GAMMA-DIURNAL`, `DIAG-GAMMA-DRIFT`, `DIAG-GAMMA-ALIGNMENT`, `DIAG-GAMMA-HV-SHORT`, `DIAG-GAMMA-SUPPRESSION`, `DIAG-GAMMA-HIGH-REPEAT` |
| `gammaThreshold` | `sensorhub-driver-rapiscan` | `samplingTime`, `threshold` (nominal alarm threshold in cps) | `counts/interval` | On background update (~1–60 s) | `DIAG-GAMMA-SUPPRESSION` (sub-threshold gamma alarm detection) |
| `neutronCounts` | `sensorhub-driver-rapiscan`, `sensorhub-driver-aspect` | `samplingTime` (`0`), `alarmState` (`1`: `Background`, `Alarm`, `Fault - Neutron High`), `neutronGrossCount` (`2`), optional 4-channel `neutronCount1..4` (`3..6`) | `counts/interval` (`nps` at 1 Hz) | 1 Hz (typical) | `DIAG-WEATHER-RAINFALL` (flat-neutron confirmation), `DIAG-NEUTRON-CORONA`, `DIAG-NEUTRON-DRIFT`, `DIAG-RF-GAMMA-NEUTRON` |
| `occupancy` | `sensorhub-process-occupancy` (driven by Rapiscan / Aspect) | `samplingTime` (`0`), `occupancyCount` daily counter (`1`), `startTime` (`2`), `endTime` (`3`), `gammaAlarm` (`5`), `neutronAlarm` (`6`), `maxGamma` (`7`) | `epoch s`, `boolean`, `cps`, daily int counter | Event-driven (per vehicle transit) | `DIAG-OCC-SPEED-ANOMALY`, `DIAG-GAMMA-SUPPRESSION`, `DIAG-RF-GAMMA-NEUTRON`, `DIAG-CONFIG-OR-REBOOT` (daily counter reset) |
| `speed` | `sensorhub-driver-rapiscan`, `sensorhub-driver-aspect` | `samplingTime` (`0`), `speedKph` (`3` live / `speedKph` or `speed` JSON) | `km/h` (`>100 kph` automatically filtered as photo-beam window artifacts) | Event-driven (per vehicle transit) | `DIAG-OCC-SPEED-ANOMALY` |
| `tamper` | `sensorhub-driver-rapiscan` | `samplingTime` (`0`), `tamperStatus` (`1`, `boolean`: `true` = active tamper) | `boolean` | Event-driven (`TT`/`TC` transitions) | `DIAG-TAMPER-FLAP`, `DIAG-POWER-LOSS-TAMPER`, `DIAG-GAMMA-DRIFT` (6h post-tamper onset correlation) |
| `connectionStatus` (RPM) | `sensorhub-driver-rapiscan`, `sensorhub-driver-aspect` | `samplingTime` (`0`), `isConnected` (`1`, `boolean`) | `boolean` | Event-driven + heartbeat | `DIAG-NET-CORRELATED-DROP`, `DIAG-POWER-LOSS-TAMPER` (backup battery survival duration), `DIAG-OCC-SPEED-ANOMALY` (online gate) |
| `setupGamma` | `sensorhub-driver-rapiscan` | `samplingTime` (`0`), `highBackgroundFault` (`1`), `lowBackgroundFault` (`2`), `occupancyHoldin` (`4`), `nsigma` (`5`), `detectors` SG2 bitmask (`6`), `controlLowLevelDiscriminator` (`7`), `controlUpperLevelDiscriminator` (`8`), `slaveLowLevelDiscriminator` (`12`), `slaveUpperLevelDiscriminator` (`13`), `backgroundTime` (`14`), `backgroundSigma` (`15`) | Controller units / bitmask string | Daily midnight rollover & program-mode exit | `DIAG-CONFIG-OR-REBOOT` |
| `setupNeutron` | `sensorhub-driver-rapiscan` | `samplingTime` (`0`), `highBackgroundFault` (`1`), `alphaValue` (`3`), `zMaxValue` (`4`), `backgroundTime` (`6`), `controlLowLevelDiscriminator` (`7`), `controlUpperLevelDiscriminator` (`8`), `slaveLowLevelDiscriminator` (`9`), `slaveUpperLevelDiscriminator` (`10`) | Controller units | Daily midnight rollover & program-mode exit | `DIAG-CONFIG-OR-REBOOT` |
| `dailyFile` | `sensorhub-driver-rapiscan`, `sensorhub-driver-aspect` | Raw legacy CSV lines (`SG1`, `SG2`, `SG3`, `SN1`, `SN2`, `GX`) when typed setup streams are absent | CSV text | Daily / event-driven | `DIAG-CONFIG-OR-REBOOT` |
| `connectionStatus` (Camera) | `sensorhub-driver-ffmpeg` (`FFMPEGSensorBase`) | `samplingTime` (`0`), `isConnected` (`1`, `boolean`); optional nighttime low-luminance % (`nightLowLumaPct`) | `boolean`, `%` | Event-driven + reconnect cycle | `DIAG-CAM-OPTICS-OCR` |
| `vehicleOcr` | `sensorhub-process-ocr` (published via `LaneSystem`) | `sampleTime` (`0`), `value` / `normalizedValue`, `confidence` (`4`, `0.0..1.0`), `checksumValid` | `0.0–1.0` confidence | Event-driven (async per alarm/occupancy) | `DIAG-CAM-OPTICS-OCR` |

### Mobile Spectroscopic Subsystem Streams (`MobileDetectorSystem`)

| SWE Output Name | Primary Producer(s) | Consumed Fields | Units / Semantics | Nominal Cadence | Feeds DTCs |
| --- | --- | --- | --- | --- | --- |
| `status` (or Kromek `KromekSerialStatusReport`) | `sensorhub-driver-rs350`, `sensorhub-driver-kromek-d5` | `batteryCharge` / `batteryLevel` (`%`), optional `estimatedFullRuntimeMin`, `coldStartStabSec`, `stabilizationLockLoss`, `k40PeakDriftPct`, `energyResolutionFwhmPct`, `rtcClockSkewSec` | `%`, `min`, `s`, `%` | 0.1–1 Hz while connected | `DIAG-MOBILE-STAB-BATT` |
| `location` (or `KromekSerialRadiometricStatusReport`) | `sensorhub-driver-rs350`, `sensorhub-driver-kromek-d5` | GPS fix validity (`latitude`/`longitude` presence; coordinates are never persisted into rollups or fleet exports) | Fix-present / fix-lost counts only | 1 Hz | `DIAG-MOBILE-STAB-BATT` |
| `connectionStatus` | `sensorhub-driver-rs350`, `sensorhub-driver-kromek-d5` | `samplingTime`, `isConnected` (`boolean`) | `boolean` | Event-driven | `DIAG-MOBILE-STAB-BATT` |

### Host, UPS & Gateway TLS Snapshots

- **Host SMART / Thermal / NIC / NTP:** Read-only JSON file at `/run/oscar-host-health/status.json` (configurable via `SubsystemDiagnosticsConfig.hostHealthStatusPath`), polled by `HostHealthStatusInspector`. Feeds `DIAG-HOST-STORAGE-THERMAL` and `DIAG-NET-CORRELATED-DROP`.
- **Host UPS Telemetry:** Read-only JSON file at `/run/oscar-ups/status.json`, polled by `UpsStatusInspector`. Feeds `DIAG-UPS-POWER-QUALITY`.
- **Gateway HTTPS TLS Certificate:** Inspected read-only by `GatewayTlsCertInspector`. Feeds `DIAG-HOST-STORAGE-THERMAL`.

---

## Complete Built-in Layer 1 `SubsystemAssessmentRule` Catalog

All 19 built-in rules ship at version `4.1.0` and `priority = 100`. Every parameter below can be inspected via `GET /sensorhub/oscar/diagnostics/rules` and tuned via `SubsystemDiagnosticsConfig.ruleParameterOverridesJson` (strictly validated and clamped to `[min, max]`).

| Rule ID | Target DTC | Families | Tunable Parameters (`type`, `default`, `min..max`, `unit`) | Physics / Statistical Basis |
| --- | --- | --- | --- | --- |
| `oscar.builtin.weather.rainfall-washout` | `DIAG-WEATHER-RAINFALL` | `*` | `gammaRiseFactor` (`DOUBLE`, `1.15`, `1.05..2.0`, `ratio`); `neutronFlatTolerancePct` (`DOUBLE`, `10.0`, `2.0..50.0`, `%`) | Concerted all-channel `Rn-222 -> Pb-214` rainout gamma rise (`>=15%`) with flat neutron counts and 2–4h decay tail; suppresses false drift and repeat Gamma High alerts during rain. |
| `oscar.builtin.gamma.diurnal-oscillation` | `DIAG-GAMMA-DIURNAL` | `*` | `diurnalAmplitudeThresholdPct` (`DOUBLE`, `20.0`, `5.0..80.0`, `%`); `minConsecutiveDays` (`INT`, `3`, `1..7`, `days`); `minFlaggedDays` (`INT`, `5`, `1..7`, `days`) | Detects repeated 24h thermal/PMT diurnal gamma oscillation exceeding threshold or `>=3x` site peer diurnal median. |
| `oscar.builtin.gamma.baseline-drift` | `DIAG-GAMMA-DRIFT` | `*` | `shortTermShiftThresholdPct` (`DOUBLE`, `15.0`, `5.0..60.0`, `%`); `maintenanceShiftThresholdPct` (`DOUBLE`, `25.0`, `10.0..80.0`, `%`); `longTermRampThresholdPct` (`DOUBLE`, `8.0`, `3.0..40.0`, `%`); `longTermMinCleanDays` (`INT`, `45`, `30..150`, `days`) | Dual-horizon detector: (1) 14-day two-sided Page-Hinkley step-shift with 6h post-tamper correlation; (2) 60–180d peer-normalized slow-ramp PMT/HV aging check requiring monotonic fortnightly trend across clean non-rainfall days. |
| `oscar.builtin.gamma.channel-alignment` | `DIAG-GAMMA-ALIGNMENT` | `*` | `gammaAlignmentDivergencePct` (`DOUBLE`, `20.0`, `5.0..75.0`, `%`); `minDivergentHours24h` (`INT`, `12`, `3..24`, `hours`) | Single gamma detector (`g1..g4`) or Master/Slave pillar divergence from sibling channels sustained across `>=12h` in 24h. |
| `oscar.builtin.gamma.hv-short-and-gl` | `DIAG-GAMMA-HV-SHORT` | `*` | `highFanoThreshold` (`DOUBLE`, `6.0`, `2.0..25.0`, `ratio`); `pairedFanoThreshold` (`DOUBLE`, `3.0`, `1.5..15.0`, `ratio`); `minBadHours24h` (`INT`, `6`, `1..24`, `hours`); `gammaLow7dThreshold` (`INT`, `5`, `1..50`, `faults`); `gammaLow24hThreshold` (`INT`, `3`, `1..30`, `faults`) | Bidirectional HV spikes, excess Fano variance/mean ratio, peer-gated stuck/dead scaler detection (`Fano < 0.05` vs Poisson peers), and repeated Gamma Low (`GL`) faults. |
| `oscar.builtin.gamma.background-suppression` | `DIAG-GAMMA-SUPPRESSION` | `*` | `minDipEvents7d` (`INT`, `3`, `1..50`, `events`); `minSubThresholdAlarms7d` (`INT`, `3`, `1..50`, `alarms`) | Repeated `>=10%` background suppression dips paired with sub-threshold gamma alarms (e.g., parked vehicles shielding detectors during background update). |
| `oscar.builtin.gamma.high-fault-repeat` | `DIAG-GAMMA-HIGH-REPEAT` | `*` | `gammaHigh7dThreshold` (`INT`, `5`, `1..50`, `faults`); `gammaHigh24hThreshold` (`INT`, `3`, `1..30`, `faults`) | Recurring non-rainfall quick-recovery Gamma High (`GH`) faults with 8-hour UTC shift-window clustering (e.g., adjacent NII X-ray interference). |
| `oscar.builtin.neutron.corona-and-spikes` | `DIAG-NEUTRON-CORONA` | `*` | `minChannelSpikes7d` (`INT`, `5`, `2..50`, `spikes`); `singleHourSpikeThreshold` (`INT`, `8`, `3..50`, `spikes`); `morningCoronaRatio` (`DOUBLE`, `1.35`, `1.1..5.0`, `ratio`); `minMorningCoronaDays` (`INT`, `2`, `1..7`, `days`) | Single-channel He-3 HV corona spike bursts (`>=5x` siblings) or anti-phase early-morning (`04:00–08:00 UTC`) moisture-cycle elevation vs midday baseline. |
| `oscar.builtin.neutron.baseline-drift` | `DIAG-NEUTRON-DRIFT` | `*` | `shiftThresholdPct` (`DOUBLE`, `25.0`, `10.0..100.0`, `%`); `minAbsoluteDeltaNps` (`DOUBLE`, `0.30`, `0.05..5.0`, `nps`); `abnormalFanoHoursThreshold` (`INT`, `24`, `6..168`, `hours`) | Sustained 14-day neutron rate shift (with absolute `nps` floor for low-count tubes) or prolonged abnormal neutron Fano ratio (`>3.0` or `<0.15`). |
| `oscar.builtin.neutron.rf-gamma-crosstalk` | `DIAG-RF-GAMMA-NEUTRON` | `*` | `minEvents7d` (`INT`, `3`, `1..30`, `events`) | Simultaneous Gamma + Neutron alarms where neutron counts occur exclusively in the Master pillar (`(n1+n2) >= 4 * (n3+n4)`), indicating RF/HV crosstalk. |
| `oscar.builtin.tamper.switch-chatter` | `DIAG-TAMPER-FLAP` | `*` | `minTransitions24h` (`INT`, `5`, `2..100`, `transitions`); `maxMedianDwellSec` (`DOUBLE`, `30.0`, `1.0..300.0`, `s`) | Single-lane high-frequency cabinet tamper chatter with short dwell (`<30s`); suppressed automatically on lanes experiencing site AC power loss. |
| `oscar.builtin.power.tamper-and-battery-survival` | `DIAG-POWER-LOSS-TAMPER` | `*` | `minSimultaneousLanes` (`INT`, `2`, `2..20`, `lanes`); `shortBatterySurvivalThresholdMin` (`DOUBLE`, `120.0`, `15.0..360.0`, `min`) | Correlates simultaneous multi-lane tamper onset (`<=30s`), 5–9h backup depletion signatures, and `<120m` early battery collapse during AC outages. |
| `oscar.builtin.occupancy.speed-and-alarm-anomaly` | `DIAG-OCC-SPEED-ANOMALY` | `*` | `modalSpeedThresholdKph` (`DOUBLE`, `16.0`, `5.0..60.0`, `kph`); `gammaAlarmRateThresholdPct` (`DOUBLE`, `3.0`, `0.5..25.0`, `%`); `ghostOccupancy24hThreshold` (`INT`, `20`, `5..200`, `occupancies`); `missingSpeedRatioThreshold` (`DOUBLE`, `0.40`, `0.10..0.95`, `ratio`); `stuckAlarmRatio24h` (`DOUBLE`, `0.85`, `0.50..1.00`, `ratio`) | Dead occupancy sensor (`0` occ over 48h vs active peers), stuck every-occupancy alarming, `<1s` ghost triggers, peer-gated missing speed, modal transit speed (`>100 kph` excluded), and peer NORM-normalized gamma alarm rate. |
| `oscar.builtin.camera.optics-rtsp-and-ocr` | `DIAG-CAM-OPTICS-OCR` | `CAMERA_RTSP`, `*` | `cameraDrops24hThreshold` (`INT`, `6`, `2..100`, `drops`); `cameraOfflineSec24hThreshold` (`INT`, `900`, `60..43200`, `s`); `ocrConfidenceDropRatio` (`DOUBLE`, `0.75`, `0.30..0.95`, `ratio`); `webrelayErrors24hThreshold` (`INT`, `5`, `1..100`, `errors`) | RTSP disconnect churn, nighttime IR low-luminance failure, `>=25%` OCR P50 confidence drop, and WebRelay control error bursts. |
| `oscar.builtin.mobile.stabilization-and-battery` | `DIAG-MOBILE-STAB-BATT` | `MOBILE_SPECTROSCOPIC`, `RS350`, `KROMEK_D5`, `*` | `minEstimatedRuntimeMin` (`DOUBLE`, `480.0`, `60.0..1440.0`, `min`); `runtimeDecay30dThresholdPct` (`DOUBLE`, `30.0`, `10.0..80.0`, `%`); `maxStabilizationP95Sec` (`DOUBLE`, `300.0`, `30.0..1800.0`, `s`); `maxK40DriftPct` (`DOUBLE`, `2.0`, `0.5..10.0`, `%`); `maxRtcSkewSec` (`DOUBLE`, `30.0`, `5.0..600.0`, `s`) | Handheld/backpack battery runtime decay, K-40 stabilization latency and lock losses, FWHM resolution degradation, RTC clock skew, and GPS fix loss. |
| `oscar.builtin.network.correlated-outage-and-uplink` | `DIAG-NET-CORRELATED-DROP` | `NETWORK_SWITCH`, `HOST_SERVER`, `*` | `nicErrors24hThreshold` (`INT`, `100`, `10..100000`, `packets`); `ntpOffsetMsThreshold` (`DOUBLE`, `500.0`, `50.0..10000.0`, `ms`); `uffSmbLatencyMsThreshold` (`DOUBLE`, `5000.0`, `500.0..60000.0`, `ms`); `tunnelDrops24hThreshold` (`INT`, `6`, `2..100`, `drops`) | Correlated `>=3`-lane disconnect bursts within `<=3s`, host NIC speed downgrade/errors, NTP drift, Cargo UFF SMB stalls, and Zero-Trust tunnel churn. |
| `oscar.builtin.host.storage-thermal-and-tls` | `DIAG-HOST-STORAGE-THERMAL` | `HOST_SERVER`, `*` | `nvmeWearThresholdPct` (`DOUBLE`, `80.0`, `50.0..99.0`, `%`); `diskUsedThresholdPct` (`DOUBLE`, `85.0`, `60.0..98.0`, `%`); `diskProjectionDaysThreshold` (`DOUBLE`, `30.0`, `3.0..180.0`, `days`); `thermalThrottleHours24h` (`INT`, `3`, `1..24`, `hours`); `tlsExpiryDaysThreshold` (`INT`, `30`, `3..90`, `days`) | NVMe/USB SSD SMART wear & media errors, CPU thermal throttling, least-squares disk burn projection to 85%, stale backups (`>48h`), and gateway TLS certificate expiration. |
| `oscar.builtin.ups.power-quality-and-runtime` | `DIAG-UPS-POWER-QUALITY` | `UPS_POWER`, `HOST_SERVER`, `*` | `brownouts30dThreshold` (`INT`, `5`, `1..100`, `events`); `outages7dThreshold` (`INT`, `3`, `1..50`, `events`); `runtimeDecay30dThresholdPct` (`DOUBLE`, `30.0`, `10.0..80.0`, `%`) | UPS replace-battery faults, brownout bursts (`<105V`), repeated on-battery transfers, and 30-day full-charge runtime decay. |
| `oscar.builtin.controller.config-and-reboot` | `DIAG-CONFIG-OR-REBOOT` | `*` | `siteRolloverMinLanes` (`INT`, `3`, `2..50`, `lanes`); `clockSkewMinutesThreshold` (`DOUBLE`, `15.0`, `5.0..120.0`, `min`); `maintenanceReboots7dThreshold` (`INT`, `3`, `2..20`, `reboots`) | Controller setup edits, `SG2` detector mask reductions, midnight clock skew, and isolated mid-day power cycles; filters out simultaneous `>=3`-lane site rollovers or planned site restarts. |

---

## Runtime Configuration & REST Introspection

### Disabling Rules & Overriding Parameters

In `OSCARServiceConfig -> subsystemDiagnosticsConfig`:

- `disabledRuleIds`: comma-separated rule IDs to skip during evaluation, e.g.:
  ```text
  oscar.builtin.gamma.diurnal-oscillation, custom.experimental.rule
  ```
- `ruleParameterOverridesJson`: JSON object mapping `ruleId -> { paramName: value }`:
  ```json
  {
    "oscar.builtin.gamma.baseline-drift": {
      "longTermRampThresholdPct": 10.0,
      "longTermMinCleanDays": 60
    },
    "oscar.builtin.controller.config-and-reboot": {
      "siteRolloverMinLanes": 4
    }
  }
  ```
  Malformed JSON is ignored safely without disrupting evaluation. Numeric overrides outside `[minValue, maxValue]` are clamped automatically.

### Introspection Endpoints

- `GET /sensorhub/oscar/diagnostics/rules` — authenticated read-only endpoint (`Cache-Control: no-store`, `X-Content-Type-Options: nosniff`) returning `generatedAt` and all registered rules with `ruleId`, `version`, `targetDtc`, `priority`, `builtin`, `enabled`, `supportedFamilies`, and each parameter's `defaultValue`, `effectiveValue`, `minValue`, `maxValue`, `unit`, and `description`.
- `GET /sensorhub/oscar/diagnostics/advisors` — authenticated read-only list of loaded Layer 2 advisors.

---

## Step-by-Step Developer Templates

### 1. Creating a Custom Layer 1 `SubsystemAssessmentRule` (ServiceLoader Plugin)

Example: replacing OSCAR's built-in `oscar.builtin.gamma.diurnal-oscillation` rule with a 24-hour fundamental harmonic (DFT/FFT) oscillation detector on `RAPISCAN_RPM` lanes (`priority = 50 < 100`), while letting OSCAR's built-in rule continue handling `ASPECT_RPM` lanes.

```java
package com.example.oscar.rules;

import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DtcCode;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.LaneHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.Severity;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentProfile;
import com.botts.impl.service.oscar.diagnostics.health.rule.AssessmentContext;
import com.botts.impl.service.oscar.diagnostics.health.rule.RuleParameterDescriptor;
import com.botts.impl.service.oscar.diagnostics.health.rule.SubsystemAssessmentRule;
import com.botts.impl.service.oscar.diagnostics.health.rule.TriggeredAssessment;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class HarmonicGammaDiurnalRule implements SubsystemAssessmentRule {

    public static final String RULE_ID = "acme.spectral.gamma.harmonic-diurnal";
    public static final String VERSION = "1.0.0";

    @Override public String ruleId() { return RULE_ID; }
    @Override public String version() { return VERSION; }
    @Override public String displayName() { return "24h Harmonic (DFT) Gamma Diurnal Detector"; }
    @Override public String description() {
        return "Measures 24-hour fundamental sinusoidal amplitude of clean gamma background using a 1-bin DFT.";
    }
    @Override public DtcCode targetDtc() { return DtcCode.DIAG_GAMMA_DIURNAL; }
    @Override public int priority() { return 50; } // < 100 overrides built-in on matching families
    @Override public List<String> supportedFamilies() { return List.of("RAPISCAN_RPM"); }

    @Override
    public boolean supports(EquipmentProfile profile) {
        return profile != null && "RAPISCAN_RPM".equalsIgnoreCase(profile.equipmentFamily());
    }

    @Override
    public List<RuleParameterDescriptor> parameterDescriptors() {
        return List.of(
                RuleParameterDescriptor.ofDouble(
                        "harmonicAmplitudePct", 14.0, 4.0, 60.0, "%",
                        "24-hour DFT fundamental amplitude (% of 7-day mean) triggering maintenance review")
        );
    }

    @Override
    public List<TriggeredAssessment> evaluate(AssessmentContext ctx) {
        double thresholdPct = ctx.paramDouble(RULE_ID, "harmonicAmplitudePct", 14.0, 4.0, 60.0);
        long window7dStart = ctx.evaluatedAtEpochSec() - (7L * 86_400L);
        List<TriggeredAssessment> findings = new ArrayList<>();

        for (Map.Entry<String, List<LaneHourRollup>> e : ctx.laneRollupsByUid().entrySet()) {
            String laneUid = e.getKey();
            List<LaneHourRollup> series = e.getValue();
            if (series == null || series.isEmpty()) continue;
            LaneHourRollup latest = series.get(series.size() - 1);
            if (!"RAPISCAN_RPM".equalsIgnoreCase(latest.equipmentFamily)) continue;

            Set<Long> rainHours = ctx.rainfallHoursForLane(laneUid);
            double sum = 0.0, cosSum = 0.0, sinSum = 0.0;
            int n = 0;
            for (LaneHourRollup r : series) {
                if (r.bucketHourEpochSec < window7dStart || r.gammaSampleCount <= 0L
                        || r.gammaBgMean <= 0.0 || rainHours.contains(r.bucketHourEpochSec)) {
                    continue;
                }
                double angle = (2.0 * Math.PI * (r.bucketHourEpochSec % 86_400L)) / 86_400.0;
                sum += r.gammaBgMean;
                cosSum += r.gammaBgMean * Math.cos(angle);
                sinSum += r.gammaBgMean * Math.sin(angle);
                n++;
            }
            if (n < 72 || sum <= 0.0) continue;

            double mean = sum / n;
            double amplitudePct = ((2.0 * Math.hypot(cosSum, sinSum) / n) / mean) * 100.0;
            if (amplitudePct >= thresholdPct) {
                String observed = String.format(Locale.US,
                        "24-hour DFT fundamental diurnal amplitude is %.1f%% of 7-day mean (>= %.1f%%).",
                        amplitudePct, thresholdPct);
                findings.add(new TriggeredAssessment(
                        DtcCode.DIAG_GAMMA_DIURNAL,
                        Severity.MAINTENANCE,
                        laneUid,
                        latest.laneLabel != null ? latest.laneLabel : laneUid,
                        latest.operationalView,
                        latest.equipmentFamily,
                        latest.driverModel,
                        n,
                        7,
                        amplitudePct,
                        observed,
                        Map.of("harmonicAmplitudePct", amplitudePct),
                        ctx.buildGammaSparkline(series, 72),
                        List.of(),
                        RULE_ID,
                        VERSION,
                        null // Use standard Layer 2 advisor matching
                ));
            }
        }
        return findings;
    }
}
```

Register the implementation in your module's JAR resource file:

```text
src/main/resources/META-INF/services/com.botts.impl.service.oscar.diagnostics.health.rule.SubsystemAssessmentRule
```

with a single line containing the fully qualified class name:

```text
com.example.oscar.rules.HarmonicGammaDiurnalRule
```

Drop the JAR on OSCAR's classpath and restart: `GET /sensorhub/oscar/diagnostics/rules` immediately lists `acme.spectral.gamma.harmonic-diurnal` at `priority = 50`, indicators carry `ruleId` and `ruleVersion`, and `FleetReliabilityExporter` includes anonymous `ruleProvenance`.

---

### 2. Creating a Custom Layer 2 `EquipmentDiagnosticAdvisor` (ServiceLoader Plugin)

To provide hardware-specific field guidance (manual references, board jumpers, spare part checks) for a new detector model without changing Layer 1 detection math:

```java
package com.example.oscar.advisors;

import com.botts.impl.service.oscar.diagnostics.health.advisor.AdvisorGuidance;
import com.botts.impl.service.oscar.diagnostics.health.advisor.DiagnosticContext;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentDiagnosticAdvisor;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentProfile;

import java.util.List;
import java.util.Optional;

public final class VendorXPortalAdvisor implements EquipmentDiagnosticAdvisor {

    public static final String ADVISOR_ID = "vendorx-portal-advisor";

    @Override public String advisorId() { return ADVISOR_ID; }
    @Override public String displayName() { return "VendorX Portal Maintenance Advisor"; }
    @Override public List<String> supportedFamilies() { return List.of("VENDORX_RPM"); }
    @Override public int priority() { return 50; } // < 100 takes precedence over generic fallback

    @Override
    public boolean supports(EquipmentProfile profile) {
        return profile != null && "VENDORX_RPM".equalsIgnoreCase(profile.equipmentFamily());
    }

    @Override
    public Optional<AdvisorGuidance> advise(DiagnosticContext ctx) {
        if ("DIAG-GAMMA-DIURNAL".equals(ctx.dtcCode())) {
            return Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Thermal gain drift on VendorX scintillation panel may reduce alarm margin during midday heat.",
                    List.of("Aging PMT divider resistor or failed pillar thermostat fan"),
                    List.of("Verify pillar intake filter airflow and inspect HV rail stability in VendorX service console."),
                    "Include 7-day diurnal heatmap and ambient cabinet temperature log in reachback ticket.",
                    List.of("VENDORX-PM-4.2")
            ));
        }
        return Optional.empty(); // Defer unhandled DTCs to lower-priority advisors
    }
}
```

Register in:

```text
src/main/resources/META-INF/services/com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentDiagnosticAdvisor
```

---

### 3. Wiring a New Detector Driver into Predictive Subsystem Health

To integrate a brand-new fixed portal or mobile spectroscopic driver with **zero modifications** to `sensorhub-service-oscar`:

1. **Publish standard SWE output names:** Reuse the canonical output names (`gammaCounts`, `neutronCounts`, `occupancy`, `speed`, `tamper`, `connectionStatus`, `setupGamma`, `setupNeutron`, or `status`/`location`/`connectionStatus` for mobile units) with the field semantics in the Telemetry Contract table above.
2. **Attach under `LaneSystem` or `MobileDetectorSystem`:** `SubsystemHealthManager` discovers registered lane and mobile members automatically on startup and on `ModuleEvent` lifecycle updates.
3. **Publish clean `alarmState` strings:** Emit `"Background"` during nominal operation, `"Alarm"` during radiation alarms, and `"Fault - Gamma High"` / `"Fault - Gamma Low"` / `"Fault - Neutron High"` during hardware faults so both live ingestion and DuckDB Parquet backfill classify samples identically.
4. **Ship optional equipment plugins:** Bundle a `META-INF/services/...EquipmentDiagnosticAdvisor` (and, if needed, a family-scoped `META-INF/services/...SubsystemAssessmentRule`) directly inside your driver module JAR.
