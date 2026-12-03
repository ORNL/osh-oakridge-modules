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

import com.botts.impl.service.oscar.diagnostics.health.HostHealthStatusInspector.HostHealthStatus;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DiagnosticIndicator;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.HostHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.LaneHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.MobileHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.ServiceAnnotation;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SubsystemHealthAccumulatorsAndStoreTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void welfordAccumulatorComputesExactStatsFanoAndParallelMerge() {
        OnlineWelfordAccumulator acc = new OnlineWelfordAccumulator();
        double[] samples = {100.0, 110.0, 90.0, 105.0, 95.0, Double.NaN, Double.POSITIVE_INFINITY};
        for (double v : samples) {
            acc.accept(v);
        }
        assertEquals(5L, acc.count());
        assertEquals(100.0, acc.mean(), 1e-9);
        assertEquals(90.0, acc.min(), 1e-9);
        assertEquals(110.0, acc.max(), 1e-9);
        // Sample variance of {100,110,90,105,95} = (0+100+100+25+25)/4 = 62.5
        assertEquals(62.5, acc.sampleVariance(), 1e-9);
        assertEquals(0.625, acc.fanoRatio(), 1e-9);

        // Chan's parallel merge must match single-pass Welford
        OnlineWelfordAccumulator partA = new OnlineWelfordAccumulator();
        OnlineWelfordAccumulator partB = new OnlineWelfordAccumulator();
        OnlineWelfordAccumulator whole = new OnlineWelfordAccumulator();
        Random rng = new Random(42L);
        for (int i = 0; i < 500; i++) {
            double x = 120.0 + rng.nextGaussian() * 11.0;
            whole.accept(x);
            if (i < 200) partA.accept(x);
            else partB.accept(x);
        }
        partA.merge(partB);
        assertEquals(whole.count(), partA.count());
        assertEquals(whole.mean(), partA.mean(), 1e-9);
        assertEquals(whole.sampleVariance(), partA.sampleVariance(), 1e-6);
        assertEquals(whole.min(), partA.min(), 1e-9);
        assertEquals(whole.max(), partA.max(), 1e-9);
    }

    @Test
    public void p2QuantileEstimatorTracksMedianAndP95InO1Memory() {
        // Small sample exact interpolation (<5)
        P2QuantileEstimator small = new P2QuantileEstimator(0.50);
        small.accept(10.0);
        small.accept(30.0);
        small.accept(20.0);
        assertEquals(20.0, small.quantile(), 1e-6);

        // Large uniform distribution [0, 1000]
        P2QuantileEstimator p50 = new P2QuantileEstimator(0.50);
        P2QuantileEstimator p95 = new P2QuantileEstimator(0.95);
        Random rng = new Random(12345L);
        for (int i = 0; i < 10_000; i++) {
            double v = rng.nextDouble() * 1000.0;
            p50.accept(v);
            p95.accept(v);
        }
        assertEquals(500.0, p50.quantile(), 25.0);
        assertEquals(950.0, p95.quantile(), 25.0);
    }

    @Test
    public void storePersistsAtomicMonthlyShardsEvictsHotRingAndReloadsColdHistory() throws Exception {
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        Path stateDir = tempFolder.newFolder("oscar-state").toPath();

        // Create a stale partial file to verify startup cleanup
        Path staleDir = stateDir.resolve("subsystem-health/rollups/lanes");
        Files.createDirectories(staleDir);
        Path stalePartial = staleDir.resolve("2026-12.ndjson.gz.partial-stale");
        Files.writeString(stalePartial, "orphan", StandardCharsets.UTF_8);

        SubsystemHealthStore store = new SubsystemHealthStore(
                stateDir, 30, clock, LoggerFactory.getLogger(SubsystemHealthAccumulatorsAndStoreTest.class));
        assertFalse("Abandoned .partial file should be removed on startup", Files.exists(stalePartial));

        // 1. Cold bucket (120 days ago — outside 30-day hot RAM ring!)
        Instant coldTs = Instant.parse("2026-08-05T14:00:00Z");
        LaneHourRollup coldLane = new LaneHourRollup();
        coldLane.bucketHourEpochSec = coldTs.getEpochSecond();
        coldLane.laneUid = "urn:osh:system:lane:lane-01";
        coldLane.laneLabel = "Lane01";
        coldLane.equipmentFamily = "RAPISCAN_RPM";
        coldLane.gammaSampleCount = 3600;
        coldLane.gammaBgMean = 118.5;
        store.upsertLaneRollup(coldLane);
        store.flushDirtyRollups();

        // Cold bucket must NOT stay in hot RAM ring after eviction, but MUST exist in 2026-08.ndjson.gz!
        Path augShard = store.lanesRollupDir().resolve("2026-08.ndjson.gz");
        assertTrue("Monthly cold shard should be persisted", Files.isRegularFile(augShard));
        assertEquals(0, store.hotLaneBucketCount());

        // 2. Hot bucket (1 hour ago)
        Instant hotTs = Instant.parse("2026-12-03T01:00:00Z");
        LaneHourRollup hotLane = new LaneHourRollup();
        hotLane.bucketHourEpochSec = hotTs.getEpochSecond();
        hotLane.laneUid = "urn:osh:system:lane:lane-01";
        hotLane.laneLabel = "Lane01";
        hotLane.equipmentFamily = "RAPISCAN_RPM";
        hotLane.gammaSampleCount = 3600;
        hotLane.gammaBgMean = 122.4;
        hotLane.gammaChannelMeans = new double[]{30.0, 31.0, 30.5, 30.9};
        store.upsertLaneRollup(hotLane);

        MobileHourRollup mob = new MobileHourRollup();
        mob.bucketHourEpochSec = hotTs.getEpochSecond();
        mob.deviceUid = "urn:osh:mobile:rs350-01";
        mob.label = "RS350-01";
        mob.deviceModel = "RS-350";
        mob.estimatedFullRuntimeMin = 520.0;
        store.upsertMobileRollup(mob);

        HostHourRollup host = new HostHourRollup();
        host.bucketHourEpochSec = hotTs.getEpochSecond();
        host.nvmeWearPctUsed = 6.0;
        host.diskUsedPct = 34.5;
        store.upsertHostRollup(host);

        store.flushDirtyRollups();

        // Verify 0600 POSIX permissions where supported
        Path decShard = store.lanesRollupDir().resolve("2026-12.ndjson.gz");
        assertTrue(Files.isRegularFile(decShard));
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(decShard);
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms);
        } catch (UnsupportedOperationException ignored) {
        }

        // Persist indicator and annotation atomically
        DiagnosticIndicator ind = new DiagnosticIndicator();
        ind.indicatorId = "ind-1";
        ind.dtcCode = "DIAG-GAMMA-DIURNAL";
        ind.targetUid = "urn:osh:system:lane:lane-01";
        ind.state = "ACTIVE";
        store.saveIndicators(List.of(ind));

        ServiceAnnotation ann = new ServiceAnnotation(
                "ann-1", "LANE", "urn:osh:system:lane:lane-01", "Lane01",
                now.toString(), "CALIBRATION", "MCA8000D alignment completed", "admin", List.of("ind-1"));
        store.addAnnotation(ann);

        // Reload cleanly into a brand-new store instance
        SubsystemHealthStore reloaded = new SubsystemHealthStore(
                stateDir, 30, clock, LoggerFactory.getLogger(SubsystemHealthAccumulatorsAndStoreTest.class));
        assertEquals(1, reloaded.hotLaneBucketCount());
        assertNotNull(reloaded.findIndicatorById("ind-1"));
        assertEquals(1, reloaded.listAnnotations().size());
        assertEquals("MCA8000D alignment completed", reloaded.listAnnotations().get(0).summary);

        // Query spanning 150 days must transparently merge hot RAM + cold August disk shard!
        var wide = reloaded.queryLaneRollups(coldTs.getEpochSecond() - 3600, now.getEpochSecond(), null);
        assertEquals(2, wide.get("urn:osh:system:lane:lane-01").size());
        assertEquals(118.5, wide.get("urn:osh:system:lane:lane-01").get(0).gammaBgMean, 0.01);
        assertEquals(122.4, wide.get("urn:osh:system:lane:lane-01").get(1).gammaBgMean, 0.01);

        var mobReload = reloaded.queryMobileRollups(hotTs.getEpochSecond() - 3600, now.getEpochSecond(), null);
        assertEquals(1, mobReload.get("urn:osh:mobile:rs350-01").size());
        var hostReload = reloaded.queryHostRollups(hotTs.getEpochSecond() - 3600, now.getEpochSecond());
        assertEquals(1, hostReload.size());
    }

    @Test
    public void hostHealthStatusInspectorParsesValidRejectsOversizeStaleAndMissing() throws Exception {
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);

        // 1. Missing file -> unconfigured, never throws
        Path absent = tempFolder.getRoot().toPath().resolve("missing-host-health.json");
        HostHealthStatus missingStatus = new HostHealthStatusInspector(absent, clock).inspect();
        assertFalse(missingStatus.configured());
        assertFalse(missingStatus.available());
        assertNull(missingStatus.nvmeWearPctUsed());

        // 2. Valid fresh snapshot (exact Section 7 schema)
        Path validFile = tempFolder.newFile("host-valid.json").toPath();
        Files.writeString(validFile, """
                {
                  "schemaVersion": 1,
                  "updatedAt": "2026-12-03T01:57:00Z",
                  "osFamily": "Ubuntu 24.04 LTS",
                  "ssdModel": "Samsung PM9A3",
                  "nvmeWearPctUsed": 4.0,
                  "nvmeAvailableSparePct": 100.0,
                  "nvmeMediaErrors": 0,
                  "nvmeUnsafeShutdowns": 2,
                  "nvmeTempCMax": 39.0,
                  "nvmeProjectedEnduranceYrs": 12.5,
                  "usbBackupWearPctUsed": 1.0,
                  "hoursSinceVerifiedBackup": 0.4,
                  "backupEnabled": true,
                  "diskUsedPct": 28.4,
                  "diskUsedBytes": 140000000000,
                  "diskTotalBytes": 500000000000,
                  "cpuTempCMax": 52.0,
                  "cpuThermalThrottleCount": 0,
                  "nicLinkSpeedMbps": 1000,
                  "nicRxTxErrors": 0,
                  "nicRxDropped": 0,
                  "nicCarrierChanges": 0,
                  "ntpOffsetMs": 1.2,
                  "ntpSynced": true
                }
                """, StandardCharsets.UTF_8);
        HostHealthStatus fresh = new HostHealthStatusInspector(validFile, clock).inspect();
        assertTrue(fresh.configured());
        assertTrue(fresh.available());
        assertFalse(fresh.stale());
        assertEquals(4.0, fresh.nvmeWearPctUsed(), 0.01);
        assertEquals(Integer.valueOf(1000), fresh.nicLinkSpeedMbps());
        assertEquals("Ubuntu 24.04 LTS", fresh.osFamily());

        // 3. Stale (>15 minutes = 900s)
        Path staleFile = tempFolder.newFile("host-stale.json").toPath();
        Files.writeString(staleFile, """
                {
                  "schemaVersion": 1,
                  "updatedAt": "2026-12-03T01:40:00Z",
                  "diskUsedPct": 30.0
                }
                """, StandardCharsets.UTF_8);
        HostHealthStatus stale = new HostHealthStatusInspector(staleFile, clock).inspect();
        assertTrue(stale.configured());
        assertTrue(stale.stale());
        assertTrue(stale.ageSeconds() > 900L);

        // 4. Oversize (>128 KiB) rejected cleanly
        Path oversize = tempFolder.newFile("host-oversize.json").toPath();
        String pad = "x".repeat(HostHealthStatusInspector.MAX_STATUS_FILE_BYTES + 2048);
        Files.writeString(oversize, "{\"schemaVersion\":1,\"updatedAt\":\"2026-12-03T01:59:00Z\",\"pad\":\"" + pad + "\"}",
                StandardCharsets.UTF_8);
        HostHealthStatus overStatus = new HostHealthStatusInspector(oversize, clock).inspect();
        assertFalse(overStatus.configured());
        assertFalse(overStatus.available());
    }

    @Test
    public void hostHealthStatusInspectorRejectsSymlinks() throws Exception {
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        Path target = tempFolder.newFile("real-host-health.json").toPath();
        Files.writeString(target, "{\"schemaVersion\":1,\"updatedAt\":\"2026-12-03T01:59:00Z\",\"diskUsedPct\":20.0}",
                StandardCharsets.UTF_8);
        Path symlink = tempFolder.getRoot().toPath().resolve("symlink-host-health.json");
        try {
            Files.createSymbolicLink(symlink, target);
        } catch (UnsupportedOperationException | SecurityException | java.io.IOException e) {
            Assume.assumeNoException("OS environment does not permit unprivileged symlink creation", e);
        }
        HostHealthStatus status = new HostHealthStatusInspector(symlink, clock).inspect();
        assertFalse("Symlink target must be rejected via NOFOLLOW_LINKS", status.configured());
        assertFalse(status.available());
    }
}
