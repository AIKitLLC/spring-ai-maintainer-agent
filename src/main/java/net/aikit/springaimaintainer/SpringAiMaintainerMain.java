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
import net.aikit.springaimaintainer.codegraph.RulCodegraphStdioClient;
import net.aikit.springaimaintainer.llm.DeepSeekFlashLlmClient;
import net.aikit.springaimaintainer.llm.FreeLlmClient;
import net.aikit.springaimaintainer.mcp.OsmMcpServer;
import net.aikit.springaimaintainer.springai.SpringAiAdvisorDogfoodHarness;
import net.aikit.springaimaintainer.springai.SpringAiSelfRebuildRunner;
import net.aikit.springaimaintainer.util.MiniJson;
import net.aikit.springaimaintainer.vitals.SpringAiVitalsEvaluator;
import net.aikit.springaimaintainer.workspace.CodingWorkspaceTools;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified CLI entrypoint for {@code spring-ai-maintainer-agent}.
 * Supports legacy flags ({@code --selfcheck}, {@code --detect-drift}, {@code --rebuild-and-rerun},
 * {@code --codegraph-scan}, {@code --serve-mcp-stdio}) and Wave 8 deliverable modes
 * ({@code --mode arcade-improve|bug-fix|dogfood-self}).
 */
public final class SpringAiMaintainerMain {

    private SpringAiMaintainerMain() {}

    public static void main(String[] args) throws Exception {
        String mode = parseMode(args);
        switch (mode) {
            case "selfcheck" -> runSelfcheck();
            case "detect-drift" -> runDetectDrift();
            case "rebuild-and-rerun" -> runRebuildAndRerun();
            case "codegraph-scan" -> runCodegraphScan(args);
            case "serve-mcp-stdio" -> new OsmMcpServer(Path.of(".")).serveStdio(System.in, System.out);
            case "arcade-improve" -> runOptimizerMode(
                    "arcade-improve",
                    Path.of(optionValue(args, "--fork-dir", ".")),
                    optionValue(args, "--issue", ""),
                    parseDryRun(args),
                    optionValue(args, "--out-json", ""),
                    optionValue(args, "--out-md", "")
            );
            case "bug-fix" -> runOptimizerMode(
                    "bug-fix",
                    Path.of(optionValue(args, "--fork-dir", ".")),
                    optionValue(args, "--issue", "7661"),
                    parseDryRun(args),
                    optionValue(args, "--out-json", ""),
                    optionValue(args, "--out-md", "")
            );
            case "dogfood-self" -> runOptimizerMode(
                    "dogfood-self",
                    Path.of(optionValue(args, "--repo-root", ".")),
                    "",
                    parseDryRun(args),
                    optionValue(args, "--out-json", ""),
                    optionValue(args, "--out-md", "")
            );
            default -> {
                System.err.println("Usage: SpringAiMaintainerMain --selfcheck | --detect-drift | --rebuild-and-rerun | --codegraph-scan [dir] [--receipt <path>] | --serve-mcp-stdio | --mode <arcade-improve|bug-fix|dogfood-self> [--fork-dir <dir>] [--issue <n>] [--dry-run=true|false] [--out-json <path>] [--out-md <path>]");
                System.exit(2);
            }
        }
    }

    public static Map<String, Object> executeOptimizerMode(
            String mode,
            Path workspaceDir,
            String issueNumber,
            boolean dryRun,
            Map<String, String> env
    ) throws Exception {
        Path normalized = workspaceDir.toAbsolutePath().normalize();
        boolean hasLlmKey = !FreeLlmClient.resolveEndpoints(env).isEmpty();
        boolean liveLlm = !dryRun && hasLlmKey;
        String executionMode = dryRun ? "dry-run" : (hasLlmKey ? "live" : "missing-api-key");

        RulCodegraphStdioClient codegraphClient = null;
        String codegraphHandle = null;
        if (liveLlm) {
            Path bin = RulCodegraphStdioClient.defaultBinaryPath();
            if (java.nio.file.Files.isExecutable(bin)) {
                try {
                    codegraphClient = RulCodegraphStdioClient.start(bin, Duration.ofSeconds(20));
                    Map<String, Object> ingest = codegraphClient.ingestJvmGraph(normalized);
                    codegraphHandle = MiniJson.asString(ingest.get("handle"), null);
                } catch (Exception ignored) {
                    if (codegraphClient != null) {
                        codegraphClient.close();
                        codegraphClient = null;
                    }
                    codegraphHandle = null;
                }
            }
        }
        boolean codegraphActive = codegraphClient != null && codegraphHandle != null && !codegraphHandle.isBlank();

        try {
            CodingWorkspaceTools tools = new CodingWorkspaceTools(
                    normalized,
                    CodingWorkspaceTools.DEFAULT_MAX_FILES,
                    CodingWorkspaceTools.DEFAULT_MAX_LINES,
                    codegraphClient,
                    codegraphHandle
            );
            SpringAiCodeOptimizerAgent optimizer = new SpringAiCodeOptimizerAgent();
            List<SpringAiCodeOptimizerAgent.OptimizerTask> tasks = switch (mode) {
                case "bug-fix" -> List.of(new SpringAiCodeOptimizerAgent.OptimizerTask(
                        "bug-fix-" + (issueNumber.isBlank() ? "7661" : issueNumber),
                        "spring-ai-client-chat",
                        "Diagnose and fix spring-projects/spring-ai#" + (issueNumber.isBlank() ? "7661" : issueNumber)
                                + " inside AIKitLLC/spring-ai (upstream read-only).",
                        12,
                        codegraphActive
                ));
                case "dogfood-self" -> List.of(new SpringAiCodeOptimizerAgent.OptimizerTask(
                        "dogfood-self",
                        "spring-ai-maintainer-agent",
                        "Audit and improve spring-ai-maintainer-agent self-health, KV-prefix cache rate >=95%, and 20-vital ratchet.",
                        8,
                        codegraphActive
                ));
                default -> List.of(
                        new SpringAiCodeOptimizerAgent.OptimizerTask(
                                "arcade-advisor-chat",
                                "spring-ai-client-chat",
                                "Inspect ToolCallingAdvisor and advisor modules for multi-SystemMessage and architectural improvements.",
                                10,
                                codegraphActive
                        ),
                        new SpringAiCodeOptimizerAgent.OptimizerTask(
                                "arcade-webflux-mcp",
                                "mcp/transport/mcp-spring-webflux",
                                "Inspect WebFluxSseClientTransport resilience and backoff safety.",
                                8,
                                codegraphActive
                        )
                );
            };

            FreeLlmClient llmClient = liveLlm ? FreeLlmClient.fromEnv(env, Duration.ofSeconds(60)) : null;
            String diagLabel = executionMode.equals("missing-api-key")
                    ? "missing-api-key: DEEPSEEK_API_KEY not configured for " + mode
                    : "dry-run deliverable plan generated for " + mode;
            SpringAiCodeOptimizerAgent.TurnModel turnModel = liveLlm
                    ? (sys, ctx) -> {
                        try {
                            return llmClient.complete(sys, ctx).content();
                        } catch (Exception e) {
                            return "{\"actions\":[],\"finish\":false,\"summary\":\"llm-error\"}";
                        }
                    }
                    : (sys, ctx) -> {
                        if (ctx.contains("git_diff_summary(true)")) {
                            return "{\"actions\":[],\"finish\":true,\"summary\":\"" + diagLabel + "\"}";
                        }
                        return "{\"actions\":[{\"tool\":\"list_files\",\"args\":{\"dir\":\".\"}},"
                                + "{\"tool\":\"git_diff_summary\",\"args\":{}}],\"finish\":false,\"summary\":\"inspect\"}";
                    };

            var batch = optimizer.runBatch(tasks, tools, turnModel, Instant.now(),
                    SpringAiCodeOptimizerAgent.DEFAULT_MAX_STAGNANT_ATTEMPTS, () -> {});
            var scorecard = SpringAiVitalsEvaluator.evaluateWorkspace(Path.of("."));

            Map<String, Object> report = new LinkedHashMap<>();
            report.put("schema_version", "1.0");
            report.put("mode", mode);
            report.put("execution_mode", executionMode);
            report.put("workspace", normalized.toString());
            report.put("dry_run", dryRun);
            report.put("live_llm_used", liveLlm);
            report.put("codegraph_active", codegraphActive);
            report.put("upstream_automation", false);
            report.put("completed_count", batch.completedCount());
            report.put("rotated_count", batch.rotatedCount());
            report.put("kv_prefix_cache_hit_rate_pct", scorecard.kvPrefixCacheHitRatePct());
            report.put("composite_score", scorecard.compositeScore());
            report.put("llm_provider", DeepSeekFlashLlmClient.readiness(env));
            report.put("diagnoses", batch.diagnoses().stream()
                    .map(d -> Map.<String, Object>of(
                            "task_id", d.taskId(),
                            "module_subtree", d.moduleSubtree(),
                            "status", d.status(),
                            "turns_used", d.turnsUsed(),
                            "reason", d.reason()
                    ))
                    .toList());
            return report;
        } finally {
            if (codegraphClient != null) {
                codegraphClient.close();
            }
        }
    }

    private static void runOptimizerMode(
            String mode,
            Path workspaceDir,
            String issueNumber,
            boolean dryRun,
            String outJson,
            String outMd
    ) throws Exception {
        Map<String, Object> report = executeOptimizerMode(mode, workspaceDir, issueNumber, dryRun, System.getenv());
        String json = MiniJson.prettyPrint(report);
        if (!outJson.isBlank()) {
            Path p = Path.of(outJson);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, json, StandardCharsets.UTF_8);
        }
        if (!outMd.isBlank()) {
            Path p = Path.of(outMd);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            String md = "## Spring AI Maintainer Deliverable (`" + mode + "`)\n\n"
                    + "- **Dry Run:** `" + dryRun + "`\n"
                    + "- **Live LLM Used:** `" + report.get("live_llm_used") + "`\n"
                    + "- **Completed / Rotated:** `" + report.get("completed_count") + "` / `" + report.get("rotated_count") + "`\n"
                    + "- **KV-Prefix Cache Rate (`V05`):** `" + report.get("kv_prefix_cache_hit_rate_pct") + "%`\n"
                    + "- **Composite Score:** `" + report.get("composite_score") + "`\n";
            Files.writeString(p, md, StandardCharsets.UTF_8);
        }
        System.out.print(json);
    }

    private static void runSelfcheck() {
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

    private static void runDetectDrift() throws Exception {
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

    private static void runRebuildAndRerun() throws Exception {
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

    private static void runCodegraphScan(String[] args) throws Exception {
        Path scanDir = (args.length >= 2 && !args[1].startsWith("--")) ? Path.of(args[1]) : Path.of("src/main/java");
        Path receiptPath = null;
        for (int i = 1; i + 1 < args.length; i++) {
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

    private static String parseMode(String[] args) {
        if (args.length == 0) {
            return "selfcheck";
        }
        String explicit = optionValue(args, "--mode", "");
        if (!explicit.isBlank()) {
            return explicit;
        }
        return switch (args[0]) {
            case "--selfcheck" -> "selfcheck";
            case "--detect-drift" -> "detect-drift";
            case "--rebuild-and-rerun" -> "rebuild-and-rerun";
            case "--codegraph-scan" -> "codegraph-scan";
            case "--serve-mcp-stdio" -> "serve-mcp-stdio";
            default -> args[0];
        };
    }

    private static String optionValue(String[] args, String flag, String fallback) {
        String eqPrefix = flag + "=";
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith(eqPrefix)) {
                return args[i].substring(eqPrefix.length());
            }
            if (args[i].equals(flag) && i + 1 < args.length) {
                return args[i + 1];
            }
        }
        return fallback;
    }

    private static boolean parseDryRun(String[] args) {
        for (String arg : args) {
            if (arg.equals("--dry-run")) return true;
            if (arg.startsWith("--dry-run=")) {
                return Boolean.parseBoolean(arg.substring("--dry-run=".length()));
            }
        }
        return true;
    }
}
