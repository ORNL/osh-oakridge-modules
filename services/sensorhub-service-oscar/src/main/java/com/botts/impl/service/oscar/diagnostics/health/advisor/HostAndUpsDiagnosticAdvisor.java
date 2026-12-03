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

package com.botts.impl.service.oscar.diagnostics.health.advisor;

import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DiagnosticDomain;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DtcCode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Built-in Layer 2 diagnostic advisor for OSCAR host server storage/SMART, thermals,
 * TLS/backups, UPS power quality, and correlated network infrastructure events.
 */
public final class HostAndUpsDiagnosticAdvisor implements EquipmentDiagnosticAdvisor {

    public static final String ADVISOR_ID = "host-ups";

    @Override
    public String advisorId() {
        return ADVISOR_ID;
    }

    @Override
    public String displayName() {
        return "Host Server, Storage, Network & UPS Advisor";
    }

    @Override
    public List<String> supportedFamilies() {
        return List.of("HOST_SERVER", "UPS_POWER", "NETWORK_SWITCH");
    }

    @Override
    public int priority() {
        return 50;
    }

    @Override
    public boolean supports(EquipmentProfile profile) {
        if (profile == null) {
            return false;
        }
        String text = profile.normalizedSearchText();
        return text.contains("host")
                || text.contains("ups")
                || text.contains("storage")
                || text.contains("network")
                || text.contains("server");
    }

    @Override
    public Optional<AdvisorGuidance> advise(DiagnosticContext ctx) {
        if (ctx == null || ctx.dtcCode() == null) {
            return Optional.empty();
        }
        DtcCode code = DtcCode.fromCode(ctx.dtcCode());
        if (code == null) {
            return Optional.empty();
        }
        return switch (code) {
            case DIAG_NET_CORRELATED_DROP -> {
                List<String> causes = new ArrayList<>();
                List<String> checks = new ArrayList<>();
                List<String> tags = new ArrayList<>();
                if (ctx.flag("correlatedBurst")) {
                    causes.add("Possible shared Ethernet switch port/power fault, fiber uplink interruption, or common lane power circuit trip");
                    checks.add("Inspect the shared Ethernet switch, fiber uplink transceivers, and lane power circuit BEFORE servicing individual RPMs.");
                    tags.add("CORRELATED-OUTAGE");
                }
                if (ctx.flag("nicDegraded")) {
                    causes.add("Possible host NIC link-speed negotiation downgrade (e.g., 1000 -> 100 Mbps), faulty patch cable, or packet error burst");
                    checks.add("Inspect the OSCAR server NIC cable, SFP/RJ45 port, and switch interface error counters.");
                    tags.add("NIC-LINK");
                }
                if (ctx.flag("ntpDrift")) {
                    causes.add("Possible host NTP/chrony sync loss causing timestamp skew across portals and cameras");
                    checks.add("Verify host NTP/chrony upstream peers and clock discipline status.");
                    tags.add("NTP-SYNC");
                }
                if (ctx.flag("uffSmbIssue")) {
                    causes.add("Possible Cargo UFF SMB share latency spike, NAS congestion, or network authentication error");
                    checks.add("Check Cargo NII NAS reachability, SMBv2/SMBv3 throughput, and switch path congestion.");
                    tags.add("CARGO-UFF-SMB");
                }
                if (ctx.flag("tunnelChurn")) {
                    causes.add("Possible Zero-Trust tunnel or federation uplink instability");
                    checks.add("Verify WAN/site uplink stability and federation hub connectivity; local offline screening remains unaffected.");
                    tags.add("FEDERATION-TUNNEL");
                }
                if (causes.isEmpty()) {
                    causes.add("Possible shared network infrastructure or host link degradation");
                }
                if (checks.isEmpty()) {
                    checks.add("Inspect shared Ethernet switch, uplinks, host NIC, and NTP synchronization.");
                }
                if (tags.isEmpty()) {
                    tags.add("NETWORK-INFRA");
                }
                yield Optional.of(new AdvisorGuidance(
                        ADVISOR_ID,
                        "Shared network degradation can simultaneously disrupt multiple lanes, cameras, or time synchronization across the site.",
                        causes,
                        checks,
                        ctx.stringMetric("detail", "Correlated bursts are grouped to suppress redundant per-lane flap alerts."),
                        tags
                ));
            }
            case DIAG_HOST_STORAGE_THERMAL -> {
                List<String> causes = new ArrayList<>();
                List<String> checks = new ArrayList<>();
                List<String> tags = new ArrayList<>();
                if (ctx.flag("smartWear")) {
                    causes.add("Possible NVMe SSD or USB backup drive approaching rated write-endurance limit or reporting media errors");
                    checks.add("Verify an up-to-date OSCAR_BACKUP external drive and schedule SSD/media replacement before spare capacity is exhausted.");
                    tags.add("NVME-SMART");
                }
                if (ctx.flag("thermalThrottle")) {
                    causes.add("Possible server enclosure airflow obstruction, dust buildup, or failing cooling fan causing CPU thermal throttling");
                    checks.add("Inspect server cabinet ventilation, air filters, cooling fans, and ambient room temperature.");
                    tags.add("CPU-THERMAL");
                }
                if (ctx.flag("diskBurnRate")) {
                    causes.add("Projected disk growth may cross the 85% retention pressure threshold within 30 days");
                    checks.add("Review video/Parquet retention settings and verify scheduled archival cleanup is completing cleanly.");
                    tags.add("DISK-FORECAST");
                }
                if (ctx.flag("staleBackup")) {
                    causes.add("Possible disconnected OSCAR_BACKUP USB drive or failed scheduled incremental backup run");
                    checks.add("Verify the OSCAR_BACKUP USB drive is connected and check host backup service logs.");
                    tags.add("BACKUP-RECENCY");
                }
                if (ctx.flag("tlsExpiry")) {
                    causes.add("HTTPS gateway TLS certificate is approaching expiration");
                    checks.add("Rotate or renew the OSCAR HTTPS gateway certificate before expiration to avoid browser/client trust interruption.");
                    tags.add("TLS-EXPIRY");
                }
                if (causes.isEmpty()) {
                    causes.add("Possible host storage, cooling, backup, or TLS maintenance condition");
                }
                if (checks.isEmpty()) {
                    checks.add("Inspect host SMART metrics, disk capacity, cooling, backup status, and TLS certificate validity.");
                }
                yield Optional.of(new AdvisorGuidance(
                        ADVISOR_ID,
                        "Host storage wear, thermal throttling, low disk headroom, stale backups, or expiring TLS certificates threaten long-term continuous recording and UI access.",
                        causes,
                        checks,
                        ctx.stringMetric("detail", "Metrics sourced read-only from /run/oscar-host-health/status.json and gateway TLS inspector (zero docker.sock)."),
                        tags.isEmpty() ? List.of("HOST-HEALTH") : tags
                ));
            }
            case DIAG_UPS_POWER_QUALITY -> {
                List<String> causes = new ArrayList<>();
                List<String> checks = new ArrayList<>();
                List<String> tags = new ArrayList<>(List.of("UPS-POWER"));
                if (ctx.flag("replaceBattery")) {
                    causes.add("UPS controller is actively reporting a battery replacement fault");
                    checks.add("Schedule immediate UPS battery cartridge replacement and verify graceful shutdown thresholds.");
                    tags.add("UPS-REPLACE-BATTERY");
                }
                if (ctx.flag("runtimeDecay")) {
                    causes.add("Possible UPS battery cell aging reducing full-charge hold-up runtime");
                    checks.add("Perform a controlled UPS battery health test and verify runtime remains above graceful PostgreSQL checkpoint shutdown margins.");
                    tags.add("UPS-RUNTIME-DECAY");
                }
                if (ctx.flag("brownouts") || ctx.flag("outageBursts")) {
                    causes.add("Possible unstable utility mains voltage, brownouts, or recurring site AC interruptions");
                    checks.add("Inspect facility power conditioning, UPS input voltage logs, and upstream breaker load.");
                    tags.add("UTILITY-BROWNOUT");
                }
                if (causes.isEmpty()) {
                    causes.add("Possible utility power instability or UPS battery degradation");
                }
                if (checks.isEmpty()) {
                    checks.add("Inspect UPS health status, battery age, and facility AC input power quality.");
                }
                yield Optional.of(new AdvisorGuidance(
                        ADVISOR_ID,
                        "Frequent brownouts or degraded UPS battery hold-up reduce protection against abrupt server power loss and uncontrolled database shutdowns.",
                        causes,
                        checks,
                        ctx.stringMetric("detail", "Metrics sourced read-only from /run/oscar-ups/status.json."),
                        tags
                ));
            }
            case DIAG_POWER_LOSS_TAMPER -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Simultaneous portal tampers or sustained tamper-to-disconnect sequences indicate probable AC power loss across multiple lanes.",
                    List.of(
                            "Possible site-wide AC power outage or tripped lane distribution breaker",
                            "Possible portal backup batteries depleting 5-9 hours after AC loss"
                    ),
                    List.of(
                            "Verify facility AC mains, UPS status, and lane power distribution breakers immediately.",
                            "Inspect portal backup batteries after AC restoration."
                    ),
                    "Multi-lane tamper correlation elevates power-loss awareness before batteries reach low-voltage disconnect.",
                    List.of("SITE-POWER-LOSS", "UPS-CORRELATION")
            ));
            default -> {
                if (ctx.domain() == DiagnosticDomain.HOST || ctx.domain() == DiagnosticDomain.NETWORK) {
                    yield Optional.of(new AdvisorGuidance(
                            ADVISOR_ID,
                            "Host or network condition may affect continuous portal telemetry or data retention.",
                            List.of("Possible host resource, power, or network infrastructure anomaly"),
                            List.of("Inspect host telemetry snapshot, UPS health, and shared network infrastructure."),
                            null,
                            List.of("HOST-UPS")
                    ));
                }
                yield Optional.empty();
            }
        };
    }
}
