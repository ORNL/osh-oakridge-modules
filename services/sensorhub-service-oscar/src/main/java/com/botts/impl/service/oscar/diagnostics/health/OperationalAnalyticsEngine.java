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

import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.BackfillStatus;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.LaneHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.LaneMonthOperationalSummary;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Instant multi-year operational analytics engine backed exclusively by OSCAR's bounded hourly
 * rollup shards and immutable closed-month summary cache ({@code operational-analytics-cache.v1.json.gz}).
 *
 * <ul>
 *   <li>Zero DuckDB sessions, zero PostgreSQL queries, {@code O(1)} heap memory up to 10 years
 *       (120 months, 1..3650 days).</li>
 *   <li>Computes throughput, exclusive Gamma/Neutron/Gamma+Neutron alarm totals and rates, RPM and
 *       camera uptime SLAs (3-decimal precision), 24x7 UTC shift heatmap, speed distribution
 *       (1..100 kph strictly excluding {@code > 100 kph} photo-beam artifacts), and exact-with-fallback
 *       {@code > 8 kph} speed compliance.</li>
 * </ul>
 */
public final class OperationalAnalyticsEngine {

    public static final int SCHEMA_VERSION = 1;
    public static final int DEFAULT_WINDOW_DAYS = 365;
    public static final int MIN_WINDOW_DAYS = 1;
    public static final int MAX_WINDOW_DAYS = 3650;
    public static final int AUTO_DAILY_MAX_DAYS = 90;

    public static final String GRANULARITY_AUTO = "auto";
    public static final String GRANULARITY_DAILY = "daily";
    public static final String GRANULARITY_MONTHLY = "monthly";

    public static final String SPEED_METHOD_EXACT = "EXACT_SAMPLE_COUNT";
    public static final String SPEED_METHOD_MODAL = "HOURLY_MODAL_ESTIMATE";
    public static final String SPEED_METHOD_MIXED = "MIXED";

    public static final List<String> DAY_LABELS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");

    private OperationalAnalyticsEngine() {
    }

    public record SiteSummary(
            long totalOccupancies,
            long gammaAlarms,
            long neutronAlarms,
            long gammaNeutronAlarms,
            long totalAlarms,
            double alarmRatePct,
            double gammaAlarmRatePct,
            double neutronAlarmRatePct,
            double rpmUptimePct,
            double cameraUptimePct,
            long rpmDisconnects,
            long cameraDisconnects,
            long observedLaneHours,
            long speedSamplesValid,
            long speedArtifactsExcludedGt100,
            long speedMissingOrZero,
            long speedAbove8KphCount,
            double speedAbove8KphPct,
            String speedComplianceMethod,
            Integer modalSpeedKph
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("totalOccupancies", totalOccupancies);
            m.put("gammaAlarms", gammaAlarms);
            m.put("neutronAlarms", neutronAlarms);
            m.put("gammaNeutronAlarms", gammaNeutronAlarms);
            m.put("totalAlarms", totalAlarms);
            m.put("alarmRatePct", alarmRatePct);
            m.put("gammaAlarmRatePct", gammaAlarmRatePct);
            m.put("neutronAlarmRatePct", neutronAlarmRatePct);
            m.put("rpmUptimePct", rpmUptimePct);
            m.put("cameraUptimePct", cameraUptimePct);
            m.put("rpmDisconnects", rpmDisconnects);
            m.put("cameraDisconnects", cameraDisconnects);
            m.put("observedLaneHours", observedLaneHours);
            m.put("speedSamplesValid", speedSamplesValid);
            m.put("speedArtifactsExcludedGt100", speedArtifactsExcludedGt100);
            m.put("speedMissingOrZero", speedMissingOrZero);
            m.put("speedAbove8KphCount", speedAbove8KphCount);
            m.put("speedAbove8KphPct", speedAbove8KphPct);
            m.put("speedComplianceMethod", speedComplianceMethod);
            m.put("modalSpeedKph", modalSpeedKph);
            return m;
        }
    }

    public record SeriesBucket(
            String bucketKey,
            String bucketStartUtc,
            long occupancies,
            long gammaAlarms,
            long neutronAlarms,
            long gammaNeutronAlarms,
            long totalAlarms,
            double alarmRatePct,
            double rpmUptimePct,
            double cameraUptimePct,
            double speedAbove8KphPct,
            Integer modalSpeedKph
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bucketKey", bucketKey);
            m.put("bucketStartUtc", bucketStartUtc);
            m.put("occupancies", occupancies);
            m.put("gammaAlarms", gammaAlarms);
            m.put("neutronAlarms", neutronAlarms);
            m.put("gammaNeutronAlarms", gammaNeutronAlarms);
            m.put("totalAlarms", totalAlarms);
            m.put("alarmRatePct", alarmRatePct);
            m.put("rpmUptimePct", rpmUptimePct);
            m.put("cameraUptimePct", cameraUptimePct);
            m.put("speedAbove8KphPct", speedAbove8KphPct);
            m.put("modalSpeedKph", modalSpeedKph);
            return m;
        }
    }

    public record ShiftHeatmap(
            String timezone,
            List<String> days,
            long[][] occupanciesByDayHour,
            long[][] alarmsByDayHour,
            String peakDay,
            Integer peakHour,
            long peakHourOccupancies
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("timezone", timezone);
            m.put("days", days);
            m.put("occupanciesByDayHour", toMatrixList(occupanciesByDayHour));
            m.put("alarmsByDayHour", toMatrixList(alarmsByDayHour));
            m.put("peakDay", peakDay);
            m.put("peakHour", peakHour);
            m.put("peakHourOccupancies", peakHourOccupancies);
            return m;
        }

        private static List<List<Long>> toMatrixList(long[][] grid) {
            List<List<Long>> rows = new ArrayList<>(7);
            for (int d = 0; d < 7; d++) {
                List<Long> row = new ArrayList<>(24);
                for (int h = 0; h < 24; h++) {
                    row.add(grid != null && d < grid.length && h < grid[d].length ? grid[d][h] : 0L);
                }
                rows.add(row);
            }
            return rows;
        }
    }

    public record SpeedBin(int speedKph, long sampleCount) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("speedKph", speedKph);
            m.put("sampleCount", sampleCount);
            return m;
        }
    }

    public record LaneSlaRow(
            String laneUid,
            String laneLabel,
            String equipmentFamily,
            long observedHours,
            long occupancies,
            long gammaAlarms,
            long neutronAlarms,
            long gammaNeutronAlarms,
            double alarmRatePct,
            double rpmUptimePct,
            double cameraUptimePct,
            long rpmOfflineSeconds,
            long cameraOfflineSeconds,
            long rpmDisconnects,
            long cameraDisconnects,
            long speedSamplesValid,
            double speedAbove8KphPct,
            long speedArtifactsExcludedGt100,
            Integer modalSpeedKph
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("laneUid", laneUid);
            m.put("laneLabel", laneLabel);
            m.put("equipmentFamily", equipmentFamily);
            m.put("observedHours", observedHours);
            m.put("occupancies", occupancies);
            m.put("gammaAlarms", gammaAlarms);
            m.put("neutronAlarms", neutronAlarms);
            m.put("gammaNeutronAlarms", gammaNeutronAlarms);
            m.put("alarmRatePct", alarmRatePct);
            m.put("rpmUptimePct", rpmUptimePct);
            m.put("cameraUptimePct", cameraUptimePct);
            m.put("rpmOfflineSeconds", rpmOfflineSeconds);
            m.put("cameraOfflineSeconds", cameraOfflineSeconds);
            m.put("rpmDisconnects", rpmDisconnects);
            m.put("cameraDisconnects", cameraDisconnects);
            m.put("speedSamplesValid", speedSamplesValid);
            m.put("speedAbove8KphPct", speedAbove8KphPct);
            m.put("speedArtifactsExcludedGt100", speedArtifactsExcludedGt100);
            m.put("modalSpeedKph", modalSpeedKph);
            return m;
        }
    }

    public record OperationalAnalyticsSnapshot(
            int schemaVersion,
            Instant generatedAt,
            Instant windowStartUtc,
            Instant windowEndUtc,
            int windowDays,
            String granularity,
            int monthsCovered,
            int laneCount,
            SiteSummary siteSummary,
            List<SeriesBucket> series,
            ShiftHeatmap shiftHeatmap,
            List<SpeedBin> speedDistribution,
            List<LaneSlaRow> lanes,
            BackfillStatus backfill
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("schemaVersion", schemaVersion);
            m.put("generatedAt", generatedAt.toString());
            m.put("windowStartUtc", windowStartUtc.toString());
            m.put("windowEndUtc", windowEndUtc.toString());
            m.put("windowDays", windowDays);
            m.put("granularity", granularity);
            m.put("monthsCovered", monthsCovered);
            m.put("laneCount", laneCount);
            m.put("siteSummary", siteSummary.toMap());
            List<Map<String, Object>> seriesMaps = new ArrayList<>(series.size());
            for (SeriesBucket b : series) {
                seriesMaps.add(b.toMap());
            }
            m.put("series", seriesMaps);
            m.put("shiftHeatmap", shiftHeatmap.toMap());
            List<Map<String, Object>> speedMaps = new ArrayList<>(speedDistribution.size());
            for (SpeedBin sb : speedDistribution) {
                speedMaps.add(sb.toMap());
            }
            m.put("speedDistribution", speedMaps);
            List<Map<String, Object>> laneMaps = new ArrayList<>(lanes.size());
            for (LaneSlaRow row : lanes) {
                laneMaps.add(row.toMap());
            }
            m.put("lanes", laneMaps);
            m.put("backfill", (backfill != null ? backfill : new BackfillStatus()).toMap());
            return m;
        }
    }

    private static final class AggregateAcc {
        String laneUid;
        String laneLabel;
        String equipmentFamily = "GENERIC_RPM";

        long observedHours;
        long occupancies;
        long gammaAlarms;
        long neutronAlarms;
        long gammaNeutronAlarms;
        long rpmOfflineSeconds;
        long cameraOfflineSeconds;
        long rpmDisconnects;
        long cameraDisconnects;
        long speedSamplesValid;
        long speedArtifactsExcludedGt100;
        long speedMissingOrZero;
        long speedAbove8Exact;
        long speedLegacyFallbackAbove8;
        long speedModalAbove8All;
        long speedExactBuckets;
        long speedLegacyFallbackBuckets;
        final long[] speedHistogram = new long[101]; // 1..100 kph

        void addHour(LaneHourRollup r) {
            if (r == null) {
                return;
            }
            if (r.laneUid != null && !r.laneUid.isBlank()) {
                this.laneUid = r.laneUid;
            }
            if (r.laneLabel != null && !r.laneLabel.isBlank()) {
                this.laneLabel = r.laneLabel.trim();
            }
            if (r.equipmentFamily != null && !r.equipmentFamily.isBlank()) {
                this.equipmentFamily = r.equipmentFamily.trim();
            }

            observedHours++;
            occupancies += Math.max(0, r.occupancyCount);

            int[] decomposed = decomposeAlarms(r);
            gammaAlarms += decomposed[0];
            neutronAlarms += decomposed[1];
            gammaNeutronAlarms += decomposed[2];

            rpmOfflineSeconds += Math.max(0, Math.min(3600, r.rpmOfflineSeconds));
            cameraOfflineSeconds += Math.max(0, Math.min(3600, r.cameraOfflineSeconds));
            rpmDisconnects += Math.max(0, r.rpmDisconnectCount);
            cameraDisconnects += Math.max(0, r.cameraDisconnectCount);

            int validSamples = Math.max(0, r.speedSampleCount);
            speedSamplesValid += validSamples;
            speedArtifactsExcludedGt100 += Math.max(0, r.speedArtifactGt100Count);
            speedMissingOrZero += Math.max(0, r.speedMissingOrZero);

            boolean modalValid = r.speedModeKph != null
                    && Double.isFinite(r.speedModeKph)
                    && r.speedModeKph > 0.0
                    && r.speedModeKph <= 100.0;
            boolean modalAbove8 = modalValid && r.speedModeKph > 8.0;
            if (modalValid && validSamples > 0) {
                int bin = Math.max(1, Math.min(100, (int) Math.round(r.speedModeKph)));
                speedHistogram[bin] += validSamples;
            }
            if (modalAbove8 && validSamples > 0) {
                speedModalAbove8All += validSamples;
            }
            if (validSamples > 0) {
                int exactAbove8 = Math.max(0, Math.min(validSamples, r.speedAbove8KphCount));
                if (exactAbove8 > 0) {
                    speedAbove8Exact += exactAbove8;
                    speedExactBuckets++;
                } else if (modalAbove8) {
                    speedLegacyFallbackAbove8 += validSamples;
                    speedLegacyFallbackBuckets++;
                }
            }
        }

        void addMonthSummary(LaneMonthOperationalSummary s) {
            if (s == null) {
                return;
            }
            if (s.laneUid() != null && !s.laneUid().isBlank()) {
                this.laneUid = s.laneUid();
            }
            if (s.laneLabel() != null && !s.laneLabel().isBlank()) {
                this.laneLabel = s.laneLabel().trim();
            }
            if (s.equipmentFamily() != null && !s.equipmentFamily().isBlank()) {
                this.equipmentFamily = s.equipmentFamily().trim();
            }

            observedHours += Math.max(0, s.hourCount());
            occupancies += Math.max(0, s.occupancyCount());
            gammaAlarms += Math.max(0, s.gammaAlarmCount());
            neutronAlarms += Math.max(0, s.neutronAlarmCount());
            gammaNeutronAlarms += Math.max(0, s.gammaAndNeutronAlarmCount());
            rpmOfflineSeconds += Math.max(0L, s.rpmOfflineSeconds());
            cameraOfflineSeconds += Math.max(0L, s.cameraOfflineSeconds());
            rpmDisconnects += Math.max(0, s.rpmDisconnectCount());
            cameraDisconnects += Math.max(0, s.cameraDisconnectCount());

            speedSamplesValid += Math.max(0, s.speedSampleCount());
            speedArtifactsExcludedGt100 += Math.max(0, s.speedArtifactGt100Count());
            speedMissingOrZero += Math.max(0, s.speedMissingOrZero());
            speedAbove8Exact += Math.max(0, s.speedAbove8KphCount());
            speedModalAbove8All += Math.max(0, s.speedModalAbove8KphSampleCount());

            int legacyCount = Math.max(0, s.speedLegacyFallbackAbove8KphCount());
            int exactBuckets = Math.max(0, s.speedExactBucketCount());
            int legacyBuckets = Math.max(0, s.speedLegacyFallbackBucketCount());
            // Support externally-constructed summaries where only speedModalAbove8KphSampleCount was set
            if (legacyCount == 0 && legacyBuckets == 0
                    && s.speedAbove8KphCount() == 0 && s.speedModalAbove8KphSampleCount() > 0) {
                legacyCount = s.speedModalAbove8KphSampleCount();
                legacyBuckets = Math.max(1, s.hourCount());
            }
            speedLegacyFallbackAbove8 += legacyCount;
            speedExactBuckets += exactBuckets;
            speedLegacyFallbackBuckets += legacyBuckets;

            if (s.speedModeHistogram() != null) {
                for (Map.Entry<Integer, Integer> e : s.speedModeHistogram().entrySet()) {
                    Integer kph = e.getKey();
                    Integer cnt = e.getValue();
                    if (kph != null && cnt != null && kph >= 1 && kph <= 100 && cnt > 0) {
                        speedHistogram[kph] += cnt;
                    }
                }
            }
        }

        long totalAlarms() {
            return gammaAlarms + neutronAlarms + gammaNeutronAlarms;
        }

        long effectiveSpeedAbove8Count() {
            return Math.min(speedSamplesValid, speedAbove8Exact + speedLegacyFallbackAbove8);
        }

        String speedComplianceMethod() {
            boolean hasLegacy = speedLegacyFallbackBuckets > 0L || speedLegacyFallbackAbove8 > 0L;
            boolean hasExact = speedExactBuckets > 0L || speedAbove8Exact > 0L;
            if (!hasLegacy) {
                return SPEED_METHOD_EXACT;
            }
            if (hasExact) {
                return SPEED_METHOD_MIXED;
            }
            return SPEED_METHOD_MODAL;
        }

        double speedAbove8Pct() {
            if (speedSamplesValid <= 0L) {
                return 0.0;
            }
            return SubsystemHealthModels.round2((100.0 * effectiveSpeedAbove8Count()) / (double) speedSamplesValid);
        }

        double alarmRatePct() {
            if (occupancies <= 0L) {
                return 0.0;
            }
            return SubsystemHealthModels.round3((100.0 * totalAlarms()) / (double) occupancies);
        }

        double gammaAlarmRatePct() {
            if (occupancies <= 0L) {
                return 0.0;
            }
            return SubsystemHealthModels.round3((100.0 * (gammaAlarms + gammaNeutronAlarms)) / (double) occupancies);
        }

        double neutronAlarmRatePct() {
            if (occupancies <= 0L) {
                return 0.0;
            }
            return SubsystemHealthModels.round3((100.0 * (neutronAlarms + gammaNeutronAlarms)) / (double) occupancies);
        }

        double rpmUptimePct() {
            return computeUptimePct(observedHours, rpmOfflineSeconds);
        }

        double cameraUptimePct() {
            return computeUptimePct(observedHours, cameraOfflineSeconds);
        }

        Integer modalSpeedKph() {
            int bestBin = -1;
            long bestCount = 0L;
            for (int kph = 1; kph <= 100; kph++) {
                if (speedHistogram[kph] > bestCount) {
                    bestCount = speedHistogram[kph];
                    bestBin = kph;
                }
            }
            return bestBin > 0 ? bestBin : null;
        }
    }

    /**
     * Summarizes a single UTC calendar month of lane hourly rollups into compact immutable
     * {@link LaneMonthOperationalSummary} entries (one per lane), suitable for caching in
     * {@code operational-analytics-cache.v1.json.gz}.
     */
    public static Map<String, LaneMonthOperationalSummary> summarizeLaneMonth(
            String monthKey,
            Map<String, List<LaneHourRollup>> rollupsByLane
    ) {
        if (monthKey == null || rollupsByLane == null || rollupsByLane.isEmpty()) {
            return Map.of();
        }
        Map<String, LaneMonthOperationalSummary> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<LaneHourRollup>> entry : rollupsByLane.entrySet()) {
            String laneUid = entry.getKey();
            List<LaneHourRollup> rawList = entry.getValue();
            if (laneUid == null || laneUid.isBlank() || rawList == null || rawList.isEmpty()) {
                continue;
            }
            // Deduplicate by bucketHourEpochSec
            TreeMap<Long, LaneHourRollup> byHour = new TreeMap<>();
            for (LaneHourRollup r : rawList) {
                if (r != null) {
                    byHour.put(r.bucketHourEpochSec, r);
                }
            }
            if (byHour.isEmpty()) {
                continue;
            }

            String laneLabel = laneUid;
            String equipmentFamily = "GENERIC_RPM";
            int hourCount = 0;
            int occupancyCount = 0;
            int gammaAlarmCount = 0;
            int neutronAlarmCount = 0;
            int gammaAndNeutronAlarmCount = 0;
            int ghostOccupancyLt1s = 0;
            int gammaHighCount = 0;
            int gammaLowCount = 0;
            int neutronHighCount = 0;
            int tamperTransitionCount = 0;
            long rpmOfflineSeconds = 0L;
            long cameraOfflineSeconds = 0L;
            int rpmDisconnectCount = 0;
            int cameraDisconnectCount = 0;
            int speedSampleCount = 0;
            int speedMissingOrZero = 0;
            int speedArtifactGt100Count = 0;
            int speedAbove8KphCount = 0;
            int speedModalAbove8KphSampleCount = 0;
            int speedLegacyFallbackAbove8KphCount = 0;
            int speedExactBucketCount = 0;
            int speedLegacyFallbackBucketCount = 0;
            int[] speedHist = new int[101];
            int[] dowHourOcc = new int[168];
            int[] dowHourAlarms = new int[168];

            for (LaneHourRollup r : byHour.values()) {
                if (r.laneLabel != null && !r.laneLabel.isBlank()) {
                    laneLabel = r.laneLabel.trim();
                }
                if (r.equipmentFamily != null && !r.equipmentFamily.isBlank()) {
                    equipmentFamily = r.equipmentFamily.trim();
                }
                hourCount++;
                int occ = Math.max(0, r.occupancyCount);
                occupancyCount += occ;

                int[] decomposed = decomposeAlarms(r);
                gammaAlarmCount += decomposed[0];
                neutronAlarmCount += decomposed[1];
                gammaAndNeutronAlarmCount += decomposed[2];
                int hourTotalAlarms = decomposed[0] + decomposed[1] + decomposed[2];

                ghostOccupancyLt1s += Math.max(0, r.ghostOccupancyLt1s);
                gammaHighCount += Math.max(0, r.gammaHighCount);
                gammaLowCount += Math.max(0, r.gammaLowCount);
                neutronHighCount += Math.max(0, r.neutronHighCount);
                tamperTransitionCount += Math.max(0, r.tamperTransitionCount);

                rpmOfflineSeconds += Math.max(0, Math.min(3600, r.rpmOfflineSeconds));
                cameraOfflineSeconds += Math.max(0, Math.min(3600, r.cameraOfflineSeconds));
                rpmDisconnectCount += Math.max(0, r.rpmDisconnectCount);
                cameraDisconnectCount += Math.max(0, r.cameraDisconnectCount);

                int validSpeeds = Math.max(0, r.speedSampleCount);
                speedSampleCount += validSpeeds;
                speedMissingOrZero += Math.max(0, r.speedMissingOrZero);
                speedArtifactGt100Count += Math.max(0, r.speedArtifactGt100Count);

                boolean modalValid = r.speedModeKph != null
                        && Double.isFinite(r.speedModeKph)
                        && r.speedModeKph > 0.0
                        && r.speedModeKph <= 100.0;
                boolean modalAbove8 = modalValid && r.speedModeKph > 8.0;
                if (modalValid && validSpeeds > 0) {
                    int bin = Math.max(1, Math.min(100, (int) Math.round(r.speedModeKph)));
                    speedHist[bin] += validSpeeds;
                }
                if (modalAbove8 && validSpeeds > 0) {
                    speedModalAbove8KphSampleCount += validSpeeds;
                }
                if (validSpeeds > 0) {
                    int exactAbove8 = Math.max(0, Math.min(validSpeeds, r.speedAbove8KphCount));
                    if (exactAbove8 > 0) {
                        speedAbove8KphCount += exactAbove8;
                        speedExactBucketCount++;
                    } else if (modalAbove8) {
                        speedLegacyFallbackAbove8KphCount += validSpeeds;
                        speedLegacyFallbackBucketCount++;
                    }
                }

                int dowHourIdx = utcDowHourIndex(r.bucketHourEpochSec);
                dowHourOcc[dowHourIdx] += occ;
                dowHourAlarms[dowHourIdx] += hourTotalAlarms;
            }

            Map<Integer, Integer> sparseHist = new LinkedHashMap<>();
            for (int kph = 1; kph <= 100; kph++) {
                if (speedHist[kph] > 0) {
                    sparseHist.put(kph, speedHist[kph]);
                }
            }

            out.put(laneUid, new LaneMonthOperationalSummary(
                    monthKey,
                    laneUid,
                    laneLabel,
                    equipmentFamily,
                    hourCount,
                    occupancyCount,
                    gammaAlarmCount,
                    neutronAlarmCount,
                    gammaAndNeutronAlarmCount,
                    ghostOccupancyLt1s,
                    gammaHighCount,
                    gammaLowCount,
                    neutronHighCount,
                    tamperTransitionCount,
                    rpmOfflineSeconds,
                    cameraOfflineSeconds,
                    rpmDisconnectCount,
                    cameraDisconnectCount,
                    speedSampleCount,
                    speedMissingOrZero,
                    speedArtifactGt100Count,
                    speedAbove8KphCount,
                    speedModalAbove8KphSampleCount,
                    speedLegacyFallbackAbove8KphCount,
                    speedExactBucketCount,
                    speedLegacyFallbackBucketCount,
                    sparseHist,
                    dowHourOcc,
                    dowHourAlarms
            ));
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * Evaluates operational analytics across {@code [startUtc, endUtc]} (or trailing {@code windowDays}
     * clamped to {@code 1..3650}) using exclusively bounded hourly rollups (for daily granularity) or
     * cached closed-month operational summaries plus the live current month (for monthly granularity).
     */
    public static OperationalAnalyticsSnapshot evaluate(
            SubsystemHealthStore store,
            Instant startUtc,
            Instant endUtc,
            int windowDaysRaw,
            String granularityRaw,
            Set<String> laneFilter,
            BackfillStatus backfillStatus,
            Instant now
    ) {
        Instant effectiveNow = now != null ? now : Instant.now();
        Instant effectiveEnd = endUtc != null ? endUtc : effectiveNow;
        int windowDays;
        Instant effectiveStart;
        if (startUtc != null) {
            if (startUtc.isAfter(effectiveEnd)) {
                throw new IllegalArgumentException("start must not be after end");
            }
            long rawDays = Math.max(1L, (Duration.between(startUtc, effectiveEnd).getSeconds() + 86_399L) / 86_400L);
            if (rawDays > MAX_WINDOW_DAYS) {
                windowDays = MAX_WINDOW_DAYS;
                effectiveStart = effectiveEnd.minus(Duration.ofDays(MAX_WINDOW_DAYS));
            } else {
                windowDays = (int) rawDays;
                effectiveStart = startUtc;
            }
        } else {
            windowDays = clampWindowDays(windowDaysRaw);
            effectiveStart = effectiveEnd.minus(Duration.ofDays(windowDays));
        }

        String effectiveGranularity = resolveGranularity(granularityRaw, windowDays);
        Set<String> normalizedFilter = normalizeLaneFilter(laneFilter);

        if (GRANULARITY_MONTHLY.equals(effectiveGranularity)) {
            return evaluateMonthly(store, effectiveStart, effectiveEnd, windowDays,
                    normalizedFilter, backfillStatus, effectiveNow);
        }
        return evaluateDaily(store, effectiveStart, effectiveEnd, windowDays,
                normalizedFilter, backfillStatus, effectiveNow);
    }

    public static int clampWindowDays(int windowDaysRaw) {
        if (windowDaysRaw <= 0) {
            return DEFAULT_WINDOW_DAYS;
        }
        return Math.max(MIN_WINDOW_DAYS, Math.min(MAX_WINDOW_DAYS, windowDaysRaw));
    }

    public static String resolveGranularity(String granularityRaw, int windowDays) {
        if (granularityRaw == null || granularityRaw.isBlank()
                || GRANULARITY_AUTO.equalsIgnoreCase(granularityRaw.trim())) {
            return windowDays <= AUTO_DAILY_MAX_DAYS ? GRANULARITY_DAILY : GRANULARITY_MONTHLY;
        }
        String norm = granularityRaw.trim().toLowerCase(Locale.ROOT);
        if (GRANULARITY_DAILY.equals(norm) || GRANULARITY_MONTHLY.equals(norm)) {
            return norm;
        }
        throw new IllegalArgumentException("Invalid granularity '" + granularityRaw
                + "' (expected auto, daily, or monthly)");
    }

    private static OperationalAnalyticsSnapshot evaluateMonthly(
            SubsystemHealthStore store,
            Instant startUtc,
            Instant endUtc,
            int windowDays,
            Set<String> laneFilter,
            BackfillStatus backfillStatus,
            Instant generatedAt
    ) {
        YearMonth startYm = YearMonth.from(startUtc.atZone(ZoneOffset.UTC));
        YearMonth endYm = YearMonth.from(endUtc.atZone(ZoneOffset.UTC));

        Map<String, Map<String, LaneMonthOperationalSummary>> byMonth = store != null
                ? store.queryLaneMonthlyOperationalSummaries(startYm, endYm)
                : Map.of();

        AggregateAcc siteAcc = new AggregateAcc();
        TreeMap<String, AggregateAcc> seriesByMonth = new TreeMap<>();
        Map<String, AggregateAcc> byLane = new LinkedHashMap<>();
        long[][] occGrid = new long[7][24];
        long[][] alarmGrid = new long[7][24];
        Set<String> monthsWithData = new LinkedHashSet<>();

        for (Map.Entry<String, Map<String, LaneMonthOperationalSummary>> monthEntry : byMonth.entrySet()) {
            String monthKey = monthEntry.getKey();
            Map<String, LaneMonthOperationalSummary> laneMap = monthEntry.getValue();
            if (laneMap == null || laneMap.isEmpty()) {
                continue;
            }
            for (LaneMonthOperationalSummary s : laneMap.values()) {
                if (s == null || !matchesLaneFilter(laneFilter, s.laneUid(), s.laneLabel())) {
                    continue;
                }
                monthsWithData.add(monthKey);
                siteAcc.addMonthSummary(s);
                seriesByMonth.computeIfAbsent(monthKey, k -> new AggregateAcc()).addMonthSummary(s);
                byLane.computeIfAbsent(s.laneUid(), k -> new AggregateAcc()).addMonthSummary(s);

                int[] mOcc = s.dowHourOccupancies();
                int[] mAlm = s.dowHourAlarms();
                for (int d = 0; d < 7; d++) {
                    int base = d * 24;
                    for (int h = 0; h < 24; h++) {
                        occGrid[d][h] += Math.max(0, mOcc[base + h]);
                        alarmGrid[d][h] += Math.max(0, mAlm[base + h]);
                    }
                }
            }
        }

        List<SeriesBucket> series = new ArrayList<>(seriesByMonth.size());
        for (Map.Entry<String, AggregateAcc> e : seriesByMonth.entrySet()) {
            String mKey = e.getKey();
            AggregateAcc acc = e.getValue();
            String startIso = mKey + "-01T00:00:00Z";
            series.add(toSeriesBucket(mKey, startIso, acc));
        }

        return finalizeSnapshot(
                generatedAt, startUtc, endUtc, windowDays, GRANULARITY_MONTHLY,
                monthsWithData.size(), siteAcc, series, occGrid, alarmGrid, byLane, backfillStatus
        );
    }

    private static OperationalAnalyticsSnapshot evaluateDaily(
            SubsystemHealthStore store,
            Instant startUtc,
            Instant endUtc,
            int windowDays,
            Set<String> laneFilter,
            BackfillStatus backfillStatus,
            Instant generatedAt
    ) {
        long startSec = startUtc.getEpochSecond();
        long endSec = endUtc.getEpochSecond();
        Map<String, List<LaneHourRollup>> allLanes = store != null
                ? store.queryLaneRollups(startSec, endSec, null)
                : Map.of();

        AggregateAcc siteAcc = new AggregateAcc();
        TreeMap<String, AggregateAcc> seriesByDay = new TreeMap<>();
        Map<String, AggregateAcc> byLane = new LinkedHashMap<>();
        long[][] occGrid = new long[7][24];
        long[][] alarmGrid = new long[7][24];
        Set<String> monthsWithData = new LinkedHashSet<>();

        for (Map.Entry<String, List<LaneHourRollup>> entry : allLanes.entrySet()) {
            String laneUid = entry.getKey();
            List<LaneHourRollup> list = entry.getValue();
            if (list == null || list.isEmpty()) {
                continue;
            }
            String latestLabel = list.get(list.size() - 1).laneLabel;
            if (!matchesLaneFilter(laneFilter, laneUid, latestLabel)) {
                continue;
            }
            AggregateAcc laneAcc = byLane.computeIfAbsent(laneUid, k -> new AggregateAcc());
            for (LaneHourRollup r : list) {
                if (r == null || r.bucketHourEpochSec < startSec || r.bucketHourEpochSec > endSec) {
                    continue;
                }
                ZonedDateTime zdt = Instant.ofEpochSecond(r.bucketHourEpochSec).atZone(ZoneOffset.UTC);
                LocalDate day = zdt.toLocalDate();
                String dayKey = day.toString();
                String monthKey = dayKey.substring(0, 7);
                monthsWithData.add(monthKey);

                siteAcc.addHour(r);
                seriesByDay.computeIfAbsent(dayKey, k -> new AggregateAcc()).addHour(r);
                laneAcc.addHour(r);

                int dIdx = zdt.getDayOfWeek().getValue() - 1;
                int hIdx = zdt.getHour();
                occGrid[dIdx][hIdx] += Math.max(0, r.occupancyCount);
                int[] decomposed = decomposeAlarms(r);
                alarmGrid[dIdx][hIdx] += (decomposed[0] + decomposed[1] + decomposed[2]);
            }
        }

        List<SeriesBucket> series = new ArrayList<>(seriesByDay.size());
        for (Map.Entry<String, AggregateAcc> e : seriesByDay.entrySet()) {
            String dayKey = e.getKey();
            AggregateAcc acc = e.getValue();
            series.add(toSeriesBucket(dayKey, dayKey + "T00:00:00Z", acc));
        }

        return finalizeSnapshot(
                generatedAt, startUtc, endUtc, windowDays, GRANULARITY_DAILY,
                monthsWithData.size(), siteAcc, series, occGrid, alarmGrid, byLane, backfillStatus
        );
    }

    private static OperationalAnalyticsSnapshot finalizeSnapshot(
            Instant generatedAt,
            Instant windowStartUtc,
            Instant windowEndUtc,
            int windowDays,
            String granularity,
            int monthsCovered,
            AggregateAcc siteAcc,
            List<SeriesBucket> series,
            long[][] occGrid,
            long[][] alarmGrid,
            Map<String, AggregateAcc> byLane,
            BackfillStatus backfillStatus
    ) {
        SiteSummary siteSummary = new SiteSummary(
                siteAcc.occupancies,
                siteAcc.gammaAlarms,
                siteAcc.neutronAlarms,
                siteAcc.gammaNeutronAlarms,
                siteAcc.totalAlarms(),
                siteAcc.alarmRatePct(),
                siteAcc.gammaAlarmRatePct(),
                siteAcc.neutronAlarmRatePct(),
                siteAcc.rpmUptimePct(),
                siteAcc.cameraUptimePct(),
                siteAcc.rpmDisconnects,
                siteAcc.cameraDisconnects,
                siteAcc.observedHours,
                siteAcc.speedSamplesValid,
                siteAcc.speedArtifactsExcludedGt100,
                siteAcc.speedMissingOrZero,
                siteAcc.effectiveSpeedAbove8Count(),
                siteAcc.speedAbove8Pct(),
                siteAcc.speedComplianceMethod(),
                siteAcc.modalSpeedKph()
        );

        String peakDay = null;
        Integer peakHour = null;
        long peakOcc = 0L;
        for (int d = 0; d < 7; d++) {
            for (int h = 0; h < 24; h++) {
                if (occGrid[d][h] > peakOcc) {
                    peakOcc = occGrid[d][h];
                    peakDay = DAY_LABELS.get(d);
                    peakHour = h;
                }
            }
        }
        ShiftHeatmap heatmap = new ShiftHeatmap("UTC", DAY_LABELS, occGrid, alarmGrid, peakDay, peakHour, peakOcc);

        List<SpeedBin> speedDist = new ArrayList<>();
        for (int kph = 1; kph <= 100; kph++) {
            if (siteAcc.speedHistogram[kph] > 0L) {
                speedDist.add(new SpeedBin(kph, siteAcc.speedHistogram[kph]));
            }
        }

        List<LaneSlaRow> lanes = new ArrayList<>(byLane.size());
        for (Map.Entry<String, AggregateAcc> e : byLane.entrySet()) {
            String uid = e.getKey();
            AggregateAcc la = e.getValue();
            if (la.observedHours <= 0L) {
                continue;
            }
            String label = (la.laneLabel != null && !la.laneLabel.isBlank()) ? la.laneLabel : uid;
            lanes.add(new LaneSlaRow(
                    uid,
                    label,
                    la.equipmentFamily,
                    la.observedHours,
                    la.occupancies,
                    la.gammaAlarms,
                    la.neutronAlarms,
                    la.gammaNeutronAlarms,
                    la.alarmRatePct(),
                    la.rpmUptimePct(),
                    la.cameraUptimePct(),
                    la.rpmOfflineSeconds,
                    la.cameraOfflineSeconds,
                    la.rpmDisconnects,
                    la.cameraDisconnects,
                    la.speedSamplesValid,
                    la.speedAbove8Pct(),
                    la.speedArtifactsExcludedGt100,
                    la.modalSpeedKph()
            ));
        }
        lanes.sort(Comparator.comparing(LaneSlaRow::laneLabel, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(LaneSlaRow::laneUid));

        return new OperationalAnalyticsSnapshot(
                SCHEMA_VERSION,
                generatedAt,
                windowStartUtc,
                windowEndUtc,
                windowDays,
                granularity,
                monthsCovered,
                lanes.size(),
                siteSummary,
                List.copyOf(series),
                heatmap,
                List.copyOf(speedDist),
                List.copyOf(lanes),
                backfillStatus != null ? backfillStatus.copy() : new BackfillStatus()
        );
    }

    private static SeriesBucket toSeriesBucket(String bucketKey, String bucketStartUtc, AggregateAcc acc) {
        return new SeriesBucket(
                bucketKey,
                bucketStartUtc,
                acc.occupancies,
                acc.gammaAlarms,
                acc.neutronAlarms,
                acc.gammaNeutronAlarms,
                acc.totalAlarms(),
                acc.alarmRatePct(),
                acc.rpmUptimePct(),
                acc.cameraUptimePct(),
                acc.speedAbove8Pct(),
                acc.modalSpeedKph()
        );
    }

    static double computeUptimePct(long observedLaneHours, long offlineSeconds) {
        if (observedLaneHours <= 0L) {
            return 100.0;
        }
        double denom = (double) observedLaneHours * 3600.0;
        double pct = 100.0 * (1.0 - ((double) Math.max(0L, offlineSeconds) / denom));
        double clamped = Math.max(0.0, Math.min(100.0, pct));
        return SubsystemHealthModels.round3(clamped);
    }

    /**
     * Decomposes {@link LaneHourRollup} alarm counts into mutually exclusive
     * {@code [gammaOnly, neutronOnly, gammaAndNeutron]} counts so {@code totalAlarms == gamma + neutron + gammaNeutron}
     * without double-counting dual alarms.
     */
    static int[] decomposeAlarms(LaneHourRollup r) {
        int rawG = Math.max(0, r.gammaAlarmCount);
        int rawN = Math.max(0, r.neutronAlarmCount);
        int rawGN = Math.max(0, r.gammaAndNeutronAlarmCount);
        if (rawGN > 0 && rawG >= rawGN && rawN >= rawGN) {
            return new int[]{rawG - rawGN, rawN - rawGN, rawGN};
        }
        return new int[]{rawG, rawN, rawGN};
    }

    private static int utcDowHourIndex(long bucketHourEpochSec) {
        ZonedDateTime zdt = Instant.ofEpochSecond(bucketHourEpochSec).atZone(ZoneOffset.UTC);
        int dow = zdt.getDayOfWeek().getValue() - 1; // Mon=0 .. Sun=6
        int hr = zdt.getHour();                      // 0 .. 23
        return (dow * 24) + hr;
    }

    private static Set<String> normalizeLaneFilter(Set<String> laneFilter) {
        if (laneFilter == null || laneFilter.isEmpty()) {
            return Set.of();
        }
        Set<String> norm = new LinkedHashSet<>();
        for (String item : laneFilter) {
            if (item != null && !item.isBlank() && !"NONE".equalsIgnoreCase(item.trim())) {
                norm.add(item.trim().toLowerCase(Locale.ROOT));
            }
        }
        return norm;
    }

    private static boolean matchesLaneFilter(Set<String> normalizedFilter, String laneUid, String laneLabel) {
        if (normalizedFilter == null || normalizedFilter.isEmpty()) {
            return true;
        }
        if (laneUid != null && normalizedFilter.contains(laneUid.trim().toLowerCase(Locale.ROOT))) {
            return true;
        }
        return laneLabel != null && normalizedFilter.contains(laneLabel.trim().toLowerCase(Locale.ROOT));
    }
}
