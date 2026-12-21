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

import net.aikit.springaimaintainer.springai.SpringAiAdvisorDogfoodHarness;
import net.aikit.springaimaintainer.springai.SpringAiSelfRebuildRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpringAiAdvisorAndRebuildTest {

    @Test
    void multiSystemMessagesSurviveWhenInternalHistoryDisabled() {
        var harness = new SpringAiAdvisorDogfoodHarness();
        var pass = harness.verifyMultiSystemMessageGate(
                new SpringAiAdvisorDogfoodHarness.ToolCallingAdvisorModel(true));
        assertEquals("GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES", pass.gateId());
        assertTrue(pass.passed(), pass.detail());

        var regression = harness.verifyMultiSystemMessageGate(
                new SpringAiAdvisorDogfoodHarness.ToolCallingAdvisorModel(false));
        assertFalse(regression.passed());
    }

    @Test
    void emptyStreamRetainsSessionContext() {
        var harness = new SpringAiAdvisorDogfoodHarness();
        var pass = harness.verifyEmptyStreamContextGate(
                new SpringAiAdvisorDogfoodHarness.SessionMemoryStreamAdvisorModel(true));
        assertEquals("GATE-CUSTOM-SPRINGAI-STREAM-CONTEXT", pass.gateId());
        assertTrue(pass.passed(), pass.detail());

        var regression = harness.verifyEmptyStreamContextGate(
                new SpringAiAdvisorDogfoodHarness.SessionMemoryStreamAdvisorModel(false));
        assertFalse(regression.passed());
    }

    @Test
    void toolCallbackAndForkBridgeContract() {
        SpringAiAdvisorDogfoodHarness.ToolCallback callback = new SpringAiAdvisorDogfoodHarness.ToolCallback() {
            @Override
            public String name() {
                return "rul_graph_blast_radius";
            }

            @Override
            public String description() {
                return "Compute blast radius";
            }

            @Override
            public String call(Map<String, Object> arguments) {
                return "ok:" + arguments.get("query");
            }
        };
        assertEquals("rul_graph_blast_radius", callback.name());
        assertEquals("ok:ChatClient", callback.call(Map.of("query", "ChatClient")));

        var bridge = new SpringAiAdvisorDogfoodHarness().inspectLinkedForkClass();
        assertEquals(SpringAiAdvisorDogfoodHarness.FORK_ADVISOR_CLASS, bridge.advisorClassName());
    }

    @Test
    void driftRebuildRerunAndRollbackCycle(@TempDir Path tempDir) throws Exception {
        Path watched = tempDir.resolve("src");
        Files.createDirectories(watched);
        Path advisor = watched.resolve("ToolCallingAdvisor.java");
        Files.writeString(advisor, "class ToolCallingAdvisor { int v = 1; }\n");
        Path manifest = tempDir.resolve("runtime-manifest.json");

        var r1 = SpringAiSelfRebuildRunner.runDriftRebuildAndRerun(
                manifest, "sha-111", watched, true, gen -> true, gen -> true);
        assertEquals(0, r1.generationBefore());
        assertEquals(1, r1.generationAfter());
        assertTrue(r1.activeTreeHash().startsWith("sha256:"));
        assertEquals("UNBUILT_GENERATION_0", r1.driftReason());

        var r2 = SpringAiSelfRebuildRunner.runDriftRebuildAndRerun(
                manifest, "sha-111", watched, true, gen -> false, gen -> true);
        assertFalse(r2.rebuilt());
        assertEquals("UP_TO_DATE", r2.driftReason());

        Files.writeString(advisor, "class ToolCallingAdvisor { int v = 2; }\n");
        var r3 = SpringAiSelfRebuildRunner.runDriftRebuildAndRerun(
                manifest, "sha-111", watched, true, gen -> true, gen -> true);
        assertEquals(2, r3.generationAfter());
        assertEquals("WORKING_TREE_PATCHED", r3.driftReason());

        var r4 = SpringAiSelfRebuildRunner.runDriftRebuildAndRerun(
                manifest, "sha-bad", watched, true, gen -> true, gen -> false);
        assertTrue(r4.rolledBack());
        assertEquals("rolled-back", r4.status());
        assertEquals(2, r4.generationAfter());
        assertEquals("sha-111", r4.activeSha());
    }
}
