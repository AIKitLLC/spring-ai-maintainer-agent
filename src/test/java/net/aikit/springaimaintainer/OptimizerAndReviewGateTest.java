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
package net.aikit.springaimaintainer;

import net.aikit.springaimaintainer.agent.SpringAiCodeOptimizerAgent;
import net.aikit.springaimaintainer.review.ForkPrReviewMergeAgent;
import net.aikit.springaimaintainer.workspace.CodingWorkspaceTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OptimizerAndReviewGateTest {

    @Test
    void optimizerExecutesBatchedLoopDistillsLessonAndHonorsCooldown(@TempDir Path repo) throws Exception {
        Files.createDirectories(repo.resolve("src/main/java"));
        var tools = new CodingWorkspaceTools(repo);
        var agent = new SpringAiCodeOptimizerAgent(Duration.ofMinutes(15));
        AtomicInteger turn = new AtomicInteger();

        var task = new SpringAiCodeOptimizerAgent.OptimizerTask(
                "task-7661", "spring-ai-client-chat", "Preserve SystemMessage blocks", 5, false);
        var outcome = agent.run(task, tools, (sys, ctx) -> {
            if (turn.incrementAndGet() == 1) {
                return "{\"actions\":[{\"tool\":\"create_file\",\"args\":{\"path\":\"src/main/java/Fix.java\",\"content\":\"class Fix {}\\n\"}}],\"finish\":false,\"summary\":\"created fix\"}";
            }
            return "{\"actions\":[{\"tool\":\"read_file\",\"args\":{\"path\":\"src/main/java/Fix.java\"}}],\"finish\":true,\"summary\":\"verified multi-system forwarding\"}";
        }, Instant.parse("2026-12-21T00:00:00Z"));

        assertEquals("COMPLETED", outcome.status());
        assertEquals(2, outcome.turnsUsed());
        assertNotNull(outcome.distilledLesson());
        assertTrue(outcome.distilledLesson().lessonId().startsWith("LESSON-SPRINGAI-"));

        // Subtree cooldown blocks immediate retry after failure
        agent.recordSubtreeFailure("spring-ai-client-chat", Instant.parse("2026-12-21T00:00:00Z"));
        var skipped = agent.run(task, tools, (s, c) -> "{}", Instant.parse("2026-12-21T00:05:00Z"));
        assertEquals("SKIPPED_COOLDOWN", skipped.status());
    }

    @Test
    void reviewGateApprovesForkWhenAll16GatesPassAndBlocksUpstreamOrMissingGate() {
        var reviewer = new ForkPrReviewMergeAgent();
        Map<String, Boolean> allPass = new LinkedHashMap<>();
        ForkPrReviewMergeAgent.REQUIRED_VITAL_GATES.forEach(g -> allPass.put(g, true));
        ForkPrReviewMergeAgent.REQUIRED_EXTENDED_GATES.forEach(g -> allPass.put(g, true));
        ForkPrReviewMergeAgent.REQUIRED_CUSTOM_GATES.forEach(g -> allPass.put(g, true));

        var approved = reviewer.evaluate(new ForkPrReviewMergeAgent.PrReviewRequest(
                "AIKitLLC/spring-ai", "auto/arcade-advisor", "abcdef1234567890", 3, 80, 15, 400, allPass));
        assertTrue(approved.approved());
        assertTrue(approved.autoMergeEligible());
        assertEquals("APPROVED", approved.verdict());
        assertEquals("<!-- osm-pr-audit:abcdef123456:APPROVED -->", approved.auditMarker());

        // Upstream repo is ALWAYS blocked
        var upstream = reviewer.evaluate(new ForkPrReviewMergeAgent.PrReviewRequest(
                "spring-projects/spring-ai", "auto/arcade-advisor", "abcdef1234567890", 1, 10, 15, 400, allPass));
        assertFalse(upstream.approved());
        assertEquals("BLOCKED", upstream.verdict());
        assertTrue(upstream.blockingReasons().stream().anyMatch(r -> r.contains("UPSTREAM_FORBIDDEN")));

        // Missing custom gate blocks auto-merge
        Map<String, Boolean> missingCustom = new LinkedHashMap<>(allPass);
        missingCustom.put("GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES", false);
        var blocked = reviewer.evaluate(new ForkPrReviewMergeAgent.PrReviewRequest(
                "AIKitLLC/spring-ai", "auto/fix-7661", "abcdef1234567890", 2, 20, 15, 400, missingCustom));
        assertFalse(blocked.approved());
        assertEquals("BLOCKED", blocked.verdict());
        assertTrue(blocked.blockingReasons().stream().anyMatch(r -> r.contains("GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES")));
    }
}
