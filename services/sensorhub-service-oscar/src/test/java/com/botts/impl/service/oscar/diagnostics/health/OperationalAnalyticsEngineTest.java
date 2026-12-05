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
import com.botts.impl.service.oscar.diagnostics.SystemDiagnosticsServlet;
import com.botts.impl.service.oscar.diagnostics.UpsStatusInspector;
import com.botts.impl.service.oscar.diagnostics.health.OperationalAnalyticsEngine.OperationalAnalyticsSnapshot;
import com.botts.impl.service.oscar.diagnostics.health.OperationalAnalyticsEngine.SpeedBin;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.LaneHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentDiagnosticAdvisorRegistry;
import com.botts.impl.service.oscar.reports.helpers.ReportCmdType;
import com.botts.impl.service.oscar.reports.helpers.ReportFormat;
import com.botts.impl.service.oscar.reports.types.OperationalAnalyticsReport;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.sensorhub.api.ISensorHub;
import org.sensorhub.api.security.ISecurityManager;
import org.sensorhub.api.security.IUserInfo;
import org.slf4j.LoggerFactory;

import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link OperationalAnalyticsEngine}, closed-month operational analytics cache in
 * {@link SubsystemHealthStore}, streaming {@link OperationalAnalyticsReport} (PDF/CSV/JSON/XLSX),
 * and {@code GET /sensorhub/oscar/diagnostics/operational-analytics} RBAC and query validation.
 */
public class OperationalAnalyticsEngineTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void tenYearCachedMonthlyQueryRunsSub100MsWithZeroShardDiskReReads() throws Exception {
        // 120 closed months: 2016-12 .. 2026-11, queried on 2026-12-05T12:00:00Z
        Instant now = Instant.parse("2026-12-05T12:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        Path stateDir = tempFolder.newFolder("ten-year-ops").toPath();

        SubsystemHealthStore store = new SubsystemHealthStore(
                stateDir, 90, clock, LoggerFactory.getLogger(OperationalAnalyticsEngineTest.class));

        YearMonth startYm = YearMonth.of(2016, 12);
        List<String> lanes = List.of("urn:osh:system:lane:l01", "urn:osh:system:lane:l02", "urn:osh:system:lane:l03");
        int totalMonths = 120;
        for (int m = 0; m < totalMonths; m++) {
            YearMonth ym = startYm.plusMonths(m);
            List<LaneHourRollup> batch = new ArrayList<>();
            long baseEpoch = ym.atDay(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
            for (int lIdx = 0; lIdx < lanes.size(); lIdx++) {
                String uid = lanes.get(lIdx);
                // 24 sample hours per closed month per lane to keep test fixture fast while exercising all 120 shards
                for (int h = 0; h < 24; h++) {
                    LaneHourRollup r = new LaneHourRollup();
                    r.bucketHourEpochSec = baseEpoch + h * 3600L;
                    r.bucketHourUtc = SubsystemHealthModels.hourIso(r.bucketHourEpochSec);
                    r.laneUid = uid;
                    r.laneLabel = "Lane-0" + (lIdx + 1);
                    r.equipmentFamily = "RAPISCAN_RPM";
                    r.occupancyCount = 100;
                    // Inclusive gamma=4, neutron=2, gammaAndNeutron=1 => exclusive G=3, N=1, G+N=1, total=5
                    r.gammaAlarmCount = 4;
                    r.neutronAlarmCount = 2;
                    r.gammaAndNeutronAlarmCount = 1;
                    r.rpmOfflineSeconds = 18;    // 0.5% offline -> 99.500% uptime
                    r.cameraOfflineSeconds = 36; // 1.0% offline -> 99.000% uptime
                    r.speedSampleCount = 90;
                    r.speedAbove8KphCount = 18;  // 20.0% > 8 kph
                    r.speedArtifactGt100Count = 5;
                    r.speedModeKph = 7.0;
                    batch.add(r);
                }
            }
            upsertAndFlushLanes(store, batch);
        }

        // First evaluation warms the immutable closed-month cache file on disk
        OperationalAnalyticsSnapshot warmSnap = OperationalAnalyticsEngine.evaluate(
                store, null, now, 3650, "auto", Set.of(), null, now);
        assertEquals("monthly", warmSnap.granularity());
        assertEquals(120, warmSnap.monthsCovered());
        assertEquals(3, warmSnap.laneCount());
        assertTrue("Cache file must be persisted on disk",
                Files.exists(stateDir.resolve("subsystem-health")
                        .resolve(SubsystemHealthStore.OPERATIONAL_CACHE_FILE_NAME)));
        assertTrue(store.operationalCacheDiskWriteCount() >= 1);

        // Cold store reload from disk: must serve full 10-year query in <100ms with 0 closed-month shard reads
        SubsystemHealthStore reloaded = new SubsystemHealthStore(
                stateDir, 90, clock, LoggerFactory.getLogger(OperationalAnalyticsEngineTest.class));
        assertEquals(0, reloaded.operationalMonthDiskReadCount());

        long t0 = System.nanoTime();
        OperationalAnalyticsSnapshot cachedSnap = OperationalAnalyticsEngine.evaluate(
                reloaded, null, now, 3650, "auto", Set.of(), null, now);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertEquals("Closed-month cache hit must perform 0 shard disk reads",
                0, reloaded.operationalMonthDiskReadCount());
        assertTrue("10-year cached query took " + elapsedMs + " ms (limit < 100 ms)", elapsedMs < 100L);
        assertEquals(120, cachedSnap.monthsCovered());
        assertEquals(120, cachedSnap.series().size());
        assertEquals(120L * 3L * 24L * 100L, cachedSnap.siteSummary().totalOccupancies());

        // Exclusive alarm decomposition: no double-counting of G+N
        long expectedG = 120L * 3L * 24L * 3L;
        long expectedN = 120L * 3L * 24L * 1L;
        long expectedGN = 120L * 3L * 24L * 1L;
        assertEquals(expectedG, cachedSnap.siteSummary().gammaAlarms());
        assertEquals(expectedN, cachedSnap.siteSummary().neutronAlarms());
        assertEquals(expectedGN, cachedSnap.siteSummary().gammaNeutronAlarms());
        assertEquals(expectedG + expectedN + expectedGN, cachedSnap.siteSummary().totalAlarms());
        assertEquals(99.5, cachedSnap.siteSummary().rpmUptimePct(), 0.001);
        assertEquals(99.0, cachedSnap.siteSummary().cameraUptimePct(), 0.001);
        assertEquals(OperationalAnalyticsEngine.SPEED_METHOD_EXACT, cachedSnap.siteSummary().speedComplianceMethod());
        assertEquals(20.0, cachedSnap.siteSummary().speedAbove8KphPct(), 0.01);
        assertEquals(Integer.valueOf(7), cachedSnap.siteSummary().modalSpeedKph());
    }

    @Test
    public void speedComplianceSupportsExactLegacyFallbackMixedAndExcludesGt100Artifacts() throws Exception {
        Instant now = Instant.parse("2026-12-05T12:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);

        // 1. Pure v4.2 exact sample counts + >100 kph artifacts strictly excluded
        Path dirExact = tempFolder.newFolder("speed-exact").toPath();
        SubsystemHealthStore exactStore = new SubsystemHealthStore(
                dirExact, 90, clock, LoggerFactory.getLogger(OperationalAnalyticsEngineTest.class));
        long h0 = now.minus(Duration.ofHours(3)).getEpochSecond() / 3600L * 3600L;

        LaneHourRollup r1 = new LaneHourRollup();
        r1.bucketHourEpochSec = h0;
        r1.bucketHourUtc = SubsystemHealthModels.hourIso(h0);
        r1.laneUid = "urn:osh:system:lane:s1";
        r1.laneLabel = "Lane-S1";
        r1.occupancyCount = 100;
        r1.speedSampleCount = 80;
        r1.speedAbove8KphCount = 20;
        r1.speedArtifactGt100Count = 45;
        r1.speedMissingOrZero = 20;
        r1.speedModeKph = 7.0;

        // Defensive check: even if a corrupt rollup had speedModeKph=145.0, >100 kph must never appear in speedDistribution
        LaneHourRollup rBadMode = new LaneHourRollup();
        rBadMode.bucketHourEpochSec = h0 + 3600L;
        rBadMode.bucketHourUtc = SubsystemHealthModels.hourIso(h0 + 3600L);
        rBadMode.laneUid = "urn:osh:system:lane:s1";
        rBadMode.laneLabel = "Lane-S1";
        rBadMode.occupancyCount = 50;
        rBadMode.speedSampleCount = 20;
        rBadMode.speedAbove8KphCount = 10;
        rBadMode.speedArtifactGt100Count = 30;
        rBadMode.speedModeKph = 145.0;

        upsertAndFlushLanes(exactStore, List.of(r1, rBadMode));
        OperationalAnalyticsSnapshot exactSnap = OperationalAnalyticsEngine.evaluate(
                exactStore, null, now, 7, "daily", Set.of(), null, now);
        assertEquals(OperationalAnalyticsEngine.SPEED_METHOD_EXACT, exactSnap.siteSummary().speedComplianceMethod());
        assertEquals(100L, exactSnap.siteSummary().speedSamplesValid());
        assertEquals(30L, exactSnap.siteSummary().speedAbove8KphCount());
        assertEquals(30.0, exactSnap.siteSummary().speedAbove8KphPct(), 0.01);
        assertEquals(75L, exactSnap.siteSummary().speedArtifactsExcludedGt100());
        assertEquals(Integer.valueOf(7), exactSnap.siteSummary().modalSpeedKph());
        for (SpeedBin bin : exactSnap.speedDistribution()) {
            assertTrue("Speed bin must be 1..100 kph: " + bin.speedKph(),
                    bin.speedKph() >= 1 && bin.speedKph() <= 100);
        }

        // 2. Pure legacy v4.1 shards (speedAbove8KphCount == 0) -> HOURLY_MODAL_ESTIMATE
        Path dirLegacy = tempFolder.newFolder("speed-legacy").toPath();
        SubsystemHealthStore legacyStore = new SubsystemHealthStore(
                dirLegacy, 90, clock, LoggerFactory.getLogger(OperationalAnalyticsEngineTest.class));
        LaneHourRollup legFast = new LaneHourRollup();
        legFast.bucketHourEpochSec = h0;
        legFast.bucketHourUtc = SubsystemHealthModels.hourIso(h0);
        legFast.laneUid = "urn:osh:system:lane:l1";
        legFast.laneLabel = "Lane-L1";
        legFast.occupancyCount = 50;
        legFast.speedSampleCount = 40;
        legFast.speedAbove8KphCount = 0; // legacy shard
        legFast.speedModeKph = 12.0;     // > 8 kph

        LaneHourRollup legSlow = new LaneHourRollup();
        legSlow.bucketHourEpochSec = h0 + 3600L;
        legSlow.bucketHourUtc = SubsystemHealthModels.hourIso(h0 + 3600L);
        legSlow.laneUid = "urn:osh:system:lane:l1";
        legSlow.laneLabel = "Lane-L1";
        legSlow.occupancyCount = 60;
        legSlow.speedSampleCount = 60;
        legSlow.speedAbove8KphCount = 0; // legacy shard
        legSlow.speedModeKph = 6.0;      // <= 8 kph

        upsertAndFlushLanes(legacyStore, List.of(legFast, legSlow));
        OperationalAnalyticsSnapshot legacySnap = OperationalAnalyticsEngine.evaluate(
                legacyStore, null, now, 7, "daily", Set.of(), null, now);
        assertEquals(OperationalAnalyticsEngine.SPEED_METHOD_MODAL, legacySnap.siteSummary().speedComplianceMethod());
        assertEquals(40L, legacySnap.siteSummary().speedAbove8KphCount());
        assertEquals(40.0, legacySnap.siteSummary().speedAbove8KphPct(), 0.01);

        // 3. Mixed v4.1 + v4.2 -> MIXED
        LaneHourRollup v42Hour = new LaneHourRollup();
        v42Hour.bucketHourEpochSec = h0 + 7200L;
        v42Hour.bucketHourUtc = SubsystemHealthModels.hourIso(h0 + 7200L);
        v42Hour.laneUid = "urn:osh:system:lane:l1";
        v42Hour.laneLabel = "Lane-L1";
        v42Hour.occupancyCount = 100;
        v42Hour.speedSampleCount = 100;
        v42Hour.speedAbove8KphCount = 10;
        v42Hour.speedModeKph = 7.0;
        upsertAndFlushLanes(legacyStore, List.of(v42Hour));

        OperationalAnalyticsSnapshot mixedSnap = OperationalAnalyticsEngine.evaluate(
                legacyStore, null, now, 7, "daily", Set.of(), null, now);
        assertEquals(OperationalAnalyticsEngine.SPEED_METHOD_MIXED, mixedSnap.siteSummary().speedComplianceMethod());
        assertEquals(50L, mixedSnap.siteSummary().speedAbove8KphCount()); // 40 (legacy fallback) + 10 (exact)
        assertEquals(25.0, mixedSnap.siteSummary().speedAbove8KphPct(), 0.01);

        // 4. Live ingestion via SubsystemHealthManager tracks exact speedAbove8KphCount and excludes >100 kph
        Path liveState = tempFolder.newFolder("speed-live").toPath();
        Path absent = tempFolder.getRoot().toPath().resolve("absent");
        SubsystemHealthManager mgr = new SubsystemHealthManager(
                null, new OSCARServiceConfig(), new SubsystemDiagnosticsConfig(), liveState,
                new HostHealthStatusInspector(absent, clock),
                new UpsStatusInspector(absent, clock),
                new GatewayTlsCertInspector(absent, clock),
                new EquipmentDiagnosticAdvisorRegistry(),
                clock,
                LoggerFactory.getLogger(OperationalAnalyticsEngineTest.class)
        );
        for (int i = 0; i < 50; i++) {
            mgr.recordSpeed("urn:osh:system:lane:live1", "LiveLane1", "RAPISCAN_RPM", "", now.minusSeconds(100 + i), 135.0);
        }
        for (int i = 0; i < 10; i++) {
            mgr.recordSpeed("urn:osh:system:lane:live1", "LiveLane1", "RAPISCAN_RPM", "", now.minusSeconds(200 + i), 6.0);
        }
        for (int i = 0; i < 15; i++) {
            mgr.recordSpeed("urn:osh:system:lane:live1", "LiveLane1", "RAPISCAN_RPM", "", now.minusSeconds(300 + i), 11.0);
        }
        mgr.evaluateAndFlushNow();
        OperationalAnalyticsSnapshot liveSnap = mgr.buildOperationalAnalytics(null, now, 1, "daily", Set.of());
        assertEquals(25L, liveSnap.siteSummary().speedSamplesValid());
        assertEquals(15L, liveSnap.siteSummary().speedAbove8KphCount());
        assertEquals(60.0, liveSnap.siteSummary().speedAbove8KphPct(), 0.01);
        assertEquals(50L, liveSnap.siteSummary().speedArtifactsExcludedGt100());
        assertEquals(Integer.valueOf(11), liveSnap.siteSummary().modalSpeedKph());
    }

    @Test
    public void shiftHeatmapUptimeSlaGranularityAndLaneFilteringWorkAccurately() throws Exception {
        // 2026-12-05 is a Saturday; Wednesday 2026-12-02 14:00 UTC is our planted peak shift hour
        Instant now = Instant.parse("2026-12-05T18:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        Path stateDir = tempFolder.newFolder("heatmap-state").toPath();
        SubsystemHealthStore store = new SubsystemHealthStore(
                stateDir, 90, clock, LoggerFactory.getLogger(OperationalAnalyticsEngineTest.class));

        Instant wed14 = ZonedDateTime.of(2026, 12, 2, 14, 0, 0, 0, ZoneOffset.UTC).toInstant();
        assertEquals(DayOfWeek.WEDNESDAY, wed14.atOffset(ZoneOffset.UTC).getDayOfWeek());

        List<LaneHourRollup> rollups = new ArrayList<>();
        // 10 hours on Lane 1: total 36,000s, 18s RPM offline -> 99.950%, 36s camera offline -> 99.900%
        for (int i = 0; i < 10; i++) {
            long epoch = wed14.minus(Duration.ofHours(i)).getEpochSecond();
            LaneHourRollup r = new LaneHourRollup();
            r.bucketHourEpochSec = epoch;
            r.bucketHourUtc = SubsystemHealthModels.hourIso(epoch);
            r.laneUid = "urn:osh:system:lane:l01";
            r.laneLabel = "Lane-01";
            r.equipmentFamily = "RAPISCAN_RPM";
            r.occupancyCount = (i == 0) ? 250 : 20;
            r.gammaAlarmCount = (i == 0) ? 7 : 1;
            r.neutronAlarmCount = (i == 0) ? 2 : 0;
            r.gammaAndNeutronAlarmCount = (i == 0) ? 1 : 0; // exclusive: 6G + 1N + 1GN = 8 alarms at peak
            r.rpmOfflineSeconds = (i == 0) ? 18 : 0;
            r.cameraOfflineSeconds = (i == 0) ? 36 : 0;
            r.rpmDisconnectCount = (i == 0) ? 1 : 0;
            r.cameraDisconnectCount = (i == 0) ? 2 : 0;
            rollups.add(r);
        }
        // Second lane to verify lane filtering
        LaneHourRollup rLane2 = new LaneHourRollup();
        rLane2.bucketHourEpochSec = wed14.getEpochSecond();
        rLane2.bucketHourUtc = SubsystemHealthModels.hourIso(wed14.getEpochSecond());
        rLane2.laneUid = "urn:osh:system:lane:l02";
        rLane2.laneLabel = "Lane-02";
        rLane2.equipmentFamily = "ASPECT_RPM";
        rLane2.occupancyCount = 500;
        rLane2.gammaAlarmCount = 10;
        rollups.add(rLane2);

        upsertAndFlushLanes(store, rollups);

        // Filtered to Lane-01 only, 14d auto -> daily
        OperationalAnalyticsSnapshot snap = OperationalAnalyticsEngine.evaluate(
                store, null, now, 14, "auto", Set.of("urn:osh:system:lane:l01"), null, now);
        assertEquals("daily", snap.granularity());
        assertEquals(1, snap.laneCount());
        assertEquals(10L, snap.siteSummary().observedLaneHours());
        assertEquals(99.95, snap.siteSummary().rpmUptimePct(), 0.0005);
        assertEquals(99.90, snap.siteSummary().cameraUptimePct(), 0.0005);
        assertEquals("UTC", snap.shiftHeatmap().timezone());
        assertEquals("WED", snap.shiftHeatmap().peakDay());
        assertEquals(Integer.valueOf(14), snap.shiftHeatmap().peakHour());
        assertEquals(250L, snap.shiftHeatmap().peakHourOccupancies());
        assertEquals(8L, snap.shiftHeatmap().alarmsByDayHour()[2][14]); // WED=index 2, hour=14

        // Unfiltered sees both lanes -> peak hour occupancies 250 + 500 = 750
        OperationalAnalyticsSnapshot allSnap = OperationalAnalyticsEngine.evaluate(
                store, null, now, 14, "monthly", Set.of(), null, now);
        assertEquals("monthly", allSnap.granularity());
        assertEquals(2, allSnap.laneCount());
        assertEquals(750L, allSnap.shiftHeatmap().peakHourOccupancies());
    }

    @Test
    public void streamingOperationalAnalyticsReportGeneratesAllFourFormatsAndEndpointEnforcesRbac() throws Exception {
        Instant now = Instant.parse("2026-12-05T12:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        Path stateDir = tempFolder.newFolder("ops-report-state").toPath();
        Path absent = tempFolder.getRoot().toPath().resolve("absent");

        OSCARServiceConfig cfg = new OSCARServiceConfig();
        cfg.nodeId = "PORT-OPS-01";
        cfg.nodeName = "Port Ops Terminal";
        SubsystemHealthManager mgr = new SubsystemHealthManager(
                null, cfg, new SubsystemDiagnosticsConfig(), stateDir,
                new HostHealthStatusInspector(absent, clock),
                new UpsStatusInspector(absent, clock),
                new GatewayTlsCertInspector(absent, clock),
                new EquipmentDiagnosticAdvisorRegistry(),
                clock,
                LoggerFactory.getLogger(OperationalAnalyticsEngineTest.class)
        );

        long baseEpoch = now.minus(Duration.ofDays(10)).getEpochSecond() / 3600L * 3600L;
        List<LaneHourRollup> seed = new ArrayList<>();
        for (int h = 0; h < 48; h++) {
            LaneHourRollup r = new LaneHourRollup();
            r.bucketHourEpochSec = baseEpoch + h * 3600L;
            r.bucketHourUtc = SubsystemHealthModels.hourIso(r.bucketHourEpochSec);
            r.laneUid = "urn:osh:system:lane:ops01";
            r.laneLabel = "Ops-Lane-01";
            r.equipmentFamily = "RAPISCAN_RPM";
            r.occupancyCount = 80;
            r.gammaAlarmCount = 3;
            r.neutronAlarmCount = 1;
            r.gammaAndNeutronAlarmCount = 1;
            r.rpmOfflineSeconds = 12;
            r.cameraOfflineSeconds = 24;
            r.speedSampleCount = 70;
            r.speedAbove8KphCount = 14;
            r.speedModeKph = 8.0;
            seed.add(r);
        }
        upsertAndFlushLanes(mgr.getStore(), seed);

        // 1. ReportCmdType invariants
        assertTrue(ReportCmdType.OPERATIONAL_ANALYTICS.isOperationalAnalytics());
        assertEquals(ReportCmdType.OPERATIONAL_ANALYTICS, ReportCmdType.OPERATIONAL_ANALYTICS_PDF.baseType());
        assertEquals(ReportFormat.PDF, ReportCmdType.OPERATIONAL_ANALYTICS_PDF.defaultFormat());
        assertEquals(ReportFormat.CSV, ReportCmdType.OPERATIONAL_ANALYTICS_CSV.defaultFormat());
        assertEquals(ReportFormat.JSON, ReportCmdType.OPERATIONAL_ANALYTICS_JSON.defaultFormat());
        assertEquals(ReportFormat.XLSX, ReportCmdType.OPERATIONAL_ANALYTICS_XLSX.defaultFormat());

        Instant start = now.minus(Duration.ofDays(30));

        // 2. Streaming PDF (module == null proves zero DuckDB/SQL)
        ByteArrayOutputStream pdfOut = new ByteArrayOutputStream();
        new OperationalAnalyticsReport(pdfOut, start, now, null, ReportFormat.PDF, null, mgr).generate();
        byte[] pdfBytes = pdfOut.toByteArray();
        assertTrue("PDF must be non-trivial", pdfBytes.length > 2_000);
        assertEquals("%PDF-", new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII));

        // 3. Streaming CSV
        ByteArrayOutputStream csvOut = new ByteArrayOutputStream();
        new OperationalAnalyticsReport(csvOut, start, now, null, ReportFormat.CSV, null, mgr).generate();
        String csv = csvOut.toString(StandardCharsets.UTF_8);
        assertTrue(csv.contains("SITE_SUMMARY"));
        assertTrue(csv.contains("SERIES_BUCKET"));
        assertTrue(csv.contains("LANE_SLA"));
        assertTrue(csv.contains("SPEED_BIN"));

        // 4. Streaming JSON
        ByteArrayOutputStream jsonOut = new ByteArrayOutputStream();
        new OperationalAnalyticsReport(jsonOut, start, now, null, ReportFormat.JSON, null, mgr).generate();
        JsonObject reportJson = JsonParser.parseString(jsonOut.toString(StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("OPERATIONAL_ANALYTICS", reportJson.get("reportType").getAsString());
        assertTrue(reportJson.has("siteSummary"));
        assertTrue(reportJson.has("series"));
        assertTrue(reportJson.has("shiftHeatmap"));
        assertTrue(reportJson.has("speedDistribution"));
        assertTrue(reportJson.has("lanes"));

        // 5. Streaming XLSX (5 worksheets)
        ByteArrayOutputStream xlsxOut = new ByteArrayOutputStream();
        new OperationalAnalyticsReport(xlsxOut, start, now, null, ReportFormat.XLSX, null, mgr).generate();
        int sheetCount = 0;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(xlsxOut.toByteArray()))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.getName().startsWith("xl/worksheets/sheet")) {
                    sheetCount++;
                }
            }
        }
        assertEquals(5, sheetCount);

        // 6. REST Endpoint RBAC & validation
        ISensorHub hub = stubHub(Map.of(
                "admin", List.of("admin"),
                "operator", List.of("operator"),
                "viewer", List.of("viewer"),
                "svc-fed-hq", List.of("viewer"),
                "guest", List.of("guest")
        ));
        SystemDiagnosticsServlet servlet = new SystemDiagnosticsServlet(
                hub,
                new GatewayTlsCertInspector(absent, clock),
                new UpsStatusInspector(absent, clock),
                mgr,
                LoggerFactory.getLogger(OperationalAnalyticsEngineTest.class)
        );

        // 401 unauthenticated
        ResponseCapture unauth = new ResponseCapture();
        invokeGet(servlet, "/operational-analytics", null, Map.of(), unauth);
        assertEquals(401, unauth.status);

        // 403 unrecognized role
        ResponseCapture guestResp = new ResponseCapture();
        invokeGet(servlet, "/operational-analytics", "guest", Map.of(), guestResp);
        assertEquals(403, guestResp.status);

        // 200 viewer & federation service account svc-fed-hq
        for (String user : List.of("viewer", "operator", "admin", "svc-fed-hq")) {
            ResponseCapture ok = new ResponseCapture();
            invokeGet(servlet, "/operational-analytics", user,
                    Map.of("windowDays", "30", "granularity", "auto"), ok);
            assertEquals("User " + user + " must get 200", 200, ok.status);
            assertEquals("no-store", ok.headers.get("Cache-Control"));
            assertEquals("nosniff", ok.headers.get("X-Content-Type-Options"));
            JsonObject payload = JsonParser.parseString(ok.bodyUtf8()).getAsJsonObject();
            assertEquals(1, payload.get("schemaVersion").getAsInt());
            assertEquals("daily", payload.get("granularity").getAsString());
            assertTrue(payload.getAsJsonObject("siteSummary").get("totalOccupancies").getAsLong() > 0);
        }

        // 400 invalid granularity
        ResponseCapture badGran = new ResponseCapture();
        invokeGet(servlet, "/operational-analytics", "viewer", Map.of("granularity", "hourly"), badGran);
        assertEquals(400, badGran.status);

        // 400 start > end
        ResponseCapture badRange = new ResponseCapture();
        invokeGet(servlet, "/operational-analytics", "viewer",
                Map.of("start", "2026-12-10T00:00:00Z", "end", "2026-12-01T00:00:00Z"), badRange);
        assertEquals(400, badRange.status);
    }

    private static void upsertAndFlushLanes(SubsystemHealthStore store, List<LaneHourRollup> list) throws Exception {
        for (LaneHourRollup r : list) {
            store.upsertLaneRollup(r);
        }
        store.flushDirtyRollups();
    }

    private static ISensorHub stubHub(Map<String, List<String>> rolesByUser) {
        ISecurityManager sec = (ISecurityManager) Proxy.newProxyInstance(
                ISecurityManager.class.getClassLoader(),
                new Class<?>[]{ISecurityManager.class},
                (proxy, method, args) -> {
                    if ("getUserInfo".equals(method.getName()) && args != null && args.length == 1) {
                        String u = String.valueOf(args[0]);
                        List<String> roles = rolesByUser.get(u);
                        if (roles == null) return null;
                        return (IUserInfo) Proxy.newProxyInstance(
                                IUserInfo.class.getClassLoader(),
                                new Class<?>[]{IUserInfo.class},
                                (up, um, ua) -> switch (um.getName()) {
                                    case "getId" -> u;
                                    case "getRoles" -> (Collection<String>) roles;
                                    default -> null;
                                });
                    }
                    return null;
                });
        return (ISensorHub) Proxy.newProxyInstance(
                ISensorHub.class.getClassLoader(),
                new Class<?>[]{ISensorHub.class},
                (proxy, method, args) -> "getSecurityManager".equals(method.getName()) ? sec : null);
    }

    private static final class ResponseCapture {
        int status = 200;
        final Map<String, String> headers = new HashMap<>();
        final ByteArrayOutputStream body = new ByteArrayOutputStream();

        String bodyUtf8() {
            return body.toString(StandardCharsets.UTF_8);
        }

        HttpServletResponse proxy() {
            return (HttpServletResponse) Proxy.newProxyInstance(
                    HttpServletResponse.class.getClassLoader(),
                    new Class<?>[]{HttpServletResponse.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "setStatus" -> { status = (Integer) args[0]; yield null; }
                        case "setHeader", "addHeader" -> { headers.put(String.valueOf(args[0]), String.valueOf(args[1])); yield null; }
                        case "setContentType" -> { headers.put("Content-Type", String.valueOf(args[0])); yield null; }
                        case "setContentLength" -> null;
                        case "getOutputStream" -> new ServletOutputStream() {
                            @Override public boolean isReady() { return true; }
                            @Override public void setWriteListener(WriteListener writeListener) {}
                            @Override public void write(int b) { body.write(b); }
                        };
                        default -> null;
                    });
        }
    }

    private static void invokeGet(
            SystemDiagnosticsServlet servlet,
            String pathInfo,
            String user,
            Map<String, String> params,
            ResponseCapture capture
    ) throws Exception {
        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMethod" -> "GET";
                    case "getPathInfo" -> pathInfo;
                    case "getRequestURI" -> "/sensorhub/oscar/diagnostics" + pathInfo;
                    case "getRemoteUser" -> user;
                    case "getUserPrincipal" -> user == null ? null : (Principal) () -> user;
                    case "getParameter" -> params.get(String.valueOf(args[0]));
                    case "getParameterValues" -> {
                        String v = params.get(String.valueOf(args[0]));
                        yield v == null ? null : new String[]{v};
                    }
                    case "isUserInRole" -> false;
                    default -> null;
                });
        servlet.service(req, capture.proxy());
    }
}
