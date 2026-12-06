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

package com.botts.impl.service.oscar.diagnostics.health.rules;

import com.botts.impl.service.oscar.diagnostics.GatewayTlsCertInspector.GatewayTlsStatus;
import com.botts.impl.service.oscar.diagnostics.health.HostHealthStatusInspector.HostHealthStatus;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DtcCode;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.HostHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.Severity;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentProfile;
import com.botts.impl.service.oscar.diagnostics.health.rule.AssessmentContext;
import com.botts.impl.service.oscar.diagnostics.health.rule.BuiltinSubsystemAssessmentRules;
import com.botts.impl.service.oscar.diagnostics.health.rule.RuleParameterDescriptor;
import com.botts.impl.service.oscar.diagnostics.health.rule.SubsystemAssessmentRule;
import com.botts.impl.service.oscar.diagnostics.health.rule.TriggeredAssessment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Built-in Rule #17 ({@code DIAG-HOST-STORAGE-THERMAL}): Host SMART Wear, Thermal Throttling,
 * Disk Burn &amp; TLS Expiry.
 */
public final class HostStorageThermalRule implements SubsystemAssessmentRule {

    private static final double MIN_DISK_PROJECTION_SPAN_DAYS = 3.0;
    private static final long DISK_PROJECTION_WINDOW_SECONDS = 30L * 86_400L;

    private static final List<String> SUPPORTED_FAMILIES = List.of("HOST_SERVER", "*");

    private static final List<RuleParameterDescriptor> PARAMETERS = List.of(
            RuleParameterDescriptor.ofDouble(
                    "nvmeWearThresholdPct", 80.0, 50.0, 99.0, "%",
                    "NVMe or USB SSD SMART percentage-used warning threshold"),
            RuleParameterDescriptor.ofDouble(
                    "diskUsedThresholdPct", 85.0, 60.0, 98.0, "%",
                    "Host disk utilization warning threshold"),
            RuleParameterDescriptor.ofDouble(
                    "diskProjectionDaysThreshold", 30.0, 3.0, 180.0, "days",
                    "Projected days remaining until 85% disk utilization warning threshold"),
            RuleParameterDescriptor.ofInt(
                    "thermalThrottleHours24h", 3, 1, 24, "hours",
                    "Hours with CPU thermal throttling in 24h"),
            RuleParameterDescriptor.ofInt(
                    "tlsExpiryDaysThreshold", 30, 3, 90, "days",
                    "Gateway HTTPS TLS certificate days remaining warning threshold")
    );

    @Override
    public String ruleId() {
        return BuiltinSubsystemAssessmentRules.RULE_HOST_STORAGE_THERMAL;
    }

    @Override
    public String version() {
        return BuiltinSubsystemAssessmentRules.BUILTIN_VERSION;
    }

    @Override
    public String displayName() {
        return "Host SMART Wear, Thermal Throttling, Disk Burn & TLS Expiry";
    }

    @Override
    public String description() {
        return "Evaluates NVMe/USB SSD SMART wear & media errors, CPU thermal throttling, projected days to 85% disk utilization, stale verified backups, and gateway TLS certificate expiration.";
    }

    @Override
    public DtcCode targetDtc() {
        return DtcCode.DIAG_HOST_STORAGE_THERMAL;
    }

    @Override
    public List<String> supportedFamilies() {
        return SUPPORTED_FAMILIES;
    }

    @Override
    public boolean supports(EquipmentProfile profile) {
        return true;
    }

    @Override
    public List<RuleParameterDescriptor> parameterDescriptors() {
        return PARAMETERS;
    }

    @Override
    public List<TriggeredAssessment> evaluate(AssessmentContext ctx) {
        return evaluate(ctx, ruleId(), version());
    }

    public static Double computeProjectedDaysTo85PctDisk(List<HostHourRollup> hostRollups, HostHealthStatus latestSnap) {
        Double snapPct = latestSnap != null ? latestSnap.diskUsedPct() : null;
        if (snapPct != null && snapPct >= 85.0) {
            return 0.0;
        }
        Double currentPct = snapPct;
        long latestRollupSec = Long.MIN_VALUE;
        if (hostRollups != null && !hostRollups.isEmpty()) {
            for (HostHourRollup r : hostRollups) {
                if (r != null && r.diskUsedPct != null && r.bucketHourEpochSec >= latestRollupSec) {
                    latestRollupSec = r.bucketHourEpochSec;
                    currentPct = r.diskUsedPct;
                }
            }
        }
        if (currentPct == null) {
            return null;
        }
        if (currentPct >= 85.0) {
            return 0.0;
        }
        if (latestRollupSec == Long.MIN_VALUE || hostRollups == null || hostRollups.size() < 2) {
            return null;
        }
        long windowStartSec = latestRollupSec - DISK_PROJECTION_WINDOW_SECONDS;
        long t0 = Long.MAX_VALUE;
        for (HostHourRollup r : hostRollups) {
            if (r != null && r.diskUsedPct != null && r.bucketHourEpochSec >= windowStartSec
                    && r.bucketHourEpochSec < t0) {
                t0 = r.bucketHourEpochSec;
            }
        }
        if (t0 == Long.MAX_VALUE) {
            return null;
        }
        List<double[]> points = new ArrayList<>(); // [dayOffset, diskUsedPct]
        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        for (HostHourRollup r : hostRollups) {
            if (r != null && r.diskUsedPct != null && r.bucketHourEpochSec >= windowStartSec) {
                double x = (r.bucketHourEpochSec - t0) / 86_400.0;
                points.add(new double[]{x, r.diskUsedPct});
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
            }
        }
        if (points.size() < 2) {
            return null;
        }
        double spanDays = maxX - minX;
        if (spanDays < MIN_DISK_PROJECTION_SPAN_DAYS) {
            return null;
        }
        double meanX = 0.0;
        double meanY = 0.0;
        for (double[] pt : points) {
            meanX += pt[0];
            meanY += pt[1];
        }
        meanX /= points.size();
        meanY /= points.size();
        double num = 0.0;
        double den = 0.0;
        for (double[] pt : points) {
            double dx = pt[0] - meanX;
            num += dx * (pt[1] - meanY);
            den += dx * dx;
        }
        if (den <= 1e-9) {
            return null;
        }
        double slopePctPerDay = num / den;
        if (slopePctPerDay <= 0.01) {
            return null;
        }
        return SubsystemHealthModels.round1((85.0 - currentPct) / slopePctPerDay);
    }

    public static List<TriggeredAssessment> evaluate(
            AssessmentContext ctx,
            String ruleId,
            String ruleVersion
    ) {
        long window24hStart = ctx.evaluatedAtEpochSec() - 86_400L;
        List<HostHourRollup> hostRollups = ctx.hostRollups();
        HostHealthStatus snap = ctx.hostSnapshot();
        GatewayTlsStatus tls = ctx.tlsStatus();
        Double projectedDaysTo85 = ctx.projectedDaysTo85PctDisk();

        double nvmeWearThrPct = ctx.paramDouble(ruleId, "nvmeWearThresholdPct", 80.0, 50.0, 99.0);
        double diskUsedThrPct = ctx.paramDouble(ruleId, "diskUsedThresholdPct", 85.0, 60.0, 98.0);
        double diskProjDaysThr = ctx.paramDouble(ruleId, "diskProjectionDaysThreshold", 30.0, 3.0, 180.0);
        int throttleHoursThr = ctx.paramInt(ruleId, "thermalThrottleHours24h", 3, 1, 24);
        int tlsExpiryDaysThr = ctx.paramInt(ruleId, "tlsExpiryDaysThreshold", 30, 3, 90);

        Double nvmeWear = snap != null ? snap.nvmeWearPctUsed() : null;
        Double nvmeSpare = snap != null ? snap.nvmeAvailableSparePct() : null;
        Long nvmeMediaErrors = snap != null ? snap.nvmeMediaErrors() : null;
        Double usbWear = snap != null ? snap.usbBackupWearPctUsed() : null;
        Double backupAgeH = snap != null ? snap.hoursSinceVerifiedBackup() : null;
        Boolean backupEnabled = snap != null ? snap.backupEnabled() : null;
        Double diskPct = snap != null ? snap.diskUsedPct() : null;
        Integer tlsDays = (tls != null && tls.available() && tls.daysRemaining() != null)
                ? tls.daysRemaining().intValue() : null;

        int throttleHours24h = 0;
        for (HostHourRollup r : hostRollups) {
            if (r.bucketHourEpochSec >= window24hStart) {
                if (r.cpuThermalThrottleDelta > 0) throttleHours24h++;
                if (nvmeWear == null && r.nvmeWearPctUsed != null) nvmeWear = r.nvmeWearPctUsed;
                if (nvmeSpare == null && r.nvmeAvailableSparePct != null) nvmeSpare = r.nvmeAvailableSparePct;
                if (nvmeMediaErrors == null && r.nvmeMediaErrors != null) nvmeMediaErrors = r.nvmeMediaErrors;
                if (usbWear == null && r.usbBackupWearPctUsed != null) usbWear = r.usbBackupWearPctUsed;
                if (backupAgeH == null && r.hoursSinceVerifiedBackup != null) backupAgeH = r.hoursSinceVerifiedBackup;
                if (backupEnabled == null && r.backupEnabled != null) backupEnabled = r.backupEnabled;
                if (diskPct == null && r.diskUsedPct != null) diskPct = r.diskUsedPct;
                if (tlsDays == null && r.tlsCertDaysRemaining != null) tlsDays = r.tlsCertDaysRemaining;
            }
        }

        boolean smartWear = (nvmeWear != null && nvmeWear >= nvmeWearThrPct)
                || (usbWear != null && usbWear >= nvmeWearThrPct)
                || (nvmeSpare != null && nvmeSpare <= 15.0)
                || (nvmeMediaErrors != null && nvmeMediaErrors > 0L);
        boolean thermalThrottle = throttleHours24h >= throttleHoursThr;
        boolean diskBurn = (projectedDaysTo85 != null && projectedDaysTo85 <= diskProjDaysThr)
                || (diskPct != null && diskPct >= diskUsedThrPct);
        boolean staleBackup = Boolean.TRUE.equals(backupEnabled) && backupAgeH != null && backupAgeH > 48.0;
        boolean tlsExpiry = tlsDays != null && tlsDays <= tlsExpiryDaysThr;

        if (smartWear || thermalThrottle || diskBurn || staleBackup || tlsExpiry) {
            List<String> parts = new ArrayList<>();
            boolean critical = false;
            if (smartWear) {
                if (nvmeMediaErrors != null && nvmeMediaErrors > 0L) critical = true;
                if (nvmeWear != null && nvmeWear >= 90.0) critical = true;
                if (nvmeSpare != null && nvmeSpare <= 10.0) critical = true;
                parts.add(String.format(Locale.US, "SMART health warning (NVMe wear=%s%%, spare=%s%%, mediaErrors=%s, USB wear=%s%%)",
                        nvmeWear != null ? SubsystemHealthModels.round1(nvmeWear) : "n/a",
                        nvmeSpare != null ? SubsystemHealthModels.round1(nvmeSpare) : "n/a",
                        nvmeMediaErrors != null ? nvmeMediaErrors : "n/a",
                        usbWear != null ? SubsystemHealthModels.round1(usbWear) : "n/a"));
            }
            if (thermalThrottle) {
                parts.add(String.format(Locale.US, "CPU thermal throttling recorded in %d hours of the last 24h", throttleHours24h));
            }
            if (diskBurn) {
                if ((projectedDaysTo85 != null && projectedDaysTo85 <= 7.0) || (diskPct != null && diskPct >= 90.0)) {
                    critical = true;
                }
                if (projectedDaysTo85 != null && projectedDaysTo85 > 0.0) {
                    parts.add(String.format(Locale.US, "disk utilization %.1f%% (projected ~%.1f days to 85%% threshold)",
                            diskPct != null ? diskPct : 0.0, projectedDaysTo85));
                } else {
                    parts.add(String.format(Locale.US, "disk utilization %.1f%% (at or above %.0f%% threshold)",
                            diskPct != null ? diskPct : 0.0, diskUsedThrPct));
                }
            }
            if (staleBackup) {
                parts.add(String.format(Locale.US, "last verified backup is %.1fh old (>48h)", backupAgeH));
            }
            if (tlsExpiry) {
                if (tlsDays <= 7) critical = true;
                parts.add(String.format(Locale.US, "gateway TLS certificate expires in %d day(s)", tlsDays));
            }
            String observed = "Host storage/thermal/maintenance warning: " + String.join("; ", parts) + ".";
            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("nvmeIssue", smartWear);
            metrics.put("smartWear", smartWear);
            if (nvmeWear != null) metrics.put("nvmeWearPct", SubsystemHealthModels.round1(nvmeWear));
            if (nvmeSpare != null) metrics.put("nvmeSparePct", SubsystemHealthModels.round1(nvmeSpare));
            if (nvmeMediaErrors != null) metrics.put("nvmeMediaErrors", nvmeMediaErrors);
            if (usbWear != null) metrics.put("usbBackupWearPct", SubsystemHealthModels.round1(usbWear));
            metrics.put("thermalThrottle", thermalThrottle);
            metrics.put("thermalThrottleHours24h", throttleHours24h);
            metrics.put("diskPressure", diskBurn);
            metrics.put("diskBurnRate", diskBurn);
            if (diskPct != null) metrics.put("diskUsedPct", SubsystemHealthModels.round1(diskPct));
            if (projectedDaysTo85 != null) metrics.put("diskDaysTo85", SubsystemHealthModels.round1(projectedDaysTo85));
            metrics.put("staleBackup", staleBackup);
            if (backupAgeH != null) metrics.put("backupAgeHours", SubsystemHealthModels.round1(backupAgeH));
            metrics.put("tlsExpiring", tlsExpiry);
            metrics.put("tlsExpiry", tlsExpiry);
            if (tlsDays != null) metrics.put("tlsDaysRemaining", tlsDays);
            metrics.put("detail", observed);

            return List.of(new TriggeredAssessment(
                    DtcCode.DIAG_HOST_STORAGE_THERMAL,
                    critical ? Severity.CRITICAL : Severity.MAINTENANCE,
                    "host:server",
                    "OSCAR Host Server",
                    null,
                    "HOST_SERVER",
                    snap != null ? snap.osFamily() : null,
                    parts.size(),
                    30,
                    nvmeWear != null ? nvmeWear : Math.max(throttleHours24h, diskPct != null ? diskPct : 1.0),
                    observed,
                    metrics,
                    null,
                    List.of(),
                    ruleId,
                    ruleVersion,
                    null
            ));
        }
        return List.of();
    }
}
