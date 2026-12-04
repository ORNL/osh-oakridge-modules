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

package com.botts.impl.service.oscar.diagnostics;

import com.botts.impl.service.oscar.diagnostics.health.FleetReliabilityExporter.ExportPreview;
import com.botts.impl.service.oscar.diagnostics.health.FleetReliabilityExporter.ExportRequest;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthManager;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthManager.AcknowledgeResult;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthManager.BatchAcknowledgeResult;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.AckAction;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.AnnotationScopeType;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.BackfillAction;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.BackfillStatus;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DiagnosticIndicator;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.ServiceAnnotation;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.ServiceCategory;
import com.botts.impl.service.oscar.security.OscarServletSecurity;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.sensorhub.api.ISensorHub;
import org.slf4j.Logger;

import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Authenticated diagnostics servlet mounted at {@code /sensorhub/oscar/diagnostics/*}.
 *
 * <ul>
 *   <li>{@code GET /tls-status}: public X.509 expiry status and trust certificate metadata.</li>
 *   <li>{@code GET /tls-certificate}: downloads the public X.509 PEM trust certificate.</li>
 *   <li>{@code GET /ups-status}: read-only host UPS telemetry snapshot.</li>
 *   <li>{@code GET /subsystems}: holistic predictive subsystem health console payload.</li>
 *   <li>{@code GET /national-summary}: lightweight site health rollup (allows federation read accounts).</li>
 *   <li>{@code GET /lanes/{laneUid}/trends}: per-lane peer envelope, diurnal matrix, and fault ticks.</li>
 *   <li>{@code GET /mobile/{deviceUid}/trends}: per-mobile battery, stabilization, K-40/FWHM, and RTC series.</li>
 *   <li>{@code GET /host/trends}: host SMART wear, thermal, UPS power quality, disk forecast, and engine vitals.</li>
 *   <li>{@code GET /advisors}: registered Layer 2 {@code EquipmentDiagnosticAdvisor} plugins.</li>
 *   <li>{@code POST /subsystems/{indicatorId}/acknowledge}: smart re-arming snooze/defer/dismiss/resolve/reopen ({@code operator}/{@code admin}).</li>
 *   <li>{@code POST /subsystems/acknowledge-batch}: atomic bulk multi-select triage (up to 100 indicators) with per-target grouped service annotations ({@code operator}/{@code admin}).</li>
 *   <li>{@code POST /service-annotations}: log maintenance/calibration annotation ({@code operator}/{@code admin}).</li>
 *   <li>{@code POST /fleet-export/preview}, {@code POST /fleet-export/download}: allowlist-only voluntary
 *       privacy-preserving fleet reliability export with automated PII/IP redaction gate ({@code admin}).</li>
 *   <li>{@code POST /backfill}: controls the bounded newest-first historical rollup backfill worker
 *       ({@code start}, {@code pause}, {@code resume}, {@code rebuild}; {@code admin}).</li>
 * </ul>
 */
public final class SystemDiagnosticsServlet extends HttpServlet {

    public static final String ENDPOINT_WILDCARD = "/oscar/diagnostics/*";
    public static final String PUBLIC_SERVLET_PREFIX = "/sensorhub/oscar/diagnostics";

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    private static final DateTimeFormatter FILE_TS_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final ISensorHub hub;
    private final GatewayTlsCertInspector tlsInspector;
    private final UpsStatusInspector upsInspector;
    private final SubsystemHealthManager healthManager;
    private final Logger logger;

    public SystemDiagnosticsServlet(Logger logger) {
        this(null, new GatewayTlsCertInspector(), new UpsStatusInspector(), null, logger);
    }

    public SystemDiagnosticsServlet(ISensorHub hub, Logger logger) {
        this(hub, new GatewayTlsCertInspector(), new UpsStatusInspector(), null, logger);
    }

    public SystemDiagnosticsServlet(ISensorHub hub, SubsystemHealthManager healthManager, Logger logger) {
        this(hub, new GatewayTlsCertInspector(), new UpsStatusInspector(), healthManager, logger);
    }

    public SystemDiagnosticsServlet(GatewayTlsCertInspector tlsInspector, Logger logger) {
        this(null, tlsInspector, new UpsStatusInspector(), null, logger);
    }

    public SystemDiagnosticsServlet(ISensorHub hub, GatewayTlsCertInspector tlsInspector, Logger logger) {
        this(hub, tlsInspector, new UpsStatusInspector(), null, logger);
    }

    public SystemDiagnosticsServlet(
            GatewayTlsCertInspector tlsInspector,
            UpsStatusInspector upsInspector,
            Logger logger) {
        this(null, tlsInspector, upsInspector, null, logger);
    }

    public SystemDiagnosticsServlet(
            ISensorHub hub,
            GatewayTlsCertInspector tlsInspector,
            UpsStatusInspector upsInspector,
            Logger logger) {
        this(hub, tlsInspector, upsInspector, null, logger);
    }

    public SystemDiagnosticsServlet(
            ISensorHub hub,
            GatewayTlsCertInspector tlsInspector,
            UpsStatusInspector upsInspector,
            SubsystemHealthManager healthManager,
            Logger logger) {
        this.hub = hub;
        this.tlsInspector = Objects.requireNonNull(tlsInspector, "tlsInspector");
        this.upsInspector = Objects.requireNonNull(upsInspector, "upsInspector");
        this.healthManager = healthManager;
        this.logger = logger;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String user = OscarServletSecurity.resolveUsername(req);
        if (user == null || user.isBlank()) {
            sendJsonError(resp, HttpServletResponse.SC_UNAUTHORIZED, "Authentication required");
            return;
        }
        String sub = normalizeSubpath(req);

        // /national-summary explicitly allows federation svc-fed-* read tokens alongside interactive users.
        if ("/national-summary".equals(sub)) {
            if (!OscarServletSecurity.hasAnyRole(hub, req, user, OscarServletSecurity.ROLES_ANY_OSCAR_USER)) {
                sendJsonError(resp, HttpServletResponse.SC_FORBIDDEN, "Valid OSCAR user or federation role required");
                return;
            }
            if (healthManager == null) {
                sendJsonError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Subsystem health diagnostics unavailable");
                return;
            }
            sendJson(resp, HttpServletResponse.SC_OK, healthManager.getNationalSummaryPayload());
            return;
        }

        if (!OscarServletSecurity.hasValidInteractiveUserRole(hub, req, user)) {
            sendJsonError(resp, HttpServletResponse.SC_FORBIDDEN, "Valid OSCAR user role required");
            return;
        }

        // Preserve existing endpoints untouched
        if ("/tls-status".equals(sub)) {
            GatewayTlsCertInspector.GatewayTlsStatus status = tlsInspector.inspect();
            sendJson(resp, HttpServletResponse.SC_OK, status.toMap());
            return;
        }
        if ("/ups-status".equals(sub)) {
            UpsStatusInspector.UpsStatus status = upsInspector.inspect();
            sendJson(resp, HttpServletResponse.SC_OK, status.toMap());
            return;
        }
        if ("/tls-certificate".equals(sub)) {
            boolean fullChain = "chain".equalsIgnoreCase(req.getParameter("scope"));
            var downloadOpt = tlsInspector.exportTrustCertificate(fullChain);
            if (downloadOpt.isEmpty()) {
                sendJsonError(resp, HttpServletResponse.SC_NOT_FOUND, "HTTPS gateway certificate is unavailable");
                return;
            }
            GatewayTlsCertInspector.TrustCertificateDownload cert = downloadOpt.get();
            byte[] pemBytes = cert.pem().getBytes(StandardCharsets.US_ASCII);
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentType("application/x-x509-ca-cert");
            resp.setHeader("Content-Disposition", "attachment; filename=\"" + cert.filename() + "\"");
            resp.setHeader("Cache-Control", "no-store");
            resp.setHeader("X-Content-Type-Options", "nosniff");
            resp.setHeader("X-OSCAR-Cert-Is-CA", String.valueOf(cert.isCa()));
            if (cert.sha256Fingerprint() != null) {
                resp.setHeader("X-OSCAR-Cert-SHA256", cert.sha256Fingerprint());
            }
            resp.setContentLength(pemBytes.length);
            resp.getOutputStream().write(pemBytes);
            return;
        }

        // Predictive Subsystem Health endpoints
        if ("/subsystems".equals(sub)) {
            if (healthManager == null) {
                sendJsonError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Subsystem health diagnostics unavailable");
                return;
            }
            String domain = req.getParameter("domain");
            String view = req.getParameter("view");
            boolean includeDismissed = "true".equalsIgnoreCase(req.getParameter("includeDismissed"));
            int windowDays = parseIntParam(req.getParameter("windowDays"), 30);
            sendJson(resp, HttpServletResponse.SC_OK,
                    healthManager.getSubsystemsPayload(domain, view, includeDismissed, windowDays));
            return;
        }

        if ("/advisors".equals(sub)) {
            if (healthManager == null) {
                sendJsonError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Subsystem health diagnostics unavailable");
                return;
            }
            sendJson(resp, HttpServletResponse.SC_OK, healthManager.getAdvisorsPayload());
            return;
        }

        if ("/rules".equals(sub)) {
            if (healthManager == null) {
                sendJsonError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Subsystem health diagnostics unavailable");
                return;
            }
            sendJson(resp, HttpServletResponse.SC_OK, healthManager.getRulesPayload());
            return;
        }

        if ("/host/trends".equals(sub)) {
            if (healthManager == null) {
                sendJsonError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Subsystem health diagnostics unavailable");
                return;
            }
            int days = parseIntParam(req.getParameter("days"), 30);
            sendJson(resp, HttpServletResponse.SC_OK, healthManager.getHostTrendsPayload(days));
            return;
        }

        if (sub.startsWith("/lanes/") && sub.endsWith("/trends")) {
            if (healthManager == null) {
                sendJsonError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Subsystem health diagnostics unavailable");
                return;
            }
            String encodedUid = sub.substring("/lanes/".length(), sub.length() - "/trends".length());
            String laneUid = decodePathSegment(encodedUid);
            if (laneUid == null || laneUid.isBlank()) {
                sendJsonError(resp, HttpServletResponse.SC_BAD_REQUEST, "Lane identifier is required");
                return;
            }
            int days = parseIntParam(req.getParameter("days"), 30);
            Map<String, Object> trends = healthManager.getLaneTrendsPayload(laneUid, days);
            if (trends == null) {
                sendJsonError(resp, HttpServletResponse.SC_NOT_FOUND, "Unknown lane: " + laneUid);
                return;
            }
            sendJson(resp, HttpServletResponse.SC_OK, trends);
            return;
        }

        if (sub.startsWith("/mobile/") && sub.endsWith("/trends")) {
            if (healthManager == null) {
                sendJsonError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Subsystem health diagnostics unavailable");
                return;
            }
            String encodedUid = sub.substring("/mobile/".length(), sub.length() - "/trends".length());
            String deviceUid = decodePathSegment(encodedUid);
            if (deviceUid == null || deviceUid.isBlank()) {
                sendJsonError(resp, HttpServletResponse.SC_BAD_REQUEST, "Mobile device identifier is required");
                return;
            }
            int days = parseIntParam(req.getParameter("days"), 90);
            Map<String, Object> trends = healthManager.getMobileTrendsPayload(deviceUid, days);
            if (trends == null) {
                sendJsonError(resp, HttpServletResponse.SC_NOT_FOUND, "Unknown mobile unit: " + deviceUid);
                return;
            }
            sendJson(resp, HttpServletResponse.SC_OK, trends);
            return;
        }

        sendJsonError(resp, HttpServletResponse.SC_NOT_FOUND, "Unknown diagnostics endpoint: " + sub);
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String user = OscarServletSecurity.resolveUsername(req);
        if (user == null || user.isBlank()) {
            sendJsonError(resp, HttpServletResponse.SC_UNAUTHORIZED, "Authentication required");
            return;
        }
        String sub = normalizeSubpath(req);
        if (healthManager == null) {
            sendJsonError(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Subsystem health diagnostics unavailable");
            return;
        }

        try {
            if ("/subsystems/acknowledge-batch".equals(sub)) {
                if (!OscarServletSecurity.isOperatorOrAdmin(hub, req, user)) {
                    sendJsonError(resp, HttpServletResponse.SC_FORBIDDEN, "Operator or Administrator role required");
                    return;
                }
                JsonObject body = OscarServletSecurity.readBoundedJsonObject(req);
                List<String> indicatorIds = getStringList(body, "indicatorIds");
                AckAction action = AckAction.parse(getStringOrNull(body, "action"));
                String note = getStringOrNull(body, "note");
                boolean createAnn = getBoolean(body, "createServiceAnnotation", false);
                ServiceCategory cat = ServiceCategory.parse(getStringOrNull(body, "serviceCategory"));

                BatchAcknowledgeResult res = healthManager.acknowledgeIndicatorsBatch(
                        indicatorIds, action, note, user, createAnn, cat);

                List<Map<String, Object>> indicatorMaps = new ArrayList<>(res.updatedIndicators().size());
                for (DiagnosticIndicator ind : res.updatedIndicators()) {
                    indicatorMaps.add(ind.toMap());
                }
                List<Map<String, Object>> annotationMaps = new ArrayList<>(res.serviceAnnotations().size());
                for (ServiceAnnotation ann : res.serviceAnnotations()) {
                    annotationMaps.add(ann.toMap());
                }

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("requestedCount", res.requestedCount());
                out.put("updatedCount", indicatorMaps.size());
                out.put("notFoundCount", res.notFoundIds().size());
                out.put("indicators", indicatorMaps);
                out.put("serviceAnnotations", annotationMaps);
                out.put("notFoundIds", res.notFoundIds());
                sendJson(resp, HttpServletResponse.SC_OK, out);
                return;
            }

            if (sub.startsWith("/subsystems/") && sub.endsWith("/acknowledge")) {
                if (!OscarServletSecurity.isOperatorOrAdmin(hub, req, user)) {
                    sendJsonError(resp, HttpServletResponse.SC_FORBIDDEN, "Operator or Administrator role required");
                    return;
                }
                String encodedId = sub.substring("/subsystems/".length(), sub.length() - "/acknowledge".length());
                String indicatorId = decodePathSegment(encodedId);
                if (indicatorId == null || indicatorId.isBlank()) {
                    sendJsonError(resp, HttpServletResponse.SC_BAD_REQUEST, "indicatorId is required");
                    return;
                }
                JsonObject body = OscarServletSecurity.readBoundedJsonObject(req);
                AckAction action = AckAction.parse(getStringOrNull(body, "action"));
                String note = getStringOrNull(body, "note");
                boolean createAnn = getBoolean(body, "createServiceAnnotation", false);
                ServiceCategory cat = ServiceCategory.parse(getStringOrNull(body, "serviceCategory"));

                AcknowledgeResult res = healthManager.acknowledgeIndicator(
                        indicatorId, action, note, user, createAnn, cat);
                if (res == null) {
                    sendJsonError(resp, HttpServletResponse.SC_NOT_FOUND, "Unknown indicatorId: " + indicatorId);
                    return;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("indicator", res.indicator().toMap());
                if (res.serviceAnnotation() != null) {
                    out.put("serviceAnnotation", res.serviceAnnotation().toMap());
                }
                sendJson(resp, HttpServletResponse.SC_OK, out);
                return;
            }

            if ("/service-annotations".equals(sub)) {
                if (!OscarServletSecurity.isOperatorOrAdmin(hub, req, user)) {
                    sendJsonError(resp, HttpServletResponse.SC_FORBIDDEN, "Operator or Administrator role required");
                    return;
                }
                JsonObject body = OscarServletSecurity.readBoundedJsonObject(req);
                AnnotationScopeType scope = AnnotationScopeType.parse(getStringOrNull(body, "scopeType"));
                String targetUid = getStringOrNull(body, "targetUid");
                String targetLabel = getStringOrNull(body, "targetLabel");
                String serviceTimeUtc = getStringOrNull(body, "serviceTimeUtc");
                ServiceCategory category = ServiceCategory.parse(getStringOrNull(body, "category"));
                String summary = getStringOrNull(body, "summary");
                List<String> linked = getStringList(body, "linkedIndicatorIds");

                ServiceAnnotation ann = healthManager.addServiceAnnotation(
                        scope, targetUid, targetLabel, serviceTimeUtc, category, summary, user, linked);
                sendJson(resp, HttpServletResponse.SC_CREATED, ann.toMap());
                return;
            }

            if ("/fleet-export/preview".equals(sub) || "/fleet-export/download".equals(sub)) {
                if (!OscarServletSecurity.isAdmin(hub, req, user)) {
                    sendJsonError(resp, HttpServletResponse.SC_FORBIDDEN, "Administrator role required");
                    return;
                }
                JsonObject body = OscarServletSecurity.readBoundedJsonObject(req);
                ExportRequest exportReq = new ExportRequest(
                        getInt(body, "windowDays", 90),
                        getStringOrNull(body, "pseudonymMode"),
                        getStringList(body, "climateTags"),
                        getStringOrNull(body, "dailyThroughputTier")
                );
                ExportPreview preview = healthManager.previewFleetExport(exportReq);
                if ("/fleet-export/preview".equals(sub)) {
                    sendJson(resp, HttpServletResponse.SC_OK, preview.toMap());
                    return;
                }
                if (!preview.privacyChecklist().passed()) {
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("error", "Fleet reliability export failed automated privacy redaction verification");
                    err.put("privacyChecklist", preview.privacyChecklist().toMap());
                    sendJson(resp, 422, err);
                    return;
                }
                byte[] bytes = GSON.toJson(preview.exportPayload()).getBytes(StandardCharsets.UTF_8);
                String filename = "oscar-fleet-reliability-" + FILE_TS_FORMAT.format(Instant.now()) + ".json";
                resp.setStatus(HttpServletResponse.SC_OK);
                resp.setContentType("application/json; charset=UTF-8");
                resp.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
                resp.setHeader("Cache-Control", "no-store");
                resp.setHeader("X-Content-Type-Options", "nosniff");
                resp.setContentLength(bytes.length);
                resp.getOutputStream().write(bytes);
                return;
            }

            if ("/backfill".equals(sub)) {
                if (!OscarServletSecurity.isAdmin(hub, req, user)) {
                    sendJsonError(resp, HttpServletResponse.SC_FORBIDDEN, "Administrator role required");
                    return;
                }
                JsonObject body = OscarServletSecurity.readBoundedJsonObject(req);
                BackfillAction action = BackfillAction.parse(getStringOrNull(body, "action"));
                BackfillStatus updated = healthManager.controlBackfill(action);
                sendJson(resp, HttpServletResponse.SC_OK, updated.toMap());
                return;
            }

            sendJsonError(resp, HttpServletResponse.SC_NOT_FOUND, "Unknown diagnostics POST endpoint: " + sub);
        } catch (OscarServletSecurity.PayloadTooLargeException tooLarge) {
            sendJsonError(resp, OscarServletSecurity.SC_PAYLOAD_TOO_LARGE, tooLarge.getMessage());
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException badReq) {
            sendJsonError(resp, HttpServletResponse.SC_BAD_REQUEST, badReq.getMessage());
        } catch (IOException ioe) {
            if (logger != null) {
                logger.warn("Diagnostics POST {} failed: {}", sub, ioe.getMessage());
            }
            sendJsonError(resp, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Unable to persist diagnostics update");
        }
    }

    private static String normalizeSubpath(HttpServletRequest req) {
        String pathInfo = req.getPathInfo();
        if (pathInfo == null || pathInfo.isBlank()) {
            return "/";
        }
        String normalized = pathInfo.replace('\\', '/');
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static String decodePathSegment(String raw) {
        if (raw == null) return null;
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8).trim();
        } catch (IllegalArgumentException ignored) {
            return raw.trim();
        }
    }

    private static int parseIntParam(String raw, int defaultVal) {
        if (raw == null || raw.isBlank()) {
            return defaultVal;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultVal;
        }
    }

    private static String getStringOrNull(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() ? el.getAsString() : null;
    }

    private static boolean getBoolean(JsonObject obj, String key, boolean defaultValue) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return defaultValue;
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive()) return defaultValue;
        try {
            return el.getAsBoolean();
        } catch (Exception ignored) {
            return defaultValue;
        }
    }

    private static int getInt(JsonObject obj, String key, int defaultValue) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return defaultValue;
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive()) return defaultValue;
        try {
            return el.getAsInt();
        } catch (Exception ignored) {
            return defaultValue;
        }
    }

    private static List<String> getStringList(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonArray()) return List.of();
        List<String> list = new ArrayList<>();
        for (JsonElement el : obj.getAsJsonArray(key)) {
            if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                list.add(el.getAsString());
            }
        }
        return list;
    }

    private static void sendJson(HttpServletResponse resp, int statusCode, Object payload) throws IOException {
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        resp.setStatus(statusCode);
        resp.setContentType("application/json; charset=UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.setHeader("X-Content-Type-Options", "nosniff");
        resp.setContentLength(bytes.length);
        resp.getOutputStream().write(bytes);
    }

    private static void sendJsonError(HttpServletResponse resp, int statusCode, String message) throws IOException {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("error", message);
        sendJson(resp, statusCode, err);
    }
}
