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
import net.aikit.springaimaintainer.workspace.CodingWorkspaceTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Wave8ToolbeltAndEarlyStopTest {

    @Test
    void writeFileBuildAllowlistFetchIssuesBranchCommitAndOpenForkPr(@TempDir Path repo) throws Exception {
        initGitRepo(repo);
        String mockIssuesJson = "["
                + "{\"number\":7661,\"title\":\"Multi-SystemMessage drop\",\"html_url\":\"https://github.com/spring-projects/spring-ai/issues/7661\",\"labels\":[{\"name\":\"bug\"}]},"
                + "{\"number\":7670,\"title\":\"Should skip PR\",\"pull_request\":{\"url\":\"https://api.github.com/pulls/7670\"}}"
                + "]";
        var tools = new CodingWorkspaceTools(
                repo, CodingWorkspaceTools.DEFAULT_MAX_FILES, CodingWorkspaceTools.DEFAULT_MAX_LINES,
                null, null, url -> mockIssuesJson);

        // write_file creates and overwrites within jail, blocks traversal
        assertTrue(tools.writeFile("src/main/java/Demo.java", "class Demo { int v = 1; }\n").ok());
        assertTrue(tools.writeFile("src/main/java/Demo.java", "class Demo { int v = 2; }\n").ok());
        assertFalse(tools.writeFile("../escape.java", "bad").ok());
        assertTrue(Files.readString(repo.resolve("src/main/java/Demo.java")).contains("v = 2"));

        // run_build_and_test rejects shell metacharacters / traversal args
        assertFalse(tools.runBuildAndTest(List.of("test;rm"), 5).ok());
        assertFalse(tools.runBuildAndTest(List.of("../pom.xml"), 5).ok());

        // fetch_open_issues filters out PRs cleanly
        var issues = tools.fetchOpenIssues("spring-projects/spring-ai", 10);
        assertTrue(issues.ok());
        assertTrue(issues.output().contains("7661"));
        assertFalse(issues.output().contains("7670"));
        assertFalse(tools.fetchOpenIssues("bad repo", 5).ok());

        // create_branch_and_commit enforces auto/(arcade|fix)-* prefix and commits cleanly
        assertFalse(tools.createBranchAndCommit("main", "bad").ok());
        var committed = tools.createBranchAndCommit("auto/fix-7661", "fix: preserve system messages");
        assertTrue(committed.ok(), committed.output());
        assertTrue(committed.output().startsWith("COMMITTED auto/fix-7661 "));

        // open_fork_pr hard-blocks upstream spring-projects/spring-ai and unknown repos
        var upstreamBlock = tools.openForkPr(
                "spring-projects/spring-ai", "auto/fix-7661", "main",
                "Forbidden", "", "", true);
        assertFalse(upstreamBlock.ok());
        assertTrue(upstreamBlock.output().contains("UPSTREAM_FORBIDDEN"));

        var unknownBlock = tools.openForkPr(
                "other-org/spring-ai", "auto/fix-7661", "main",
                "Forbidden", "", "", true);
        assertFalse(unknownBlock.ok());

        // Dry-run Ready PR succeeds for both fork and self repo with 7-Axis + 20-Vital body
        var dryFork = tools.openForkPr(
                "AIKitLLC/spring-ai", "auto/fix-7661", "main",
                "fix: multi-SystemMessage forwarding", "", "", true);
        assertTrue(dryFork.ok());
        assertTrue(dryFork.output().contains("DRY_RUN_PR_READY"));
        assertTrue(dryFork.output().contains("## 7-Axis Evidence"));
        assertTrue(dryFork.output().contains("## 20-Vital Before -> After -> Delta"));

        var drySelf = tools.openForkPr(
                "AIKitLLC/spring-ai-maintainer-agent", "auto/arcade-self", "main",
                "chore: self improvement", "", "", true);
        assertTrue(drySelf.ok());
    }

    @Test
    void optimizerStagnationEarlyStopRollsBackAndRotatesToNextTarget(@TempDir Path repo) throws Exception {
        Files.createDirectories(repo.resolve("src/main/java"));
        var tools = new CodingWorkspaceTools(repo);
        var agent = new SpringAiCodeOptimizerAgent(Duration.ofMinutes(15));
        AtomicInteger rollbacks = new AtomicInteger();
        AtomicInteger task2Turns = new AtomicInteger();

        var task1 = new SpringAiCodeOptimizerAgent.OptimizerTask(
                "stagnant-task", "mod-a", "Stagnant target should early-stop", 20, false);
        var task2 = new SpringAiCodeOptimizerAgent.OptimizerTask(
                "healthy-task", "mod-b", "Second target should run and complete", 5, false);

        var batch = agent.runBatch(List.of(task1, task2), tools, (sys, ctx) -> {
            if (sys.contains("stagnant-task")) {
                return "{\"actions\":[{\"tool\":\"read_file\",\"args\":{\"path\":\"missing.java\"}}],\"finish\":false,\"summary\":\"retry\"}";
            }
            if (task2Turns.incrementAndGet() == 1) {
                return "{\"actions\":[{\"tool\":\"write_file\",\"args\":{\"path\":\"src/main/java/Good.java\",\"content\":\"class Good {}\\n\"}}],\"finish\":true,\"summary\":\"fixed mod-b\"}";
            }
            return "{\"actions\":[],\"finish\":true,\"summary\":\"done\"}";
        }, Instant.parse("2026-12-22T00:00:00Z"), 3, rollbacks::incrementAndGet);

        assertEquals(1, batch.completedCount());
        assertEquals(1, batch.rotatedCount());
        assertEquals(1, rollbacks.get());
        assertEquals("STAGNATION_EARLY_STOP", batch.outcomes().get(0).status());
        assertEquals(3, batch.outcomes().get(0).turnsUsed());
        assertEquals("COMPLETED", batch.outcomes().get(1).status());
        assertEquals(2, batch.diagnoses().size());
    }

    @Test
    void dogfoodSelfModeProducesStructuredDeliverableReport() throws Exception {
        var report = SpringAiMaintainerMain.executeOptimizerMode(
                "dogfood-self", Path.of("."), "", true, Map.of());
        assertEquals("dogfood-self", report.get("mode"));
        assertEquals(false, report.get("upstream_automation"));
        assertEquals(true, report.get("dry_run"));
        assertEquals(1, report.get("completed_count"));
        assertTrue(((Number) report.get("kv_prefix_cache_hit_rate_pct")).doubleValue() >= 95.0);
        assertFalse(((List<?>) report.get("diagnoses")).isEmpty());
    }

    private static void initGitRepo(Path repo) throws Exception {
        runGit(repo, "init", "-q");
        runGit(repo, "config", "user.email", "test@aikit.invalid");
        runGit(repo, "config", "user.name", "Test");
    }

    private static void runGit(Path repo, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "git failed: " + out);
    }
}
