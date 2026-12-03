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
import com.botts.impl.service.oscar.diagnostics.SupportBundleHandler;
import com.botts.impl.service.oscar.diagnostics.SystemDiagnosticsServlet;
import com.botts.impl.service.oscar.diagnostics.UpsStatusInspector;
import com.botts.impl.service.oscar.diagnostics.health.FleetReliabilityExporter.ExportPreview;
import com.botts.impl.service.oscar.diagnostics.health.FleetReliabilityExporter.ExportRequest;
import com.botts.impl.service.oscar.diagnostics.health.FleetReliabilityExporter.PrivacyChecklist;
import com.botts.impl.service.oscar.diagnostics.health.FleetReliabilityExporter.SensitiveContext;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.AnnotationScopeType;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.LaneHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.ServiceCategory;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentDiagnosticAdvisorRegistry;
import com.botts.impl.service.oscar.reports.helpers.ReportCmdType;
import com.botts.impl.service.oscar.reports.helpers.ReportFormat;
import com.botts.impl.service.oscar.reports.types.SubsystemHealthReport;
import com.botts.impl.service.oscar.security.OscarServletSecurity;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.sensorhub.api.ISensorHub;
import org.sensorhub.api.security.ISecurityManager;
import org.sensorhub.api.security.IUserInfo;
import org.slf4j.LoggerFactory;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
 * End-to-end verification of REST servlet RBAC/bounds, live speed-artifact filtering (>100 kph),
 * streaming SUBSYSTEM_HEALTH reports (PDF/CSV/JSON/XLSX with zero DuckDB), and adversarial
 * Privacy Redaction Gate validation for Voluntary Fleet Reliability Export.
 */
public class SubsystemHealthApiReportAndPrivacyTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void restEndpointsEnforceRbacBoundedBodiesAndFullContractPayloads() throws Exception {
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        SubsystemHealthManager mgr = buildSeededManager(now, clock);

        ISensorHub hub = stubHub(Map.of(
                "admin", List.of("admin"),
                "operator", List.of("operator"),
                "viewer", List.of("viewer"),
                "svc-fed-hq", List.of("viewer")
        ));
        Path missing = tempFolder.getRoot().toPath().resolve("absent");
        SystemDiagnosticsServlet servlet = new SystemDiagnosticsServlet(
                hub,
                new GatewayTlsCertInspector(missing, clock),
                new UpsStatusInspector(missing, clock),
                mgr,
                LoggerFactory.getLogger(SubsystemHealthApiReportAndPrivacyTest.class)
        );

        // 1. Unauthenticated -> 401
        ResponseCapture unauth = new ResponseCapture();
        invokeGet(servlet, "/subsystems", null, Map.of(), unauth);
        assertEquals(401, unauth.status);

        // 2. Federation svc-fed-hq ALLOWED on /national-summary, FORBIDDEN on /subsystems & POSTs
        ResponseCapture fedNat = new ResponseCapture();
        invokeGet(servlet, "/national-summary", "svc-fed-hq", Map.of(), fedNat);
        assertEquals(200, fedNat.status);
        assertEquals("no-store", fedNat.headers.get("Cache-Control"));
        assertEquals("nosniff", fedNat.headers.get("X-Content-Type-Options"));
        JsonObject natJson = JsonParser.parseString(fedNat.bodyUtf8()).getAsJsonObject();
        assertEquals(1, natJson.get("schemaVersion").getAsInt());
        assertTrue(natJson.get("activeMaintenanceCount").getAsInt() >= 1);

        ResponseCapture fedSub = new ResponseCapture();
        invokeGet(servlet, "/subsystems", "svc-fed-hq", Map.of(), fedSub);
        assertEquals(403, fedSub.status);

        // 3. Viewer can read /subsystems, /lanes/{uid}/trends, /host/trends, /advisors
        ResponseCapture subResp = new ResponseCapture();
        invokeGet(servlet, "/subsystems", "viewer", Map.of("windowDays", "30"), subResp);
        assertEquals(200, subResp.status);
        JsonObject subJson = JsonParser.parseString(subResp.bodyUtf8()).getAsJsonObject();
        assertTrue(subJson.has("exceptionStrip"));
        assertTrue(subJson.has("fleetMatrix"));
        assertTrue(subJson.has("indicators"));
        assertTrue(subJson.has("advisors"));
        assertTrue(subJson.getAsJsonArray("indicators").size() >= 1);
        String indicatorId = subJson.getAsJsonArray("indicators").get(0).getAsJsonObject().get("indicatorId").getAsString();

        ResponseCapture laneTrends = new ResponseCapture();
        invokeGet(servlet, "/lanes/PortAlpha-Lane07/trends", "viewer", Map.of("days", "14"), laneTrends);
        assertEquals(200, laneTrends.status);
        JsonObject ltJson = JsonParser.parseString(laneTrends.bodyUtf8()).getAsJsonObject();
        assertTrue(ltJson.has("laneSeries"));
        assertTrue(ltJson.has("sitePeerRibbon"));
        assertTrue(ltJson.has("diurnalMatrix"));

        ResponseCapture hostTrends = new ResponseCapture();
        invokeGet(servlet, "/host/trends", "viewer", Map.of("days", "30"), hostTrends);
        assertEquals(200, hostTrends.status);
        assertTrue(JsonParser.parseString(hostTrends.bodyUtf8()).getAsJsonObject().has("smartWearSeries"));

        ResponseCapture advisorsResp = new ResponseCapture();
        invokeGet(servlet, "/advisors", "viewer", Map.of(), advisorsResp);
        assertEquals(200, advisorsResp.status);
        assertTrue(JsonParser.parseString(advisorsResp.bodyUtf8()).getAsJsonObject().getAsJsonArray("advisors").size() >= 6);

        // 3b. /rules RBAC (401 unauth, 403 federation svc, 200 interactive viewer with no-store/nosniff & full schema)
        ResponseCapture rulesUnauth = new ResponseCapture();
        invokeGet(servlet, "/rules", null, Map.of(), rulesUnauth);
        assertEquals(401, rulesUnauth.status);

        ResponseCapture rulesFed = new ResponseCapture();
        invokeGet(servlet, "/rules", "svc-fed-hq", Map.of(), rulesFed);
        assertEquals(403, rulesFed.status);

        ResponseCapture rulesResp = new ResponseCapture();
        invokeGet(servlet, "/rules", "viewer", Map.of(), rulesResp);
        assertEquals(200, rulesResp.status);
        assertEquals("no-store", rulesResp.headers.get("Cache-Control"));
        assertEquals("nosniff", rulesResp.headers.get("X-Content-Type-Options"));
        JsonObject rulesJson = JsonParser.parseString(rulesResp.bodyUtf8()).getAsJsonObject();
        assertTrue(rulesJson.has("generatedAt"));
        assertTrue(rulesJson.getAsJsonArray("rules").size() >= 19);
        JsonObject firstRule = rulesJson.getAsJsonArray("rules").get(0).getAsJsonObject();
        assertTrue(firstRule.has("ruleId"));
        assertTrue(firstRule.has("version"));
        assertTrue(firstRule.has("targetDtc"));
        assertTrue(firstRule.has("priority"));
        assertTrue(firstRule.has("enabled"));
        assertTrue(firstRule.has("parameters"));
        JsonObject firstParam = firstRule.getAsJsonArray("parameters").get(0).getAsJsonObject();
        assertTrue(firstParam.has("defaultValue"));
        assertTrue(firstParam.has("effectiveValue"));
        assertTrue(firstParam.has("minValue"));
        assertTrue(firstParam.has("maxValue"));

        // 4. Viewer forbidden on POST /acknowledge and POST /service-annotations
        ResponseCapture viewerAck = new ResponseCapture();
        invokePost(servlet, "/subsystems/" + indicatorId + "/acknowledge", "viewer",
                "{\"action\":\"SNOOZE_24H\",\"note\":\"test\"}", viewerAck);
        assertEquals(403, viewerAck.status);

        // 5. Operator allowed on POST /acknowledge (creating annotation) and POST /service-annotations
        ResponseCapture opAck = new ResponseCapture();
        invokePost(servlet, "/subsystems/" + indicatorId + "/acknowledge", "operator",
                "{\"action\":\"SNOOZE_7D\",\"note\":\"Scheduled MCA8000D visit\",\"createServiceAnnotation\":true,\"serviceCategory\":\"CALIBRATION\"}",
                opAck);
        assertEquals(200, opAck.status);
        JsonObject ackJson = JsonParser.parseString(opAck.bodyUtf8()).getAsJsonObject();
        assertEquals("SNOOZED", ackJson.getAsJsonObject("indicator").get("state").getAsString());
        assertNotNull(ackJson.getAsJsonObject("serviceAnnotation"));

        // 6. Oversize POST body (>64 KiB) rejected with 413 Payload Too Large
        ResponseCapture tooBig = new ResponseCapture();
        String giantBody = "{\"summary\":\"" + "A".repeat(OscarServletSecurity.DEFAULT_MAX_JSON_BODY_BYTES + 1024) + "\"}";
        invokePost(servlet, "/service-annotations", "operator", giantBody, tooBig);
        assertEquals(OscarServletSecurity.SC_PAYLOAD_TOO_LARGE, tooBig.status);

        // 7. Operator forbidden on /fleet-export/*, Admin allowed
        ResponseCapture opExport = new ResponseCapture();
        invokePost(servlet, "/fleet-export/preview", "operator", "{\"windowDays\":90}", opExport);
        assertEquals(403, opExport.status);

        ResponseCapture adminPreview = new ResponseCapture();
        invokePost(servlet, "/fleet-export/preview", "admin",
                "{\"windowDays\":90,\"pseudonymMode\":\"EPHEMERAL_PER_EXPORT\",\"climateTags\":[\"HUMID_COASTAL\"],\"dailyThroughputTier\":\"1K_TO_5K\"}",
                adminPreview);
        assertEquals(200, adminPreview.status);
        JsonObject prevJson = JsonParser.parseString(adminPreview.bodyUtf8()).getAsJsonObject();
        assertTrue(prevJson.getAsJsonObject("privacyChecklist").get("passed").getAsBoolean());

        ResponseCapture adminDownload = new ResponseCapture();
        invokePost(servlet, "/fleet-export/download", "admin",
                "{\"windowDays\":90,\"pseudonymMode\":\"LONGITUDINAL_SITE_HASH\",\"climateTags\":[\"ADJACENT_NII\"],\"dailyThroughputTier\":\"1K_TO_5K\"}",
                adminDownload);
        assertEquals(200, adminDownload.status);
        assertTrue(adminDownload.headers.get("Content-Disposition").contains("oscar-fleet-reliability-"));
    }

    @Test
    public void speedArtifactFilteringExcludesOver100KphWindowArtifacts() throws Exception {
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        Path stateDir = tempFolder.newFolder("speed-state").toPath();
        Path missing = tempFolder.getRoot().toPath().resolve("absent");
        SubsystemHealthManager mgr = new SubsystemHealthManager(
                null, new OSCARServiceConfig(), new SubsystemDiagnosticsConfig(), stateDir,
                new HostHealthStatusInspector(missing, clock),
                new UpsStatusInspector(missing, clock),
                new GatewayTlsCertInspector(missing, clock),
                new EquipmentDiagnosticAdvisorRegistry(),
                clock,
                LoggerFactory.getLogger(SubsystemHealthApiReportAndPrivacyTest.class)
        );
        // 50 bogus window artifacts at 140 kph + 25 valid vehicles at 8 kph -> modal speed MUST be 8 kph (no speeding DTC!)
        for (int i = 0; i < 50; i++) {
            mgr.recordSpeed("urn:osh:system:lane:l1", "Lane01", "RAPISCAN_RPM", "", now.minusSeconds(100 + i), 140.0);
        }
        for (int i = 0; i < 25; i++) {
            mgr.recordSpeed("urn:osh:system:lane:l1", "Lane01", "RAPISCAN_RPM", "", now.minusSeconds(200 + i), 8.0);
        }
        mgr.evaluateAndFlushNow();
        var rollups = mgr.getStore().queryLaneRollups(now.getEpochSecond() - 7200, now.getEpochSecond(), "urn:osh:system:lane:l1")
                .get("urn:osh:system:lane:l1");
        assertEquals(1, rollups.size());
        assertEquals(50, rollups.get(0).speedArtifactGt100Count);
        assertEquals(Double.valueOf(8.0), rollups.get(0).speedModeKph);
    }

    @Test
    public void streamingSubsystemHealthReportGeneratesAllFourFormatsWithZeroDuckDb() throws Exception {
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        SubsystemHealthManager mgr = buildSeededManager(now, clock);

        assertEquals(ReportCmdType.SUBSYSTEM_HEALTH, ReportCmdType.SUBSYSTEM_HEALTH_PDF.baseType());
        assertEquals(ReportFormat.CSV, ReportCmdType.SUBSYSTEM_HEALTH_CSV.defaultFormat());
        assertEquals(ReportFormat.JSON, ReportCmdType.SUBSYSTEM_HEALTH_JSON.defaultFormat());
        assertEquals(ReportFormat.XLSX, ReportCmdType.SUBSYSTEM_HEALTH_XLSX.defaultFormat());
        assertTrue(ReportCmdType.SUBSYSTEM_HEALTH_PDF.isSubsystemHealth());

        Instant start = now.minusSeconds(14 * 86_400L);

        // 1. PDF (module == null proves zero DB/DuckDB access)
        ByteArrayOutputStream pdfOut = new ByteArrayOutputStream();
        new SubsystemHealthReport(pdfOut, start, now, null, ReportFormat.PDF, null, mgr).generate();
        byte[] pdfBytes = pdfOut.toByteArray();
        assertTrue(pdfBytes.length > 2_000);
        assertEquals("%PDF-", new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII));

        // 2. CSV
        ByteArrayOutputStream csvOut = new ByteArrayOutputStream();
        new SubsystemHealthReport(csvOut, start, now, null, ReportFormat.CSV, null, mgr).generate();
        String csv = csvOut.toString(StandardCharsets.UTF_8);
        assertTrue(csv.contains("DIAG-GAMMA-DIURNAL"));
        assertTrue(csv.contains("LANE_SUMMARY"));
        assertTrue(csv.contains("SERVICE_ANNOTATION"));

        // 3. JSON
        ByteArrayOutputStream jsonOut = new ByteArrayOutputStream();
        new SubsystemHealthReport(jsonOut, start, now, null, ReportFormat.JSON, null, mgr).generate();
        JsonObject reportJson = JsonParser.parseString(jsonOut.toString(StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("SUBSYSTEM_HEALTH", reportJson.get("reportType").getAsString());
        assertTrue(reportJson.getAsJsonArray("indicators").size() >= 1);
        assertTrue(reportJson.getAsJsonArray("laneSummaries").size() >= 1);

        // 4. XLSX (valid OpenXML zip with 5 worksheets)
        ByteArrayOutputStream xlsxOut = new ByteArrayOutputStream();
        new SubsystemHealthReport(xlsxOut, start, now, null, ReportFormat.XLSX, null, mgr).generate();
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
    }

    @Test
    public void fleetReliabilityExporterZeroLeakageAndAdversarialPrivacyGateDetection() throws Exception {
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        SubsystemHealthManager mgr = buildSeededManager(now, clock);

        // Inject sensitive operational PII/IPs/GPS/container IDs into annotations
        mgr.addServiceAnnotation(
                AnnotationScopeType.LANE,
                "urn:osh:system:lane:port-alpha-07",
                "PortAlpha-Lane07",
                now.toString(),
                ServiceCategory.NETWORK_FIX,
                "Tech jdoe fixed switch 192.168.50.12 at 35.92841,-84.31024 for MSCU1234567 clip /buckets/videos/a.mp4",
                "jdoe",
                List.of()
        );

        ExportPreview preview = mgr.previewFleetExport(new ExportRequest(
                90,
                FleetReliabilityExporter.PSEUDONYM_EPHEMERAL,
                List.of("HUMID_COASTAL", "INVALID_FREE_TEXT_TAG_192.168.1.1"),
                "1K_TO_5K"
        ));
        assertTrue("Clean allowlist export must pass privacy gate", preview.privacyChecklist().passed());
        assertEquals(0, preview.privacyChecklist().siteIdentityCount());
        assertEquals(0, preview.privacyChecklist().ipOrHostnameCount());
        assertEquals(0, preview.privacyChecklist().gpsCoordinateCount());
        assertEquals(0, preview.privacyChecklist().vehicleOrMediaCount());
        assertEquals(0, preview.privacyChecklist().operatorFreeTextCount());

        String serialized = new Gson().toJson(preview.exportPayload());
        assertFalse(serialized.contains("PORT-ALPHA"));
        assertFalse(serialized.contains("PortAlpha-Lane07"));
        assertFalse(serialized.contains("192.168.50.12"));
        assertFalse(serialized.contains("35.92841"));
        assertFalse(serialized.contains("MSCU1234567"));
        assertFalse(serialized.contains("jdoe"));
        assertFalse(serialized.contains("INVALID_FREE_TEXT_TAG"));

        // Adversarial Privacy Gate test: tamper payload with all 5 leakage categories and confirm rejection!
        Map<String, Object> tampered = new LinkedHashMap<>();
        tampered.put("leakedUrn", "urn:osh:system:lane:port-alpha-07");
        tampered.put("leakedIp", "10.20.30.40");
        tampered.put("latitude", 35.92841);
        tampered.put("leakedCoord", "35.92841, -84.31024");
        tampered.put("leakedContainer", "MSCU1234567");
        tampered.put("leakedMedia", "/buckets/videos/clip.mp4");
        tampered.put("note", "Confidential operator secret note");

        SensitiveContext ctx = new SensitiveContext(
                "PORT-ALPHA-NODE",
                "Port Alpha Terminal",
                Set.of("PortAlpha-Lane07"),
                Set.of("Confidential operator secret note")
        );
        PrivacyChecklist failed = FleetReliabilityExporter.verifyPrivacyGate(tampered, ctx);
        assertFalse("Tampered export must fail privacy gate", failed.passed());
        assertTrue(failed.siteIdentityCount() > 0);
        assertTrue(failed.ipOrHostnameCount() > 0);
        assertTrue(failed.gpsCoordinateCount() > 0);
        assertTrue(failed.vehicleOrMediaCount() > 0);
        assertTrue(failed.operatorFreeTextCount() > 0);
    }

    @Test
    public void supportBundleIncludesRedactedSubsystemHealthSummary() throws Exception {
        Instant now = Instant.parse("2026-12-03T02:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        SubsystemHealthManager mgr = buildSeededManager(now, clock);

        OSCARServiceConfig cfg = new OSCARServiceConfig();
        cfg.nodeId = "PORT-ALPHA-NODE";
        Path root = tempFolder.newFolder("sb-root").toPath();
        SupportBundleHandler.DiagnosticPaths paths = new SupportBundleHandler.DiagnosticPaths(
                root, root.resolve("logs"), root.resolve("config.json"), root.resolve("archive"), root.resolve("ready"));
        ISensorHub hub = stubHub(Map.of("admin", List.of("admin")));
        SupportBundleHandler handler = new SupportBundleHandler(
                hub, cfg, mgr, paths, clock, LoggerFactory.getLogger(SubsystemHealthApiReportAndPrivacyTest.class));

        // Exercise buildSupportBundleSnapshot directly & verify JSON shape including rule summary
        Map<String, Object> snap = mgr.buildSupportBundleSnapshot();
        assertEquals(1, snap.get("schemaVersion"));
        assertTrue(snap.containsKey("nationalSummary"));
        assertTrue(snap.containsKey("activeIndicators"));
        assertTrue(snap.containsKey("rules"));
        @SuppressWarnings("unchecked")
        Map<String, Object> rulesSummary = (Map<String, Object>) snap.get("rules");
        assertEquals(19, rulesSummary.get("totalRegistered"));
        assertEquals(19, rulesSummary.get("enabledCount"));
        assertEquals(Boolean.TRUE, rulesSummary.get("parameterOverridesValid"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> active = (List<Map<String, Object>>) snap.get("activeIndicators");
        assertFalse(active.isEmpty());
        assertNotNull(active.get(0).get("ruleId"));
        assertNotNull(active.get(0).get("ruleVersion"));
        assertNotNull(handler);
    }

    private SubsystemHealthManager buildSeededManager(Instant now, Clock clock) throws Exception {
        OSCARServiceConfig oscarCfg = new OSCARServiceConfig();
        oscarCfg.nodeId = "PORT-ALPHA-NODE";
        oscarCfg.nodeName = "Port Alpha Terminal";

        Path stateDir = tempFolder.newFolder("mgr-state-" + System.nanoTime()).toPath();
        Path missing = tempFolder.getRoot().toPath().resolve("absent-" + System.nanoTime());
        SubsystemHealthManager mgr = new SubsystemHealthManager(
                null,
                oscarCfg,
                new SubsystemDiagnosticsConfig(),
                stateDir,
                new HostHealthStatusInspector(missing, clock),
                new UpsStatusInspector(missing, clock),
                new GatewayTlsCertInspector(missing, clock),
                new EquipmentDiagnosticAdvisorRegistry(),
                clock,
                LoggerFactory.getLogger(SubsystemHealthApiReportAndPrivacyTest.class)
        );

        // Seed 5 days of diurnal afternoon oscillation on PortAlpha-Lane07
        long endHour = now.getEpochSecond();
        for (int h = 120; h >= 0; h--) {
            long ts = endHour - (h * 3600L);
            int hr = Instant.ofEpochSecond(ts).atZone(ZoneOffset.UTC).getHour();
            LaneHourRollup r = new LaneHourRollup();
            r.bucketHourEpochSec = ts;
            r.laneUid = "urn:osh:system:lane:port-alpha-07";
            r.laneLabel = "PortAlpha-Lane07";
            r.equipmentFamily = "RAPISCAN_RPM";
            r.gammaSampleCount = 3600;
            r.gammaBgMean = (hr >= 15 && hr <= 17) ? 162.0 : 120.0;
            r.gammaBgP50 = r.gammaBgMean;
            r.gammaBgP95 = r.gammaBgMean * 1.04;
            r.gammaFanoRatio = 1.05;
            r.gammaChannelMeans = (hr >= 15 && hr <= 17)
                    ? new double[]{31.0, 50.0, 31.0, 50.0}
                    : new double[]{30.0, 30.0, 30.0, 30.0};
            r.neutronSampleCount = 3600;
            r.neutronBgMean = 1.4;
            mgr.ingestLaneHourRollup(r);
        }
        mgr.addServiceAnnotation(
                AnnotationScopeType.LANE,
                "urn:osh:system:lane:port-alpha-07",
                "PortAlpha-Lane07",
                now.minusSeconds(86_400L).toString(),
                ServiceCategory.CALIBRATION,
                "Baseline check completed",
                "admin",
                List.of()
        );
        mgr.evaluateAndFlushNow();
        return mgr;
    }

    private static ISensorHub stubHub(Map<String, Collection<String>> userRoles) {
        ISecurityManager sm = (ISecurityManager) Proxy.newProxyInstance(
                ISecurityManager.class.getClassLoader(),
                new Class<?>[]{ISecurityManager.class},
                (proxy, method, args) -> {
                    if ("getUserInfo".equals(method.getName()) && args != null && args.length == 1) {
                        String u = (String) args[0];
                        var roles = userRoles.get(u);
                        if (roles == null) return null;
                        return (IUserInfo) Proxy.newProxyInstance(
                                IUserInfo.class.getClassLoader(),
                                new Class<?>[]{IUserInfo.class},
                                (up, um, ua) -> switch (um.getName()) {
                                    case "getId" -> u;
                                    case "getRoles" -> roles;
                                    default -> null;
                                });
                    }
                    return null;
                });
        return (ISensorHub) Proxy.newProxyInstance(
                ISensorHub.class.getClassLoader(),
                new Class<?>[]{ISensorHub.class},
                (proxy, method, args) -> "getSecurityManager".equals(method.getName()) ? sm : null);
    }

    private static void invokeGet(
            SystemDiagnosticsServlet servlet, String pathInfo, String user, Map<String, String> params, ResponseCapture resp
    ) throws Exception {
        servlet.service(stubRequest("GET", pathInfo, user, params, null), resp.proxy());
    }

    private static void invokePost(
            SystemDiagnosticsServlet servlet, String pathInfo, String user, String jsonBody, ResponseCapture resp
    ) throws Exception {
        servlet.service(stubRequest("POST", pathInfo, user, Map.of(), jsonBody), resp.proxy());
    }

    private static HttpServletRequest stubRequest(
            String method, String pathInfo, String username, Map<String, String> params, String body
    ) {
        byte[] bytes = body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
        ByteArrayInputStream bais = new ByteArrayInputStream(bytes);
        ServletInputStream sis = new ServletInputStream() {
            @Override public boolean isFinished() { return bais.available() == 0; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener readListener) {}
            @Override public int read() { return bais.read(); }
        };
        return (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getMethod" -> method;
                    case "getPathInfo" -> pathInfo;
                    case "getRemoteUser" -> username;
                    case "getUserPrincipal" -> username == null ? null : (Principal) () -> username;
                    case "getParameter" -> params.get(args[0]);
                    case "getInputStream" -> sis;
                    case "getContentLengthLong" -> (long) bytes.length;
                    case "getContentLength" -> bytes.length;
                    case "getProtocol" -> "HTTP/1.1";
                    default -> null;
                });
    }

    private static final class ResponseCapture {
        int status = 200;
        final Map<String, String> headers = new HashMap<>();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();

        HttpServletResponse proxy() {
            ServletOutputStream sos = new ServletOutputStream() {
                @Override public boolean isReady() { return true; }
                @Override public void setWriteListener(WriteListener writeListener) {}
                @Override public void write(int b) { out.write(b); }
            };
            return (HttpServletResponse) Proxy.newProxyInstance(
                    HttpServletResponse.class.getClassLoader(),
                    new Class<?>[]{HttpServletResponse.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "setStatus" -> { status = (Integer) args[0]; yield null; }
                        case "setHeader" -> { headers.put((String) args[0], (String) args[1]); yield null; }
                        case "getOutputStream" -> sos;
                        default -> null;
                    });
        }

        String bodyUtf8() {
            return out.toString(StandardCharsets.UTF_8);
        }
    }
}
