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

import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.DtcCode;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Built-in Layer 2 diagnostic advisor for Aspect / Yantar / TSM radiation portal monitors.
 */
public final class AspectDiagnosticAdvisor implements EquipmentDiagnosticAdvisor {

    public static final String ADVISOR_ID = "aspect-yantar";

    @Override
    public String advisorId() {
        return ADVISOR_ID;
    }

    @Override
    public String displayName() {
        return "Aspect / Yantar RPM Advisor";
    }

    @Override
    public List<String> supportedFamilies() {
        return List.of("ASPECT_RPM", "YANTAR_RPM", "TSM_RPM");
    }

    @Override
    public int priority() {
        return 20;
    }

    @Override
    public boolean supports(EquipmentProfile profile) {
        if (profile == null) {
            return false;
        }
        String fam = profile.equipmentFamily() != null ? profile.equipmentFamily().toUpperCase(Locale.ROOT) : "";
        if ("ASPECT_RPM".equals(fam) || "YANTAR_RPM".equals(fam) || "TSM_RPM".equals(fam)) {
            return true;
        }
        String text = profile.normalizedSearchText();
        return text.contains("aspect") || text.contains("yantar") || text.contains("tsm");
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
            case DIAG_NET_CORRELATED_DROP -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Intermittent telemetry drops can delay or interrupt portal alarm delivery to OSCAR.",
                    List.of(
                            "Possible RS-485 bus termination, Modbus-TCP gateway, or COM-port adapter fault",
                            "Possible cable shielding degradation or shared switch/power interruption"
                    ),
                    List.of(
                            "Inspect RS-485 bus wiring, COM-port/Modbus-TCP converter status, cable shielding, and polling latency.",
                            "Verify shared network switch and power feeds before servicing individual Yantar pillars."
                    ),
                    "Check Modbus-TCP / RS-485 link error counters alongside lane disconnect timestamps.",
                    List.of("RS-485", "MODBUS-TCP", "COM-ADAPTER")
            ));
            case DIAG_GAMMA_DIURNAL, DIAG_GAMMA_DRIFT, DIAG_GAMMA_ALIGNMENT, DIAG_GAMMA_HV_SHORT,
                 DIAG_GAMMA_HIGH_REPEAT, DIAG_NEUTRON_CORONA, DIAG_NEUTRON_DRIFT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Detector background drift, high variance, or elevated alarm rate may impact Yantar detection sensitivity and nuisance alarm volume.",
                    List.of(
                            "Possible PVC-01M control panel threshold (VAR/BCGR) or discriminator drift",
                            "Possible BDS-G / BDN detector amplitude spectrum shift or detection efficiency change",
                            "Possible protective grounding loop or cabinet moisture interference"
                    ),
                    List.of(
                            "Verify PVC-01M control panel parameters (including VAR/BCGR discriminators).",
                            "Check BDS-G (gamma) and BDN (neutron) amplitude spectra, detection efficiency, and protective grounding loop continuity."
                    ),
                    "Record pre- and post-verification PVC-01M parameter snapshots during maintenance.",
                    List.of("PVC-01M", "VAR-BCGR", "BDS-G", "BDN", "GROUNDING-LOOP")
            ));
            case DIAG_OCC_SPEED_ANOMALY -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Occupancy sensor misalignment or excessive transit speed can cause missed speed readings, ghost occupancies, or high alarm rates.",
                    List.of(
                            "Possible Yantar-1A / 1Zh / 2P2 occupancy sensor misalignment or optical fouling",
                            "Possible vehicle speeds exceeding operational limits or PVC-01M VAR/BCGR threshold sensitivity"
                    ),
                    List.of(
                            "Inspect Yantar-1A / 1Zh / 2P2 occupancy sensor alignment, lenses, and mounting stability.",
                            "Review lane speed control measures and verify PVC-01M VAR/BCGR settings if gamma alarm rate exceeds 3%."
                    ),
                    "Verify occupancy dwell distribution alongside Yantar status registers.",
                    List.of("YANTAR-1A", "YANTAR-1ZH", "YANTAR-2P2", "PVC-01M")
            ));
            case DIAG_POWER_LOSS_TAMPER -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "AC power loss shifts Yantar portals to internal backup battery; degraded packs can drop portals offline before power returns.",
                    List.of(
                            "Possible site AC power interruption affecting portal power circuits",
                            "Possible Yantar internal backup battery capacity degraded below 75%"
                    ),
                    List.of(
                            "Verify site AC power distribution and UPS status.",
                            "Test Yantar internal backup battery capacity and replace packs measuring below 75% rated capacity."
                    ),
                    "Confirm charger voltage and battery hold-up duration after AC restoration.",
                    List.of("YANTAR-BATTERY", "CAPACITY-75PCT", "AC-POWER-LOSS")
            ));
            default -> Optional.empty();
        };
    }
}
