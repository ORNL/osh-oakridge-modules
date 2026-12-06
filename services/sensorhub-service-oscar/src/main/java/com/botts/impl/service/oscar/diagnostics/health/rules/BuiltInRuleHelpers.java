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

import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.LaneHourRollup;
import com.botts.impl.service.oscar.diagnostics.health.SubsystemHealthModels.SparklineSeries;
import com.botts.impl.service.oscar.diagnostics.health.advisor.EquipmentProfile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared pure-math, channel-validation, sparkline, and equipment-matching helpers used across
 * OSCAR's 20 built-in Layer 1 {@link com.botts.impl.service.oscar.diagnostics.health.rule.SubsystemAssessmentRule}
 * implementations.
 */
public final class BuiltInRuleHelpers {

    private BuiltInRuleHelpers() {
    }

    public static boolean isPortalOrAny(EquipmentProfile profile) {
        if (profile == null || profile.subsystemType() == null || profile.subsystemType().isBlank()) {
            return true;
        }
        return !"MOBILE".equalsIgnoreCase(profile.subsystemType());
    }

    public static boolean hasValid4Channels(double[] ch) {
        if (ch == null || ch.length != 4) {
            return false;
        }
        for (double v : ch) {
            if (!Double.isFinite(v) || v <= 0.0) {
                return false;
            }
        }
        return true;
    }

    public static String dominantPortalFamily(Map<String, List<LaneHourRollup>> lanes) {
        Map<String, Integer> counts = new HashMap<>();
        for (List<LaneHourRollup> list : lanes.values()) {
            if (list != null && !list.isEmpty()) {
                counts.merge(safeFamily(list.get(list.size() - 1).equipmentFamily), 1, Integer::sum);
            }
        }
        return counts.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("HOST_SERVER");
    }

    public static SparklineSeries buildNeutronSparkline(List<LaneHourRollup> series, int maxPoints) {
        if (series == null || series.isEmpty()) {
            return new SparklineSeries(List.of(), List.of(), List.of());
        }
        int start = Math.max(0, series.size() - maxPoints);
        List<String> ts = new ArrayList<>();
        List<Double> vals = new ArrayList<>();
        for (int i = start; i < series.size(); i++) {
            LaneHourRollup r = series.get(i);
            ts.add(SubsystemHealthModels.hourIso(r.bucketHourEpochSec));
            vals.add(SubsystemHealthModels.round3(r.neutronBgMean));
        }
        return new SparklineSeries(ts, vals, List.of());
    }

    public static double gammaBidirectionalHighThreshold(double mean) {
        return mean + Math.max(mean * 0.5, 5.5 * Math.sqrt(mean));
    }

    public static double gammaBidirectionalLowThreshold(double mean) {
        return Math.max(0.0, mean - Math.max(mean * 0.5, 4.5 * Math.sqrt(mean)));
    }

    public static double neutronSingleChannelSpikeThreshold(double siblingAvg) {
        double safeSib = Math.max(0.0, siblingAvg);
        return Math.max(8.0, Math.max(safeSib * 5.0, safeSib + 7.0 * Math.sqrt(Math.max(safeSib, 1.0))));
    }

    public static String safeLabel(String label, String fallback) {
        return (label != null && !label.isBlank()) ? label.trim() : safeStr(fallback);
    }

    public static String safeFamily(String family) {
        return (family != null && !family.isBlank()) ? family.trim() : "GENERIC_RPM";
    }

    public static String safeStr(String s) {
        return s != null ? s : "";
    }

    public static List<String> tailList(List<String> list, int max) {
        if (list == null || list.isEmpty()) return List.of();
        if (list.size() <= max) return new ArrayList<>(list);
        return new ArrayList<>(list.subList(list.size() - max, list.size()));
    }
}
