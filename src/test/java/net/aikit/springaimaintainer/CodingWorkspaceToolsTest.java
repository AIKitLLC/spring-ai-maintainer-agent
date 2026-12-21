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

import net.aikit.springaimaintainer.workspace.CodingWorkspaceTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodingWorkspaceToolsTest {

    @Test
    void allNineWorkspaceToolsAndPathJail(@TempDir Path repo) throws Exception {
        initGitRepo(repo);
        var tools = new CodingWorkspaceTools(repo);

        assertTrue(tools.createFile("src/main/java/demo/A.java",
                "package demo;\npublic class A { String v = \"one\"; }\n").ok());
        assertTrue(tools.listFiles(".").output().contains("src/main/java/demo/A.java"));
        assertTrue(tools.searchCode("one", "src").output().contains("A.java:2"));
        assertTrue(tools.readFile("src/main/java/demo/A.java", 1, 5).output().contains("public class A"));
        assertTrue(tools.editFile("src/main/java/demo/A.java", "\"one\"", "\"two\"").ok());
        assertTrue(tools.moveFile("src/main/java/demo/A.java", "src/main/java/demo/B.java").ok());
        assertTrue(tools.revertFile("src/main/java/demo/B.java").ok());
        assertFalse(Files.exists(repo.resolve("src/main/java/demo/B.java")));

        assertTrue(tools.createFile("src/main/java/demo/C.java", "package demo;\nclass C {}\n").ok());
        assertTrue(tools.deleteFile("src/main/java/demo/C.java").ok());

        // Path jail blocks traversal outside repo root
        assertFalse(tools.readFile("../outside.txt", 1, 5).ok());
        assertFalse(tools.createFile("../escape.java", "bad").ok());
        assertFalse(tools.dispatch("unknown_tool", Map.of()).ok());
    }

    @Test
    void metaInfSpiGuardBlocksSpringFactoriesImportsAndServices(@TempDir Path repo) throws Exception {
        initGitRepo(repo);
        Path factories = repo.resolve("src/main/resources/META-INF/spring.factories");
        Path imports = repo.resolve("src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports");
        Path services = repo.resolve("src/main/resources/META-INF/services/demo.MySpi");
        Files.createDirectories(factories.getParent());
        Files.createDirectories(imports.getParent());
        Files.createDirectories(services.getParent());
        Files.writeString(factories, "org.example.Factory=demo.FactoryImpl\n");
        Files.writeString(imports, "demo.AutoConfig\n");
        Files.writeString(services, "demo.SpiImpl\n");

        Path f1 = repo.resolve("src/main/java/demo/FactoryImpl.java");
        Path f2 = repo.resolve("src/main/java/demo/AutoConfig.java");
        Path f3 = repo.resolve("src/main/java/demo/SpiImpl.java");
        Files.createDirectories(f1.getParent());
        Files.writeString(f1, "package demo;\npublic class FactoryImpl {}\n");
        Files.writeString(f2, "package demo;\npublic class AutoConfig {}\n");
        Files.writeString(f3, "package demo;\npublic class SpiImpl {}\n");

        var tools = new CodingWorkspaceTools(repo);
        var d1 = tools.deleteFile("src/main/java/demo/FactoryImpl.java");
        assertFalse(d1.ok());
        assertTrue(d1.output().contains("MetaInfSpiGuard"));

        var m2 = tools.moveFile("src/main/java/demo/AutoConfig.java", "src/main/java/demo/internal/AutoConfig.java");
        assertFalse(m2.ok());
        assertTrue(m2.output().contains("MetaInfSpiGuard"));

        var d3 = tools.deleteFile("src/main/java/demo/SpiImpl.java");
        assertFalse(d3.ok());
        assertTrue(d3.output().contains("MetaInfSpiGuard"));
    }

    @Test
    void gitDiffStatsCountsNewFilesInsideUntrackedSubpackages(@TempDir Path repo) throws Exception {
        initGitRepo(repo);
        Path tracked = repo.resolve("src/main/java/demo/Existing.java");
        Files.createDirectories(tracked.getParent());
        Files.writeString(tracked, "package demo;\npublic class Existing {\n  int a = 1;\n}\n");
        runGit(repo, "add", ".");
        runGit(repo, "commit", "-q", "-m", "initial");

        // Staged tracked edit (1 line changed -> +1/-1)
        Files.writeString(tracked, "package demo;\npublic class Existing {\n  int a = 2;\n}\n");
        runGit(repo, "add", "src/main/java/demo/Existing.java");

        // Brand-new untracked sub-package containing 2 files (3 + 4 = 7 added lines)
        var tools = new CodingWorkspaceTools(repo, 2, 6, null, null);
        assertTrue(tools.createFile("src/main/java/demo/internal/HelperOne.java",
                "package demo.internal;\npublic class HelperOne {\n}\n").ok());
        assertTrue(tools.createFile("src/main/java/demo/internal/HelperTwo.java",
                "package demo.internal;\npublic class HelperTwo {\n  int x = 1;\n}\n").ok());

        var stats = tools.gitDiffStats();
        assertEquals(3, stats.changedFiles().size(), "Expected 3 files: " + stats.changedFiles());
        assertTrue(stats.changedFiles().contains("src/main/java/demo/internal/HelperOne.java"));
        assertTrue(stats.changedFiles().contains("src/main/java/demo/internal/HelperTwo.java"));
        assertEquals(8, stats.addedLines());
        assertEquals(1, stats.deletedLines());
        assertEquals(9, stats.totalChangedLines());
        assertTrue(tools.exceedsDiffCap(stats));
        assertFalse(tools.gitDiffSummary().ok());
    }

    private static void initGitRepo(Path repo) throws Exception {
        runGit(repo, "init", "-q");
        runGit(repo, "config", "user.email", "test@aikit.invalid");
        runGit(repo, "config", "user.name", "Test");
    }

    private static void runGit(Path repo, String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "git failed: " + out);
    }
}
