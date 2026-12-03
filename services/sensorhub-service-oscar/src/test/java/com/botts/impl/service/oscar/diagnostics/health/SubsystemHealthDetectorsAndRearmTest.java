/*******************************************************************************

 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 The Initial Developer is Botts Innovative Research Inc. Portions created by the Initial
 Developer are Copyright (C) 2026 the Initial Developer. All Rights Reserved.

 ******************************************************************************/

package com.botts.impl.service.oscar.diagnostics.health;

import com.botts.impl.service.oscar.OSCARServiceConfig;
import com.botts.impl.service.oscar.diagnostics.GatewayTlsCertInspector;
import com.botts.impl.service.oscar.diagnostics.GatewayTlsCertInspector.GatewayTlsStatus;
import com.botts.impl.service.oscar.diagnostics.UpsStatusInspector;
import com.botts.impl.service.oscar.diagnostics.UpsStatusInspector.UpsStatus;
import com.botts.impl.service.oscar.diagnostics.health.HostHealthStatusInspector.HostHealthStatus;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthEvaluator.EvaluationResult;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.AckMetadata;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DiagnosticIndicator;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DisconnectEvent;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DtcCode;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.HostHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.IndicatorState;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.LaneHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.MobileHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.Severity;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.TamperEvent;
import com.botts.impl.service.oscar.diagnostics.health.advisor.AdvisorGuidance;
import com.botts.impl.service.oscar.diagnostics.health.advisor.DiagnosticContext;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentDiagnosticAdvisor;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentDiagnosticAdvisorRegistry;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentProfile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Exhaustive physics, statistical, smart re-arming, safety-first awareness, and modular advisor
 * test suite covering all 19 OSCAR v4.1.0 Predictive Subsystem Health DTC codes.
 */
public class SubsystemHealthDetectorsAndRearmTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private static final Instant NOW = Instant.parse("2026-12-03T02:00:00Z");
    private static final SubsystemDiagnosticsConfig CFG = new SubsystemDiagnosticsConfig();
    private static final EquipmentDiagnosticAdvisorRegistry REGISTRY = new EquipmentDiagnosticAdvisorRegistry();

    @Test
    public void rainfallWashoutEmitsWeatherContextAndSuppressesFalseHardwareDriftAndGhRepeat() {
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();
        List<LaneHourRollup> s = new ArrayList<>();
        long endHour = NOW.getEpochSecond();
        // 72 hours nominal (120 cps, 4x30), then rainfall washout burst + 3h Pb-214 decay tail with flat neutron (1.5 nps)
        for (int h = 72; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("urn:osh:system:lane:lane-01", "Lane01", "RAPISCAN_RPM", ts, 120.0, 1.5);
            if (h == 4) {
                r.gammaBgMean = 160.0;
                r.gammaChannelMeans = new double[]{40.0, 40.5, 39.5, 40.0};
                r.gammaHighCount = 3;
                r.gammaHighQuickRecoveryCount = 3;
            } else if (h == 3) {
                r.gammaBgMean = 148.0;
                r.gammaChannelMeans = new double[]{37.0, 37.2, 36.8, 37.0};
                r.gammaHighCount = 2;
                r.gammaHighQuickRecoveryCount = 2;
            } else if (h == 2) {
                r.gammaBgMean = 134.0;
                r.gammaChannelMeans = new double[]{33.5, 33.6, 33.4, 33.5};
            } else if (h == 1) {
                r.gammaBgMean = 125.0;
                r.gammaChannelMeans = new double[]{31.2, 31.3, 31.2, 31.3};
            }
            s.add(r);
        }
        lanes.put("urn:osh:system:lane:lane-01", s);

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);
        assertNotNull("Active weather notice should be populated for recent rainfall", res.activeWeatherNotice());
        assertNotNull(findDtc(res, DtcCode.DIAG_WEATHER_RAINFALL));
        assertNull("Rainfall washout must suppress false DIAG-GAMMA-HIGH-REPEAT", findDtc(res, DtcCode.DIAG_GAMMA_HIGH_REPEAT));
        assertNull("Rainfall washout must suppress false DIAG-GAMMA-DRIFT", findDtc(res, DtcCode.DIAG_GAMMA_DRIFT));
    }

    @Test
    public void gammaDiurnal4To6PmOscillationAndPeerVsSmallSiteFallback() {
        // 4-lane site -> SITE_MEDIAN mode; Lane04 oscillates strongly 15:00-17:00 on g2 & g4
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();
        long endHour = NOW.getEpochSecond();
        for (int laneIdx = 1; laneIdx <= 4; laneIdx++) {
            String uid = "urn:osh:system:lane:lane-0" + laneIdx;
            String label = "Lane0" + laneIdx;
            List<LaneHourRollup> list = new ArrayList<>();
            for (int h = 144; h >= 0; h--) {
                long ts = endHour - (h * 3600L);
                int hourOfDay = Instant.ofEpochSecond(ts).atZone(ZoneOffset.UTC).getHour();
                LaneHourRollup r = nominalLaneHour(uid, label, "RAPISCAN_RPM", ts, 120.0, 1.4);
                if (laneIdx == 4 && hourOfDay >= 15 && hourOfDay <= 17) {
                    r.gammaBgMean = 158.0; // +32% afternoon peak
                    r.gammaChannelMeans = new double[]{31.0, 48.0, 31.0, 44.0}; // g2 & g4 asymmetric swing
                }
                list.add(r);
            }
            lanes.put(uid, list);
        }

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);
        assertEquals(PeerBaselineNormalizer.PEER_MODE_SITE_MEDIAN, res.peerBaseline().peerMode());
        DiagnosticIndicator diurnal = findDtc(res, DtcCode.DIAG_GAMMA_DIURNAL, "urn:osh:system:lane:lane-04");
        assertNotNull(diurnal);
        assertEquals(Severity.MAINTENANCE.name(), diurnal.severity);
        assertEquals("rapiscan-rpm", diurnal.advisorId);
        assertTrue(diurnal.reachbackNotes.contains("g2"));
        assertTrue(diurnal.referenceTags.contains("THERMAL-SWING"));
        assertTrue(diurnal.referenceTags.contains("QUALIFIED-TECH-REVIEW"));

        // Small-site (<4 lanes) automatically falls back to SELF_BASELINE
        Map<String, List<LaneHourRollup>> smallSite = Map.of("urn:osh:system:lane:lane-04", lanes.get("urn:osh:system:lane:lane-04"));
        EvaluationResult smallRes = evaluate(smallSite, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);
        assertEquals(PeerBaselineNormalizer.PEER_MODE_SELF_BASELINE, smallRes.peerBaseline().peerMode());
        assertNotNull(findDtc(smallRes, DtcCode.DIAG_GAMMA_DIURNAL));
    }

    @Test
    public void gammaDriftPostTamperAlignmentHvShortSuppressionAndGhRepeat() {
        long endHour = NOW.getEpochSecond();
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();

        // Lane A: +30% step drift preceded by tamper within 3h
        List<LaneHourRollup> driftSeries = new ArrayList<>();
        for (int h = 96; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            double bg = h <= 26 ? 156.0 : 120.0;
            LaneHourRollup r = nominalLaneHour("lane-drift", "LaneDrift", "RAPISCAN_RPM", ts, bg, 1.4);
            if (h == 28) {
                r.tamperTransitionCount = 1;
                r.tamperActiveSeconds = 120;
            }
            driftSeries.add(r);
        }
        lanes.put("lane-drift", driftSeries);

        // Lane B: single detector g3 alignment divergence (+35% for 16h)
        List<LaneHourRollup> alignSeries = new ArrayList<>();
        for (int h = 24; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-align", "LaneAlign", "RAPISCAN_RPM", ts, 130.0, 1.4);
            if (h <= 16) {
                r.gammaChannelMeans = new double[]{30.0, 30.0, 42.0, 30.0};
            }
            alignSeries.add(r);
        }
        lanes.put("lane-align", alignSeries);

        // Lane C: HV shorting (bidirectional spikes + Fano 7.5 across 8h)
        List<LaneHourRollup> hvSeries = new ArrayList<>();
        for (int h = 24; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-hv", "LaneHv", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h <= 8) {
                r.gammaFanoRatio = 7.5;
                r.gammaChannelBidirectionalSpikes = new int[]{3, 0, 0, 0};
            }
            hvSeries.add(r);
        }
        lanes.put("lane-hv", hvSeries);

        // Lane D: background suppression + sub-threshold alarms + repeat GH faults
        List<LaneHourRollup> suppSeries = new ArrayList<>();
        for (int h = 72; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-supp", "LaneSupp", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h == 10 || h == 20 || h == 30 || h == 40) {
                r.bgSuppressionDipCount = 1;
                r.gammaBgMin = 98.0;
                r.subThresholdGammaAlarmCount = 2;
            }
            if (h == 12 || h == 13 || h == 36 || h == 37 || h == 60) {
                r.gammaHighCount = 1;
                r.gammaHighQuickRecoveryCount = 1;
            }
            suppSeries.add(r);
        }
        lanes.put("lane-supp", suppSeries);

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);

        DiagnosticIndicator drift = findDtc(res, DtcCode.DIAG_GAMMA_DRIFT, "lane-drift");
        assertNotNull(drift);
        assertEquals(Severity.MAINTENANCE.name(), drift.severity);
        assertTrue(drift.observedText.toLowerCase().contains("tamper"));
        assertTrue(drift.referenceTags.contains("POST-TAMPER-DRIFT"));

        DiagnosticIndicator align = findDtc(res, DtcCode.DIAG_GAMMA_ALIGNMENT, "lane-align");
        assertNotNull(align);
        assertTrue(align.observedText.contains("g3"));

        DiagnosticIndicator hv = findDtc(res, DtcCode.DIAG_GAMMA_HV_SHORT, "lane-hv");
        assertNotNull(hv);
        assertEquals(Severity.CRITICAL.name(), hv.severity);
        assertTrue(hv.referenceTags.contains("HV-NOISE-AND-STABILITY"));
        assertTrue(hv.referenceTags.contains("QUALIFIED-TECH-REVIEW"));

        assertNotNull(findDtc(res, DtcCode.DIAG_GAMMA_SUPPRESSION, "lane-supp"));
        DiagnosticIndicator gh = findDtc(res, DtcCode.DIAG_GAMMA_HIGH_REPEAT, "lane-supp");
        assertNotNull(gh);
        assertTrue(gh.observedText.contains("clustered during"));
    }

    @Test
    public void neutronCorona6AmNeutronDriftRfCrosstalkTamperFlapPowerLossOccSpeedAndCamera() {
        long endHour = NOW.getEpochSecond();
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();

        // Lane N1: 6 AM neutron corona anti-phase oscillation + RF master-pillar gamma->neutron crosstalk
        List<LaneHourRollup> nCoronaSeries = new ArrayList<>();
        for (int h = 96; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            int hr = Instant.ofEpochSecond(ts).atZone(ZoneOffset.UTC).getHour();
            double nBg = (hr >= 5 && hr <= 7) ? 4.5 : 1.4;
            LaneHourRollup r = nominalLaneHour("lane-ncorona", "LaneNCorona", "RAPISCAN_RPM", ts, 120.0, nBg);
            if (h == 10 || h == 22 || h == 34) {
                r.masterOnlyGammaInducedNeutronAlarms = 1;
            }
            nCoronaSeries.add(r);
        }
        lanes.put("lane-ncorona", nCoronaSeries);

        // Lane N2: Neutron drift (+50% across 30h) + single-lane tamper flap (7 transitions, 8s dwell)
        List<LaneHourRollup> nDriftSeries = new ArrayList<>();
        for (int h = 96; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            double nBg = h <= 28 ? 3.0 : 1.5;
            LaneHourRollup r = nominalLaneHour("lane-ndrift", "LaneNDrift", "ASPECT_RPM", ts, 120.0, nBg);
            if (h == 4) {
                r.tamperTransitionCount = 7;
                r.tamperActiveSeconds = 56;
                r.tamperMedianDwellSec = 8.0;
            }
            nDriftSeries.add(r);
        }
        lanes.put("lane-ndrift", nDriftSeries);

        // Lane O1: Occ/Speed anomaly (modal speed 22 kph, missing speed 45%, gamma alarm rate 5%, ghost occs 25)
        // + Camera/OCR/WebRelay degradation
        List<LaneHourRollup> occCamSeries = new ArrayList<>();
        for (int h = 72; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-occ", "LaneOcc", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h >= 30) {
                r.ocrAttemptCount = 10;
                r.ocrConfidenceP50 = 0.92;
            } else if (h <= 10) {
                r.occupancyCount = 10;
                r.gammaAlarmCount = 1; // 10% > 3%
                r.speedMissingOrZero = 5; // 50% >= 40%
                r.speedSampleCount = 5;
                r.speedModeKph = 22.0; // > 16 kph
                if (h == 2) r.ghostOccupancyLt1s = 25;
                r.cameraDisconnectCount = 2;
                r.cameraOfflineSeconds = 200;
                r.ocrAttemptCount = 5;
                r.ocrConfidenceP50 = 0.60; // 35% drop from 0.92
                r.webrelayErrorCount = 1;
            }
            if (h == 5 || h == 29) {
                r.nightLowLumaPct = 88.0; // 2 distinct nights
            }
            occCamSeries.add(r);
        }
        lanes.put("lane-occ", occCamSeries);

        // Lane P1: Sustained tamper (>=1h) followed 7h later by RPM comm loss (LD-260 battery depletion)
        List<LaneHourRollup> powerSeries = new ArrayList<>();
        for (int h = 24; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-pwr", "LanePwr", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h == 10) {
                r.tamperTransitionCount = 1;
                r.tamperActiveSeconds = 3600;
            }
            if (h == 3) {
                r.rpmDisconnectCount = 1;
                r.rpmOfflineSeconds = 1200;
            }
            powerSeries.add(r);
        }
        lanes.put("lane-pwr", powerSeries);

        // Simultaneous tamper on 2 lanes within 12s
        long tBaseMs = NOW.minusSeconds(1800).toEpochMilli();
        List<TamperEvent> tampers = List.of(
                new TamperEvent(tBaseMs, "lane-pwr", "LanePwr", 3600),
                new TamperEvent(tBaseMs + 12_000L, "lane-occ", "LaneOcc", 3600)
        );

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), tampers, Map.of(), null, null, null);

        DiagnosticIndicator corona = findDtc(res, DtcCode.DIAG_NEUTRON_CORONA, "lane-ncorona");
        assertNotNull(corona);
        assertTrue(corona.referenceTags.contains("CABINET-MOISTURE"));
        assertTrue(corona.referenceTags.contains("NEUTRON-STABILITY"));
        assertTrue(corona.referenceTags.contains("QUALIFIED-TECH-REVIEW"));

        DiagnosticIndicator rf = findDtc(res, DtcCode.DIAG_RF_GAMMA_NEUTRON, "lane-ncorona");
        assertNotNull(rf);
        assertTrue(rf.referenceTags.contains("RF-CROSSTALK-SUSPECT"));
        assertTrue(rf.referenceTags.contains("QUALIFIED-TECH-REVIEW"));

        DiagnosticIndicator ndrift = findDtc(res, DtcCode.DIAG_NEUTRON_DRIFT, "lane-ndrift");
        assertNotNull(ndrift);
        assertEquals("aspect-yantar", ndrift.advisorId);

        assertNotNull(findDtc(res, DtcCode.DIAG_TAMPER_FLAP, "lane-ndrift"));

        DiagnosticIndicator pwr = findDtc(res, DtcCode.DIAG_POWER_LOSS_TAMPER, "site:power");
        assertNotNull(pwr);
        assertEquals(Severity.CRITICAL.name(), pwr.severity);

        DiagnosticIndicator occ = findDtc(res, DtcCode.DIAG_OCC_SPEED_ANOMALY, "lane-occ");
        assertNotNull(occ);
        assertTrue(occ.observedText.contains("22 kph"));
        assertTrue(occ.observedText.contains("gamma alarm rate"));
        assertTrue(occ.referenceTags.contains("TRAFFIC-AND-OCCUPANCY"));
        assertTrue(occ.referenceTags.contains("OCCUPANCY-SENSORS"));
        assertTrue(occ.referenceTags.contains("TRANSIT-SPEED"));
        assertTrue(occ.referenceTags.contains("ALARM-RATE-REVIEW"));

        // Verify non-prescriptive, topic-tagged Rapiscan guidance for tamper chatter and comm/network drops
        EquipmentProfile rapProfile = new EquipmentProfile("RAPISCAN_RPM", "RapiscanSensor", "VM-250", "NETWORK", "lane-1", "Lane01");
        AdvisorGuidance rapTamper = REGISTRY.advise(new DiagnosticContext(
                DtcCode.DIAG_TAMPER_FLAP.code(), DtcCode.DIAG_TAMPER_FLAP.domain(), Severity.ADVISORY,
                DtcCode.DIAG_TAMPER_FLAP.subsystemType(), rapProfile, "Tamper chatter", Map.of()));
        assertTrue(rapTamper.referenceTags().contains("TAMPER-SWITCH"));
        assertTrue(rapTamper.referenceTags().contains("CABINET-DOOR"));

        AdvisorGuidance rapNet = REGISTRY.advise(new DiagnosticContext(
                DtcCode.DIAG_NET_CORRELATED_DROP.code(), DtcCode.DIAG_NET_CORRELATED_DROP.domain(), Severity.MAINTENANCE,
                DtcCode.DIAG_NET_CORRELATED_DROP.subsystemType(), rapProfile, "Portal comms drops", Map.of()));
        assertEquals("rapiscan-rpm", rapNet.advisorId());
        assertTrue(rapNet.referenceTags().contains("SHARED-NETWORK-FABRIC"));
        assertTrue(rapNet.referenceTags().contains("PORTAL-COMMS"));
        assertTrue(rapNet.referenceTags().contains("QUALIFIED-TECH-REVIEW"));

        DiagnosticIndicator cam = findDtc(res, DtcCode.DIAG_CAM_OPTICS_OCR, "lane-occ");
        assertNotNull(cam);
        assertEquals("camera-ocr", cam.advisorId);
        assertTrue(cam.referenceTags.contains("OPTICS-AND-ILLUMINATION"));
        assertTrue(cam.referenceTags.contains("VEHICLE-OCR"));
    }

    @Test
    public void mobileNetworkHostStorageThermalAndUpsDetectors() {
        long endHour = NOW.getEpochSecond();

        // Mobile unit with battery decay (<360m), stabilization p95 >300s, K-40 drift 2.6%, RTC skew 45s
        List<MobileHourRollup> mobSeries = new ArrayList<>();
        for (int d = 20; d >= 0; d--) {
            MobileHourRollup m = new MobileHourRollup();
            m.bucketHourEpochSec = endHour - (d * 86_400L);
            m.deviceUid = "urn:osh:mobile:rs350-01";
            m.label = "RS350-Unit01";
            m.deviceModel = "RS-350";
            m.firmwareVersion = "2.4.1";
            m.equipmentFamily = "MOBILE_RS350";
            m.estimatedFullRuntimeMin = d > 10 ? 540.0 : 340.0;
            m.coldStartStabP50Sec = 95.0;
            m.coldStartStabP95Sec = d == 0 ? 340.0 : 120.0;
            m.stabilizationLockLossCount = d <= 2 ? 2 : 0;
            m.k40PeakDriftPct = d == 0 ? 2.6 : 0.3;
            m.energyResolutionFwhmPct = d > 10 ? 6.8 : 8.5;
            m.rtcClockSkewMaxSec = d == 0 ? 45.0 : 1.0;
            mobSeries.add(m);
        }

        // Correlated 4-lane disconnect within 1.5s
        long burstMs = NOW.minusSeconds(3600).toEpochMilli();
        List<DisconnectEvent> drops = List.of(
                new DisconnectEvent(burstMs, "lane-1", "Lane01", 25),
                new DisconnectEvent(burstMs + 400, "lane-2", "Lane02", 25),
                new DisconnectEvent(burstMs + 900, "lane-3", "Lane03", 25),
                new DisconnectEvent(burstMs + 1400, "lane-4", "Lane04", 25)
        );

        // Host rollups: NVMe wear 86%, 4 thermal throttle hours, disk rising 72 -> 80% over 4 days (~2.5d to 85%),
        // NIC downgraded 1000 -> 100 Mbps, NTP 720ms, UPS 6 brownouts & runtime decay 60m -> 35m
        List<HostHourRollup> hostSeries = new ArrayList<>();
        for (int h = 96; h >= 0; h--) {
            HostHourRollup hr = new HostHourRollup();
            hr.bucketHourEpochSec = endHour - (h * 3600L);
            hr.osFamily = "Ubuntu 24.04 LTS";
            hr.nvmeWearPctUsed = 86.0;
            hr.nvmeAvailableSparePct = 12.0;
            hr.nvmeMediaErrors = 2L;
            hr.diskUsedPct = 72.0 + ((96 - h) / 96.0) * 8.0; // +2%/day -> reaches 85% in ~2.5 days
            hr.cpuThermalThrottleDelta = (h <= 5) ? 1 : 0;
            hr.nicLinkSpeedMbps = h > 10 ? 1000 : 100;
            hr.ntpMaxOffsetMs = h == 0 ? 720.0 : 2.0;
            hr.hoursSinceVerifiedBackup = 60.0;
            hr.backupEnabled = true;
            hr.upsStatus = "ONLINE";
            hr.upsBrownoutCount = (h % 16 == 0) ? 1 : 0; // 7 brownouts
            hr.upsFullChargeRuntimeMin = h > 48 ? 60.0 : 35.0; // 41% decay
            hostSeries.add(hr);
        }

        HostHealthStatus hostSnap = new HostHealthStatus(
                true, true, false, 900L, 10L, NOW.toString(), NOW.toString(),
                "Ubuntu 24.04 LTS", "Samsung PM9A3", 86.0, 12.0, 2L, 0L, 48.0, 1.2,
                10.0, 60.0, true, 80.0, 400_000_000_000L, 500_000_000_000L,
                84.0, 10L, 100, 0L, 0L, 4L, 720.0, false, null
        );
        UpsStatus upsSnap = new UpsStatus(
                true, true, false, 90L, 5L, UpsStatusInspector.STATUS_ONLINE,
                "nut", "ups0", "Eaton 5P", "OL", false, false, true, false, false,
                100.0, 2100L, 35.0, 118.0, null, NOW.toString(), NOW.toString(), null
        );
        GatewayTlsStatus tlsSnap = new GatewayTlsStatus(
                true, "WARNING", 14L,
                NOW.minusSeconds(86400).toString(), NOW.plusSeconds(14 * 86400L).toString(),
                "CN=oscar", "CN=oscar", false
        );

        EvaluationResult res = evaluate(
                Map.of(),
                Map.of("urn:osh:mobile:rs350-01", mobSeries),
                hostSeries,
                drops,
                List.of(),
                Map.of(),
                hostSnap,
                upsSnap,
                tlsSnap
        );

        DiagnosticIndicator mob = findDtc(res, DtcCode.DIAG_MOBILE_STAB_BATT);
        assertNotNull(mob);
        assertEquals("mobile-spectroscopic", mob.advisorId);
        assertEquals(Severity.MAINTENANCE.name(), mob.severity);

        DiagnosticIndicator net = findDtc(res, DtcCode.DIAG_NET_CORRELATED_DROP);
        assertNotNull(net);
        assertEquals(1, res.correlatedOutageGroups().size());
        assertEquals(4, res.correlatedOutageGroups().get(0).affectedLaneUids().size());
        assertEquals("host-ups", net.advisorId);

        DiagnosticIndicator host = findDtc(res, DtcCode.DIAG_HOST_STORAGE_THERMAL);
        assertNotNull(host);
        assertEquals(Severity.CRITICAL.name(), host.severity);
        assertTrue(host.referenceTags.contains("STORAGE-HEALTH"));
        assertTrue(host.referenceTags.contains("TLS-CERT-EXPIRY"));

        DiagnosticIndicator ups = findDtc(res, DtcCode.DIAG_UPS_POWER_QUALITY);
        assertNotNull(ups);
        assertEquals(Severity.CRITICAL.name(), ups.severity);
        assertTrue(ups.referenceTags.contains("UPS-POWER-QUALITY"));
        assertTrue(ups.referenceTags.contains("POWER-AND-BATTERY"));
    }

    @Test
    public void smartRearmingStateMachineRearmsOnExpiryRateEscalationAndSeverityEscalation() {
        long endHour = NOW.getEpochSecond();
        List<LaneHourRollup> ghSeries = new ArrayList<>();
        for (int h = 48; h >= 0; h--) {
            LaneHourRollup r = nominalLaneHour("lane-rearm", "LaneRearm", "RAPISCAN_RPM", endHour - h * 3600L, 120.0, 1.4);
            if (h < 6) {
                r.gammaHighCount = 1;
                r.gammaHighQuickRecoveryCount = 1;
            }
            ghSeries.add(r);
        }
        Map<String, List<LaneHourRollup>> lanes = Map.of("lane-rearm", ghSeries);

        // Initial trigger
        EvaluationResult first = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);
        DiagnosticIndicator ind = findDtc(first, DtcCode.DIAG_GAMMA_HIGH_REPEAT);
        assertNotNull(ind);
        assertEquals(IndicatorState.ACTIVE.name(), ind.state);

        // 1. Snooze for 24h at baseline rate -> remains SNOOZED before expiry
        ind.state = IndicatorState.SNOOZED.name();
        ind.ack = new AckMetadata("SNOOZE_24H", "op1", NOW.toString(), NOW.plusSeconds(86_400L).toString(), "watching", ind.currentRateMetric, 0);
        EvaluationResult whileSnoozed = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(ind.key(), ind), null, null, null);
        assertEquals(IndicatorState.SNOOZED.name(), findDtc(whileSnoozed, DtcCode.DIAG_GAMMA_HIGH_REPEAT).state);

        // 2. Snooze expires -> auto-rearms to ACTIVE and increments rearmCount
        ind.ack.until = NOW.minusSeconds(60L).toString();
        EvaluationResult afterExpiry = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(ind.key(), ind), null, null, null);
        DiagnosticIndicator rearmedExpiry = findDtc(afterExpiry, DtcCode.DIAG_GAMMA_HIGH_REPEAT);
        assertEquals(IndicatorState.ACTIVE.name(), rearmedExpiry.state);
        assertEquals(1, rearmedExpiry.ack.rearmCount);

        // 3. DISMISSED_AT_BASELINE -> stays dismissed at same rate, auto-rearms at >=2.0x rate escalation
        rearmedExpiry.state = IndicatorState.DISMISSED_AT_BASELINE.name();
        rearmedExpiry.ack.baselineRate = rearmedExpiry.currentRateMetric;
        EvaluationResult stillDismissed = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(rearmedExpiry.key(), rearmedExpiry), null, null, null);
        assertEquals(IndicatorState.DISMISSED_AT_BASELINE.name(), findDtc(stillDismissed, DtcCode.DIAG_GAMMA_HIGH_REPEAT).state);

        // Double the fault rate (>=2.0x)
        for (int i = ghSeries.size() - 6; i < ghSeries.size(); i++) {
            ghSeries.get(i).gammaHighQuickRecoveryCount = 3;
            ghSeries.get(i).gammaHighCount = 3;
        }
        EvaluationResult rateEscalated = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(rearmedExpiry.key(), rearmedExpiry), null, null, null);
        DiagnosticIndicator rearmedRate = findDtc(rateEscalated, DtcCode.DIAG_GAMMA_HIGH_REPEAT);
        assertEquals(IndicatorState.ACTIVE.name(), rearmedRate.state);
        assertEquals(2, rearmedRate.ack.rearmCount);
    }

    @Test
    public void modularAdvisorRegistrySupportsCustomPluginPriorityAndGenericFallback() {
        EquipmentDiagnosticAdvisor customVendor = new EquipmentDiagnosticAdvisor() {
            @Override public String advisorId() { return "custom-third-party"; }
            @Override public String displayName() { return "Custom Third-Party Vendor"; }
            @Override public List<String> supportedFamilies() { return List.of("ACME_RPM"); }
            @Override public int priority() { return 5; }
            @Override public boolean supports(EquipmentProfile p) { return p != null && "ACME_RPM".equals(p.equipmentFamily()); }
            @Override public Optional<AdvisorGuidance> advise(DiagnosticContext ctx) {
                return Optional.of(new AdvisorGuidance(advisorId(), "Acme impact", List.of("Acme cause"), List.of("Run Acme self-test"), null, List.of("ACME-01")));
            }
        };
        List<EquipmentDiagnosticAdvisor> all = new ArrayList<>(EquipmentDiagnosticAdvisorRegistry.defaultAdvisors(null));
        all.add(customVendor);
        EquipmentDiagnosticAdvisorRegistry reg = new EquipmentDiagnosticAdvisorRegistry(all);

        // Custom plugin wins for ACME_RPM
        AdvisorGuidance acme = reg.advise(new DiagnosticContext(
                DtcCode.DIAG_GAMMA_DIURNAL.code(),
                DtcCode.DIAG_GAMMA_DIURNAL.domain(),
                Severity.MAINTENANCE,
                DtcCode.DIAG_GAMMA_DIURNAL.subsystemType(),
                new EquipmentProfile("ACME_RPM", "AcmeSensor", "Acme-9000", "GAMMA", "lane-acme", "LaneAcme"),
                "Observed swing",
                Map.of()
        ));
        assertEquals("custom-third-party", acme.advisorId());
        assertTrue(acme.referenceTags().contains("ACME-01"));

        // Completely unknown vendor falls back cleanly to generic-fallback (Integer.MAX_VALUE)
        AdvisorGuidance unknown = reg.advise(new DiagnosticContext(
                DtcCode.DIAG_GAMMA_DIURNAL.code(),
                DtcCode.DIAG_GAMMA_DIURNAL.domain(),
                Severity.MAINTENANCE,
                DtcCode.DIAG_GAMMA_DIURNAL.subsystemType(),
                new EquipmentProfile("UNKNOWN_VENDOR_XYZ", "UnknownDriver", "Model-Z", "GAMMA", "lane-z", "LaneZ"),
                "Observed swing",
                Map.of()
        ));
        assertEquals("generic-fallback", unknown.advisorId());
        assertFalse(unknown.recommendedChecks().isEmpty());
    }

    @Test
    public void allBuiltInAdvisorsAvoidPrescriptiveInvasiveProcedureCodesAndEscalateComplexWork() {
        List<EquipmentProfile> profiles = List.of(
                new EquipmentProfile("RAPISCAN_RPM", "RapiscanSensor", "VM-250", "GAMMA", "lane-r", "LaneRap"),
                new EquipmentProfile("ASPECT_RPM", "AspectSensor", "Yantar-1A", "GAMMA", "lane-a", "LaneAsp"),
                new EquipmentProfile("MOBILE_RS350", "Rs350Sensor", "RS-350", "MOBILE", "mob-1", "RS350-01"),
                new EquipmentProfile("CAMERA_RTSP", "FfmpegCamera", "RTSP", "CAMERA", "cam-1", "Cam01"),
                new EquipmentProfile("HOST_SERVER", "HostAgent", "Ubuntu", "STORAGE", "host:server", "Host"),
                new EquipmentProfile("UPS_POWER", "UpsAgent", "Eaton", "UPS", "host:ups", "UPS"),
                new EquipmentProfile("UNKNOWN_VENDOR", "UnknownDriver", "Model-X", "GAMMA", "lane-u", "LaneU")
        );
        Set<DtcCode> requiresQualifiedEscalation = Set.of(
                DtcCode.DIAG_GAMMA_DIURNAL,
                DtcCode.DIAG_GAMMA_DRIFT,
                DtcCode.DIAG_GAMMA_ALIGNMENT,
                DtcCode.DIAG_GAMMA_HV_SHORT,
                DtcCode.DIAG_NEUTRON_CORONA,
                DtcCode.DIAG_NEUTRON_DRIFT,
                DtcCode.DIAG_RF_GAMMA_NEUTRON,
                DtcCode.DIAG_CONFIG_OR_REBOOT
        );

        for (EquipmentProfile profile : profiles) {
            for (DtcCode code : DtcCode.values()) {
                AdvisorGuidance g = REGISTRY.advise(new DiagnosticContext(
                        code.code(),
                        code.domain(),
                        code.defaultSeverity(),
                        code.subsystemType(),
                        profile,
                        "Observed telemetry deviation",
                        Map.of("repeatedGammaLow", true, "detectorMaskDisabled", true, "shortBatteryRuntime", true)
                ));
                assertNotNull(g);
                for (String tag : g.referenceTags()) {
                    assertFalse("No prescriptive CM procedure code in referenceTags (" + g.advisorId() + "/" + code.code() + "): " + tag,
                            tag.toUpperCase(Locale.ROOT).contains("DET-RPM-RAP-CM") || tag.toUpperCase(Locale.ROOT).contains("DET-RPM-RAP-RM"));
                }
                String joinedChecks = String.join(" ", g.recommendedChecks()).toLowerCase(Locale.ROOT);
                assertFalse("No prescriptive CM procedure code in recommendedChecks (" + g.advisorId() + "/" + code.code() + ")",
                        joinedChecks.contains("det-rpm-rap-cm") || joinedChecks.contains("det-rpm-rap-rm"));
                assertFalse("No prescriptive board/divider/PMT replacement instructions in recommendedChecks",
                        joinedChecks.contains("vd-580") || joinedChecks.contains("mca8000d") || joinedChecks.contains("fair-rite"));
                if (requiresQualifiedEscalation.contains(code)
                        && !profile.equipmentFamily().equals("CAMERA_RTSP")
                        && !profile.equipmentFamily().equals("HOST_SERVER")
                        && !profile.equipmentFamily().equals("UPS_POWER")
                        && !profile.equipmentFamily().equals("MOBILE_RS350")) {
                    assertTrue("Complex detector DTC " + code.code() + " (" + g.advisorId() + ") must advise coordinating with qualified personnel",
                            joinedChecks.contains("qualified") || joinedChecks.contains("reachback"));
                }
            }
        }
    }

    @Test
    public void configOrRebootDetectorCatchesPowerCycleParameterDriftDetectorMaskDropAndClockSkew() throws Exception {
        Instant baseMidnight = Instant.parse("2026-12-01T00:02:00Z");
        Instant evalNow = Instant.parse("2026-12-03T02:00:00Z");
        Clock clock = Clock.fixed(evalNow, ZoneOffset.UTC);
        Path stateDir = tempFolder.newFolder("config-reboot-state").toPath();
        Path missing = tempFolder.getRoot().toPath().resolve("absent-cfg");
        SubsystemHealthManager mgr = new SubsystemHealthManager(
                null, new OSCARServiceConfig(), new SubsystemDiagnosticsConfig(), stateDir,
                new HostHealthStatusInspector(missing, clock),
                new UpsStatusInspector(missing, clock),
                new GatewayTlsCertInspector(missing, clock),
                new EquipmentDiagnosticAdvisorRegistry(),
                clock,
                LoggerFactory.getLogger(SubsystemHealthDetectorsAndRearmTest.class)
        );

        String laneUid = "urn:osh:system:lane:cfg-01";
        // 1. Normal midnight setup baseline (00:02 UTC -> within 15 min, establishes baseline)
        mgr.recordDailyFileLine(laneUid, "LaneCfg01", "RAPISCAN_RPM", "", baseMidnight, "SG1,500,5,5,10,7.0");
        mgr.recordDailyFileLine(laneUid, "LaneCfg01", "RAPISCAN_RPM", "", baseMidnight, "SG2,1111,0.069,0.455,1,1001,A");
        mgr.recordDailyFileLine(laneUid, "LaneCfg01", "RAPISCAN_RPM", "", baseMidnight, "SG3,0.069,0.455,20,0.0,1.10.1");
        mgr.recordDailyFileLine(laneUid, "LaneCfg01", "RAPISCAN_RPM", "", baseMidnight.plusSeconds(60), "GX,42,1500");

        // 2. Mid-day GX counter reset (42 -> 1 at 14:00 UTC) -> unexpected power cycle!
        Instant midDay = Instant.parse("2026-12-01T14:00:00Z");
        mgr.recordDailyFileLine(laneUid, "LaneCfg01", "RAPISCAN_RPM", "", midDay, "GX,1,1500");

        // 3. Skewed midnight rollover next day (00:24 UTC -> 24 min > 15 min skew)
        Instant skewedMidnight = Instant.parse("2026-12-02T00:24:00Z");
        mgr.recordDailyFileLine(laneUid, "LaneCfg01", "RAPISCAN_RPM", "", skewedMidnight, "SG1,500,5,5,10,7.0");

        // Evaluate after reboot + clock skew (no mask drop yet -> ADVISORY)
        EvaluationResult advisoryRes = mgr.evaluateAndFlushNow();
        DiagnosticIndicator advCfg = findDtc(advisoryRes, DtcCode.DIAG_CONFIG_OR_REBOOT, laneUid);
        assertNotNull("Unexpected power cycle + clock skew must emit DIAG-CONFIG-OR-REBOOT", advCfg);
        assertEquals(Severity.ADVISORY.name(), advCfg.severity);
        assertTrue(advCfg.observedText.contains("power cycle"));
        assertTrue(advCfg.observedText.contains("24 min"));

        // 4. Mid-day program-mode edit changing nSigma (7.0 -> 9.0) and masking detector g4 offline (1111 -> 1110) -> MAINTENANCE!
        Instant editTime = Instant.parse("2026-12-02T15:00:00Z");
        mgr.recordDailyFileLine(laneUid, "LaneCfg01", "RAPISCAN_RPM", "", editTime, "SG1,500,5,5,10,9.0");
        mgr.recordDailyFileLine(laneUid, "LaneCfg01", "RAPISCAN_RPM", "", editTime, "SG2,1110,0.069,0.455,1,1001,A");

        EvaluationResult maintRes = mgr.evaluateAndFlushNow();
        DiagnosticIndicator maintCfg = findDtc(maintRes, DtcCode.DIAG_CONFIG_OR_REBOOT, laneUid);
        assertNotNull(maintCfg);
        assertEquals("Detector mask drop in SG2 must escalate DIAG-CONFIG-OR-REBOOT to MAINTENANCE",
                Severity.MAINTENANCE.name(), maintCfg.severity);
        assertTrue(maintCfg.observedText.contains("1110"));
        assertTrue(maintCfg.observedText.contains("nSigma"));
        assertTrue(maintCfg.referenceTags.contains("DETECTOR-MASK"));
        assertTrue(maintCfg.referenceTags.contains("CONFIG-AND-BASELINE"));
    }

    @Test
    public void deadOccupancySensorStuckEveryOccAlarmRepeatedGammaLowAndShortBackupBatteryRuntime() {
        long endHour = NOW.getEpochSecond();
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();

        // Active peer lane: 24 occupancies/day over 48h (1/hour)
        List<LaneHourRollup> peerActive = new ArrayList<>();
        // Dead occupancy lane ("Will Not Occupy"): online 48h with 0 offline, 0 occupancies
        List<LaneHourRollup> deadOccLane = new ArrayList<>();
        // Stuck every-occupancy alarming lane: 10 occupancies in 24h, 9 alarmed (90% >= 85%)
        List<LaneHourRollup> stuckAlarmLane = new ArrayList<>();
        // Repeated Gamma Low (GL) lane: nominal Fano (1.02), zero spikes, but 5 GL faults in 7d (3 in 24h)
        List<LaneHourRollup> glLane = new ArrayList<>();

        for (int h = 72; h >= 0; h--) {
            long ts = endHour - (h * 3600L);

            LaneHourRollup p = nominalLaneHour("lane-peer-active", "LanePeerActive", "RAPISCAN_RPM", ts, 120.0, 1.4);
            p.occupancyCount = 1; // 24/day
            p.speedSampleCount = 1;
            p.speedModeKph = 8.0;
            peerActive.add(p);

            LaneHourRollup d = nominalLaneHour("lane-dead-occ", "LaneDeadOcc", "RAPISCAN_RPM", ts, 120.0, 1.4);
            d.occupancyCount = 0;
            d.rpmOfflineSeconds = 0;
            deadOccLane.add(d);

            LaneHourRollup st = nominalLaneHour("lane-stuck-alarm", "LaneStuckAlarm", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h <= 9) {
                st.occupancyCount = 1;
                st.gammaAlarmCount = (h == 0) ? 0 : 1; // 9 of 10 = 90%
                st.speedSampleCount = 1;
                st.speedModeKph = 8.0;
            }
            stuckAlarmLane.add(st);

            LaneHourRollup gl = nominalLaneHour("lane-gl-repeat", "LaneGlRepeat", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h == 2 || h == 6 || h == 10 || h == 40 || h == 60) {
                gl.gammaLowCount = 1; // 5 in 7d, 3 in 24h, Fano remains 1.05
            }
            glLane.add(gl);
        }

        lanes.put("lane-peer-active", peerActive);
        lanes.put("lane-dead-occ", deadOccLane);
        lanes.put("lane-stuck-alarm", stuckAlarmLane);
        lanes.put("lane-gl-repeat", glLane);

        // AC power outage (simultaneous tamper across 2 lanes) followed 45 min later by RPM comm loss (<120m!)
        long outageStartMs = NOW.minusSeconds(7200).toEpochMilli();
        List<TamperEvent> tampers = List.of(
                new TamperEvent(outageStartMs, "lane-peer-active", "LanePeerActive", 3600),
                new TamperEvent(outageStartMs + 8_000L, "lane-dead-occ", "LaneDeadOcc", 3600)
        );
        List<DisconnectEvent> disconnects = List.of(
                new DisconnectEvent(outageStartMs + (45L * 60_000L), "lane-dead-occ", "LaneDeadOcc", 600)
        );

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), disconnects, tampers, Map.of(), null, null, null);

        // 1. Dead Occupancy Sensor ("Will Not Occupy")
        DiagnosticIndicator deadOcc = findDtc(res, DtcCode.DIAG_OCC_SPEED_ANOMALY, "lane-dead-occ");
        assertNotNull("Online lane with 0 occupancies over 48h while peer averages 24/day must trigger DIAG-OCC-SPEED-ANOMALY", deadOcc);
        assertEquals(Severity.ADVISORY.name(), deadOcc.severity);
        assertTrue(deadOcc.observedText.contains("0 occupancies over 48+ hours"));
        assertTrue(deadOcc.referenceTags.contains("OCCUPANCY-SENSORS"));

        // 2. Stuck Every-Occupancy Alarming -> escalated to MAINTENANCE
        DiagnosticIndicator stuck = findDtc(res, DtcCode.DIAG_OCC_SPEED_ANOMALY, "lane-stuck-alarm");
        assertNotNull("Lane alarming on 90% of >=5 occupancies in 24h must trigger DIAG-OCC-SPEED-ANOMALY", stuck);
        assertEquals(Severity.MAINTENANCE.name(), stuck.severity);
        assertTrue(stuck.observedText.contains("Alarming on nearly every occupancy"));
        assertTrue(stuck.referenceTags.contains("ALARM-RATE-REVIEW"));

        // 3. Repeated Gamma Low (GL) faults without elevated Fano ratio
        DiagnosticIndicator glInd = findDtc(res, DtcCode.DIAG_GAMMA_HV_SHORT, "lane-gl-repeat");
        assertNotNull("Repeated Gamma Low (GL) faults must trigger DIAG-GAMMA-HV-SHORT even with nominal Fano", glInd);
        assertEquals(Severity.MAINTENANCE.name(), glInd.severity);
        assertTrue(glInd.observedText.contains("Gamma Low (GL)"));
        assertTrue(glInd.referenceTags.contains("GAMMA-LOW-FAULTS"));

        // 4. Measured RPM backup-battery runtime (<120 min) on AC outage
        DiagnosticIndicator pwr = findDtc(res, DtcCode.DIAG_POWER_LOSS_TAMPER, "site:power");
        assertNotNull(pwr);
        assertEquals(Severity.CRITICAL.name(), pwr.severity);
        assertTrue("Observed text must include measured 45 min backup survival duration",
                pwr.observedText.contains("45 min"));
        assertTrue(pwr.observedText.toLowerCase(Locale.ROOT).contains("aging backup battery"));
        assertTrue(pwr.referenceTags.contains("BACKUP-BATTERY-HEALTH"));
    }

    @Test
    public void subPoissonSiteBackgroundAndSmoothDiurnalRampAvoidFalseHvShortWhileRealFaultsStillFire() {
        long endHour = NOW.getEpochSecond();
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();

        // 5 healthy lanes with smoothed/averaged sub-Poisson background (Fano ~ 0.01 across all channels & lanes)
        for (int i = 1; i <= 5; i++) {
            String uid = "lane-smooth-" + i;
            List<LaneHourRollup> s = new ArrayList<>();
            for (int h = 144; h >= 0; h--) {
                long ts = endHour - (h * 3600L);
                LaneHourRollup r = nominalLaneHour(uid, "LaneSmooth0" + i, "RAPISCAN_RPM", ts, 120.0, 1.4);
                r.gammaFanoRatio = 0.01;
                r.gammaChannelFano = new double[]{0.01, 0.01, 0.01, 0.01};
                s.add(r);
            }
            lanes.put(uid, s);
        }

        // Smooth diurnal thermal ramp lane (max Fano 4.6, zero bidirectional spikes -> diurnal ONLY, no HV short!)
        List<LaneHourRollup> diurnalSeries = new ArrayList<>();
        for (int h = 144; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            int hourOfDay = Instant.ofEpochSecond(ts).atZone(ZoneOffset.UTC).getHour();
            boolean afternoon = hourOfDay >= 14 && hourOfDay <= 17;
            LaneHourRollup r = nominalLaneHour("lane-diurnal-smooth", "Lane07", "RAPISCAN_RPM", ts,
                    afternoon ? 162.0 : 120.0, 1.4);
            r.gammaFanoRatio = afternoon ? 4.6 : 0.02;
            r.gammaChannelFano = afternoon ? new double[]{0.02, 4.6, 0.02, 4.4} : new double[]{0.01, 0.01, 0.01, 0.01};
            r.gammaChannelMeans = afternoon ? new double[]{30.0, 51.0, 30.0, 51.0} : new double[]{30.0, 30.0, 30.0, 30.0};
            r.gammaChannelMin = afternoon ? new double[]{29.0, 44.0, 29.0, 44.0} : new double[]{29.0, 29.0, 29.0, 29.0};
            r.gammaChannelMax = afternoon ? new double[]{31.0, 56.0, 31.0, 56.0} : new double[]{31.0, 31.0, 31.0, 31.0};
            diurnalSeries.add(r);
        }
        lanes.put("lane-diurnal-smooth", diurnalSeries);

        // Real HV arcing lane (max Fano 38.99 across 8h)
        List<LaneHourRollup> arcingSeries = new ArrayList<>();
        for (int h = 24; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-arcing", "Lane24", "RAPISCAN_RPM", ts, 120.0, 1.4);
            r.gammaFanoRatio = h <= 8 ? 38.99 : 0.01;
            r.gammaChannelFano = h <= 8 ? new double[]{0.01, 0.01, 38.99, 0.01} : new double[]{0.01, 0.01, 0.01, 0.01};
            arcingSeries.add(r);
        }
        lanes.put("lane-arcing", arcingSeries);

        // Real collapsed/dead single channel (g2 = 0.5 cps vs 30 cps siblings)
        List<LaneHourRollup> deadChSeries = new ArrayList<>();
        for (int h = 24; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-dead-ch", "LaneDeadCh", "RAPISCAN_RPM", ts, 90.5, 1.4);
            r.gammaFanoRatio = 0.01;
            r.gammaChannelFano = new double[]{0.01, 0.01, 0.01, 0.01};
            r.gammaChannelMeans = h <= 8 ? new double[]{30.0, 0.5, 30.0, 30.0} : new double[]{30.0, 30.0, 30.0, 30.0};
            deadChSeries.add(r);
        }
        lanes.put("lane-dead-ch", deadChSeries);

        // Isolated stuck single channel while sibling channels have normal Poisson Fano ~ 1.05
        List<LaneHourRollup> stuckSiblingSeries = new ArrayList<>();
        for (int h = 24; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-stuck-sib", "LaneStuckSib", "RAPISCAN_RPM", ts, 120.0, 1.4);
            r.gammaFanoRatio = 0.95;
            r.gammaChannelFano = h <= 8 ? new double[]{0.01, 1.05, 1.02, 1.08} : new double[]{1.02, 1.05, 1.02, 1.08};
            stuckSiblingSeries.add(r);
        }
        lanes.put("lane-stuck-sib", stuckSiblingSeries);

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);

        for (int i = 1; i <= 5; i++) {
            assertNull("Sub-Poisson healthy peer lane-smooth-" + i + " must NOT false-fire DIAG-GAMMA-HV-SHORT",
                    findDtc(res, DtcCode.DIAG_GAMMA_HV_SHORT, "lane-smooth-" + i));
        }
        assertNotNull("Smooth diurnal ramp must still fire DIAG-GAMMA-DIURNAL",
                findDtc(res, DtcCode.DIAG_GAMMA_DIURNAL, "lane-diurnal-smooth"));
        assertNull("Smooth diurnal ramp (Fano 4.6, 0 bidirectional spikes) must NOT false-fire DIAG-GAMMA-HV-SHORT",
                findDtc(res, DtcCode.DIAG_GAMMA_HV_SHORT, "lane-diurnal-smooth"));

        DiagnosticIndicator arcing = findDtc(res, DtcCode.DIAG_GAMMA_HV_SHORT, "lane-arcing");
        assertNotNull("Real HV arcing (Fano 38.99) must fire DIAG-GAMMA-HV-SHORT", arcing);
        assertEquals(Severity.CRITICAL.name(), arcing.severity);

        DiagnosticIndicator deadCh = findDtc(res, DtcCode.DIAG_GAMMA_HV_SHORT, "lane-dead-ch");
        assertNotNull("Collapsed/dead single channel must fire DIAG-GAMMA-HV-SHORT", deadCh);
        assertEquals(Severity.CRITICAL.name(), deadCh.severity);

        DiagnosticIndicator stuckSib = findDtc(res, DtcCode.DIAG_GAMMA_HV_SHORT, "lane-stuck-sib");
        assertNotNull("Isolated stuck channel alongside Poisson siblings must fire DIAG-GAMMA-HV-SHORT", stuckSib);
        assertEquals(Severity.CRITICAL.name(), stuckSib.severity);
    }

    @Test
    public void siteWideNoSpeedSensorsAndNormCargoBaselineAvoidFalseOccSpeedWhileRealOutliersStillFire() {
        long endHour = NOW.getEpochSecond();
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();

        // 5 healthy NORM-port lanes: NO speed sensors installed (speedSampleCount=0, speedMissingOrZero=10/hr)
        // AND 6% natural NORM cargo gamma alarm rate (6 of 100 occupancies in 7d)
        for (int i = 1; i <= 5; i++) {
            String uid = "lane-norm-" + i;
            List<LaneHourRollup> s = new ArrayList<>();
            for (int h = 168; h >= 0; h--) {
                long ts = endHour - (h * 3600L);
                LaneHourRollup r = nominalLaneHour(uid, "LaneNorm0" + i, "RAPISCAN_RPM", ts, 120.0, 1.4);
                if (h < 10) {
                    r.occupancyCount = 10; // 100 occs in 7d
                    r.gammaAlarmCount = (h < 6) ? 1 : 0; // 6% NORM rate across all 5 healthy lanes
                    r.speedSampleCount = 0;
                    r.speedMissingOrZero = 10; // 100% missing because no physical speed sensor is installed
                }
                s.add(r);
            }
            lanes.put(uid, s);
        }

        // Outlier A: Ghost <1s occupancies (25 in 24h)
        List<LaneHourRollup> ghostLane = new ArrayList<>();
        for (int h = 168; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-ghost-out", "LaneGhost", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h < 10) {
                r.occupancyCount = 10;
                r.gammaAlarmCount = (h < 6) ? 1 : 0;
                r.speedMissingOrZero = 10;
            }
            if (h == 2) {
                r.ghostOccupancyLt1s = 25;
            }
            ghostLane.add(r);
        }
        lanes.put("lane-ghost-out", ghostLane);

        // Outlier B: Had valid speed readings earlier in history (>7d ago), then lost speed sensor!
        List<LaneHourRollup> lostSpeedLane = new ArrayList<>();
        for (int h = 240; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-lost-speed", "LaneLostSpd", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h == 200) {
                r.occupancyCount = 5;
                r.speedSampleCount = 5;
                r.speedModeKph = 8.0;
            } else if (h < 10) {
                r.occupancyCount = 10;
                r.gammaAlarmCount = (h < 6) ? 1 : 0;
                r.speedSampleCount = 0;
                r.speedMissingOrZero = 10;
            }
            lostSpeedLane.add(r);
        }
        lanes.put("lane-lost-speed", lostSpeedLane);

        // Outlier C: 20% gamma alarm rate vs 6% site peer median (> 6% * 2.2 = 13.2%)
        List<LaneHourRollup> highAlarmLane = new ArrayList<>();
        for (int h = 168; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-high-alarm", "LaneHighAlarm", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h < 10) {
                r.occupancyCount = 10; // 100 occs
                r.gammaAlarmCount = 2; // 20% > 13.2% peer-normalized threshold
                r.speedMissingOrZero = 10;
            }
            highAlarmLane.add(r);
        }
        lanes.put("lane-high-alarm", highAlarmLane);

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);

        for (int i = 1; i <= 5; i++) {
            assertNull("Healthy NORM-port lane without physical speed sensors must NOT false-fire DIAG-OCC-SPEED-ANOMALY",
                    findDtc(res, DtcCode.DIAG_OCC_SPEED_ANOMALY, "lane-norm-" + i));
        }

        DiagnosticIndicator ghost = findDtc(res, DtcCode.DIAG_OCC_SPEED_ANOMALY, "lane-ghost-out");
        assertNotNull("Ghost occupancies outlier must still fire DIAG-OCC-SPEED-ANOMALY", ghost);
        assertTrue(ghost.observedText.contains("ghost (<1s)"));

        DiagnosticIndicator lostSpd = findDtc(res, DtcCode.DIAG_OCC_SPEED_ANOMALY, "lane-lost-speed");
        assertNotNull("Lane that previously reported valid speed and then lost it must still fire DIAG-OCC-SPEED-ANOMALY", lostSpd);
        assertTrue(lostSpd.observedText.contains("speed missing"));

        DiagnosticIndicator highAl = findDtc(res, DtcCode.DIAG_OCC_SPEED_ANOMALY, "lane-high-alarm");
        assertNotNull("20% gamma alarm outlier vs 6% site peer median must still fire DIAG-OCC-SPEED-ANOMALY", highAl);
        assertTrue(highAl.observedText.contains("site peer median"));
    }

    @Test
    public void isolatedNeutronPoissonTicksDoNotFalseFireCoronaWhileRealBurstsStillFire() {
        long endHour = NOW.getEpochSecond();
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();

        // Healthy lane with 2 random Poisson tail noise ticks across 2 separate hours in 7d -> must NOT fire!
        List<LaneHourRollup> noiseLane = new ArrayList<>();
        for (int h = 144; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-n-noise", "LaneNoise", "RAPISCAN_RPM", ts, 120.0, 1.4);
            r.neutronChannelMax = new double[]{2.0, 2.0, 2.0, 2.0};
            if (h == 10 || h == 70) {
                r.neutronChannelSpikes = new int[]{0, 1, 0, 0}; // 2 total spikes across 2 hours
                r.neutronChannelMax = new double[]{1.0, 5.0, 1.0, 1.0}; // verify same-hour max doesn't double-count!
            }
            noiseLane.add(r);
        }
        lanes.put("lane-n-noise", noiseLane);

        // Real bursty corona lane: 6 spikes across 2 hours on n2 -> MUST fire!
        List<LaneHourRollup> burstLane = new ArrayList<>();
        for (int h = 144; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            LaneHourRollup r = nominalLaneHour("lane-n-burst", "LaneBurst", "RAPISCAN_RPM", ts, 120.0, 1.4);
            if (h == 12 || h == 36) {
                r.neutronChannelSpikes = new int[]{0, 3, 0, 0}; // 6 spikes across 2 hours >= 5 && >= 2h
            }
            burstLane.add(r);
        }
        lanes.put("lane-n-burst", burstLane);

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);
        assertNull("2 isolated Poisson noise ticks in 7d must NOT false-fire DIAG-NEUTRON-CORONA",
                findDtc(res, DtcCode.DIAG_NEUTRON_CORONA, "lane-n-noise"));
        assertNotNull("Real bursty single-channel neutron corona (>=5 spikes across >=2 hours) must fire DIAG-NEUTRON-CORONA",
                findDtc(res, DtcCode.DIAG_NEUTRON_CORONA, "lane-n-burst"));
    }

    @Test
    public void configOrRebootFiltersSimultaneousSiteRolloverWhilePreservingIsolatedResetAndSg2MaskDrop() {
        long endHour = NOW.getEpochSecond();
        long rolloverHour = endHour - (12L * 3600L);
        long isolatedHour = endHour - (6L * 3600L);
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();

        // 4 lanes all reset in the exact same UTC hour (e.g., local-timezone midnight rollover or planned site restart)
        for (int idx = 1; idx <= 4; idx++) {
            String uid = "lane-roll-" + idx;
            String label = "LaneRoll" + idx;
            List<LaneHourRollup> list = new ArrayList<>();
            for (int h = 48; h >= 0; h--) {
                long ts = endHour - (h * 3600L);
                LaneHourRollup r = nominalLaneHour(uid, label, "RAPISCAN_RPM", ts, 120.0, 1.4);
                if (ts == rolloverHour) {
                    r.unexpectedPowerCycleCount = 1; // Site-wide simultaneous 4-lane rollover -> must be filtered!
                    if (idx == 3) {
                        r.detectorDisabledMaskChanged = 1; // SG2 mask drop during rollover hour -> MUST survive!
                        r.latestDetectorMask = "1110";
                    }
                    if (idx == 4) {
                        r.setupConfigChangeCount = 1; // Setup change during rollover hour -> MUST survive!
                        r.setupChangeSummary = "nSigma 7.00->9.00";
                    }
                }
                if (idx == 2 && ts == isolatedHour) {
                    r.unexpectedPowerCycleCount = 1; // Isolated single-lane reset -> MUST fire!
                }
                list.add(r);
            }
            lanes.put(uid, list);
        }

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);
        assertNull("Lane with ONLY simultaneous >=3-lane rollover must NOT fire DIAG-CONFIG-OR-REBOOT",
                findDtc(res, DtcCode.DIAG_CONFIG_OR_REBOOT, "lane-roll-1"));

        DiagnosticIndicator isolated = findDtc(res, DtcCode.DIAG_CONFIG_OR_REBOOT, "lane-roll-2");
        assertNotNull("Isolated single-lane reset must still fire DIAG-CONFIG-OR-REBOOT", isolated);
        assertEquals(Severity.ADVISORY.name(), isolated.severity);

        DiagnosticIndicator sg2Drop = findDtc(res, DtcCode.DIAG_CONFIG_OR_REBOOT, "lane-roll-3");
        assertNotNull("SG2 detector mask drop must still fire even during rollover hour", sg2Drop);
        assertEquals(Severity.MAINTENANCE.name(), sg2Drop.severity);
        assertTrue(sg2Drop.observedText.contains("1110"));

        DiagnosticIndicator cfgEdit = findDtc(res, DtcCode.DIAG_CONFIG_OR_REBOOT, "lane-roll-4");
        assertNotNull("Setup parameter change must still fire even during rollover hour", cfgEdit);
        assertTrue(cfgEdit.observedText.contains("nSigma"));
    }

    @Test
    public void gammaDriftDetectsGradual90DayMonotonicPmtAgingRampAndRejectsNoisyOscillation() {
        long endHour = NOW.getEpochSecond();
        int totalDays = 90;
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();

        // 5 stable peer lanes (~1000 cps with shared seasonal wave + shared 3h rainstorm on day 45)
        for (int p = 1; p <= 5; p++) {
            String uid = "lane-peer-" + p;
            List<LaneHourRollup> list = new ArrayList<>();
            for (int d = totalDays - 1; d >= 0; d--) {
                double seasonal = 1.0 + 0.03 * Math.sin((2.0 * Math.PI * d) / 60.0);
                for (int hr = 0; hr < 24; hr += 4) { // 6 clean samples/day across 90 days
                    long ts = endHour - (d * 86_400L) - ((20L - hr) * 3600L);
                    double g = 1000.0 * seasonal;
                    if (d == 45 && hr == 8) {
                        g *= 1.25; // Rainfall washout peak
                    }
                    list.add(nominalLaneHour(uid, "Peer" + p, "RAPISCAN_RPM", ts, g, 1.4));
                }
            }
            lanes.put(uid, list);
        }

        // Lane 4: Gradual 90-day monotonic -10.5% PMT aging ramp (far below 14-day 15% step threshold!)
        List<LaneHourRollup> rampLane = new ArrayList<>();
        // Lane 5: Severe 90-day monotonic -18% PMT aging ramp -> escalates to MAINTENANCE
        List<LaneHourRollup> severeRampLane = new ArrayList<>();
        // Lane 6: Noisy non-monotonic oscillation swinging +-12% across fortnights -> must NOT fire!
        List<LaneHourRollup> noisyLane = new ArrayList<>();

        for (int d = totalDays - 1; d >= 0; d--) {
            double progress = (double) (totalDays - 1 - d) / (double) (totalDays - 1); // 0.0 at earliest -> 1.0 at latest
            double seasonal = 1.0 + 0.03 * Math.sin((2.0 * Math.PI * d) / 60.0);
            int fortnightIdx = (totalDays - 1 - d) / 14;
            double noisyMult = switch (fortnightIdx % 4) {
                case 0 -> 1.08;
                case 1 -> 0.90;
                case 2 -> 1.09;
                default -> 0.92;
            };
            for (int hr = 0; hr < 24; hr += 4) {
                long ts = endHour - (d * 86_400L) - ((20L - hr) * 3600L);
                double rainMult = (d == 45 && hr == 8) ? 1.25 : 1.0;
                double gRamp = 1000.0 * seasonal * (1.0 - 0.105 * progress) * rainMult;
                double gSevere = 1000.0 * seasonal * (1.0 - 0.180 * progress) * rainMult;
                double gNoisy = 1000.0 * seasonal * noisyMult * rainMult;
                rampLane.add(nominalLaneHour("lane-ramp-10", "Ramp10", "RAPISCAN_RPM", ts, gRamp, 1.4));
                severeRampLane.add(nominalLaneHour("lane-ramp-18", "Ramp18", "RAPISCAN_RPM", ts, gSevere, 1.4));
                noisyLane.add(nominalLaneHour("lane-noisy", "NoisyLane", "RAPISCAN_RPM", ts, gNoisy, 1.4));
            }
        }
        lanes.put("lane-ramp-10", rampLane);
        lanes.put("lane-ramp-18", severeRampLane);
        lanes.put("lane-noisy", noisyLane);

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);

        DiagnosticIndicator advRamp = findDtc(res, DtcCode.DIAG_GAMMA_DRIFT, "lane-ramp-10");
        assertNotNull("Gradual 90d monotonic -10.5% ramp must trigger DIAG-GAMMA-DRIFT", advRamp);
        assertEquals(Severity.ADVISORY.name(), advRamp.severity);
        assertTrue(advRamp.observedText.contains("PMT/HV aging drift"));

        DiagnosticIndicator maintRamp = findDtc(res, DtcCode.DIAG_GAMMA_DRIFT, "lane-ramp-18");
        assertNotNull("Severe 90d monotonic -18% ramp must trigger MAINTENANCE DIAG-GAMMA-DRIFT", maintRamp);
        assertEquals(Severity.MAINTENANCE.name(), maintRamp.severity);

        assertNull("Non-monotonic noisy oscillation must NOT false-fire long-term DIAG-GAMMA-DRIFT",
                findDtc(res, DtcCode.DIAG_GAMMA_DRIFT, "lane-noisy"));
        assertNull("Stable peer lane must NOT trigger DIAG-GAMMA-DRIFT",
                findDtc(res, DtcCode.DIAG_GAMMA_DRIFT, "lane-peer-1"));
    }

    @Test
    public void gammaDriftDetects180DayLinearTenPercentPmtAgingRamp() {
        long endHour = NOW.getEpochSecond();
        int totalDays = 180;
        Map<String, List<LaneHourRollup>> lanes = new LinkedHashMap<>();

        for (int p = 1; p <= 4; p++) {
            String uid = "lane-peer180-" + p;
            List<LaneHourRollup> list = new ArrayList<>();
            for (int d = totalDays - 1; d >= 0; d--) {
                double seasonal = 1.0 + 0.06 * Math.sin((2.0 * Math.PI * d) / 365.0);
                for (int hr = 0; hr < 24; hr += 6) {
                    long ts = endHour - (d * 86_400L) - ((18L - hr) * 3600L);
                    list.add(nominalLaneHour(uid, "Peer180-" + p, "RAPISCAN_RPM", ts, 125.0 * seasonal, 1.8));
                }
            }
            lanes.put(uid, list);
        }

        // Textbook 180-day +10.5% linear upward PMT ramp (~+1.75%/month, matching Lane09 10-year archive)
        List<LaneHourRollup> ramp180 = new ArrayList<>();
        for (int d = totalDays - 1; d >= 0; d--) {
            double progress = (double) (totalDays - 1 - d) / (double) (totalDays - 1);
            double seasonal = 1.0 + 0.06 * Math.sin((2.0 * Math.PI * d) / 365.0);
            for (int hr = 0; hr < 24; hr += 6) {
                long ts = endHour - (d * 86_400L) - ((18L - hr) * 3600L);
                ramp180.add(nominalLaneHour("lane-ramp-180", "Lane09", "RAPISCAN_RPM", ts,
                        125.0 * seasonal * (1.0 + 0.105 * progress), 1.8));
            }
        }
        lanes.put("lane-ramp-180", ramp180);

        EvaluationResult res = evaluate(lanes, Map.of(), List.of(), List.of(), List.of(), Map.of(), null, null, null);
        DiagnosticIndicator ind = findDtc(res, DtcCode.DIAG_GAMMA_DRIFT, "lane-ramp-180");
        assertNotNull("180-day linear +10.5% PMT aging ramp must trigger DIAG-GAMMA-DRIFT", ind);
        assertEquals(Severity.ADVISORY.name(), ind.severity);
        assertTrue(ind.observedText.contains("PMT/HV aging drift"));
        assertTrue(ind.observedText.contains("drifted upward"));
    }

    private static EvaluationResult evaluate(
            Map<String, List<LaneHourRollup>> lanes,
            Map<String, List<MobileHourRollup>> mobiles,
            List<HostHourRollup> hosts,
            List<DisconnectEvent> drops,
            List<TamperEvent> tampers,
            Map<String, DiagnosticIndicator> prev,
            HostHealthStatus hostSnap,
            UpsStatus upsSnap,
            GatewayTlsStatus tlsSnap
    ) {
        return SubsystemHealthEvaluator.evaluate(
                lanes, mobiles, hosts, drops, tampers, prev, hostSnap, upsSnap, tlsSnap, REGISTRY, CFG, NOW);
    }

    private static LaneHourRollup nominalLaneHour(
            String uid, String label, String family, long hourEpochSec, double gammaMean, double neutronMean
    ) {
        LaneHourRollup r = new LaneHourRollup();
        r.bucketHourEpochSec = hourEpochSec;
        r.bucketHourUtc = SubsystemHealthModels.hourIso(hourEpochSec);
        r.laneUid = uid;
        r.laneLabel = label;
        r.equipmentFamily = family;
        r.gammaSampleCount = 3600;
        r.gammaBgMean = gammaMean;
        r.gammaBgP50 = gammaMean;
        r.gammaBgP95 = gammaMean * 1.04;
        r.gammaBgMin = gammaMean * 0.96;
        r.gammaBgMax = gammaMean * 1.05;
        r.gammaFanoRatio = 1.05;
        r.gammaChannelMeans = new double[]{gammaMean / 4.0, gammaMean / 4.0, gammaMean / 4.0, gammaMean / 4.0};
        r.neutronSampleCount = 3600;
        r.neutronBgMean = neutronMean;
        r.neutronBgP50 = neutronMean;
        r.neutronFanoRatio = 1.02;
        r.neutronChannelMeans = new double[]{neutronMean / 4.0, neutronMean / 4.0, neutronMean / 4.0, neutronMean / 4.0};
        return r;
    }

    private static DiagnosticIndicator findDtc(EvaluationResult res, DtcCode code) {
        return findDtc(res, code, null);
    }

    private static DiagnosticIndicator findDtc(EvaluationResult res, DtcCode code, String targetUid) {
        for (DiagnosticIndicator ind : res.indicators()) {
            if (code.code().equals(ind.dtcCode) && (targetUid == null || targetUid.equals(ind.targetUid))) {
                return ind;
            }
        }
        return null;
    }
}
