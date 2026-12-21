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
 * and unchanged-read deduplication ({@code [cache-ref: <path> unchanged since Turn K]}) to achieve
 * {@code >= 95%} DeepSeek KV-prefix cache hit rates across multi-turn runs.
 */
public final class SpringAiCodeOptimizerAgent {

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

    public record OptimizationOutcome(
            String taskId,
            String status,
            int turnsUsed,
            boolean turn1BlastRadiusExecuted,
            List<String> executedTools,
            String summary,
            DistilledLesson distilledLesson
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
     * Immutable static system prompt prefix — 100% byte-identical across all turns so DeepSeek KV
     * prefix caching hits maximally on turns 2..N.
     */
    public static String staticSystemPrompt(OptimizerTask task) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("role", "Spring AI Code Optimizer");
        spec.put("repo", "AIKitLLC/spring-ai");
        spec.put("upstream_read_only", "spring-projects/spring-ai");
        spec.put("task", task.taskId());
        spec.put("module", task.moduleSubtree());
        spec.put("mandatory_turn1", task.enforceTurn1BlastRadius() ? "graph_blast_radius" : "optional");
        spec.put("spi_guard", "META-INF/spring.factories, META-INF/spring/*.imports, META-INF/services/*");
        spec.put("response_schema", "{actions:[{tool,args}], finish:boolean, summary:string}");
        return MiniJson.stringify(spec)
                + "\nRules: Preserve all SystemMessage blocks (#7661); preserve sessionId on empty streams (#7510); "
                + "never exceed diff cap (15f/400L default, 35f/2000L hard); return strictly ONE raw JSON object.";
    }

    /**
     * Builds the byte-stable turn prompt: immutable task header + immutable append-only history +
     * ultra-compact 1-line dynamic turn cursor at the tail.
     */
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

    /**
     * Deduplicates unchanged {@code read_file} outputs against prior turns in the same task.
     */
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

    public OptimizationOutcome run(
            OptimizerTask task,
            CodingWorkspaceTools tools,
            TurnModel model,
            Instant now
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
        int maxTurns = Math.max(1, Math.min(task.maxTurns(), 65));

        for (int turn = 1; turn <= maxTurns; turn++) {
            String prompt = buildTurnPrompt(task, turn, maxTurns, editsCount, history);
            String raw = model.completeJson(systemPrompt, prompt);
            Map<String, Object> envelope;
            try {
                envelope = MiniJson.parseObject(extractJsonObject(raw));
            } catch (IllegalArgumentException e) {
                history.add("T" + turn + " ERR:invalid-json");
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
                    continue;
                }
            }

            for (Object item : actions) {
                Map<String, Object> action = MiniJson.asObject(item);
                String toolName = MiniJson.asString(action.get("tool"), "");
                Map<String, Object> args = MiniJson.asObject(action.get("args"));
                CodingWorkspaceTools.ToolResult res = tools.dispatch(toolName, args);
                executed.add(toolName);
                if ("graph_blast_radius".equals(toolName) && res.ok()) {
                    sawBlastRadius = true;
                }
                if (res.ok() && List.of("edit_file", "create_file", "delete_file", "move_file", "revert_file").contains(toolName)) {
                    editsCount++;
                    String p = MiniJson.asString(args.get("path"), MiniJson.asString(args.get("from"), ""));
                    readCache.remove(p);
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
        }

        recordSubtreeFailure(task.moduleSubtree(), now);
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
