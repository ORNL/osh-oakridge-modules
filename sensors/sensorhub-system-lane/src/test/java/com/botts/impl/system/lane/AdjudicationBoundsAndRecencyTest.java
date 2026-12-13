package com.botts.impl.system.lane;

import net.opengis.swe.v20.DataBlock;
import org.junit.Test;
import org.sensorhub.api.ISensorHub;
import org.sensorhub.api.command.CommandData;
import org.sensorhub.api.command.ICommandStatus;
import org.sensorhub.api.common.BigId;
import org.sensorhub.api.common.IdEncoder;
import org.sensorhub.api.common.IdEncoders;
import org.sensorhub.api.data.IObsData;
import org.sensorhub.api.data.ObsData;
import org.sensorhub.api.datastore.obs.DataStreamKey;
import org.sensorhub.api.datastore.obs.IDataStreamStore;
import org.sensorhub.api.datastore.obs.IObsStore;
import org.sensorhub.api.data.IDataStreamInfo;
import org.sensorhub.impl.common.IdEncodersBase32;
import org.sensorhub.impl.utils.rad.RADHelper;
import org.sensorhub.impl.utils.rad.model.Adjudication;
import org.sensorhub.impl.utils.rad.model.Occupancy;
import org.sensorhub.impl.utils.rad.model.OccupancyExtended;
import org.sensorhub.impl.utils.rad.output.OccupancyOutput;
import org.sensorhub.impl.sensor.SensorSystem;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class AdjudicationBoundsAndRecencyTest {

    @Test
    public void occupancyAdjudicatedIdsDeduplicatesAndRespectsCap() {
        Occupancy occ = new Occupancy.Builder().occupancyCount(1).build();
        occ.addAdjudicatedId(Adjudication.EML_NON_THREAT_MARKER);
        occ.recordAdjudicationCode(4);
        occ.addAdjudicatedId("cmd-dup");
        occ.addAdjudicatedId("cmd-dup");
        assertEquals(3, occ.getAdjudicatedIds().size());

        for (int i = 0; i < Occupancy.MAX_ADJUDICATED_IDS + 50; i++) {
            occ.addAdjudicatedId("cmd-" + i);
        }
        assertEquals(Occupancy.MAX_ADJUDICATED_IDS, occ.getAdjudicatedIds().size());
        assertTrue("Synthetic markers must be preserved when evicting oldest IDs",
                occ.getAdjudicatedIds().contains(Adjudication.EML_NON_THREAT_MARKER));
        assertTrue(occ.getLatestAdjudicationCode().isPresent());
        assertEquals(4, occ.getLatestAdjudicationCode().getAsInt());
        assertTrue(occ.getAdjudicatedIds().contains("cmd-" + (Occupancy.MAX_ADJUDICATED_IDS + 49)));
    }

    @Test
    public void adjudicationEnforcesIsotopeAndFilePathArrayBounds() {
        List<String> tooManyIsotopes = new ArrayList<>();
        for (int i = 0; i < Adjudication.MAX_ISOTOPES + 1; i++) {
            tooManyIsotopes.add("Cs-137-" + i);
        }
        Adjudication overIsotopes = new Adjudication.Builder()
                .feedback("test")
                .adjudicationCode(1)
                .isotopes(tooManyIsotopes)
                .secondaryInspectionStatus(Adjudication.SecondaryInspectionStatus.NONE)
                .filePaths(List.of())
                .occupancyObsId("obs-1")
                .vehicleId("V1")
                .build();

        try {
            Adjudication.fromAdjudication(overIsotopes);
            fail("Expected IllegalArgumentException for oversized isotopes array");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("Isotope"));
        }

        try {
            AdjudicationControl.buildResultData(overIsotopes, "operator");
            fail("Expected IllegalArgumentException from buildResultData for oversized isotopes array");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("Isotope"));
        }

        List<String> tooManyFiles = new ArrayList<>();
        for (int i = 0; i < Adjudication.MAX_FILE_PATHS + 1; i++) {
            tooManyFiles.add("file-" + i + ".n42");
        }
        Adjudication overFiles = new Adjudication.Builder()
                .feedback("test")
                .adjudicationCode(1)
                .isotopes(List.of())
                .secondaryInspectionStatus(Adjudication.SecondaryInspectionStatus.NONE)
                .filePaths(tooManyFiles)
                .occupancyObsId("obs-1")
                .vehicleId("V1")
                .build();

        try {
            Adjudication.fromAdjudication(overFiles);
            fail("Expected IllegalArgumentException for oversized filePaths array");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("File path"));
        }
    }

    @Test
    public void executeAdjudicationUnifiesErrorsAndPreservesNewerDisposition() {
        IdEncoders encoders = new IdEncodersBase32();
        ISensorHub hub = (ISensorHub) Proxy.newProxyInstance(
                ISensorHub.class.getClassLoader(),
                new Class<?>[]{ISensorHub.class},
                (proxy, method, args) -> "getIdEncoders".equals(method.getName()) ? encoders : null);

        var occRecord = new OccupancyOutput<>(new SensorSystem()).getRecordDescription();
        Occupancy initialOcc = new Occupancy.Builder()
                .samplingTime(1700000000.0)
                .occupancyCount(7)
                .startTime(1699999990.0)
                .endTime(1700000000.0)
                .gammaAlarm(true)
                .build();
        DataBlock initialBlock = OccupancyExtended.writeOccupancy(occRecord, initialOcc);
        BigId dsId = BigId.fromLong(1, 10L);
        BigId obsId = BigId.fromLong(1, 42L);
        String encodedObsId = encoders.getObsIdEncoder().encodeID(obsId);

        Map<BigId, IObsData> storeMap = new HashMap<>();
        storeMap.put(obsId, new ObsData.Builder()
                .withDataStream(dsId)
                .withPhenomenonTime(Instant.ofEpochSecond(1700000000L))
                .withResult(initialBlock)
                .build());

        IDataStreamInfo dsInfo = (IDataStreamInfo) Proxy.newProxyInstance(
                IDataStreamInfo.class.getClassLoader(),
                new Class<?>[]{IDataStreamInfo.class},
                (proxy, method, args) -> "getRecordStructure".equals(method.getName()) ? occRecord : null);

        IDataStreamStore dsStore = (IDataStreamStore) Proxy.newProxyInstance(
                IDataStreamStore.class.getClassLoader(),
                new Class<?>[]{IDataStreamStore.class},
                (proxy, method, args) -> {
                    if ("get".equals(method.getName()) && args[0] instanceof DataStreamKey key) {
                        return dsId.equals(key.getInternalID()) ? dsInfo : null;
                    }
                    return null;
                });

        IObsStore obsStore = (IObsStore) Proxy.newProxyInstance(
                IObsStore.class.getClassLoader(),
                new Class<?>[]{IObsStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "get" -> storeMap.get(args[0]);
                    case "put" -> {
                        storeMap.put((BigId) args[0], (IObsData) args[1]);
                        yield null;
                    }
                    case "getDataStreams" -> dsStore;
                    default -> null;
                });

        // 1. Missing observation returns unified generic observation error
        String missingEncoded = encoders.getObsIdEncoder().encodeID(BigId.fromLong(1, 9999L));
        CommandData missingCmd = new CommandData.Builder()
                .withCommandStream(BigId.fromLong(1, 1L))
                .withSender("operator")
                .withIssueTime(Instant.parse("2026-12-13T12:00:00Z"))
                .withParams(Adjudication.fromAdjudication(new Adjudication.Builder()
                        .feedback("missing")
                        .adjudicationCode(2)
                        .isotopes(List.of())
                        .secondaryInspectionStatus(Adjudication.SecondaryInspectionStatus.NONE)
                        .filePaths(List.of())
                        .occupancyObsId(missingEncoded)
                        .vehicleId("")
                        .build()))
                .build();
        missingCmd.assignID(BigId.fromLong(1, 100L));

        ICommandStatus missingStatus = AdjudicationControl.executeAdjudication(
                hub, missingCmd, Instant.now(), "urn:lane:1", "Lane 1",
                code -> code >= 0 && code <= 11,
                id -> obsStore, id -> obsStore, null, null, null, null);
        assertEquals(ICommandStatus.CommandStatusCode.FAILED, missingStatus.getStatusCode());
        assertEquals(AdjudicationControl.GENERIC_OBSERVATION_ERROR, missingStatus.getMessage());

        // 2. Newer adjudication (T2, code=4) arrives first, then older adjudication (T1 < T2, code=1) arrives later
        Instant t1 = Instant.parse("2026-12-13T12:00:01Z");
        Instant t2 = Instant.parse("2026-12-13T12:00:10Z");

        CommandData newerCmd = new CommandData.Builder()
                .withCommandStream(BigId.fromLong(1, 1L))
                .withSender("operator-b")
                .withIssueTime(t2)
                .withParams(Adjudication.fromAdjudication(new Adjudication.Builder()
                        .feedback("newer")
                        .adjudicationCode(4)
                        .isotopes(List.of())
                        .secondaryInspectionStatus(Adjudication.SecondaryInspectionStatus.NONE)
                        .filePaths(List.of())
                        .occupancyObsId(encodedObsId)
                        .vehicleId("")
                        .build()))
                .build();
        newerCmd.assignID(BigId.fromLong(1, 202L));

        CommandData olderCmd = new CommandData.Builder()
                .withCommandStream(BigId.fromLong(1, 1L))
                .withSender("operator-a")
                .withIssueTime(t1)
                .withParams(Adjudication.fromAdjudication(new Adjudication.Builder()
                        .feedback("older")
                        .adjudicationCode(1)
                        .isotopes(List.of())
                        .secondaryInspectionStatus(Adjudication.SecondaryInspectionStatus.NONE)
                        .filePaths(List.of())
                        .occupancyObsId(encodedObsId)
                        .vehicleId("")
                        .build()))
                .build();
        olderCmd.assignID(BigId.fromLong(1, 201L));

        ICommandStatus newerStatus = AdjudicationControl.executeAdjudication(
                hub, newerCmd, t2, "urn:lane:1", "Lane 1",
                code -> code >= 0 && code <= 11,
                id -> obsStore, id -> obsStore, null, null, null, null);
        assertEquals(ICommandStatus.CommandStatusCode.COMPLETED, newerStatus.getStatusCode());

        ICommandStatus olderStatus = AdjudicationControl.executeAdjudication(
                hub, olderCmd, t1, "urn:lane:1", "Lane 1",
                code -> code >= 0 && code <= 11,
                id -> obsStore, id -> obsStore, null, null, null, null);
        assertEquals(ICommandStatus.CommandStatusCode.COMPLETED, olderStatus.getStatusCode());

        Occupancy updated = OccupancyExtended.readOccupancy(occRecord, storeMap.get(obsId).getResult());
        assertTrue(updated.getLatestAdjudicationCode().isPresent());
        assertEquals("Older out-of-order adjudication must not overwrite newer disposition code",
                4, updated.getLatestAdjudicationCode().getAsInt());

        // 3. Unexpected internal exception returns generic failure message without leaking details
        IObsStore failingStore = (IObsStore) Proxy.newProxyInstance(
                IObsStore.class.getClassLoader(),
                new Class<?>[]{IObsStore.class},
                (proxy, method, args) -> {
                    throw new RuntimeException("internal-db-secret-detail");
                });
        ICommandStatus errStatus = AdjudicationControl.executeAdjudication(
                hub, newerCmd, t2, "urn:lane:1", "Lane 1",
                code -> code >= 0 && code <= 11,
                id -> failingStore, id -> failingStore, null, null, null, null);
        assertEquals(ICommandStatus.CommandStatusCode.FAILED, errStatus.getStatusCode());
        assertEquals(AdjudicationControl.GENERIC_COMMAND_FAILURE_ERROR, errStatus.getMessage());
        assertFalse(errStatus.getMessage().contains("internal-db-secret-detail"));
    }
}
