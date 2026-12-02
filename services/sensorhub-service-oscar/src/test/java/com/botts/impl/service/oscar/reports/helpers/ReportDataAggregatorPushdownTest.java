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

package com.botts.impl.service.oscar.reports.helpers;

import com.botts.impl.service.oscar.OSCARServiceModule;
import net.opengis.swe.v20.DataBlock;
import net.opengis.swe.v20.DataComponent;
import org.geotools.api.filter.Filter;
import org.junit.Test;
import org.sensorhub.api.ISensorHub;
import org.sensorhub.api.command.ICommandResult;
import org.sensorhub.api.command.ICommandStatus;
import org.sensorhub.api.common.BigId;
import org.sensorhub.api.data.DataStreamInfo;
import org.sensorhub.api.data.IDataStreamInfo;
import org.sensorhub.api.data.IObsData;
import org.sensorhub.api.data.ObsData;
import org.sensorhub.api.database.IDatabaseRegistry;
import org.sensorhub.api.database.IFederatedDatabase;
import org.sensorhub.api.database.IObsSystemDatabase;
import org.sensorhub.api.datastore.command.ICommandStatusStore;
import org.sensorhub.api.datastore.obs.DataStreamKey;
import org.sensorhub.api.datastore.obs.EmptyObsStore;
import org.sensorhub.api.datastore.obs.IDataStreamStore;
import org.sensorhub.api.datastore.obs.ObsFilter;
import org.sensorhub.api.datastore.system.ISystemDescStore;
import org.sensorhub.api.feature.FeatureId;
import org.sensorhub.api.system.ISystemWithDesc;
import org.sensorhub.impl.sensor.SensorSystem;
import org.sensorhub.impl.utils.rad.RADHelper;
import org.sensorhub.impl.utils.rad.model.Adjudication;
import org.sensorhub.impl.utils.rad.model.Occupancy;
import org.sensorhub.impl.utils.rad.output.OccupancyOutput;
import org.vast.data.TextEncodingImpl;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies CQL summary-counter pushdown, single-batched {@code DataStreamStore} resolution,
 * and zero-observation short-circuiting in {@link ReportDataAggregator} against a CQL-capable
 * tiered observation store.
 */
public class ReportDataAggregatorPushdownTest {

    private record CountKey(BigId dsId, String cql) {}

    /** Concrete store whose class name simulates a CQL-capable tiered PostGIS store. */
    private static final class TieredCqlTestObsStore extends EmptyObsStore {
        private final IDataStreamStore dsStore;
        private final Map<BigId, IDataStreamInfo> streams;
        private final Map<CountKey, Long> counts;
        private final List<IObsData> streamedObservations;
        private final List<ObsFilter> capturedSelectFilters;
        private final AtomicInteger selectCalls;
        private final AtomicInteger countCalls;

        private TieredCqlTestObsStore(
                IDataStreamStore dsStore,
                Map<BigId, IDataStreamInfo> streams,
                Map<CountKey, Long> counts,
                List<IObsData> streamedObservations,
                List<ObsFilter> capturedSelectFilters,
                AtomicInteger selectCalls,
                AtomicInteger countCalls) {
            this.dsStore = dsStore;
            this.streams = streams;
            this.counts = counts;
            this.streamedObservations = streamedObservations;
            this.capturedSelectFilters = capturedSelectFilters;
            this.selectCalls = selectCalls;
            this.countCalls = countCalls;
        }

        @Override
        public IDataStreamStore getDataStreams() {
            return dsStore;
        }

        @Override
        public Stream<IObsData> select(ObsFilter filter) {
            selectCalls.incrementAndGet();
            capturedSelectFilters.add(filter);
            if (!streamedObservations.isEmpty()) {
                return streamedObservations.stream();
            }
            throw new AssertionError("CQL summary-counter pushdown should not stream raw observations");
        }

        @Override
        public long countMatchingEntries(ObsFilter filter) {
            countCalls.incrementAndGet();
            String cql = normalizeCql(filter.getCQLFilter());
            Collection<BigId> dsIds = filter.getDataStreamFilter() != null
                    && filter.getDataStreamFilter().getInternalIDs() != null
                    ? filter.getDataStreamFilter().getInternalIDs()
                    : streams.keySet();
            long sum = 0L;
            for (BigId id : dsIds) {
                sum += counts.getOrDefault(new CountKey(id, cql), 0L);
            }
            return sum;
        }

        private static String normalizeCql(Filter filter) {
            return filter == null ? "<ALL>" : filter.toString();
        }
    }

    private static final class Fixture {
        final OSCARServiceModule module;
        final AtomicInteger dataStreamSelectCalls = new AtomicInteger(0);
        final AtomicInteger obsSelectCalls = new AtomicInteger(0);
        final AtomicInteger obsCountCalls = new AtomicInteger(0);
        final Map<BigId, IDataStreamInfo> streams = new LinkedHashMap<>();
        final Map<BigId, BigId> parentBySystemId = new HashMap<>();
        final Map<BigId, String> uidBySystemId = new HashMap<>();
        final Map<CountKey, Long> counts = new HashMap<>();
        final List<IObsData> streamedObservations = new ArrayList<>();
        final List<ObsFilter> capturedSelectFilters = new ArrayList<>();
        final List<ICommandStatus> commandStatuses = new ArrayList<>();

        Fixture() {
            IDataStreamStore dsStore = (IDataStreamStore) Proxy.newProxyInstance(
                    IDataStreamStore.class.getClassLoader(),
                    new Class<?>[]{IDataStreamStore.class},
                    (proxy, method, args) -> {
                        if ("selectEntries".equals(method.getName())) {
                            dataStreamSelectCalls.incrementAndGet();
                            return streams.entrySet().stream()
                                    .map(e -> (Map.Entry<DataStreamKey, IDataStreamInfo>)
                                            new AbstractMap.SimpleImmutableEntry<>(new DataStreamKey(e.getKey()), e.getValue()));
                        }
                        if ("get".equals(method.getName()) && args != null && args.length == 1) {
                            return streams.get(((DataStreamKey) args[0]).getInternalID());
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });

            ISystemDescStore sysStore = (ISystemDescStore) Proxy.newProxyInstance(
                    ISystemDescStore.class.getClassLoader(),
                    new Class<?>[]{ISystemDescStore.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getParent" -> parentBySystemId.get((BigId) args[0]);
                        case "getCurrentVersion" -> {
                            String uid = uidBySystemId.get((BigId) args[0]);
                            if (uid == null)
                                yield null;
                            yield (ISystemWithDesc) Proxy.newProxyInstance(
                                    ISystemWithDesc.class.getClassLoader(),
                                    new Class<?>[]{ISystemWithDesc.class},
                                    (p, m, a) -> "getUniqueIdentifier".equals(m.getName()) ? uid : null);
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    });

            ICommandStatusStore cmdStatusStore = (ICommandStatusStore) Proxy.newProxyInstance(
                    ICommandStatusStore.class.getClassLoader(),
                    new Class<?>[]{ICommandStatusStore.class},
                    (proxy, method, args) -> "select".equals(method.getName())
                            ? commandStatuses.stream()
                            : null);

            TieredCqlTestObsStore obsStore = new TieredCqlTestObsStore(
                    dsStore, streams, counts, streamedObservations, capturedSelectFilters,
                    obsSelectCalls, obsCountCalls);

            IFederatedDatabase db = (IFederatedDatabase) Proxy.newProxyInstance(
                    IFederatedDatabase.class.getClassLoader(),
                    new Class<?>[]{IFederatedDatabase.class, IObsSystemDatabase.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getDatabaseNum" -> 1;
                        case "getObservationStore" -> obsStore;
                        case "getDataStreamStore" -> dsStore;
                        case "getSystemDescStore" -> sysStore;
                        case "getCommandStatusStore" -> cmdStatusStore;
                        default -> null;
                    });

            IDatabaseRegistry registry = (IDatabaseRegistry) Proxy.newProxyInstance(
                    IDatabaseRegistry.class.getClassLoader(),
                    new Class<?>[]{IDatabaseRegistry.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getFederatedDatabase" -> db;
                        case "getObsSystemDatabases" -> List.of(db);
                        default -> null;
                    });

            ISensorHub hub = (ISensorHub) Proxy.newProxyInstance(
                    ISensorHub.class.getClassLoader(),
                    new Class<?>[]{ISensorHub.class},
                    (proxy, method, args) -> "getDatabaseRegistry".equals(method.getName()) ? registry : null);

            this.module = new OSCARServiceModule();
            this.module.setParentHub(hub);
        }

        void registerLaneWithChildRpm(BigId laneSysId, String laneUid, BigId rpmSysId, String rpmUid) {
            uidBySystemId.put(laneSysId, laneUid);
            uidBySystemId.put(rpmSysId, rpmUid);
            parentBySystemId.put(rpmSysId, laneSysId);
        }

        void addStream(BigId dsId, BigId ownerSysId, String ownerUid, String name, DataComponent struct) {
            IDataStreamInfo info = new DataStreamInfo.Builder()
                    .withName(name)
                    .withSystem(new FeatureId(ownerSysId, ownerUid))
                    .withRecordDescription(struct)
                    .withRecordEncoding(new TextEncodingImpl(",", "\n"))
                    .build();
            streams.put(dsId, info);
        }

        void setCount(BigId dsId, String cql, long value) {
            try {
                Filter parsed = (cql == null || cql.isBlank()) ? null : ObsFilter.parseCqlFilter(cql);
                counts.put(new CountKey(dsId, TieredCqlTestObsStore.normalizeCql(parsed)), value);
            } catch (Exception e) {
                throw new IllegalArgumentException("Invalid test CQL: " + cql, e);
            }
        }
    }

    private static DataComponent occupancyStruct() {
        return new OccupancyOutput<>(new SensorSystem()).getRecordDescription();
    }

    private static DataComponent tamperStruct() {
        RADHelper h = new RADHelper();
        return h.createRecord()
                .name("tamper")
                .addField("samplingTime", h.createPrecisionTimeStamp())
                .addField("tamperStatus", h.createTamperStatus())
                .build();
    }

    private static DataComponent faultStruct() {
        RADHelper h = new RADHelper();
        return h.createRecord()
                .name("gamma")
                .addField("samplingTime", h.createPrecisionTimeStamp())
                .addField("alarmState", h.createCategory()
                        .name("alarmState")
                        .definition(RADHelper.DEF_ALARM)
                        .build())
                .build();
    }

    @Test
    public void aggregateScopeMetricsUsesSummaryCounterPushdownWithSingleDataStreamQuery() {
        Fixture f = new Fixture();
        BigId lane1Sys = BigId.fromLong(1, 10L);
        BigId rpm1Sys = BigId.fromLong(1, 11L);
        String lane1Uid = "urn:osh:system:lane:Lane1";
        f.registerLaneWithChildRpm(lane1Sys, lane1Uid, rpm1Sys, "urn:osh:sensor:rapiscan:Lane1");

        BigId occDs = BigId.fromLong(1, 100L);
        BigId tamperDs = BigId.fromLong(1, 101L);
        BigId faultDs = BigId.fromLong(1, 102L);
        f.addStream(occDs, rpm1Sys, "urn:osh:sensor:rapiscan:Lane1", OccupancyOutput.NAME, occupancyStruct());
        f.addStream(tamperDs, rpm1Sys, "urn:osh:sensor:rapiscan:Lane1", "tamper", tamperStruct());
        f.addStream(faultDs, rpm1Sys, "urn:osh:sensor:rapiscan:Lane1", "gamma", faultStruct());

        String emlCql = "(" + Utils.anyOccupancyAlarmCQL + ") AND adjudicatedIdsCount > 0 AND adjudicatedIds = '"
                + Adjudication.EML_NON_THREAT_MARKER + "'";
        f.setCount(occDs, null, 1200L);
        f.setCount(occDs, Utils.anyOccupancyAlarmCQL, 15L);
        f.setCount(occDs, Utils.gammaAlarmCQL, 10L);
        f.setCount(occDs, Utils.neutronAlarmCQL, 3L);
        f.setCount(occDs, Utils.gammaNeutronAlarmCQL, 2L);
        f.setCount(occDs, "adjudicatedIdsCount > 0", 7L);
        f.setCount(occDs, emlCql, 4L);
        f.setCount(tamperDs, Utils.tamperCQL, 2L);
        f.setCount(faultDs, Utils.faultCQL, 6L);
        f.setCount(faultDs, Utils.gammaHighFaultCQL, 2L);
        f.setCount(faultDs, Utils.gammaLowFaultCQL, 1L);
        f.setCount(faultDs, Utils.neutronFaultCQL, 1L);
        f.setCount(faultDs, Utils.extendedOccupancyFaultCQL, 2L);

        assertTrue(ReportDataAggregator.supportsCqlCountPushdown(f.module, Set.of(occDs)));

        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant end = Instant.parse("2026-12-31T23:59:59Z");
        ReportDataAggregator.ObservationMetrics metrics =
                ReportDataAggregator.aggregateScopeMetrics(f.module, lane1Uid, start, end);

        assertEquals("Scoped report must resolve all datastreams in one query", 1, f.dataStreamSelectCalls.get());
        assertEquals("CQL summary-counter pushdown must stream zero raw observations", 0, f.obsSelectCalls.get());
        assertEquals(1200L, metrics.totalOccupancies);
        assertEquals(10L, metrics.gammaAlarm);
        assertEquals(3L, metrics.neutronAlarm);
        assertEquals(2L, metrics.gammaNeutronAlarm);
        assertEquals(4L, metrics.emlSuppressed);
        assertEquals(2L, metrics.tamper);
        assertEquals(2L, metrics.gammaHighFault);
        assertEquals(1L, metrics.gammaLowFault);
        assertEquals(1L, metrics.neutronHighFault);
        assertEquals(2L, metrics.extendedOccupancyFault);
    }

    @Test
    public void aggregateMetricsByLaneBatchesDataStreamResolutionAcrossLanesAndSkipsQuietLanes() {
        Fixture f = new Fixture();
        String lane1 = "urn:osh:system:lane:Lane1";
        String lane2 = "urn:osh:system:lane:Lane2";
        String lane3 = "urn:osh:system:lane:Lane3";

        f.registerLaneWithChildRpm(BigId.fromLong(1, 10L), lane1, BigId.fromLong(1, 11L), "urn:osh:sensor:rapiscan:Lane1");
        f.registerLaneWithChildRpm(BigId.fromLong(1, 20L), lane2, BigId.fromLong(1, 21L), "urn:osh:sensor:rapiscan:Lane2");
        f.registerLaneWithChildRpm(BigId.fromLong(1, 30L), lane3, BigId.fromLong(1, 31L), "urn:osh:sensor:rapiscan:Lane3");

        BigId occ1 = BigId.fromLong(1, 100L);
        BigId occ2 = BigId.fromLong(1, 200L);
        BigId occ3 = BigId.fromLong(1, 300L);
        BigId fault1 = BigId.fromLong(1, 102L);
        BigId fault2 = BigId.fromLong(1, 202L);

        f.addStream(occ1, BigId.fromLong(1, 11L), "urn:osh:sensor:rapiscan:Lane1", OccupancyOutput.NAME, occupancyStruct());
        f.addStream(occ2, BigId.fromLong(1, 21L), "urn:osh:sensor:rapiscan:Lane2", OccupancyOutput.NAME, occupancyStruct());
        f.addStream(occ3, BigId.fromLong(1, 31L), "urn:osh:sensor:rapiscan:Lane3", OccupancyOutput.NAME, occupancyStruct());
        f.addStream(fault1, BigId.fromLong(1, 11L), "urn:osh:sensor:rapiscan:Lane1", "gamma", faultStruct());
        f.addStream(fault2, BigId.fromLong(1, 21L), "urn:osh:sensor:rapiscan:Lane2", "gamma", faultStruct());

        // Lane 1 active; Lane 2 has occupancies but zero alarms/faults; Lane 3 completely quiet.
        f.setCount(occ1, null, 50L);
        f.setCount(occ1, Utils.anyOccupancyAlarmCQL, 3L);
        f.setCount(occ1, Utils.gammaAlarmCQL, 2L);
        f.setCount(occ1, Utils.neutronAlarmCQL, 1L);
        f.setCount(occ1, Utils.gammaNeutronAlarmCQL, 0L);
        f.setCount(occ1, "adjudicatedIdsCount > 0", 0L);
        f.setCount(occ2, null, 80L);
        f.setCount(occ3, null, 0L);
        f.setCount(fault1, Utils.faultCQL, 1L);
        f.setCount(fault1, Utils.gammaHighFaultCQL, 1L);

        Instant start = Instant.parse("2026-06-01T00:00:00Z");
        Instant end = Instant.parse("2026-06-30T23:59:59Z");
        Map<String, ReportDataAggregator.ObservationMetrics> byLane =
                ReportDataAggregator.aggregateMetricsByLane(f.module, List.of(lane1, lane2, lane3), start, end);

        assertEquals("Batched lane aggregation must execute 1 DataStreamStore query across all lanes",
                1, f.dataStreamSelectCalls.get());
        assertEquals("CQL summary-counter pushdown must stream zero raw observations",
                0, f.obsSelectCalls.get());

        assertEquals(50L, byLane.get(lane1).totalOccupancies);
        assertEquals(2L, byLane.get(lane1).gammaAlarm);
        assertEquals(1L, byLane.get(lane1).neutronAlarm);
        assertEquals(1L, byLane.get(lane1).gammaHighFault);

        assertEquals(80L, byLane.get(lane2).totalOccupancies);
        assertEquals(0L, byLane.get(lane2).gammaAlarm);
        assertEquals(0L, byLane.get(lane2).gammaHighFault);

        assertEquals(0L, byLane.get(lane3).totalOccupancies);
    }

    @Test
    public void aggregateDailyEventMetricsShortCircuitsZeroWindowsWithoutStreamingOrRepeatedMetadataLookups() {
        Fixture f = new Fixture();
        String lane1 = "urn:osh:system:lane:Lane1";
        f.registerLaneWithChildRpm(BigId.fromLong(1, 10L), lane1, BigId.fromLong(1, 11L), "urn:osh:sensor:rapiscan:Lane1");

        BigId occ1 = BigId.fromLong(1, 100L);
        BigId fault1 = BigId.fromLong(1, 102L);
        BigId tamper1 = BigId.fromLong(1, 103L);
        f.addStream(occ1, BigId.fromLong(1, 11L), "urn:osh:sensor:rapiscan:Lane1", OccupancyOutput.NAME, occupancyStruct());
        f.addStream(fault1, BigId.fromLong(1, 11L), "urn:osh:sensor:rapiscan:Lane1", "gamma", faultStruct());
        f.addStream(tamper1, BigId.fromLong(1, 11L), "urn:osh:sensor:rapiscan:Lane1", "tamper", tamperStruct());

        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant end = Instant.parse("2026-01-31T23:59:59Z");

        Map<String, ReportDataAggregator.ObservationMetrics> alarmDays =
                ReportDataAggregator.aggregateDailyEventMetrics(
                        f.module, lane1, start, end, EventReportType.ALARMS_OCCUPANCIES);
        assertEquals(31, alarmDays.size());
        assertEquals("Daily event report must resolve datastreams once for all 31 days",
                1, f.dataStreamSelectCalls.get());
        assertEquals("Zero-count window must skip observation streaming completely",
                0, f.obsSelectCalls.get());

        Map<String, ReportDataAggregator.ObservationMetrics> sohDays =
                ReportDataAggregator.aggregateDailyEventMetrics(
                        f.module, lane1, start, end, EventReportType.SOH);
        assertEquals(31, sohDays.size());
        assertEquals(2, f.dataStreamSelectCalls.get());
        assertEquals(0, f.obsSelectCalls.get());
    }

    @Test
    public void aggregateDailyEventMetricsTenYearRangeUsesSinglePassWithPhenomenonTimeBounds() {
        Fixture f = new Fixture();
        String lane1 = "urn:osh:system:lane:Lane1";
        f.registerLaneWithChildRpm(BigId.fromLong(1, 10L), lane1, BigId.fromLong(1, 11L), "urn:osh:sensor:rapiscan:Lane1");

        BigId occ1 = BigId.fromLong(1, 100L);
        f.addStream(occ1, BigId.fromLong(1, 11L), "urn:osh:sensor:rapiscan:Lane1", OccupancyOutput.NAME, occupancyStruct());
        f.setCount(occ1, null, 4L);

        Instant day1 = Instant.parse("2026-01-01T12:00:00Z");
        Instant day2 = Instant.parse("2030-07-04T08:15:00Z");
        Instant day3 = Instant.parse("2035-12-31T23:45:00Z");
        f.streamedObservations.add(buildOccupancyObs(occ1, day1, false, false, List.of()));
        f.streamedObservations.add(buildOccupancyObs(occ1, day1.plusSeconds(300), true, false, List.of()));
        f.streamedObservations.add(buildOccupancyObs(occ1, day2, true, true, List.of(Adjudication.EML_NON_THREAT_MARKER)));
        f.streamedObservations.add(buildOccupancyObs(occ1, day3, false, true, List.of()));

        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        Instant end = Instant.parse("2036-01-01T00:00:00Z");
        Map<String, ReportDataAggregator.ObservationMetrics> days =
                ReportDataAggregator.aggregateDailyEventMetrics(
                        f.module, lane1, start, end, EventReportType.ALARMS_OCCUPANCIES);

        assertEquals("10-year UTC range (including 2028 & 2032 leap days) spans 3652 days", 3652, days.size());
        assertEquals("Must not execute 3,652 per-day count queries; only 1 whole-window count pre-check",
                1, f.obsCountCalls.get());
        assertEquals("Must execute exactly 1 range scan over [start, end]", 1, f.obsSelectCalls.get());
        assertEquals(1, f.capturedSelectFilters.size());

        ObsFilter captured = f.capturedSelectFilters.get(0);
        assertNotNull("Filter must include resultTime range", captured.getResultTime());
        assertEquals(start, captured.getResultTime().getMin());
        assertEquals(end, captured.getResultTime().getMax());
        assertNotNull("Filter must include padded phenomenonTime bounds for Parquet partition pruning",
                captured.getPhenomenonTime());
        assertEquals(start.minus(Duration.ofHours(24)), captured.getPhenomenonTime().getMin());
        assertEquals(end.plus(Duration.ofHours(1)), captured.getPhenomenonTime().getMax());

        ReportDataAggregator.ObservationMetrics d1 = days.get("2026-01-01");
        assertEquals(2L, d1.totalOccupancies);
        assertEquals(1L, d1.gammaAlarm);
        assertEquals(0L, d1.neutronAlarm);
        assertEquals(0L, d1.gammaNeutronAlarm);
        assertEquals(0L, d1.emlSuppressed);

        ReportDataAggregator.ObservationMetrics d2 = days.get("2030-07-04");
        assertEquals(1L, d2.totalOccupancies);
        assertEquals(1L, d2.gammaNeutronAlarm);
        assertEquals(1L, d2.emlSuppressed);

        ReportDataAggregator.ObservationMetrics d3 = days.get("2035-12-31");
        assertEquals(1L, d3.totalOccupancies);
        assertEquals(1L, d3.neutronAlarm);
    }

    @Test
    public void aggregateAdjudicationsForLaneStreamsWithDetailCapAndPreservesExactSummaryCounts() {
        Fixture f = new Fixture();
        String lane1 = "urn:osh:system:lane:Lane1";
        Instant base = Instant.parse("2026-03-01T00:00:00Z");

        for (int i = 0; i < 25; i++) {
            int code = (i % 2 == 0) ? 4 : 3;
            List<String> isotopes = (i % 2 == 0) ? List.of("K") : List.of("I-131");
            String secondary = (i < 10) ? "COMPLETED" : "NONE";
            List<String> files = (i < 6) ? List.of("dailyfiles/spec-" + i + ".n42") : List.of();
            f.commandStatuses.add(buildAdjudicationStatus(
                    base.plusSeconds(i * 60L),
                    "operator1",
                    "Review #" + i,
                    code,
                    isotopes,
                    secondary,
                    files,
                    "obs-" + i,
                    "CONT" + i));
        }

        // PDF mode: detailRows capped at 5 (+ 1 truncation notice row), structuredRecords skipped
        ReportDataAggregator.AdjudicationLaneSummary pdfSummary =
                ReportDataAggregator.aggregateAdjudicationsForLane(
                        f.module, lane1, base.minusSeconds(60), base.plusSeconds(3600), 5, true, false);

        assertEquals(25L, pdfSummary.totalRecords());
        assertEquals(Long.valueOf(13L), pdfSummary.countsByCode().get(4));
        assertEquals(Long.valueOf(12L), pdfSummary.countsByCode().get(3));
        assertEquals(Long.valueOf(13L), pdfSummary.isotopeCountsBySymbol().get("K"));
        assertEquals(Long.valueOf(12L), pdfSummary.isotopeCountsBySymbol().get("I-131"));
        assertEquals(10L, pdfSummary.secondaryCompletedCount());
        assertEquals(6L, pdfSummary.spectroscopicSecondaryCount());
        assertTrue(pdfSummary.detailRowsTruncated());
        assertEquals(20L, pdfSummary.omittedDetailRowCount());
        assertEquals("5 retained detail rows + 1 overflow notice row", 6, pdfSummary.detailRows().size());
        assertEquals("Truncated", pdfSummary.detailRows().get(5).get("Adjudication Code"));
        assertTrue("PDF mode must not buffer duplicate structuredRecords", pdfSummary.structuredRecords().isEmpty());

        // CSV/JSON/XLSX mode: structuredRecords requested without detailRows maps
        ReportDataAggregator.AdjudicationLaneSummary exportSummary =
                ReportDataAggregator.aggregateAdjudicationsForLane(
                        f.module, lane1, base.minusSeconds(60), base.plusSeconds(3600), 0, false, true);

        assertEquals(25L, exportSummary.totalRecords());
        assertFalse(exportSummary.detailRowsTruncated());
        assertEquals(0L, exportSummary.omittedDetailRowCount());
        assertTrue("Export mode must not buffer duplicate detailRows maps", exportSummary.detailRows().isEmpty());
        assertEquals(25, exportSummary.structuredRecords().size());
    }

    private static IObsData buildOccupancyObs(
            BigId dsId, Instant resultTime, boolean gammaAlarm, boolean neutronAlarm, List<String> adjudicatedIds) {
        double sec = resultTime.toEpochMilli() / 1000.0;
        Occupancy occ = new Occupancy.Builder()
                .samplingTime(sec)
                .occupancyCount(1)
                .startTime(sec - 5.0)
                .endTime(sec)
                .neutronBackground(1.0)
                .gammaAlarm(gammaAlarm)
                .neutronAlarm(neutronAlarm)
                .maxGammaCount(gammaAlarm ? 500 : 10)
                .maxNeutronCount(neutronAlarm ? 20 : 1)
                .adjudicatedIds(adjudicatedIds)
                .videoPaths(List.of())
                .webIdObsIds(List.of())
                .build();
        DataBlock block = Occupancy.fromOccupancy(occ);
        return new ObsData.Builder()
                .withDataStream(dsId)
                .withPhenomenonTime(resultTime.minusSeconds(5))
                .withResultTime(resultTime)
                .withResult(block)
                .build();
    }

    private static ICommandStatus buildAdjudicationStatus(
            Instant reportTime,
            String username,
            String feedback,
            int code,
            List<String> isotopes,
            String secondaryStatus,
            List<String> filePaths,
            String occupancyObsId,
            String vehicleId) {
        List<Object> atoms = new ArrayList<>();
        atoms.add(username);
        atoms.add(feedback);
        atoms.add(code);
        atoms.add(isotopes.size());
        atoms.addAll(isotopes);
        atoms.add(secondaryStatus);
        atoms.add(filePaths.size());
        atoms.addAll(filePaths);
        atoms.add(occupancyObsId);
        atoms.add(vehicleId);

        DataBlock block = (DataBlock) Proxy.newProxyInstance(
                DataBlock.class.getClassLoader(),
                new Class<?>[]{DataBlock.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getStringValue" -> String.valueOf(atoms.get((Integer) args[0]));
                    case "getIntValue" -> ((Number) atoms.get((Integer) args[0])).intValue();
                    case "getAtomCount" -> atoms.size();
                    default -> null;
                });

        ICommandResult result = (ICommandResult) Proxy.newProxyInstance(
                ICommandResult.class.getClassLoader(),
                new Class<?>[]{ICommandResult.class},
                (proxy, method, args) -> "getInlineRecords".equals(method.getName()) ? List.of(block) : null);

        return (ICommandStatus) Proxy.newProxyInstance(
                ICommandStatus.class.getClassLoader(),
                new Class<?>[]{ICommandStatus.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getReportTime" -> reportTime;
                    case "getResult" -> result;
                    case "getStatusCode" -> ICommandStatus.CommandStatusCode.COMPLETED;
                    default -> null;
                });
    }
}
