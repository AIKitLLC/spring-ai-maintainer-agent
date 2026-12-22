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
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mechanically verifies 1:1 parity between {@link SpringAiCodeOptimizerAgent#TOOL_SCHEMAS} /
 * {@link SpringAiCodeOptimizerAgent#staticSystemPrompt}, {@code CodingWorkspaceTools.dispatch(...)},
 * immutable KV-prefix context rules, honest CLI execution-mode reporting, and zero stale references.
 */
class ToolAndContextParityTest {

    private static final Pattern DISPATCH_CASE_PATTERN =
            Pattern.compile("case\\s+\"([a-z0-9_]+)\"\\s*->(.*?);", Pattern.DOTALL);
    private static final Pattern ARG_KEY_PATTERN =
            Pattern.compile("args\\.get\\(\"([a-z0-9_]+)\"\\)");
    private static final Pattern STALE_REF_PATTERN =
            Pattern.compile("muse-ember|META_API_KEY|MODEL_API_KEY|api\\.meta\\.ai|meta-model-api|tuannx/agents",
                    Pattern.CASE_INSENSITIVE);

    @Test
    void promptToolSchemasMatchDispatcherCasesAndArgKeysExactly() throws Exception {
        Path toolsSource = Path.of("src/main/java/net/aikit/springaimaintainer/workspace/CodingWorkspaceTools.java");
        String source = Files.readString(toolsSource, StandardCharsets.UTF_8);

        int dispatchStart = source.indexOf("public ToolResult dispatch(");
        assertTrue(dispatchStart > 0, "Could not locate dispatch()");
        int dispatchEnd = source.indexOf("default ->", dispatchStart);
        assertTrue(dispatchEnd > dispatchStart, "Could not locate dispatch() default branch");
        String dispatchBlock = source.substring(dispatchStart, dispatchEnd);

        Map<String, Set<String>> dispatcherTools = new LinkedHashMap<>();
        Matcher caseMatcher = DISPATCH_CASE_PATTERN.matcher(dispatchBlock);
        while (caseMatcher.find()) {
            String toolName = caseMatcher.group(1);
            String body = caseMatcher.group(2);
            Set<String> argKeys = new LinkedHashSet<>();
            Matcher argMatcher = ARG_KEY_PATTERN.matcher(body);
            while (argMatcher.find()) {
                argKeys.add(argMatcher.group(1));
            }
            dispatcherTools.put(toolName, argKeys);
        }

        Map<String, List<String>> promptSchemas = SpringAiCodeOptimizerAgent.TOOL_SCHEMAS;
        assertEquals(dispatcherTools.keySet(), promptSchemas.keySet(),
                "Tool names in static prompt must match CodingWorkspaceTools.dispatch 1:1");

        for (var entry : dispatcherTools.entrySet()) {
            String tool = entry.getKey();
            Set<String> declaredArgs = new LinkedHashSet<>(promptSchemas.get(tool));
            assertEquals(entry.getValue(), declaredArgs,
                    "Argument keys mismatch for tool '" + tool + "'");
        }
    }

    @Test
    void staticSystemPromptIsImmutableAndContainsAccurateRepoContext() {
        var task = new SpringAiCodeOptimizerAgent.OptimizerTask(
                "task-7661", "spring-ai-client-chat", "Fix #7661", 10, true);
        String p1 = SpringAiCodeOptimizerAgent.staticSystemPrompt(task);
        String p2 = SpringAiCodeOptimizerAgent.staticSystemPrompt(task);
        assertEquals(p1, p2, "Static system prompt must be byte-identical across calls");

        assertTrue(p1.contains("spring-projects/spring-ai"));
        assertTrue(p1.contains("\"upstream_automation\":false"));
        assertTrue(p1.contains("AIKitLLC/spring-ai"));
        assertTrue(p1.contains("AIKitLLC/spring-ai-maintainer-agent"));
        assertTrue(p1.contains("./mvnw -B -ntp"));
        assertTrue(p1.contains("graph_blast_radius"));
        assertTrue(p1.contains("maxStagnantAttempts=3"));
        assertTrue(p1.contains("\"response_schema\""));
        assertFalse(p1.contains("2026-"), "Static prompt must not contain timestamps");
    }

    @Test
    void cliDistinguishesDryRunFromMissingApiKeyHonestly() throws Exception {
        // Key present but dryRun=true MUST report execution_mode="dry-run" (never "missing-api-key")
        var dryWithKey = SpringAiMaintainerMain.executeOptimizerMode(
                "dogfood-self", Path.of("."), "", true, Map.of("DEEPSEEK_API_KEY", "ds-unit" + "-fixture"));
        assertEquals("dry-run", dryWithKey.get("execution_mode"));
        assertEquals(false, dryWithKey.get("live_llm_used"));

        // dryRun=false without any LLM key MUST report execution_mode="missing-api-key"
        var missingKey = SpringAiMaintainerMain.executeOptimizerMode(
                "dogfood-self", Path.of("."), "", false, Map.of());
        assertEquals("missing-api-key", missingKey.get("execution_mode"));
        assertEquals(false, missingKey.get("live_llm_used"));
        String reason = ((Map<?, ?>) ((List<?>) missingKey.get("diagnoses")).getFirst()).get("reason").toString();
        assertTrue(reason.contains("missing-api-key"), reason);
    }

    @Test
    void repoContainsZeroStaleMetaOrLegacyForkReferences() throws Exception {
        Path root = Path.of(".").toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> files = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        return !rel.startsWith(".git/") && !rel.startsWith("target/")
                                && !rel.endsWith("ToolAndContextParityTest.java");
                    })
                    .toList();
            for (Path file : files) {
                String text;
                try {
                    text = Files.readString(file, StandardCharsets.UTF_8);
                } catch (Exception ignored) {
                    continue;
                }
                assertFalse(STALE_REF_PATTERN.matcher(text).find(),
                        "Stale Meta/legacy fork reference found in " + root.relativize(file));
            }
        }
    }
}
