/*
 * Copyright 2026 AI Kit LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.aikit.springaimaintainer.review;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Fail-closed fork-only PR review and auto-merge gate for {@code AIKitLLC/spring-ai}.
 * Upstream {@code spring-projects/spring-ai} is strictly forbidden from automated review/merge.
 */
public final class ForkPrReviewMergeAgent {

    public static final String UPSTREAM_REPO = "spring-projects/spring-ai";
    public static final String FORK_REPO = "AIKitLLC/spring-ai";
    public static final Set<String> ALLOWED_PREFIXES = Set.of("auto/arcade-", "auto/fix-");

    public static final List<String> REQUIRED_VITAL_GATES = List.of(
            "GATE-BUILD-TEST",
            "GATE-LINT-FORMAT",
            "GATE-ARCADE-L1-L2",
            "GATE-ARCADE-ATTEST",
            "GATE-REDTEAM-DOCTRINE",
            "GATE-DEFECT-PERSISTENCE-SYMMETRY",
            "GATE-DEFECT-MULTIPASS-GUARD",
            "GATE-DEFECT-EXCEPTION-CONTRACT",
            "GATE-DEFECT-OBSERVABILITY-TRAJECTORY",
            "GATE-RUL-CODEGRAPH",
            "GATE-DOGFOOD-SELFHOST",
            "GATE-SELF-REBUILD-RERUN"
    );

    public static final List<String> REQUIRED_EXTENDED_GATES = List.of(
            "GATE-PUBLIC-API-COMPAT",
            "GATE-SUPPLYCHAIN-HYGIENE"
    );

    public static final List<String> REQUIRED_CUSTOM_GATES = List.of(
            "GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES",
            "GATE-CUSTOM-SPRINGAI-STREAM-CONTEXT"
    );

    public record PrReviewRequest(
            String targetRepo,
            String headBranch,
            String headSha,
            int changedFiles,
            int changedLines,
            int maxFiles,
            int maxLines,
            Map<String, Boolean> gateResults
    ) {}

    public record PrReviewDecision(
            boolean approved,
            boolean autoMergeEligible,
            String verdict,
            String auditMarker,
            List<String> blockingReasons
    ) {}

    public PrReviewDecision evaluate(PrReviewRequest req) {
        List<String> reasons = new ArrayList<>();
        String shortSha = req.headSha() == null ? "unknown"
                : req.headSha().substring(0, Math.min(req.headSha().length(), 12));

        if (req.targetRepo() == null || req.targetRepo().equalsIgnoreCase(UPSTREAM_REPO)) {
            reasons.add("UPSTREAM_FORBIDDEN: " + UPSTREAM_REPO + " is read-only (upstream_automation=false)");
        } else if (!req.targetRepo().equalsIgnoreCase(FORK_REPO)) {
            reasons.add("UNREGISTERED_REPO: expected " + FORK_REPO + ", got " + req.targetRepo());
        }

        boolean allowedBranch = req.headBranch() != null
                && ALLOWED_PREFIXES.stream().anyMatch(req.headBranch()::startsWith);
        if (!allowedBranch) {
            reasons.add("BRANCH_NOT_AUTO_ELIGIBLE: must start with auto/arcade- or auto/fix-");
        }

        if (req.changedFiles() > req.maxFiles() || req.changedLines() > req.maxLines()) {
            reasons.add("BLOCKED_DIFF_POLICY: files=" + req.changedFiles() + "/" + req.maxFiles()
                    + " lines=" + req.changedLines() + "/" + req.maxLines());
        }

        Map<String, Boolean> gates = req.gateResults() == null ? Map.of() : req.gateResults();
        checkGateGroup(gates, REQUIRED_VITAL_GATES, reasons);
        checkGateGroup(gates, REQUIRED_EXTENDED_GATES, reasons);
        checkGateGroup(gates, REQUIRED_CUSTOM_GATES, reasons);

        boolean approved = reasons.isEmpty();
        String verdict = approved ? "APPROVED" : "BLOCKED";
        String marker = "<!-- osm-pr-audit:" + shortSha + ":" + verdict + " -->";
        return new PrReviewDecision(approved, approved, verdict, marker, List.copyOf(reasons));
    }

    private static void checkGateGroup(Map<String, Boolean> gates, List<String> required, List<String> reasons) {
        for (String gateId : required) {
            if (!Boolean.TRUE.equals(gates.get(gateId))) {
                reasons.add("GATE_FAILED_OR_MISSING: " + gateId);
            }
        }
    }
}
