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
import java.util.Optional;

/**
 * Lowest-priority ({@link Integer#MAX_VALUE}) universal fallback advisor guaranteeing clean,
 * evidence-first, equipment-agnostic guidance for any unrecognized or third-party sensor driver.
 */
public final class GenericEquipmentDiagnosticAdvisor implements EquipmentDiagnosticAdvisor {

    public static final String ADVISOR_ID = "generic-fallback";

    @Override
    public String advisorId() {
        return ADVISOR_ID;
    }

    @Override
    public String displayName() {
        return "Generic Equipment Telemetry Advisor";
    }

    @Override
    public List<String> supportedFamilies() {
        return List.of("GENERIC");
    }

    @Override
    public int priority() {
        return Integer.MAX_VALUE;
    }

    @Override
    public boolean supports(EquipmentProfile profile) {
        return true;
    }

    @Override
    public Optional<AdvisorGuidance> advise(DiagnosticContext ctx) {
        if (ctx == null || ctx.dtcCode() == null) {
            return Optional.empty();
        }
        DtcCode code = DtcCode.fromCode(ctx.dtcCode());
        if (code == null) {
            return Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Observed telemetry deviated from historical or peer baselines; review subsystem trends.",
                    List.of("Possible hardware drift, environmental change, or communications instability"),
                    List.of("Inspect the affected subsystem telemetry trends, cabling, power supply, and vendor maintenance manual."),
                    null,
                    List.of("GENERIC-DIAGNOSTIC")
            ));
        }

        return switch (code) {
            case DIAG_GAMMA_DIURNAL -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Daily gamma background oscillation may cause sensitivity to vary by time of day.",
                    List.of("Possible detector temperature sensitivity or cabinet thermal insulation issue"),
                    List.of("Inspect detector calibration/gain alignment and enclosure thermal shielding per manufacturer guidance."),
                    null,
                    List.of("DIURNAL-SWING")
            ));
            case DIAG_GAMMA_DRIFT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Sustained gamma baseline shift can affect detection sensitivity and alarm thresholds.",
                    List.of("Possible detector gain drift, recent servicing adjustment, or nearby shielding change"),
                    List.of("Verify detector calibration against baseline reference and inspect the portal area for shielding changes."),
                    null,
                    List.of("BASELINE-DRIFT")
            ));
            case DIAG_GAMMA_ALIGNMENT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Channel-to-channel divergence may create uneven detection sensitivity across the portal.",
                    List.of("Possible single-channel gain mismatch or hardware degradation"),
                    List.of("Compare individual detector channels and perform a manufacturer-recommended channel alignment."),
                    null,
                    List.of("CHANNEL-ALIGNMENT")
            ));
            case DIAG_GAMMA_HV_SHORT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Extreme noise spikes or stuck count rates can cause false faults or blind a detector channel.",
                    List.of("Possible high-voltage supply, divider, cabling, or enclosure moisture fault"),
                    List.of("Inspect detector HV wiring, connectors, electronics boards, and cabinet moisture protection."),
                    null,
                    List.of("HV-NOISE")
            ));
            case DIAG_GAMMA_SUPPRESSION -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Depressed background updates may lower effective alarm thresholds and increase nuisance alarms.",
                    List.of("Possible nearby vehicle queuing or occupancy sensor alignment issue"),
                    List.of("Verify occupancy sensor alignment and review lane traffic spacing near the detector."),
                    null,
                    List.of("BACKGROUND-SUPPRESSION")
            ));
            case DIAG_GAMMA_HIGH_REPEAT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Repeated Gamma High faults temporarily degrade screening availability during fault periods.",
                    List.of("Possible nearby external radiation source, scanner scatter, or electronics fault"),
                    List.of("Check for nearby X-ray/NII equipment or strong sources during peak fault hours, then inspect detector electronics."),
                    null,
                    List.of("GAMMA-HIGH")
            ));
            case DIAG_NEUTRON_CORONA -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Intermittent neutron background spikes can trigger false neutron alarms requiring secondary inspection.",
                    List.of("Possible enclosure condensation or high-voltage corona discharge"),
                    List.of("Inspect enclosure desiccant, seals/conduits, and neutron HV connections for moisture."),
                    null,
                    List.of("NEUTRON-CORONA")
            ));
            case DIAG_NEUTRON_DRIFT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Sustained neutron baseline shift or abnormal variance can degrade neutron screening stability.",
                    List.of("Possible neutron channel HV/threshold drift or electronics interference"),
                    List.of("Verify neutron channel configuration, HV stability, and enclosure environmental protection."),
                    null,
                    List.of("NEUTRON-DRIFT")
            ));
            case DIAG_RF_GAMMA_NEUTRON -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Coupled gamma-to-neutron spikes can trigger false dual alarms during gamma activations.",
                    List.of("Possible electrical or RF interference from alarm relay/strobe activation into neutron electronics"),
                    List.of("Inspect alarm relay/strobe wiring, shielding, and RF suppression components; maintain secondary inspection SOPs until verified."),
                    null,
                    List.of("RF-CROSSTALK")
            ));
            case DIAG_WEATHER_RAINFALL -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Concerted all-channel gamma rise with flat neutrons is consistent with natural rainfall washout; secondary inspection still applies if an alarm or fault occurs.",
                    List.of("Probable atmospheric radon progeny (Pb-214) washout during precipitation"),
                    List.of("No maintenance action is typically needed; verify background returns to nominal within ~2-4 hours."),
                    null,
                    List.of("WEATHER-RAINFALL")
            ));
            case DIAG_TAMPER_FLAP -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Repeated brief tamper transitions add operator alert noise.",
                    List.of("Possible loose cabinet door latch, misaligned tamper switch, or intermittent switch wiring"),
                    List.of("Inspect the enclosure door switch, alignment, and wiring continuity."),
                    null,
                    List.of("TAMPER-FLAP")
            ));
            case DIAG_POWER_LOSS_TAMPER -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Correlated tampers or tamper-to-disconnect sequences may indicate AC power loss and backup battery depletion.",
                    List.of("Possible site AC power interruption or backup battery depletion"),
                    List.of("Verify facility AC breakers, UPS status, and detector backup battery health immediately."),
                    null,
                    List.of("POWER-LOSS")
            ));
            case DIAG_OCC_SPEED_ANOMALY -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "High vehicle speed, missing speed readings, ghost occupancies, or high alarm rates can reduce detection performance.",
                    List.of("Possible occupancy/speed sensor misalignment, fast lane traffic, or alarm threshold tuning need"),
                    List.of("Inspect occupancy/speed sensors, review lane speed controls, and verify alarm threshold parameters."),
                    null,
                    List.of("OCCUPANCY-SPEED")
            ));
            case DIAG_CAM_OPTICS_OCR -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Camera disconnects, poor nighttime illumination, or low OCR confidence degrade visual evidence capture.",
                    List.of("Possible camera PoE/network instability, dirty optics, IR illuminator fault, or aim drift"),
                    List.of("Inspect camera network/PoE link, lens cleanliness, IR lighting, focus/aim, and relay health."),
                    null,
                    List.of("CAMERA-OCR")
            ));
            case DIAG_MOBILE_STAB_BATT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Reduced battery runtime, stabilization drift, or clock skew can limit mobile secondary screening readiness.",
                    List.of("Possible battery pack aging, thermal/gain calibration drift, or clock/GPS sync loss"),
                    List.of("Check mobile battery health, energy/gain stabilization, and clock/GPS synchronization."),
                    null,
                    List.of("MOBILE-HEALTH")
            ));
            case DIAG_NET_CORRELATED_DROP -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Shared network disruptions can affect multiple subsystems simultaneously.",
                    List.of("Possible switch, uplink, NIC, NTP, SMB share, or tunnel connectivity issue"),
                    List.of("Inspect shared Ethernet switches, uplinks, host NIC speed/errors, and NTP synchronization."),
                    null,
                    List.of("NETWORK-HEALTH")
            ));
            case DIAG_HOST_STORAGE_THERMAL -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Host storage wear, thermal throttling, low disk headroom, stale backups, or expiring TLS certificates risk downtime.",
                    List.of("Possible SSD/USB wear, airflow obstruction, rapid disk usage, backup failure, or approaching TLS expiry"),
                    List.of("Review host SMART health, cooling, disk retention, backup status, and HTTPS certificate renewal."),
                    null,
                    List.of("HOST-STORAGE-THERMAL")
            ));
            case DIAG_UPS_POWER_QUALITY -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Recurring brownouts or UPS battery wear weaken protection against unclean server shutdowns.",
                    List.of("Possible unstable AC mains power or aging UPS battery pack"),
                    List.of("Inspect UPS battery status, test hold-up runtime, and review facility AC power quality."),
                    null,
                    List.of("UPS-POWER-QUALITY")
            ));
        };
    }
}
