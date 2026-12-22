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
package net.aikit.springaimaintainer.agent;

import net.aikit.springaimaintainer.util.MiniJson;
import net.aikit.springaimaintainer.workspace.CodingWorkspaceTools;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Autonomous batched JSON tool-loop optimizer for {@code AIKitLLC/spring-ai}.
 * Uses an immutable static prefix, append-only history, ultra-compact 1-line dynamic turn cursor,
 * unchanged-read deduplication ({@code [cache-ref: <path> unchanged since Turn K]}), and
 * deterministic stagnation early-stop ({@code maxStagnantAttempts=3}) with target rotation.
 */
public final class SpringAiCodeOptimizerAgent {

    public static final int DEFAULT_MAX_STAGNANT_ATTEMPTS = 3;

    @FunctionalInterface
    public interface TurnModel {
        String completeJson(String systemPrompt, String conversationContext);
    }

    public record OptimizerTask(
            String taskId,
            String moduleSubtree,
            String goal,
            int maxTurns,
            boolean enforceTurn1BlastRadius
    ) {}

    public record DistilledLesson(
            String lessonId,
            String problemId,
            List<String> gateIds,
            String scope,
            String title,
            String invariant
    ) {}

    public record TargetDiagnosis(
            String taskId,
            String moduleSubtree,
            String status,
            int turnsUsed,
            String reason
    ) {}

    public record OptimizationOutcome(
            String taskId,
            String status,
            int turnsUsed,
            boolean turn1BlastRadiusExecuted,
            List<String> executedTools,
            String summary,
            DistilledLesson distilledLesson
    ) {}

    public record BatchOutcome(
            List<OptimizationOutcome> outcomes,
            List<TargetDiagnosis> diagnoses,
            int completedCount,
            int rotatedCount
    ) {}

    private record ReadCacheEntry(String sha256, int firstTurn) {}

    private final Map<String, Instant> subtreeCooldownUntil = new ConcurrentHashMap<>();
    private final Duration cooldownDuration;

    public SpringAiCodeOptimizerAgent() {
        this(Duration.ofMinutes(30));
    }

    public SpringAiCodeOptimizerAgent(Duration cooldownDuration) {
        this.cooldownDuration = cooldownDuration;
    }

    public boolean isSubtreeOnCooldown(String moduleSubtree, Instant now) {
        Instant until = subtreeCooldownUntil.get(moduleSubtree);
        return until != null && now.isBefore(until);
    }

    public void recordSubtreeFailure(String moduleSubtree, Instant now) {
        subtreeCooldownUntil.put(moduleSubtree, now.plus(cooldownDuration));
    }

    /**
     * Canonical 1:1 tool-name and argument-key schema matching {@code CodingWorkspaceTools.dispatch}
     * verbatim. Any change to dispatcher cases or {@code args.get(...)} keys MUST update this map.
     */
    public static final Map<String, List<String>> TOOL_SCHEMAS = buildToolSchemas();

    private static Map<String, List<String>> buildToolSchemas() {
        Map<String, List<String>> schemas = new LinkedHashMap<>();
        schemas.put("list_files", List.of("dir"));
        schemas.put("search_code", List.of("query", "dir"));
        schemas.put("read_file", List.of("path", "start_line", "end_line"));
        schemas.put("edit_file", List.of("path", "old_text", "new_text"));
        schemas.put("create_file", List.of("path", "content"));
        schemas.put("write_file", List.of("path", "content"));
        schemas.put("delete_file", List.of("path"));
        schemas.put("move_file", List.of("from", "to"));
        schemas.put("revert_file", List.of("path"));
        schemas.put("git_diff_summary", List.of());
        schemas.put("run_build_and_test", List.of("args", "timeout_seconds"));
        schemas.put("fetch_open_issues", List.of("repo", "limit"));
        schemas.put("create_branch_and_commit", List.of("branch", "message"));
        schemas.put("open_fork_pr", List.of(
                "target_repo", "head_branch", "base_branch", "title",
                "seven_axis_summary", "vitals_summary", "dry_run"));
        schemas.put("graph_blast_radius", List.of("query", "k", "hops"));
        schemas.put("graph_lookup", List.of("name", "exact"));
        schemas.put("semantic_search", List.of("query", "k"));
        return Map.copyOf(new LinkedHashMap<>(schemas));
    }

    public static String staticSystemPrompt(OptimizerTask task) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("role", "Spring AI Code Optimizer");
        spec.put("upstream_repo", "spring-projects/spring-ai");
        spec.put("upstream_automation", false);
        spec.put("fork_repo", "AIKitLLC/spring-ai");
        spec.put("self_repo", "AIKitLLC/spring-ai-maintainer-agent");
        spec.put("build_test_cmd", "./mvnw -B -ntp / mvn -B -ntp");
        spec.put("task", task.taskId());
        spec.put("module", task.moduleSubtree());
        spec.put("mandatory_turn1", task.enforceTurn1BlastRadius() ? "graph_blast_radius" : "optional");
        spec.put("stagnation_rule", "maxStagnantAttempts=" + DEFAULT_MAX_STAGNANT_ATTEMPTS + " -> revert & rotate");
        spec.put("spi_guard", "META-INF/spring.factories, META-INF/spring/*.imports, META-INF/services/*");
        spec.put("diff_cap", "50f/2000L default, 100f/2000L hard");
        spec.put("tool_schemas", TOOL_SCHEMAS);
        spec.put("response_schema", "{actions:[{tool,args}], finish:boolean, summary:string}");
        return MiniJson.stringify(spec)
                + "\nRules: upstream spring-projects/spring-ai is READ-ONLY (upstream_automation=false); "
                + "writable targets are AIKitLLC/spring-ai and AIKitLLC/spring-ai-maintainer-agent only; "
                + "run graph_blast_radius on Turn 1 when rul-codegraph is active; "
                + "after 3 consecutive stagnant/failing attempts, revert cleanly and rotate to the next target; "
                + "preserve all SystemMessage blocks (#7661) and sessionId on empty streams (#7510); "
                + "return strictly ONE raw JSON object.";
    }

    public static String buildTurnPrompt(
            OptimizerTask task,
            int turn,
            int maxTurns,
            int editsCount,
            List<String> appendOnlyHistory
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Task: ").append(task.goal()).append('\n');
        sb.append("## Execution History\n");
        for (String entry : appendOnlyHistory) {
            sb.append(entry).append('\n');
        }
        sb.append("Turn ").append(turn).append('/').append(maxTurns).append(" | edits=").append(editsCount);
        if (turn == 1 && task.enforceTurn1BlastRadius()) {
            sb.append(" | turn1=graph_blast_radius");
        }
        return sb.toString();
    }

    public static String deduplicateReadObservation(
            String path,
            String content,
            int turn,
            Map<String, Object> readCache
    ) {
        String digest = sha256(content == null ? "" : content);
        Object existing = readCache.get(path);
        if (existing instanceof ReadCacheEntry entry && entry.sha256().equals(digest)) {
            return "[cache-ref: " + path + " unchanged since Turn " + entry.firstTurn() + "]";
        }
        readCache.put(path, new ReadCacheEntry(digest, turn));
        return content == null ? "" : content;
    }

    public BatchOutcome runBatch(
            List<OptimizerTask> tasks,
            CodingWorkspaceTools tools,
            TurnModel model,
            Instant now,
            int maxStagnantAttempts,
            Runnable onRollback
    ) {
        List<OptimizationOutcome> outcomes = new ArrayList<>();
        List<TargetDiagnosis> diagnoses = new ArrayList<>();
        int completed = 0;
        int rotated = 0;

        for (OptimizerTask task : tasks) {
            OptimizationOutcome outcome = run(task, tools, model, now, maxStagnantAttempts, onRollback);
            outcomes.add(outcome);
            diagnoses.add(new TargetDiagnosis(
                    task.taskId(),
                    task.moduleSubtree(),
                    outcome.status(),
                    outcome.turnsUsed(),
                    outcome.summary()
            ));
            if ("COMPLETED".equals(outcome.status())) {
                completed++;
            } else {
                rotated++;
            }
        }
        return new BatchOutcome(List.copyOf(outcomes), List.copyOf(diagnoses), completed, rotated);
    }

    public OptimizationOutcome run(
            OptimizerTask task,
            CodingWorkspaceTools tools,
            TurnModel model,
            Instant now
    ) {
        return run(task, tools, model, now, DEFAULT_MAX_STAGNANT_ATTEMPTS, () -> {});
    }

    public OptimizationOutcome run(
            OptimizerTask task,
            CodingWorkspaceTools tools,
            TurnModel model,
            Instant now,
            int maxStagnantAttempts,
            Runnable onRollback
    ) {
        if (isSubtreeOnCooldown(task.moduleSubtree(), now)) {
            return new OptimizationOutcome(
                    task.taskId(),
                    "SKIPPED_COOLDOWN",
                    0,
                    false,
                    List.of(),
                    "Module subtree '" + task.moduleSubtree() + "' is on cooldown",
                    null
            );
        }

        List<String> executed = new ArrayList<>();
        List<String> history = new ArrayList<>();
        Map<String, Object> readCache = new LinkedHashMap<>();
        String systemPrompt = staticSystemPrompt(task);
        boolean sawBlastRadius = false;
        int editsCount = 0;
        int stagnantStreak = 0;
        int stagnationCap = Math.max(1, maxStagnantAttempts);
        int maxTurns = Math.max(1, Math.min(task.maxTurns(), 65));

        for (int turn = 1; turn <= maxTurns; turn++) {
            String prompt = buildTurnPrompt(task, turn, maxTurns, editsCount, history);
            String raw = model.completeJson(systemPrompt, prompt);
            Map<String, Object> envelope;
            try {
                envelope = MiniJson.parseObject(extractJsonObject(raw));
            } catch (IllegalArgumentException e) {
                history.add("T" + turn + " ERR:invalid-json");
                stagnantStreak++;
                if (stagnantStreak >= stagnationCap) {
                    return stopStagnant(task, turn, sawBlastRadius, executed,
                            "Early-stopped after " + stagnantStreak + " consecutive invalid/non-improving turns",
                            now, onRollback);
                }
                continue;
            }

            List<Object> actions = MiniJson.asList(envelope.get("actions"));
            boolean finishRequested = MiniJson.asBoolean(envelope.get("finish"), false);
            String summary = MiniJson.asString(envelope.get("summary"), "");

            if (task.enforceTurn1BlastRadius() && tools.hasCodegraph() && turn == 1 && !sawBlastRadius) {
                boolean turnIncludesBlast = actions.stream()
                        .map(MiniJson::asObject)
                        .anyMatch(a -> "graph_blast_radius".equals(MiniJson.asString(a.get("tool"), "")));
                if (!turnIncludesBlast) {
                    history.add("T1 REJECT:graph_blast_radius-required");
                    stagnantStreak++;
                    if (stagnantStreak >= stagnationCap) {
                        return stopStagnant(task, turn, sawBlastRadius, executed,
                                "Early-stopped after missing Turn-1 graph_blast_radius", now, onRollback);
                    }
                    continue;
                }
            }

            boolean turnImproved = false;
            boolean turnHadFailure = false;
            for (Object item : actions) {
                Map<String, Object> action = MiniJson.asObject(item);
                String toolName = MiniJson.asString(action.get("tool"), "");
                Map<String, Object> args = MiniJson.asObject(action.get("args"));
                CodingWorkspaceTools.ToolResult res = tools.dispatch(toolName, args);
                executed.add(toolName);
                if ("graph_blast_radius".equals(toolName) && res.ok()) {
                    sawBlastRadius = true;
                }
                if (res.ok() && List.of("edit_file", "create_file", "write_file", "delete_file", "move_file").contains(toolName)) {
                    editsCount++;
                    turnImproved = true;
                    String p = MiniJson.asString(args.get("path"), MiniJson.asString(args.get("from"), ""));
                    readCache.remove(p);
                } else if (res.ok() && ("run_build_and_test".equals(toolName) || "open_fork_pr".equals(toolName))) {
                    turnImproved = true;
                } else if (!res.ok()) {
                    turnHadFailure = true;
                }
                String output = res.output();
                if ("read_file".equals(toolName) && res.ok()) {
                    String path = MiniJson.asString(args.get("path"), "");
                    output = deduplicateReadObservation(path, output, turn, readCache);
                }
                history.add("T" + turn + " " + toolName + "(" + res.ok() + "): " + output);
            }

            if (finishRequested) {
                if (task.enforceTurn1BlastRadius() && tools.hasCodegraph() && !sawBlastRadius) {
                    history.add("T" + turn + " REJECT:missing-blast-radius");
                    stagnantStreak++;
                    if (stagnantStreak >= stagnationCap) {
                        return stopStagnant(task, turn, sawBlastRadius, executed,
                                "Early-stopped after repeated finish without blast radius", now, onRollback);
                    }
                    continue;
                }
                DistilledLesson lesson = distillLesson(task, summary, executed);
                return new OptimizationOutcome(
                        task.taskId(),
                        "COMPLETED",
                        turn,
                        sawBlastRadius,
                        List.copyOf(executed),
                        summary,
                        lesson
                );
            }

            if (turnImproved && !turnHadFailure) {
                stagnantStreak = 0;
            } else if (turnHadFailure || actions.isEmpty()) {
                stagnantStreak++;
                if (stagnantStreak >= stagnationCap) {
                    return stopStagnant(task, turn, sawBlastRadius, executed,
                            "Early-stopped after " + stagnantStreak + " consecutive stagnant/failing turns",
                            now, onRollback);
                }
            }
        }

        recordSubtreeFailure(task.moduleSubtree(), now);
        if (onRollback != null) {
            onRollback.run();
        }
        return new OptimizationOutcome(
                task.taskId(),
                "MAX_TURNS_EXCEEDED",
                maxTurns,
                sawBlastRadius,
                List.copyOf(executed),
                "Reached max turns without finish; subtree placed on cooldown",
                null
        );
    }

    private OptimizationOutcome stopStagnant(
            OptimizerTask task,
            int turn,
            boolean sawBlastRadius,
            List<String> executed,
            String reason,
            Instant now,
            Runnable onRollback
    ) {
        recordSubtreeFailure(task.moduleSubtree(), now);
        if (onRollback != null) {
            onRollback.run();
        }
        return new OptimizationOutcome(
                task.taskId(),
                "STAGNATION_EARLY_STOP",
                turn,
                sawBlastRadius,
                List.copyOf(executed),
                reason,
                null
        );
    }

    public DistilledLesson distillLesson(OptimizerTask task, String summary, List<String> executedTools) {
        String idSuffix = task.taskId().toUpperCase().replaceAll("[^A-Z0-9]+", "-");
        return new DistilledLesson(
                "LESSON-SPRINGAI-" + idSuffix,
                "PROB-ALL-CONTEXT-DROP",
                List.of("GATE-BUILD-TEST", "GATE-RUL-CODEGRAPH", "GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES"),
                "project",
                "Distilled from task " + task.taskId() + " (" + task.moduleSubtree() + ")",
                summary.isBlank()
                        ? "Executed tools " + executedTools + " within sandboxed workspace rules."
                        : summary
        );
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String extractJsonObject(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return trimmed.substring(start, end + 1);
        }
        return trimmed;
    }
}
