/*******************************************************************************
 * Copyright (c) 2026 Botts Innovative Research, Inc.
 * All rights reserved.
 *******************************************************************************/
package com.botts.impl.service.oscar.extensions;

import com.botts.impl.service.oscar.sandbox.SandboxSampleAssets;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.After;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class SopPackManagerTest {

    private Path tempRoot;

    @After
    public void cleanup() throws Exception {
        if (tempRoot != null && Files.exists(tempRoot)) {
            Files.walk(tempRoot)
                    .sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                        }
                    });
        }
    }

    @Test
    public void defaultSopShipsSixCoreScenariosAndAllElevenBuiltInDispositionCodes() throws Exception {
        tempRoot = Files.createTempDirectory("oscar-sop-default-test-");
        SopPackManager mgr = new SopPackManager(tempRoot.resolve("sop"), LoggerFactory.getLogger(SopPackManagerTest.class));

        assertFalse(mgr.isCustomActive());
        Map<String, Object> active = mgr.getActiveSop();
        assertEquals("default", active.get("source"));
        assertEquals("builtin", active.get("activeSource"));
        assertEquals(Boolean.FALSE, active.get("customUploaded"));
        assertEquals(Boolean.FALSE, active.get("customActive"));
        assertNull(active.get("uploadedAt"));
        assertNull(active.get("filename"));

        JsonObject pack = (JsonObject) active.get("pack");
        assertNotNull(pack);
        assertEquals("1.0", pack.get("schemaVersion").getAsString());
        assertEquals(SopPackManager.DEFAULT_PACK_ID, pack.get("packId").getAsString());
        assertEquals(SopPackManager.DEFAULT_ORG_NAME, pack.get("organizationName").getAsString());
        assertTrue(pack.has("effectiveDate"));
        assertTrue(pack.has("revision"));
        assertTrue(pack.has("contactEscalation"));
        assertTrue(pack.has("contacts"));

        JsonArray scenarios = pack.getAsJsonArray("scenarios");
        assertEquals(6, scenarios.size());
        Set<String> expectedIds = Set.of(
                "neutron-snm",
                "gamma-point-source",
                "norm-and-extended",
                "detector-fault-offline",
                "ups-power-loss",
                "hub-network-offline"
        );
        Set<String> foundIds = new HashSet<>();
        for (JsonElement el : scenarios) {
            JsonObject sc = el.getAsJsonObject();
            foundIds.add(sc.get("id").getAsString());
            assertFalse(sc.get("severity").getAsString().isBlank());
            assertFalse(sc.get("title").getAsString().isBlank());
            assertFalse(sc.get("summary").getAsString().isBlank());
            assertTrue(sc.getAsJsonArray("triggers").size() >= 1);
            assertTrue(sc.getAsJsonArray("steps").size() >= 3);
            assertTrue(sc.getAsJsonArray("doNot").size() >= 1);
        }
        assertEquals(expectedIds, foundIds);

        JsonArray disp = pack.getAsJsonArray("dispositionGuidance");
        assertEquals(11, disp.size());
        Set<Integer> codes = new HashSet<>();
        for (JsonElement el : disp) {
            JsonObject d = el.getAsJsonObject();
            int code = d.get("code").getAsInt();
            codes.add(code);
            assertFalse(d.get("label").getAsString().isBlank());
            assertFalse(d.get("whenToUse").getAsString().isBlank());
            assertFalse(d.get("example").getAsString().isBlank());
            if (code == 4) {
                assertTrue(d.get("label").getAsString().contains("NORM"));
            } else if (code == 5) {
                assertTrue(d.get("label").getAsString().contains("Declared"));
            } else if (code == 6) {
                assertTrue(d.get("doNotConfuseWith").getAsString().toLowerCase().contains("shield"));
            } else if (code == 7) {
                assertTrue(d.get("doNotConfuseWith").getAsString().toLowerCase().contains("unresolved"));
            }
        }
        assertEquals(Set.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11), codes);

        Map<String, Object> summary = mgr.getSummaryJson();
        assertEquals("default", summary.get("source"));
        assertEquals(6, summary.get("scenarioCount"));
        assertEquals(11, summary.get("dispositionGuidanceCount"));
    }

    @Test
    public void customUploadTemplateAndSamplePersistAtomicallyAcrossRestartAndResetCleanly() throws Exception {
        tempRoot = Files.createTempDirectory("oscar-sop-upload-test-");
        Path sopDir = tempRoot.resolve("sop");
        var logger = LoggerFactory.getLogger(SopPackManagerTest.class);
        SopPackManager mgr = new SopPackManager(sopDir, logger);

        // 1. Starter template round-trips verbatim
        String tpl = mgr.getTemplateJson();
        Map<String, Object> tplUploaded = mgr.uploadSop("site-sop-template.json", tpl.getBytes(StandardCharsets.UTF_8));
        assertEquals("custom", tplUploaded.get("source"));
        assertEquals(Boolean.TRUE, tplUploaded.get("customUploaded"));
        assertEquals("site-sop-template.json", tplUploaded.get("filename"));
        assertNotNull(tplUploaded.get("uploadedAt"));
        assertTrue(mgr.isCustomActive());
        assertTrue(Files.isRegularFile(sopDir.resolve("organization-sop.json")));

        // 2. Sandbox sample SOP pack validates and uploads cleanly (including plain-text inequalities)
        SandboxSampleAssets.SamplePayload samplePayload = SandboxSampleAssets.buildSample(
                SandboxSampleAssets.FILE_SAMPLE_SOP, 10099, 8554);
        assertNotNull(samplePayload);
        Map<String, Object> sampleUploaded = mgr.uploadSop(samplePayload.fileName(), samplePayload.bytes());
        assertEquals("custom", sampleUploaded.get("source"));
        assertEquals("sandbox-port-authority-sop",
                ((JsonObject) sampleUploaded.get("pack")).get("packId").getAsString());

        // 3. Upgrade-safe persistence: fresh SopPackManager restores custom SOP from disk
        SopPackManager restarted = new SopPackManager(sopDir, logger);
        restarted.restoreActiveOnStartup();
        assertTrue(restarted.isCustomActive());
        assertEquals("custom", restarted.getActiveSop().get("source"));
        assertEquals("sample-organization-sop.json", restarted.getActiveSop().get("filename"));
        assertEquals("sandbox-port-authority-sop",
                ((JsonObject) restarted.getActiveSop().get("pack")).get("packId").getAsString());

        // 4. Reset removes persisted file and restores default SOP cleanly
        Map<String, Object> afterReset = restarted.resetToDefault();
        assertFalse(restarted.isCustomActive());
        assertEquals("default", afterReset.get("source"));
        assertEquals(Boolean.FALSE, afterReset.get("customUploaded"));
        assertFalse(Files.exists(sopDir.resolve("organization-sop.json")));
    }

    @Test
    public void rejectsXssHtmlOversizeAndInvalidSchemaWhilePreservingActivePack() throws Exception {
        tempRoot = Files.createTempDirectory("oscar-sop-security-test-");
        SopPackManager mgr = new SopPackManager(tempRoot.resolve("sop"), LoggerFactory.getLogger(SopPackManagerTest.class));

        // Activate a valid custom SOP with legitimate plain-text inequalities (< 30 s, > 100 cps)
        String validCustom = """
                {
                  "schemaVersion": "1.0",
                  "packId": "port-baseline-v1",
                  "organizationName": "Oak Ridge Training Port",
                  "effectiveDate": "2026-02-01",
                  "revision": "1.2",
                  "scenarios": [
                    {
                      "id": "gamma-spike",
                      "severity": "high",
                      "title": "Gamma Spike > 100 cps (< 30 s hold)",
                      "summary": "Review camera crops and verify background delta.",
                      "triggers": ["Gamma > 100 cps"],
                      "steps": ["Inspect all 5 frames.", "Verify OCR match."],
                      "doNot": ["Do not ignore neutron alerts."]
                    }
                  ]
                }
                """;
        mgr.uploadSop("valid-port-sop.json", validCustom.getBytes(StandardCharsets.UTF_8));
        assertTrue(mgr.isCustomActive());

        // 1. Rejects <script> tag
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop(
                "xss-script.json",
                validCustom.replace("Inspect all 5 frames.", "<script>alert(1)</script>").getBytes(StandardCharsets.UTF_8)));

        // 2. Rejects unclosed <script
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop(
                "xss-unclosed.json",
                validCustom.replace("Inspect all 5 frames.", "<SCRIPT src=evil").getBytes(StandardCharsets.UTF_8)));

        // 3. Rejects arbitrary HTML tags (<img ...>, <b>)
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop(
                "xss-img.json",
                validCustom.replace("Inspect all 5 frames.", "<img src=x onerror=alert(1)>").getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop(
                "html-bold.json",
                validCustom.replace("Inspect all 5 frames.", "<b>Inspect</b>").getBytes(StandardCharsets.UTF_8)));

        // 4. Rejects javascript: URI
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop(
                "xss-uri.json",
                validCustom.replace("Inspect all 5 frames.", "javascript:alert(1)").getBytes(StandardCharsets.UTF_8)));

        // 5. Rejects oversized payload (> 256 KiB)
        String padding = "A".repeat(SopPackManager.MAX_SOP_BYTES + 128);
        String oversized = "{\"organizationName\":\"Big Org\",\"notes\":\"" + padding + "\","
                + "\"scenarios\":[{\"id\":\"s1\",\"title\":\"T\",\"steps\":[\"Do X\"]}]}";
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop(
                "too-big.json", oversized.getBytes(StandardCharsets.UTF_8)));

        // 6. Rejects invalid JSON / missing required fields / bad severity / duplicate scenario IDs
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop("bad.json", "{not-json".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop("arr.json", "[]".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop("no-org.json",
                "{\"scenarios\":[{\"id\":\"s1\",\"title\":\"T\",\"steps\":[\"Do X\"]}]}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop("empty-sections.json",
                "{\"organizationName\":\"Empty Org\"}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop("bad-sev.json",
                "{\"organizationName\":\"Org\",\"scenarios\":[{\"id\":\"s1\",\"severity\":\"bogus\",\"title\":\"T\",\"steps\":[\"Do X\"]}]}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop("dup-id.json",
                "{\"organizationName\":\"Org\",\"scenarios\":[{\"id\":\"s1\",\"title\":\"A\",\"steps\":[\"Do A\"]},{\"id\":\"s1\",\"title\":\"B\",\"steps\":[\"Do B\"]}]}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> mgr.uploadSop("bad-ext.txt",
                validCustom.getBytes(StandardCharsets.UTF_8)));

        // Previously valid active custom SOP must remain intact after all rejected uploads
        assertTrue(mgr.isCustomActive());
        assertEquals("port-baseline-v1", ((JsonObject) mgr.getActiveSop().get("pack")).get("packId").getAsString());
    }
}
