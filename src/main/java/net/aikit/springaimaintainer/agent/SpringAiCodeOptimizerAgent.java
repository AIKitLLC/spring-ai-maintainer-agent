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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Autonomous batched JSON tool-loop optimizer for {@code AIKitLLC/spring-ai}.
 * Enforces mandatory Turn-1 {@code graph_blast_radius} when {@code rul-codegraph} is active,
 * module-subtree cooldowns, diff-cap guards, and Reflector lesson distillation.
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
        StringBuilder transcript = new StringBuilder();
        transcript.append("Task: ").append(task.goal()).append('\n');
        boolean sawBlastRadius = false;
        int maxTurns = Math.max(1, Math.min(task.maxTurns(), 65));

        for (int turn = 1; turn <= maxTurns; turn++) {
            String raw = model.completeJson(systemPrompt(task), transcript.toString());
            Map<String, Object> envelope;
            try {
                envelope = MiniJson.parseObject(extractJsonObject(raw));
            } catch (IllegalArgumentException e) {
                transcript.append("Turn ").append(turn).append(" ERROR: invalid JSON envelope\n");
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
                    transcript.append("Turn 1 REJECTED: mandatory rul-codegraph graph_blast_radius must run before edits.\n");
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
                transcript.append("Tool[").append(toolName).append("] ok=").append(res.ok())
                        .append(": ").append(res.output()).append('\n');
            }

            if (finishRequested) {
                if (task.enforceTurn1BlastRadius() && tools.hasCodegraph() && !sawBlastRadius) {
                    transcript.append("FINISH REJECTED: graph_blast_radius was never executed.\n");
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

    private static String systemPrompt(OptimizerTask task) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("role", "Spring AI Code Optimizer");
        spec.put("task", task.taskId());
        spec.put("mandatory_turn1", task.enforceTurn1BlastRadius() ? "graph_blast_radius" : "optional");
        spec.put("response_schema", "{actions:[{tool,args}], finish:boolean, summary:string}");
        return MiniJson.stringify(spec);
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
