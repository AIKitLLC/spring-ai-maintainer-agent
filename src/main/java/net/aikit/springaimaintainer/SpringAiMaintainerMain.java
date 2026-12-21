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

import net.aikit.springaimaintainer.codegraph.RulCodegraphStdioClient;
import net.aikit.springaimaintainer.llm.DeepSeekFlashLlmClient;
import net.aikit.springaimaintainer.mcp.OsmMcpServer;
import net.aikit.springaimaintainer.springai.SpringAiAdvisorDogfoodHarness;
import net.aikit.springaimaintainer.springai.SpringAiSelfRebuildRunner;
import net.aikit.springaimaintainer.util.MiniJson;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified CLI entrypoint for {@code spring-ai-maintainer-agent}.
 */
public final class SpringAiMaintainerMain {

    private SpringAiMaintainerMain() {}

    public static void main(String[] args) throws Exception {
        String mode = args.length == 0 ? "--selfcheck" : args[0];
        switch (mode) {
            case "--selfcheck" -> {
                SpringAiAdvisorDogfoodHarness harness = new SpringAiAdvisorDogfoodHarness();
                var fork = harness.inspectLinkedForkClass();
                var g1 = harness.verifyMultiSystemMessageGate(
                        new SpringAiAdvisorDogfoodHarness.ToolCallingAdvisorModel(true));
                var g2 = harness.verifyEmptyStreamContextGate(
                        new SpringAiAdvisorDogfoodHarness.SessionMemoryStreamAdvisorModel(true));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("project", "spring-ai");
                out.put("fork_linked", fork.linked());
                out.put("fork_class", fork.advisorClassName());
                out.put("llm_provider", DeepSeekFlashLlmClient.readiness(System.getenv()));
                out.put("gates", List.of(
                        Map.of("id", g1.gateId(), "passed", g1.passed(), "detail", g1.detail()),
                        Map.of("id", g2.gateId(), "passed", g2.passed(), "detail", g2.detail())
                ));
                System.out.print(MiniJson.prettyPrint(out));
                if (!g1.passed() || !g2.passed()) {
                    System.exit(1);
                }
            }
            case "--detect-drift" -> {
                Path src = Path.of("src/main/java");
                String hash = SpringAiSelfRebuildRunner.computeTreeHash(src);
                var drift = SpringAiSelfRebuildRunner.detectDrift(
                        SpringAiSelfRebuildRunner.defaultManifest(), "local", hash);
                System.out.print(MiniJson.prettyPrint(Map.of(
                        "project", "spring-ai",
                        "drifted", drift.drifted(),
                        "reason", drift.reason(),
                        "live_source_hash", drift.liveTreeHash()
                )));
            }
            case "--rebuild-and-rerun" -> {
                Path manifest = Path.of("runtime-manifest.json");
                Path watched = Path.of("src/main/java");
                SpringAiAdvisorDogfoodHarness harness = new SpringAiAdvisorDogfoodHarness();
                var res = SpringAiSelfRebuildRunner.runDriftRebuildAndRerun(
                        manifest, "local", watched, true,
                        gen -> true,
                        gen -> harness.verifyMultiSystemMessageGate(
                                new SpringAiAdvisorDogfoodHarness.ToolCallingAdvisorModel(true)).passed()
                                && harness.verifyEmptyStreamContextGate(
                                new SpringAiAdvisorDogfoodHarness.SessionMemoryStreamAdvisorModel(true)).passed()
                );
                System.out.print(MiniJson.prettyPrint(Map.of(
                        "generation_before", res.generationBefore(),
                        "generation_after", res.generationAfter(),
                        "rebuilt", res.rebuilt(),
                        "rerun_passed", res.rerunPassed(),
                        "status", res.status()
                )));
                if (!res.rerunPassed()) {
                    System.exit(1);
                }
            }
            case "--codegraph-scan" -> {
                Path scanDir = args.length >= 2 ? Path.of(args[1]) : Path.of("src/main/java");
                Path receiptPath = null;
                for (int i = 2; i + 1 < args.length; i++) {
                    if ("--receipt".equals(args[i])) {
                        receiptPath = Path.of(args[i + 1]);
                    }
                }
                try (RulCodegraphStdioClient client = RulCodegraphStdioClient.start(
                        RulCodegraphStdioClient.defaultBinaryPath(), Duration.ofSeconds(20))) {
                    var receipt = client.scanAndWriteReceipt(
                            "spring-ai", "jvm-java", scanDir,
                            "ToolCallingAdvisor SystemMessage StreamAdvisor",
                            "SpringAiAdvisorDogfoodHarness",
                            5, 1, 60, 2, receiptPath
                    );
                    System.out.print(MiniJson.prettyPrint(receipt));
                    if (!MiniJson.asBoolean(receipt.get("passed"), false)) {
                        System.exit(1);
                    }
                }
            }
            case "--serve-mcp-stdio" -> new OsmMcpServer(Path.of(".")).serveStdio(System.in, System.out);
            default -> {
                System.err.println("Usage: SpringAiMaintainerMain --selfcheck | --detect-drift | --rebuild-and-rerun | --codegraph-scan [dir] [--receipt <path>] | --serve-mcp-stdio");
                System.exit(2);
            }
        }
    }
}
