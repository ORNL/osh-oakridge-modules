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

import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DiagnosticIndicator;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.HostHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.LaneHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.MobileHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.ServiceAnnotation;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Bounded, atomic monthly compressed NDJSON rollup store and state persistence layer for
 * OSCAR v4.1.0 Predictive Subsystem Health.
 *
 * <ul>
 *   <li>Zero SQL migrations, zero growing SQL indexes, zero DuckDB scans.</li>
 *   <li>Persists hourly rollups in {@code <stateDir>/subsystem-health/rollups/{lanes,mobile,host}/YYYY-MM.ndjson.gz}
 *       plus atomic {@code indicators.v1.json} and {@code annotations.v1.json} using {@code 0600}
 *       same-directory temp files and {@code ATOMIC_MOVE}.</li>
 *   <li>Retains only the trailing {@code hotRingDays} (default 90 days) in bounded RAM while
 *       transparently reading older monthly shards from disk when trend/report windows exceed the ring.</li>
 * </ul>
 */
public final class SubsystemHealthStore {

    public static final int STATE_SCHEMA_VERSION = 1;
    public static final String ROOT_DIR_NAME = "subsystem-health";
    public static final String ROLLUPS_DIR_NAME = "rollups";
    public static final String LANES_DIR_NAME = "lanes";
    public static final String MOBILE_DIR_NAME = "mobile";
    public static final String HOST_DIR_NAME = "host";
    public static final String INDICATORS_FILE_NAME = "indicators.v1.json";
    public static final String ANNOTATIONS_FILE_NAME = "annotations.v1.json";
    public static final String SHARD_EXT = ".ndjson.gz";
    public static final int MAX_ANNOTATIONS = 5_000;
    public static final int MAX_INDICATORS = 2_000;
    public static final long MAX_STATE_FILE_BYTES = 8L * 1024L * 1024L;

    private static final DateTimeFormatter SHARD_MONTH_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final Pattern SHARD_KEY_PATTERN = Pattern.compile("^[0-9]{4}-[0-9]{2}$");
    private static final Set<PosixFilePermission> OWNER_RW_PERMISSIONS = Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE
    );
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static final class PersistedIndicatorsFile {
        int schemaVersion = STATE_SCHEMA_VERSION;
        String updatedAt;
        List<DiagnosticIndicator> indicators = new ArrayList<>();
    }

    private static final class PersistedAnnotationsFile {
        int schemaVersion = STATE_SCHEMA_VERSION;
        String updatedAt;
        List<ServiceAnnotation> annotations = new ArrayList<>();
    }

    private final Path rootDir;
    private final Path lanesRollupDir;
    private final Path mobileRollupDir;
    private final Path hostRollupDir;
    private final Path indicatorsFile;
    private final Path annotationsFile;
    private final int hotRingDays;
    private final Clock clock;
    private final Logger logger;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    // Hot RAM ring keyed by (laneUid -> sorted hourEpochSec -> rollup)
    private final Map<String, TreeMap<Long, LaneHourRollup>> hotLaneRollups = new LinkedHashMap<>();
    private final Map<String, TreeMap<Long, MobileHourRollup>> hotMobileRollups = new LinkedHashMap<>();
    private final TreeMap<Long, HostHourRollup> hotHostRollups = new TreeMap<>();

    // Track dirty monthly shards needing flush
    private final Set<String> dirtyLaneMonths = new HashSet<>();
    private final Set<String> dirtyMobileMonths = new HashSet<>();
    private final Set<String> dirtyHostMonths = new HashSet<>();

    // Indicators keyed by (dtcCode + "|" + targetUid)
    private final LinkedHashMap<String, DiagnosticIndicator> indicatorsByKey = new LinkedHashMap<>();
    // Annotations sorted newest-first
    private final List<ServiceAnnotation> annotations = new ArrayList<>();

    public SubsystemHealthStore(Path stateDir, int hotRingDays, Clock clock, Logger logger) throws IOException {
        Objects.requireNonNull(stateDir, "stateDir");
        this.hotRingDays = Math.max(7, Math.min(365, hotRingDays));
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = logger != null ? logger : LoggerFactory.getLogger(SubsystemHealthStore.class);

        Path normalized = stateDir.toAbsolutePath().normalize();
        this.rootDir = normalized.resolve(ROOT_DIR_NAME);
        Path rollups = rootDir.resolve(ROLLUPS_DIR_NAME);
        this.lanesRollupDir = rollups.resolve(LANES_DIR_NAME);
        this.mobileRollupDir = rollups.resolve(MOBILE_DIR_NAME);
        this.hostRollupDir = rollups.resolve(HOST_DIR_NAME);
        this.indicatorsFile = rootDir.resolve(INDICATORS_FILE_NAME);
        this.annotationsFile = rootDir.resolve(ANNOTATIONS_FILE_NAME);

        if (Files.isDirectory(rootDir, LinkOption.NOFOLLOW_LINKS)) {
            cleanupAbandonedPartials();
            loadHotStateFromDisk();
        }
    }

    public Path rootDir() {
        return rootDir;
    }

    public Path lanesRollupDir() {
        return lanesRollupDir;
    }

    public Path mobileRollupDir() {
        return mobileRollupDir;
    }

    public Path hostRollupDir() {
        return hostRollupDir;
    }

    public Path indicatorsFile() {
        return indicatorsFile;
    }

    public Path annotationsFile() {
        return annotationsFile;
    }

    public int hotRingDays() {
        return hotRingDays;
    }

    public static String monthKey(long bucketHourEpochSec) {
        return SHARD_MONTH_FMT.format(Instant.ofEpochSecond(bucketHourEpochSec));
    }

    private void ensureDirectories() throws IOException {
        Files.createDirectories(lanesRollupDir);
        Files.createDirectories(mobileRollupDir);
        Files.createDirectories(hostRollupDir);
    }

    private void cleanupAbandonedPartials() {
        for (Path dir : List.of(rootDir, lanesRollupDir, mobileRollupDir, hostRollupDir)) {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try (Stream<Path> stream = Files.list(dir)) {
                stream.filter(p -> p.getFileName().toString().contains(".partial-"))
                        .forEach(p -> {
                            try {
                                Files.deleteIfExists(p);
                            } catch (IOException ignored) {
                            }
                        });
            } catch (IOException ignored) {
            }
        }
    }

    private void loadHotStateFromDisk() {
        lock.writeLock().lock();
        try {
            Instant now = clock.instant();
            long cutoffSec = hotRingCutoffEpochSec(now);
            Set<String> hotMonths = monthsCoveringRange(cutoffSec, now.getEpochSecond());

            for (String month : hotMonths) {
                for (LaneHourRollup r : readShard(lanesRollupDir, month, LaneHourRollup.class)) {
                    if (r != null && r.laneUid != null && r.bucketHourEpochSec >= cutoffSec) {
                        hotLaneRollups.computeIfAbsent(r.laneUid, k -> new TreeMap<>())
                                .put(r.bucketHourEpochSec, r);
                    }
                }
                for (MobileHourRollup r : readShard(mobileRollupDir, month, MobileHourRollup.class)) {
                    if (r != null && r.deviceUid != null && r.bucketHourEpochSec >= cutoffSec) {
                        hotMobileRollups.computeIfAbsent(r.deviceUid, k -> new TreeMap<>())
                                .put(r.bucketHourEpochSec, r);
                    }
                }
                for (HostHourRollup r : readShard(hostRollupDir, month, HostHourRollup.class)) {
                    if (r != null && r.bucketHourEpochSec >= cutoffSec) {
                        hotHostRollups.put(r.bucketHourEpochSec, r);
                    }
                }
            }

            loadIndicatorsFromDisk();
            loadAnnotationsFromDisk();
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void loadIndicatorsFromDisk() {
        indicatorsByKey.clear();
        String raw = readBoundedRegularFileUtf8(indicatorsFile, MAX_STATE_FILE_BYTES);
        if (raw == null) {
            return;
        }
        try {
            PersistedIndicatorsFile parsed = GSON.fromJson(raw, PersistedIndicatorsFile.class);
            if (parsed != null && parsed.indicators != null) {
                for (DiagnosticIndicator ind : parsed.indicators) {
                    if (ind != null && ind.dtcCode != null && ind.targetUid != null) {
                        if (ind.ack == null) {
                            ind.ack = new SubsystemHealthModels.AckMetadata();
                        }
                        indicatorsByKey.put(ind.key(), ind);
                        if (indicatorsByKey.size() >= MAX_INDICATORS) {
                            break;
                        }
                    }
                }
            }
        } catch (Exception e) {
            logger.warn("Ignoring unreadable subsystem health indicators state file {}: {}", indicatorsFile, e.getMessage());
        }
    }

    private void loadAnnotationsFromDisk() {
        annotations.clear();
        String raw = readBoundedRegularFileUtf8(annotationsFile, MAX_STATE_FILE_BYTES);
        if (raw == null) {
            return;
        }
        try {
            PersistedAnnotationsFile parsed = GSON.fromJson(raw, PersistedAnnotationsFile.class);
            if (parsed != null && parsed.annotations != null) {
                for (ServiceAnnotation ann : parsed.annotations) {
                    if (ann != null && ann.annotationId != null && !ann.annotationId.isBlank()) {
                        annotations.add(ann);
                        if (annotations.size() >= MAX_ANNOTATIONS) {
                            break;
                        }
                    }
                }
                sortAnnotationsNewestFirst();
            }
        } catch (Exception e) {
            logger.warn("Ignoring unreadable subsystem health annotations file {}: {}", annotationsFile, e.getMessage());
        }
    }

    public void upsertLaneRollup(LaneHourRollup rollup) {
        if (rollup == null || rollup.laneUid == null || rollup.laneUid.isBlank()) {
            return;
        }
        if (rollup.bucketHourUtc == null || rollup.bucketHourUtc.isBlank()) {
            rollup.bucketHourUtc = SubsystemHealthModels.hourIso(rollup.bucketHourEpochSec);
        }
        lock.writeLock().lock();
        try {
            hotLaneRollups.computeIfAbsent(rollup.laneUid, k -> new TreeMap<>())
                    .put(rollup.bucketHourEpochSec, rollup);
            dirtyLaneMonths.add(monthKey(rollup.bucketHourEpochSec));
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void upsertMobileRollup(MobileHourRollup rollup) {
        if (rollup == null || rollup.deviceUid == null || rollup.deviceUid.isBlank()) {
            return;
        }
        if (rollup.bucketHourUtc == null || rollup.bucketHourUtc.isBlank()) {
            rollup.bucketHourUtc = SubsystemHealthModels.hourIso(rollup.bucketHourEpochSec);
        }
        lock.writeLock().lock();
        try {
            hotMobileRollups.computeIfAbsent(rollup.deviceUid, k -> new TreeMap<>())
                    .put(rollup.bucketHourEpochSec, rollup);
            dirtyMobileMonths.add(monthKey(rollup.bucketHourEpochSec));
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void upsertHostRollup(HostHourRollup rollup) {
        if (rollup == null) {
            return;
        }
        if (rollup.bucketHourUtc == null || rollup.bucketHourUtc.isBlank()) {
            rollup.bucketHourUtc = SubsystemHealthModels.hourIso(rollup.bucketHourEpochSec);
        }
        lock.writeLock().lock();
        try {
            hotHostRollups.put(rollup.bucketHourEpochSec, rollup);
            dirtyHostMonths.add(monthKey(rollup.bucketHourEpochSec));
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Atomically flushes all dirty monthly {@code .ndjson.gz} shards to disk, merging with any
     * existing on-disk records in the same month so older hours evicted from hot RAM are preserved.
     */
    public void flushDirtyRollups() throws IOException {
        Set<String> laneMonthsToFlush;
        Set<String> mobileMonthsToFlush;
        Set<String> hostMonthsToFlush;
        Map<String, List<LaneHourRollup>> laneSnapshotsByMonth = new HashMap<>();
        Map<String, List<MobileHourRollup>> mobileSnapshotsByMonth = new HashMap<>();
        Map<String, List<HostHourRollup>> hostSnapshotsByMonth = new HashMap<>();

        lock.writeLock().lock();
        try {
            if (dirtyLaneMonths.isEmpty() && dirtyMobileMonths.isEmpty() && dirtyHostMonths.isEmpty()) {
                return;
            }
            laneMonthsToFlush = new HashSet<>(dirtyLaneMonths);
            mobileMonthsToFlush = new HashSet<>(dirtyMobileMonths);
            hostMonthsToFlush = new HashSet<>(dirtyHostMonths);

            for (String m : laneMonthsToFlush) {
                List<LaneHourRollup> list = new ArrayList<>();
                for (TreeMap<Long, LaneHourRollup> series : hotLaneRollups.values()) {
                    for (LaneHourRollup r : series.values()) {
                        if (m.equals(monthKey(r.bucketHourEpochSec))) {
                            list.add(r);
                        }
                    }
                }
                laneSnapshotsByMonth.put(m, list);
            }
            for (String m : mobileMonthsToFlush) {
                List<MobileHourRollup> list = new ArrayList<>();
                for (TreeMap<Long, MobileHourRollup> series : hotMobileRollups.values()) {
                    for (MobileHourRollup r : series.values()) {
                        if (m.equals(monthKey(r.bucketHourEpochSec))) {
                            list.add(r);
                        }
                    }
                }
                mobileSnapshotsByMonth.put(m, list);
            }
            for (String m : hostMonthsToFlush) {
                List<HostHourRollup> list = new ArrayList<>();
                for (HostHourRollup r : hotHostRollups.values()) {
                    if (m.equals(monthKey(r.bucketHourEpochSec))) {
                        list.add(r);
                    }
                }
                hostSnapshotsByMonth.put(m, list);
            }

            dirtyLaneMonths.clear();
            dirtyMobileMonths.clear();
            dirtyHostMonths.clear();
            evictExpiredHotRollupsLocked(clock.instant());
        } finally {
            lock.writeLock().unlock();
        }

        ensureDirectories();

        for (String month : laneMonthsToFlush) {
            Map<String, LaneHourRollup> merged = new LinkedHashMap<>();
            for (LaneHourRollup existing : readShard(lanesRollupDir, month, LaneHourRollup.class)) {
                if (existing != null && existing.laneUid != null) {
                    merged.put(existing.laneUid + "|" + existing.bucketHourEpochSec, existing);
                }
            }
            for (LaneHourRollup live : laneSnapshotsByMonth.getOrDefault(month, List.of())) {
                merged.put(live.laneUid + "|" + live.bucketHourEpochSec, live);
            }
            List<LaneHourRollup> sorted = new ArrayList<>(merged.values());
            sorted.sort(Comparator.comparingLong((LaneHourRollup r) -> r.bucketHourEpochSec)
                    .thenComparing(r -> r.laneUid != null ? r.laneUid : ""));
            writeShardAtomically(lanesRollupDir, month, sorted);
        }

        for (String month : mobileMonthsToFlush) {
            Map<String, MobileHourRollup> merged = new LinkedHashMap<>();
            for (MobileHourRollup existing : readShard(mobileRollupDir, month, MobileHourRollup.class)) {
                if (existing != null && existing.deviceUid != null) {
                    merged.put(existing.deviceUid + "|" + existing.bucketHourEpochSec, existing);
                }
            }
            for (MobileHourRollup live : mobileSnapshotsByMonth.getOrDefault(month, List.of())) {
                merged.put(live.deviceUid + "|" + live.bucketHourEpochSec, live);
            }
            List<MobileHourRollup> sorted = new ArrayList<>(merged.values());
            sorted.sort(Comparator.comparingLong((MobileHourRollup r) -> r.bucketHourEpochSec)
                    .thenComparing(r -> r.deviceUid != null ? r.deviceUid : ""));
            writeShardAtomically(mobileRollupDir, month, sorted);
        }

        for (String month : hostMonthsToFlush) {
            TreeMap<Long, HostHourRollup> merged = new TreeMap<>();
            for (HostHourRollup existing : readShard(hostRollupDir, month, HostHourRollup.class)) {
                if (existing != null) {
                    merged.put(existing.bucketHourEpochSec, existing);
                }
            }
            for (HostHourRollup live : hostSnapshotsByMonth.getOrDefault(month, List.of())) {
                merged.put(live.bucketHourEpochSec, live);
            }
            writeShardAtomically(hostRollupDir, month, merged.values());
        }
    }

    /**
     * Queries lane rollups across {@code [startEpochSec, endEpochSec]} (inclusive), reading hot
     * RAM first and transparently loading older monthly shards from disk when {@code startEpochSec}
     * precedes the hot RAM ring cutoff.
     */
    public Map<String, List<LaneHourRollup>> queryLaneRollups(long startEpochSec, long endEpochSec, String laneUidFilter) {
        lock.readLock().lock();
        Map<String, TreeMap<Long, LaneHourRollup>> result = new LinkedHashMap<>();
        long hotCutoff;
        try {
            hotCutoff = hotRingCutoffEpochSec(clock.instant());
            for (Map.Entry<String, TreeMap<Long, LaneHourRollup>> entry : hotLaneRollups.entrySet()) {
                String uid = entry.getKey();
                if (laneUidFilter != null && !laneUidFilter.equals(uid)) {
                    continue;
                }
                var sub = entry.getValue().subMap(startEpochSec, true, endEpochSec, true);
                if (!sub.isEmpty()) {
                    result.computeIfAbsent(uid, k -> new TreeMap<>()).putAll(sub);
                }
            }
        } finally {
            lock.readLock().unlock();
        }

        if (startEpochSec < hotCutoff) {
            Set<String> coldMonths = monthsCoveringRange(startEpochSec, Math.min(endEpochSec, hotCutoff));
            for (String month : coldMonths) {
                for (LaneHourRollup r : readShard(lanesRollupDir, month, LaneHourRollup.class)) {
                    if (r == null || r.laneUid == null) {
                        continue;
                    }
                    if (laneUidFilter != null && !laneUidFilter.equals(r.laneUid)) {
                        continue;
                    }
                    if (r.bucketHourEpochSec >= startEpochSec && r.bucketHourEpochSec <= endEpochSec) {
                        result.computeIfAbsent(r.laneUid, k -> new TreeMap<>())
                                .putIfAbsent(r.bucketHourEpochSec, r);
                    }
                }
            }
        }

        Map<String, List<LaneHourRollup>> out = new LinkedHashMap<>(result.size());
        for (Map.Entry<String, TreeMap<Long, LaneHourRollup>> entry : result.entrySet()) {
            out.put(entry.getKey(), new ArrayList<>(entry.getValue().values()));
        }
        return out;
    }

    public Map<String, List<MobileHourRollup>> queryMobileRollups(long startEpochSec, long endEpochSec, String deviceUidFilter) {
        lock.readLock().lock();
        Map<String, TreeMap<Long, MobileHourRollup>> result = new LinkedHashMap<>();
        long hotCutoff;
        try {
            hotCutoff = hotRingCutoffEpochSec(clock.instant());
            for (Map.Entry<String, TreeMap<Long, MobileHourRollup>> entry : hotMobileRollups.entrySet()) {
                String uid = entry.getKey();
                if (deviceUidFilter != null && !deviceUidFilter.equals(uid)) {
                    continue;
                }
                var sub = entry.getValue().subMap(startEpochSec, true, endEpochSec, true);
                if (!sub.isEmpty()) {
                    result.computeIfAbsent(uid, k -> new TreeMap<>()).putAll(sub);
                }
            }
        } finally {
            lock.readLock().unlock();
        }

        if (startEpochSec < hotCutoff) {
            Set<String> coldMonths = monthsCoveringRange(startEpochSec, Math.min(endEpochSec, hotCutoff));
            for (String month : coldMonths) {
                for (MobileHourRollup r : readShard(mobileRollupDir, month, MobileHourRollup.class)) {
                    if (r == null || r.deviceUid == null) {
                        continue;
                    }
                    if (deviceUidFilter != null && !deviceUidFilter.equals(r.deviceUid)) {
                        continue;
                    }
                    if (r.bucketHourEpochSec >= startEpochSec && r.bucketHourEpochSec <= endEpochSec) {
                        result.computeIfAbsent(r.deviceUid, k -> new TreeMap<>())
                                .putIfAbsent(r.bucketHourEpochSec, r);
                    }
                }
            }
        }

        Map<String, List<MobileHourRollup>> out = new LinkedHashMap<>(result.size());
        for (Map.Entry<String, TreeMap<Long, MobileHourRollup>> entry : result.entrySet()) {
            out.put(entry.getKey(), new ArrayList<>(entry.getValue().values()));
        }
        return out;
    }

    public List<HostHourRollup> queryHostRollups(long startEpochSec, long endEpochSec) {
        lock.readLock().lock();
        TreeMap<Long, HostHourRollup> result = new TreeMap<>();
        long hotCutoff;
        try {
            hotCutoff = hotRingCutoffEpochSec(clock.instant());
            result.putAll(hotHostRollups.subMap(startEpochSec, true, endEpochSec, true));
        } finally {
            lock.readLock().unlock();
        }

        if (startEpochSec < hotCutoff) {
            Set<String> coldMonths = monthsCoveringRange(startEpochSec, Math.min(endEpochSec, hotCutoff));
            for (String month : coldMonths) {
                for (HostHourRollup r : readShard(hostRollupDir, month, HostHourRollup.class)) {
                    if (r != null && r.bucketHourEpochSec >= startEpochSec && r.bucketHourEpochSec <= endEpochSec) {
                        result.putIfAbsent(r.bucketHourEpochSec, r);
                    }
                }
            }
        }
        return new ArrayList<>(result.values());
    }

    public Map<String, DiagnosticIndicator> snapshotIndicatorsByKey() {
        lock.readLock().lock();
        try {
            return new LinkedHashMap<>(indicatorsByKey);
        } finally {
            lock.readLock().unlock();
        }
    }

    public DiagnosticIndicator findIndicatorById(String indicatorId) {
        if (indicatorId == null || indicatorId.isBlank()) {
            return null;
        }
        lock.readLock().lock();
        try {
            for (DiagnosticIndicator ind : indicatorsByKey.values()) {
                if (indicatorId.equals(ind.indicatorId)) {
                    return ind;
                }
            }
            return null;
        } finally {
            lock.readLock().unlock();
        }
    }

    public void saveIndicators(Collection<DiagnosticIndicator> updated) throws IOException {
        PersistedIndicatorsFile payload = new PersistedIndicatorsFile();
        payload.updatedAt = clock.instant().toString();
        boolean hadExisting;
        lock.writeLock().lock();
        try {
            hadExisting = !indicatorsByKey.isEmpty() || Files.exists(indicatorsFile, LinkOption.NOFOLLOW_LINKS);
            indicatorsByKey.clear();
            if (updated != null) {
                for (DiagnosticIndicator ind : updated) {
                    if (ind != null && ind.dtcCode != null && ind.targetUid != null) {
                        indicatorsByKey.put(ind.key(), ind);
                        if (indicatorsByKey.size() >= MAX_INDICATORS) {
                            break;
                        }
                    }
                }
            }
            payload.indicators.addAll(indicatorsByKey.values());
        } finally {
            lock.writeLock().unlock();
        }
        if (payload.indicators.isEmpty() && !hadExisting) {
            return;
        }
        writeJsonAtomically(indicatorsFile, payload);
    }

    public List<ServiceAnnotation> listAnnotations() {
        lock.readLock().lock();
        try {
            return new ArrayList<>(annotations);
        } finally {
            lock.readLock().unlock();
        }
    }

    public ServiceAnnotation addAnnotation(ServiceAnnotation annotation) throws IOException {
        Objects.requireNonNull(annotation, "annotation");
        PersistedAnnotationsFile payload = new PersistedAnnotationsFile();
        payload.updatedAt = clock.instant().toString();
        lock.writeLock().lock();
        try {
            annotations.add(annotation);
            sortAnnotationsNewestFirst();
            while (annotations.size() > MAX_ANNOTATIONS) {
                annotations.remove(annotations.size() - 1);
            }
            payload.annotations.addAll(annotations);
        } finally {
            lock.writeLock().unlock();
        }
        writeJsonAtomically(annotationsFile, payload);
        return annotation;
    }

    private void sortAnnotationsNewestFirst() {
        annotations.sort(Comparator.comparing(
                (ServiceAnnotation a) -> a.serviceTimeUtc != null ? a.serviceTimeUtc : "",
                Comparator.reverseOrder()
        ));
    }

    public int hotLaneBucketCount() {
        lock.readLock().lock();
        try {
            int total = 0;
            for (TreeMap<Long, LaneHourRollup> map : hotLaneRollups.values()) {
                total += map.size();
            }
            return total;
        } finally {
            lock.readLock().unlock();
        }
    }

    private long hotRingCutoffEpochSec(Instant now) {
        return now.getEpochSecond() - ((long) hotRingDays * 86_400L);
    }

    private void evictExpiredHotRollupsLocked(Instant now) {
        long cutoff = hotRingCutoffEpochSec(now);
        for (TreeMap<Long, LaneHourRollup> series : hotLaneRollups.values()) {
            series.headMap(cutoff, false).clear();
        }
        for (TreeMap<Long, MobileHourRollup> series : hotMobileRollups.values()) {
            series.headMap(cutoff, false).clear();
        }
        hotHostRollups.headMap(cutoff, false).clear();
    }

    static Set<String> monthsCoveringRange(long startEpochSec, long endEpochSec) {
        long s = Math.min(startEpochSec, endEpochSec);
        long e = Math.max(startEpochSec, endEpochSec);
        YearMonth startYm = YearMonth.from(Instant.ofEpochSecond(s).atZone(ZoneOffset.UTC));
        YearMonth endYm = YearMonth.from(Instant.ofEpochSecond(e).atZone(ZoneOffset.UTC));
        Set<String> months = new java.util.LinkedHashSet<>();
        YearMonth cur = startYm;
        int guard = 0;
        while (!cur.isAfter(endYm) && guard++ < 240) {
            months.add(cur.toString());
            cur = cur.plusMonths(1);
        }
        return months;
    }

    private <T> List<T> readShard(Path dir, String monthKey, Class<T> clazz) {
        if (monthKey == null || !SHARD_KEY_PATTERN.matcher(monthKey).matches()) {
            return List.of();
        }
        Path shardFile = dir.resolve(monthKey + SHARD_EXT);
        if (Files.isSymbolicLink(shardFile) || !Files.isRegularFile(shardFile, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<T> items = new ArrayList<>();
        try (var in = new GZIPInputStream(new BufferedInputStream(
                Files.newInputStream(shardFile, LinkOption.NOFOLLOW_LINKS)));
             var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    T parsed = GSON.fromJson(line, clazz);
                    if (parsed != null) {
                        items.add(parsed);
                    }
                } catch (Exception ignored) {
                    // Skip malformed single line without discarding remaining monthly records.
                }
            }
        } catch (IOException e) {
            logger.warn("Ignoring unreadable subsystem health shard {}: {}", shardFile, e.getMessage());
        }
        return items;
    }

    private void writeShardAtomically(Path dir, String monthKey, Collection<?> records) throws IOException {
        if (monthKey == null || !SHARD_KEY_PATTERN.matcher(monthKey).matches()) {
            throw new IllegalArgumentException("Invalid monthly shard key: " + monthKey);
        }
        Files.createDirectories(dir);
        Path target = dir.resolve(monthKey + SHARD_EXT);
        Path temp = dir.resolve(monthKey + SHARD_EXT + ".partial-" + UUID.randomUUID());
        try {
            try (var rawOut = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                 var gzOut = new GZIPOutputStream(new BufferedOutputStream(rawOut, 32_768));
                 var writer = new BufferedWriter(new OutputStreamWriter(gzOut, StandardCharsets.UTF_8))) {
                setOwnerReadWritePermissions(temp);
                for (Object rec : records) {
                    writer.write(GSON.toJson(rec));
                    writer.write('\n');
                }
                writer.flush();
                gzOut.finish();
            }
            moveAtomically(temp, target);
            setOwnerReadWritePermissions(target);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
        }
    }

    private void writeJsonAtomically(Path target, Object payload) throws IOException {
        Files.createDirectories(target.getParent());
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        Path temp = target.getParent().resolve(target.getFileName().toString() + ".partial-" + UUID.randomUUID());
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                setOwnerReadWritePermissions(temp);
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    channel.write(buf);
                }
                channel.force(true);
            }
            moveAtomically(temp, target);
            setOwnerReadWritePermissions(target);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
        }
    }

    private String readBoundedRegularFileUtf8(Path path, long maxBytes) {
        if (path == null || Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            long size = Files.size(path);
            if (size <= 0L || size > maxBytes) {
                return null;
            }
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            logger.warn("Unable to read state file {}: {}", path, e.getMessage());
            return null;
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void setOwnerReadWritePermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path, OWNER_RW_PERMISSIONS);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystems (e.g., Windows NTFS) manage ACLs separately.
        }
    }
}
