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
import net.aikit.springaimaintainer.vitals.SpringAiVitalsEvaluator;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpringAiVitalsAndCacheTest {

    @Test
    void twentyVitalsSevenAxesAndFourLevelsWeightsSumToOne() {
        assertEquals(20, SpringAiVitalsEvaluator.VITALS.size());
        double vitalSum = SpringAiVitalsEvaluator.VITALS.stream()
                .mapToDouble(SpringAiVitalsEvaluator.VitalSpec::weight).sum();
        double axisSum = Arrays.stream(SpringAiVitalsEvaluator.Axis.values())
                .mapToDouble(a -> a.weight).sum();
        double levelSum = Arrays.stream(SpringAiVitalsEvaluator.Level.values())
                .mapToDouble(l -> l.weight).sum();
        assertEquals(1.0, vitalSum, 1e-6);
        assertEquals(1.0, axisSum, 1e-6);
        assertEquals(1.0, levelSum, 1e-6);
    }

    @Test
    void kvPrefixCacheSimulationExceeds95PctAndDedupesUnchangedReads() {
        double hitRate = SpringAiVitalsEvaluator.simulatePrefixCacheHitRate(40);
        assertTrue(hitRate >= 95.0, "Expected V05 >= 95.0%, got " + hitRate + "%");

        Map<String, Object> cache = new LinkedHashMap<>();
        String body = "public class Advisor { }\n".repeat(20);
        String first = SpringAiCodeOptimizerAgent.deduplicateReadObservation("Advisor.java", body, 1, cache);
        String second = SpringAiCodeOptimizerAgent.deduplicateReadObservation("Advisor.java", body, 4, cache);
        assertEquals(body, first);
        assertEquals("[cache-ref: Advisor.java unchanged since Turn 1]", second);
        assertTrue(second.length() < first.length() / 5);
    }

    @Test
    void ratchetPassesOnHealthyWorkspaceAndBlocksCacheOrSecurityRegressions() throws Exception {
        var sc = SpringAiVitalsEvaluator.evaluateWorkspace(Path.of("."));
        assertTrue(sc.kvPrefixCacheHitRatePct() >= 95.0, "V05=" + sc.kvPrefixCacheHitRatePct());
        assertEquals(100.0, sc.ciCacheHitRatePct(), 0.01);

        Map<String, Object> okBase = Map.of(
                "composite_score", sc.compositeScore() - 5.0,
                "vitals", Map.of("V17", 100.0, "V18", 100.0)
        );
        assertTrue(SpringAiVitalsEvaluator.evaluateRatchet(okBase, sc, 95.0).passed());

        // Blocks when composite regresses below baseline
        Map<String, Object> higherBase = Map.of("composite_score", sc.compositeScore() + 1.0);
        assertFalse(SpringAiVitalsEvaluator.evaluateRatchet(higherBase, sc, 95.0).passed());

        // Blocks when V05 < 95.0
        var lowKv = new SpringAiVitalsEvaluator.Scorecard(
                sc.project(), sc.compositeScore(), 91.5, 100.0,
                sc.axisScores(), sc.levelScores(), sc.vitals(), sc.timestamp());
        assertFalse(SpringAiVitalsEvaluator.evaluateRatchet(okBase, lowKv, 95.0).passed());

        // Blocks when V12 < 95.0
        var lowCi = new SpringAiVitalsEvaluator.Scorecard(
                sc.project(), sc.compositeScore(), 98.0, 50.0,
                sc.axisScores(), sc.levelScores(), sc.vitals(), sc.timestamp());
        assertFalse(SpringAiVitalsEvaluator.evaluateRatchet(okBase, lowCi, 95.0).passed());
    }
}
