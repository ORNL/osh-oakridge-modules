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
 * Built-in Layer 2 diagnostic advisor for mobile spectroscopic detectors
 * (RS-350 backpack, Kromek D5/D3S handheld, MDS mobile systems).
 */
public final class MobileSpectroscopicDiagnosticAdvisor implements EquipmentDiagnosticAdvisor {

    public static final String ADVISOR_ID = "mobile-spectroscopic";

    @Override
    public String advisorId() {
        return ADVISOR_ID;
    }

    @Override
    public String displayName() {
        return "Mobile Spectroscopic Detector Advisor";
    }

    @Override
    public List<String> supportedFamilies() {
        return List.of("MOBILE_RS350", "MOBILE_KROMEK_D5", "MOBILE_SPECTROSCOPIC");
    }

    @Override
    public int priority() {
        return 30;
    }

    @Override
    public boolean supports(EquipmentProfile profile) {
        if (profile == null) {
            return false;
        }
        String fam = profile.equipmentFamily() != null ? profile.equipmentFamily().toUpperCase(Locale.ROOT) : "";
        if (fam.contains("MOBILE") || fam.contains("RS350") || fam.contains("KROMEK")) {
            return true;
        }
        String text = profile.normalizedSearchText();
        return text.contains("rs350")
                || text.contains("rs-350")
                || text.contains("kromek")
                || text.contains("d5")
                || text.contains("d3s")
                || text.contains("mds")
                || text.contains("mobile");
    }

    @Override
    public Optional<AdvisorGuidance> advise(DiagnosticContext ctx) {
        if (ctx == null || ctx.dtcCode() == null) {
            return Optional.empty();
        }
        if (DtcCode.fromCode(ctx.dtcCode()) != DtcCode.DIAG_MOBILE_STAB_BATT) {
            return Optional.empty();
        }
        List<String> causes = new ArrayList<>();
        List<String> checks = new ArrayList<>();
        List<String> tags = new ArrayList<>();

        if (ctx.flag("batteryDecay")) {
            causes.add("Possible aging Li-ion pack or MDS AGM battery losing charge capacity or approaching LVD cutoff");
            checks.add("Inspect Li-ion / MDS AGM battery pack capacity, charger contacts, and LVD cutoff behavior; plan pack replacement before runtime falls below shift needs.");
            tags.add("BATTERY-HEALTH");
        }
        if (ctx.flag("stabilizationIssue") || ctx.flag("k40OrFwhmDrift")) {
            causes.add("Possible crystal, SiPM, or PMT thermal disequilibrium, gain stabilization lock loss, or energy calibration drift");
            checks.add("Allow full thermal stabilization in ambient operating temperature, verify K-40 / gain stabilization lock, and perform an energy calibration and FWHM resolution check.");
            tags.add("K40-STABILIZATION");
            tags.add("ENERGY-FWHM");
        }
        if (ctx.flag("rtcOrGpsIssue")) {
            causes.add("Possible mobile RTC clock drift relative to OSCAR host or obstructed GPS antenna sky view");
            checks.add("Verify NTP / host clock synchronization on the mobile unit and inspect GPS antenna cabling and sky view.");
            tags.add("RTC-NTP-SYNC");
            tags.add("GPS-FIX");
        }
        if (causes.isEmpty()) {
            causes.add("Possible mobile power pack aging, gain stabilization drift, or timing/GPS link degradation");
        }
        if (checks.isEmpty()) {
            checks.add("Inspect battery health, gain stabilization / K-40 calibration, and host clock/GPS synchronization.");
        }
        if (tags.isEmpty()) {
            tags.add("MOBILE-SPECTROSCOPIC");
        }

        return Optional.of(new AdvisorGuidance(
                ADVISOR_ID,
                "Degraded mobile battery runtime, stabilization drift, or RTC skew can shorten secondary inspection shifts or reduce nuclide identification confidence.",
                causes,
                checks,
                ctx.stringMetric("detail", "Compare 30-day battery decay slope, K-40 peak drift, and FWHM trends prior to field deployment."),
                tags
        ));
    }
}
