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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Built-in Layer 2 diagnostic advisor for Rapiscan / TSA gross-counting RPM portals
 * (VM-250, PM-700, TM-850, TS-500). Uses strictly evidence-first, non-definitive wording.
 */
public final class RapiscanDiagnosticAdvisor implements EquipmentDiagnosticAdvisor {

    public static final String ADVISOR_ID = "rapiscan-rpm";

    @Override
    public String advisorId() {
        return ADVISOR_ID;
    }

    @Override
    public String displayName() {
        return "Rapiscan / TSA RPM Advisor";
    }

    @Override
    public List<String> supportedFamilies() {
        return List.of("RAPISCAN_RPM", "TSA_RPM");
    }

    @Override
    public int priority() {
        return 10;
    }

    @Override
    public boolean supports(EquipmentProfile profile) {
        if (profile == null) {
            return false;
        }
        String fam = profile.equipmentFamily() != null ? profile.equipmentFamily().toUpperCase(Locale.ROOT) : "";
        if ("RAPISCAN_RPM".equals(fam) || "TSA_RPM".equals(fam)) {
            return true;
        }
        String text = profile.normalizedSearchText();
        if (text.contains("aspect") || text.contains("yantar") || text.contains("rs350")
                || text.contains("rs-350") || text.contains("kromek") || text.contains("camera")
                || text.contains("host") || text.contains("ups")) {
            return false;
        }
        return text.contains("rapiscan")
                || text.contains("tsa")
                || text.contains("vm-250")
                || text.contains("vm250")
                || text.contains("pm-700")
                || text.contains("tm-850")
                || text.contains("ts-500");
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
            case DIAG_GAMMA_DIURNAL -> {
                String affected = ctx.stringMetric("affectedChannels", "");
                String reachback = affected.isEmpty()
                        ? "Compare per-detector diurnal tracking against site peer median and retain pre/post MCA8000D alignment spectra."
                        : affected + " show asymmetric thermal tracking compared to site peer median; retain pre/post MCA8000D alignment spectra.";
                yield Optional.of(new AdvisorGuidance(
                        ADVISOR_ID,
                        "Detector sensitivity may vary with afternoon cabinet temperature; screening remains active unless a Gamma High fault occurs.",
                        List.of(
                                "Possible photomultiplier tube (PMT) high-voltage thermal gain sensitivity",
                                "Possible cabinet thermal insulation, sun-shielding, or ventilation degradation"
                        ),
                        List.of(
                                "Perform an electronic detector alignment using an MCA8000D (DET-RPM-RAP-CM01) on the affected gamma detector(s) during the next service visit.",
                                "Verify cabinet ventilation, door gaskets, and sun-shielding; review whether the Gamma High fault threshold needs temporary margin while alignment is scheduled."
                        ),
                        reachback,
                        List.of("DET-RPM-RAP-CM01", "MCA8000D", "MCA-ALIGNMENT")
                ));
            }
            case DIAG_GAMMA_DRIFT -> {
                boolean postTamper = ctx.flag("postTamper");
                List<String> causes = new ArrayList<>();
                if (postTamper) {
                    causes.add("Possible unintended calibration/HV adjustment or detector disturbance during recent cabinet access (tamper preceded shift)");
                }
                causes.add("Possible PMT high-voltage or amplifier gain drift");
                causes.add("Possible change in nearby shielding or site background environment");
                List<String> checks = new ArrayList<>();
                if (postTamper) {
                    checks.add("Confirm with site maintenance whether a detector alignment or component swap occurred during the preceding cabinet tamper window.");
                }
                checks.add("Verify gamma detector alignment and PMT HV setpoint with MCA8000D (DET-RPM-RAP-CM01) to protect Minimum Detectable Quantity (MDQ).");
                checks.add("Check for newly parked cargo, structural changes, or shielding near the portal pillars.");
                yield Optional.of(new AdvisorGuidance(
                        ADVISOR_ID,
                        postTamper
                                ? "A step change following cabinet tamper may indicate an incomplete or shifted alignment, which can alter MDQ sensitivity."
                                : "Sustained gamma baseline shift can alter alarm sensitivity and Minimum Detectable Quantity (MDQ).",
                        causes,
                        checks,
                        postTamper
                                ? "Step change correlated within 6 hours of cabinet tamper; compare pre- and post-tamper spectra."
                                : "Review rolling baseline shift against peer portals to separate site-wide changes from lane-specific drift.",
                        postTamper
                                ? List.of("DET-RPM-RAP-CM01", "MCA8000D", "POST-TAMPER-DRIFT")
                                : List.of("DET-RPM-RAP-CM01", "MCA8000D")
                ));
            }
            case DIAG_GAMMA_ALIGNMENT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Asymmetric sensitivity between gamma detectors or pillars may degrade MDQ for sources passing near the lower-gain pillar.",
                    List.of(
                            "Possible single gamma detector (g1-g4) or pillar PMT gain misalignment",
                            "Possible recent PMT or scintillator replacement without matching MCA alignment"
                    ),
                    List.of(
                            "Check whether a PMT or detector assembly was recently serviced on the affected pillar.",
                            "Verify detector response and perform an MCA8000D alignment (DET-RPM-RAP-CM01) on the divergent gamma detector(s) or pillar."
                    ),
                    ctx.stringMetric("channelDetail", "Single detector or pillar diverged >20% from sibling channels across >=12 hours."),
                    List.of("DET-RPM-RAP-CM01", "MCA8000D", "DETECTOR-ALIGNMENT")
            ));
            case DIAG_GAMMA_HV_SHORT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Severe electrical noise, arcing, or a dead/stuck channel can trigger repeated faults or blind one gamma detector channel.",
                    List.of(
                            "Possible failing VD-580 high-voltage divider or HHV-448/458 HV supply",
                            "Possible loose, corroded, or moisture-compromised cabling/connectors on the SCA-774 board",
                            "Possible condensation inside the RPM housing due to exhausted cabinet desiccant or worn door gaskets"
                    ),
                    List.of(
                            "Inspect the VD-580 voltage divider, HHV-448/458 HV module, and SCA-774 signal/HV cabling and connectors for intermittent shorts.",
                            "Inspect the cabinet interior for condensation, replace saturated desiccant packs (DET-RPM-RAP-RM01), and verify door gasket seals (DET-RPM-RAP-CM32)."
                    ),
                    ctx.stringMetric("channelDetail", "Bidirectional channel spikes or abnormal Fano ratio observed on gamma channel(s)."),
                    List.of("VD-580", "HHV-448", "HHV-458", "SCA-774", "DET-RPM-RAP-RM01", "DET-RPM-RAP-CM32")
            ));
            case DIAG_GAMMA_SUPPRESSION -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Depressed background updates lower the effective gamma alarm threshold, which can generate unnecessary nuisance alarms as vehicles exit.",
                    List.of(
                            "Possible vehicle queuing or nearby traffic crowding the portal while unoccupied ('Hold-In' boundary)",
                            "Possible occupancy sensor (Banner IR, ultrasonic/radar, or pedestrian IXIO-DT1 / BEA Wizard G3) mounted too high or misaligned for low-profile traffic"
                    ),
                    List.of(
                            "Inspect occupancy sensor mounting height, alignment, and field of view (Banner IR: DET-RPM-RAP-CM14; pedestrian IXIO-DT1 / BEA Wizard G3: DET-RPM-RAP-CM15 / DET-RPM-RAP-CM16).",
                            "Review traffic flow controls (drop arms, stop lines, speed bumps, or turnstiles) to prevent vehicles or pedestrians from lingering inside the detector field of view."
                    ),
                    "Correlated background suppression dips paired with sub-threshold gamma alarms indicate background updating during partial shielding.",
                    List.of("BACKGROUND-SUPPRESSION", "HOLD-IN", "DET-RPM-RAP-CM14", "DET-RPM-RAP-CM15", "DET-RPM-RAP-CM16")
            ));
            case DIAG_GAMMA_HIGH_REPEAT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Repeated Gamma High faults temporarily degrade sensitivity and cause alarms on any occupancy during the fault window.",
                    List.of(
                            "Possible adjacent X-ray / Non-Intrusive Inspection (NII) cargo scanner scatter",
                            "Possible strong nearby medical or industrial radioactive source passing near the lane",
                            "Possible intermittent SC-770, SC-771, ThetaController, or SCA-774 electronics noise if uncorrelated with external sources"
                    ),
                    List.of(
                            "Verify whether adjacent X-ray/NII cargo scanners or medical/industrial shipments operate during the clustered shift hours.",
                            "If no external source is present, inspect SC-770 / SC-771 (DET-RPM-RAP-CM09), ThetaController (DET-RPM-RAP-CM38), and SCA-774 electronics and verify Gamma High fault threshold margin."
                    ),
                    ctx.stringMetric("shiftDetail", "Review shift-hour clustering to separate external NII scatter from electronics faults."),
                    List.of("GAMMA-HIGH", "SC-770", "SC-771", "SCA-774", "DET-RPM-RAP-CM09", "DET-RPM-RAP-CM38")
            ));
            case DIAG_NEUTRON_CORONA -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "High-voltage corona discharges can elevate neutron background and trigger false neutron alarms that require secondary inspection.",
                    List.of(
                            "Possible moisture or early-morning condensation inside the RPM cabinet causing HV corona discharge",
                            "Possible unsealed bottom cable conduit entry or worn door gasket allowing humid air infiltration as the cabinet cools",
                            "Possible neutron HV surface contamination, PMFX degradation, or exhausted cabinet desiccant"
                    ),
                    List.of(
                            "Inspect and replace cabinet desiccant packs (DET-RPM-RAP-RM01) and check for interior condensation.",
                            "Verify bottom cable conduit entries and replace degraded cabinet door gaskets (DET-RPM-RAP-CM32) to seal out overnight humidity.",
                            "Perform neutron detector contaminant removal (DET-RPM-RAP-CM29) and inspect neutron HV connections and PMFX hardware (DET-RPM-RAP-CM04)."
                    ),
                    ctx.stringMetric("channelDetail", "Check early-morning (~04:00-08:00) anti-phase peaks or single-channel neutron spikes."),
                    List.of("DET-RPM-RAP-RM01", "DET-RPM-RAP-CM04", "DET-RPM-RAP-CM29", "DET-RPM-RAP-CM32", "PMFX", "HV-CORONA")
            ));
            case DIAG_NEUTRON_DRIFT -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Sustained neutron baseline shift or abnormal variance can degrade neutron detection reliability or increase statistical false alarms.",
                    List.of(
                            "Possible He-3 / neutron detector HV or discriminator threshold drift",
                            "Possible neutron preamp moisture or electronics noise",
                            "Possible environmental moderation change near the portal"
                    ),
                    List.of(
                            "Verify neutron HV and discriminator settings on the affected pillar.",
                            "Inspect neutron detector electronics and cabinet desiccant (DET-RPM-RAP-RM01)."
                    ),
                    "Neutron alarms always require secondary inspection under OSCAR safety policy; prioritize stable neutron baselines.",
                    List.of("DET-RPM-RAP-RM01", "NEUTRON-BASELINE")
            ));
            case DIAG_RF_GAMMA_NEUTRON -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "RF crosstalk from the gamma alarm strobe can inject false neutron counts in the Master pillar, causing nuisance Gamma+Neutron alarms.",
                    List.of(
                            "Possible electromagnetic interference / current surge on the 12V SCA-775 supply lead when the red alarm strobe relay activates",
                            "Possible missing or loose snap-on ferrite core or dead-time board on the Master pillar electronics"
                    ),
                    List.of(
                            "Inspect the red-strobe relay current draw on the SCA-775 12V supply lead in the Master pillar.",
                            "Install or verify a Fair-Rite snap-on ferrite core on the SCA-775 12V cable (or verify SCA-774 dead-time board operation)."
                    ),
                    "Master pillar neutron counts (n1+n2) elevated >=4x relative to Slave pillar (n3+n4) strictly during gamma alarms. Note: continue following secondary inspection SOPs for all neutron alarms until hardware remediation is confirmed.",
                    List.of("SCA-775", "SCA-774", "FAIR-RITE-FERRITE", "RF-CROSSTALK")
            ));
            case DIAG_WEATHER_RAINFALL -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Natural rainfall washout (Rn-222 -> Pb-214, ~26.8 min half-life) typically clears within ~3 hours; hardware drift alerts are suppressed for this window, though secondary inspection SOPs still apply if an occupancy alarms or faults.",
                    List.of(
                            "Probable atmospheric radon progeny (Pb-214 / Bi-214) scrubbed onto surrounding surfaces by rainfall or snow"
                    ),
                    List.of(
                            "No hardware maintenance action is typically required for concerted all-channel gamma decay tails with flat neutrons.",
                            "If rain repeatedly triggers Gamma High faults, review Gamma High fault threshold margin and continue secondary inspection during active faults (especially for neutron alarms)."
                    ),
                    "All gamma detectors responded in concert with flat neutron background; characteristic ~2-4h Pb-214 decay envelope.",
                    List.of("WEATHER-RAINFALL", "PB-214-WASHOUT")
            ));
            case DIAG_TAMPER_FLAP -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Intermittent cabinet tamper chatter creates alarm noise and may mask genuine cabinet access events.",
                    List.of(
                            "Possible loose or misaligned cabinet door tamper microswitch",
                            "Possible wind vibration on an unlatched door or intermittent tamper loop wiring"
                    ),
                    List.of(
                            "Inspect cabinet door latches, tamper microswitch alignment, and wiring continuity (DET-RPM-RAP-CM31: Tamper Switch Alignment, Replacement, and Repair).",
                            "Verify single-lane chatter is distinct from site-wide AC power-loss tamper events."
                    ),
                    "High-frequency short-dwell (<30s) tamper transitions isolated to a single portal lane.",
                    List.of("DET-RPM-RAP-CM31", "TAMPER-SWITCH", "CABINET-DOOR")
            ));
            case DIAG_POWER_LOSS_TAMPER -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Site AC power loss places Rapiscan LD-260 portals on 12V backup battery (~8h runtime, LVD <10 VDC) and can lead to full lane outage once batteries deplete.",
                    List.of(
                            "Possible site AC breaker trip or lane power distribution outage triggering LD-260 power-loss tamper",
                            "Possible degraded 12V portal backup battery reaching low-voltage disconnect (<10 VDC) after 5-9 hours"
                    ),
                    List.of(
                            "Immediately verify site AC power feeders, lane distribution breakers, and UPS status.",
                            "Perform a 12V backup battery load test and voltage check on affected portals (DET-RPM-RAP-RM04) after AC restoration."
                    ),
                    "Multi-lane synchronized tamper onset or sustained tamper followed 5-9h later by RPM communications loss matches LD-260 AC loss and battery depletion.",
                    List.of("LD-260", "DET-RPM-RAP-RM04", "AC-POWER-LOSS", "LVD-10VDC")
            ));
            case DIAG_OCC_SPEED_ANOMALY -> {
                List<String> causes = new ArrayList<>();
                List<String> checks = new ArrayList<>();
                List<String> tags = new ArrayList<>(List.of("IR-BREAK-BEAM", "MDQ-8KPH", "NSIGMA"));
                if (ctx.flag("missingSpeed")) {
                    causes.add("Possible misalignment or failure of one of the two Banner IR break-beam sensors, sticky Nano Controller relay, or RS232-to-RS485 converter fault (VM/TM lanes)");
                    checks.add("Inspect both Banner IR photo-eye sensors and reflectors (DET-RPM-RAP-CM14), verify Nano Controller I1/I2 & OUT LEDs (DET-RPM-RAP-CM11), and check the RS232-to-RS485 converter (DET-RPM-RAP-CM17) for missing ('<none>') speed messages.");
                    tags.add("DET-RPM-RAP-CM14");
                    tags.add("DET-RPM-RAP-CM11");
                    tags.add("DET-RPM-RAP-CM17");
                }
                if (ctx.flag("highModalSpeed")) {
                    causes.add("Vehicle transit speeds frequently exceed twice the 8 kph program target (>16 kph), reducing MDQ detection sensitivity");
                    checks.add("Review lane speed controls (speed bumps, choke points, or drop arms) to bring modal transit speed closer to 8 kph.");
                }
                if (ctx.flag("highGammaAlarmRate")) {
                    causes.add("Possible low nSigma alarm threshold, unstable background updating, or elevated NORM/medical commerce");
                    checks.add("Review gamma alarm rate (>3% operational threshold), background stability, and nSigma configuration with site radiation safety staff.");
                }
                if (ctx.flag("ghostOccupancy")) {
                    causes.add("Possible flickering Banner IR beam, sticky Nano Controller relay, or misaligned pedestrian IXIO-DT1 / BEA Wizard G3 field of view causing <1s ghost occupancies");
                    checks.add("Inspect Banner IR optics/reflectors (DET-RPM-RAP-CM14) and Nano Controller (DET-RPM-RAP-CM11) on vehicle/train portals, or IXIO-DT1 / BEA Wizard G3 occupancy sensor alignment (DET-RPM-RAP-CM15 / DET-RPM-RAP-CM16) on pedestrian portals.");
                    if (!tags.contains("DET-RPM-RAP-CM14")) tags.add("DET-RPM-RAP-CM14");
                    if (!tags.contains("DET-RPM-RAP-CM11")) tags.add("DET-RPM-RAP-CM11");
                    tags.add("DET-RPM-RAP-CM15");
                    tags.add("DET-RPM-RAP-CM16");
                }
                if (causes.isEmpty()) {
                    causes.add("Possible occupancy sensor (Banner IR or IXIO-DT1 / BEA Wizard G3) misalignment or lane traffic speed variation");
                }
                if (checks.isEmpty()) {
                    checks.add("Verify Banner IR (DET-RPM-RAP-CM14) / Nano Controller (DET-RPM-RAP-CM11) or pedestrian IXIO-DT1 / BEA Wizard G3 (DET-RPM-RAP-CM15 / DET-RPM-RAP-CM16) occupancy sensors, vehicle speed compliance (target 8 kph), and gamma alarm threshold configuration.");
                }
                yield Optional.of(new AdvisorGuidance(
                        ADVISOR_ID,
                        "Speeding (>16 kph), missing speed telemetry, ghost occupancies, or >3% gamma alarm rates can degrade MDQ sensitivity or overload secondary inspection.",
                        causes,
                        checks,
                        "Speed mode calculation excludes >100 kph photo-beam window artifacts.",
                        tags
                ));
            }
            case DIAG_NET_CORRELATED_DROP -> Optional.of(new AdvisorGuidance(
                    ADVISOR_ID,
                    "Intermittent portal communications drops interrupt live screening telemetry and alarm delivery to OSCAR.",
                    List.of(
                            "Possible shared Ethernet switch, fiber uplink, or Ethernet-to-Fiber Media Converter fault",
                            "Possible SC-771 controller board or ThetaController communications fault if isolated to one portal"
                    ),
                    List.of(
                            "Inspect shared Ethernet switch ports, fiber uplinks, and the Ethernet-to-Fiber Media Converter (DET-RPM-RAP-CM12) before servicing individual portals.",
                            "If isolated to a single lane, verify SC-771 controller board (DET-RPM-RAP-CM09) or ThetaController (DET-RPM-RAP-CM38) link status and power."
                    ),
                    "Check correlated multi-lane dropout timestamps first to separate shared fiber/switch faults from single-portal controller issues.",
                    List.of("DET-RPM-RAP-CM12", "DET-RPM-RAP-CM09", "DET-RPM-RAP-CM38", "SC-771", "THETA-CONTROLLER")
            ));
            default -> Optional.empty();
        };
    }
}
