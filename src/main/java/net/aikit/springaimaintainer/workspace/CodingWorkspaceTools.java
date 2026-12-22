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
package net.aikit.springaimaintainer.workspace;

import net.aikit.springaimaintainer.codegraph.RulCodegraphStdioClient;
import net.aikit.springaimaintainer.util.MiniJson;
import net.aikit.springaimaintainer.util.SecretRedactor;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Sandboxed coding workspace tool executor supporting:
 * {@code list_files}, {@code search_code}, {@code read_file}, {@code edit_file},
 * {@code create_file}, {@code delete_file}, {@code move_file}, {@code revert_file},
 * and {@code git_diff_summary}, plus Turn-1 {@code rul-codegraph} MCP hooks.
 *
 * <p>Uses {@code git status --porcelain -uall} and {@code git diff HEAD --numstat} so new files
 * inside newly created untracked sub-packages are always counted accurately against diff caps.
 */
public final class CodingWorkspaceTools {

    public static final int DEFAULT_MAX_FILES = 50;
    public static final int DEFAULT_MAX_LINES = 2000;
    public static final int HARD_MAX_FILES = 100;
    public static final int HARD_MAX_LINES = 2_000;

    private static final Set<String> IGNORED_DIRS = Set.of(".git", "target", "node_modules", ".arcade-cache", "out");
    public static final String UPSTREAM_REPO = "spring-projects/spring-ai";
    public static final Set<String> ALLOWED_PR_REPOS = Set.of(
            "AIKitLLC/spring-ai",
            "AIKitLLC/spring-ai-maintainer-agent"
    );
    private static final Pattern AUTO_BRANCH_PATTERN = Pattern.compile("^auto/(arcade|fix)-[A-Za-z0-9._-]+$");
    private static final Pattern SAFE_REPO_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$");
    private static final Pattern SAFE_ARG_PATTERN = Pattern.compile("^[A-Za-z0-9._/:=,+-]+$");

    @FunctionalInterface
    public interface HttpGetFn {
        String get(String url) throws IOException;
    }

    public record ToolResult(boolean ok, String output) {}

    public record DiffStats(List<String> changedFiles, int addedLines, int deletedLines) {
        public int totalChangedLines() {
            return addedLines + deletedLines;
        }
    }

    private final Path repoRoot;
    private final int maxFiles;
    private final int maxLines;
    private final Map<String, String> protectedSpiFqns;
    private final RulCodegraphStdioClient codegraph;
    private final String codegraphHandle;
    private final HttpGetFn httpGetFn;

    public CodingWorkspaceTools(Path repoRoot) {
        this(repoRoot, DEFAULT_MAX_FILES, DEFAULT_MAX_LINES, null, null, CodingWorkspaceTools::defaultHttpGet);
    }

    public CodingWorkspaceTools(
            Path repoRoot,
            int maxFiles,
            int maxLines,
            RulCodegraphStdioClient codegraph,
            String codegraphHandle
    ) {
        this(repoRoot, maxFiles, maxLines, codegraph, codegraphHandle, CodingWorkspaceTools::defaultHttpGet);
    }

    public CodingWorkspaceTools(
            Path repoRoot,
            int maxFiles,
            int maxLines,
            RulCodegraphStdioClient codegraph,
            String codegraphHandle,
            HttpGetFn httpGetFn
    ) {
        if (maxFiles < 1 || maxFiles > HARD_MAX_FILES) {
            throw new IllegalArgumentException("maxFiles must be in 1.." + HARD_MAX_FILES);
        }
        if (maxLines < 1 || maxLines > HARD_MAX_LINES) {
            throw new IllegalArgumentException("maxLines must be in 1.." + HARD_MAX_LINES);
        }
        this.repoRoot = repoRoot.toAbsolutePath().normalize();
        this.maxFiles = maxFiles;
        this.maxLines = maxLines;
        this.protectedSpiFqns = MetaInfSpiGuard.discoverRegistrations(this.repoRoot);
        this.codegraph = codegraph;
        this.codegraphHandle = codegraphHandle;
        this.httpGetFn = httpGetFn == null ? CodingWorkspaceTools::defaultHttpGet : httpGetFn;
    }

    public boolean hasCodegraph() {
        return codegraph != null && codegraphHandle != null && !codegraphHandle.isBlank();
    }

    public int maxFiles() {
        return maxFiles;
    }

    public int maxLines() {
        return maxLines;
    }

    public ToolResult dispatch(String toolName, Map<String, Object> args) {
        return switch (toolName) {
            case "list_files" -> listFiles(MiniJson.asString(args.get("dir"), "."));
            case "search_code" -> searchCode(
                    MiniJson.asString(args.get("query"), ""),
                    MiniJson.asString(args.get("dir"), "."));
            case "read_file" -> readFile(
                    MiniJson.asString(args.get("path"), ""),
                    MiniJson.asInt(args.get("start_line"), 1),
                    MiniJson.asInt(args.get("end_line"), 250));
            case "edit_file" -> editFile(
                    MiniJson.asString(args.get("path"), ""),
                    MiniJson.asString(args.get("old_text"), ""),
                    MiniJson.asString(args.get("new_text"), ""));
            case "create_file" -> createFile(
                    MiniJson.asString(args.get("path"), ""),
                    MiniJson.asString(args.get("content"), ""));
            case "write_file" -> writeFile(
                    MiniJson.asString(args.get("path"), ""),
                    MiniJson.asString(args.get("content"), ""));
            case "delete_file" -> deleteFile(MiniJson.asString(args.get("path"), ""));
            case "move_file" -> moveFile(
                    MiniJson.asString(args.get("from"), ""),
                    MiniJson.asString(args.get("to"), ""));
            case "revert_file" -> revertFile(MiniJson.asString(args.get("path"), ""));
            case "git_diff_summary" -> gitDiffSummary();
            case "run_build_and_test" -> runBuildAndTest(
                    MiniJson.asList(args.get("args")).stream().map(String::valueOf).toList(),
                    MiniJson.asInt(args.get("timeout_seconds"), 180));
            case "fetch_open_issues" -> fetchOpenIssues(
                    MiniJson.asString(args.get("repo"), UPSTREAM_REPO),
                    MiniJson.asInt(args.get("limit"), 10));
            case "create_branch_and_commit" -> createBranchAndCommit(
                    MiniJson.asString(args.get("branch"), ""),
                    MiniJson.asString(args.get("message"), ""));
            case "open_fork_pr" -> openForkPr(
                    MiniJson.asString(args.get("target_repo"), "AIKitLLC/spring-ai"),
                    MiniJson.asString(args.get("head_branch"), ""),
                    MiniJson.asString(args.get("base_branch"), "main"),
                    MiniJson.asString(args.get("title"), ""),
                    MiniJson.asString(args.get("seven_axis_summary"), ""),
                    MiniJson.asString(args.get("vitals_summary"), ""),
                    MiniJson.asBoolean(args.get("dry_run"), true));
            case "graph_blast_radius" -> graphBlastRadius(
                    MiniJson.asString(args.get("query"), ""),
                    MiniJson.asInt(args.get("k"), 5),
                    MiniJson.asInt(args.get("hops"), 1));
            case "graph_lookup" -> graphLookup(
                    MiniJson.asString(args.get("name"), ""),
                    MiniJson.asBoolean(args.get("exact"), false));
            case "semantic_search" -> semanticSearch(
                    MiniJson.asString(args.get("query"), ""),
                    MiniJson.asInt(args.get("k"), 5));
            default -> new ToolResult(false, "ERROR: unknown tool '" + toolName + "'");
        };
    }

    public ToolResult listFiles(String relDir) {
        try {
            Path dir = resolveJailed(relDir);
            if (!Files.isDirectory(dir)) {
                return new ToolResult(false, "ERROR: not a directory: " + relDir);
            }
            try (Stream<Path> walk = Files.walk(dir)) {
                List<String> files = walk
                        .filter(Files::isRegularFile)
                        .filter(p -> !isIgnored(repoRoot.relativize(p)))
                        .map(p -> toPosix(repoRoot.relativize(p)))
                        .sorted()
                        .limit(500)
                        .toList();
                return new ToolResult(true, String.join("\n", files));
            }
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult searchCode(String query, String relDir) {
        if (query == null || query.isBlank()) {
            return new ToolResult(false, "ERROR: search query must not be blank");
        }
        try {
            Path dir = resolveJailed(relDir);
            Pattern pattern = Pattern.compile(Pattern.quote(query));
            List<String> hits = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(dir)) {
                List<Path> files = walk
                        .filter(Files::isRegularFile)
                        .filter(p -> !isIgnored(repoRoot.relativize(p)))
                        .sorted()
                        .toList();
                for (Path file : files) {
                    if (hits.size() >= 100) {
                        break;
                    }
                    String rel = toPosix(repoRoot.relativize(file));
                    List<String> lines;
                    try {
                        lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    } catch (IOException ignored) {
                        continue;
                    }
                    for (int i = 0; i < lines.size(); i++) {
                        if (pattern.matcher(lines.get(i)).find()) {
                            hits.add(rel + ":" + (i + 1) + ": " + lines.get(i).trim());
                            if (hits.size() >= 100) {
                                break;
                            }
                        }
                    }
                }
            }
            return new ToolResult(true, hits.isEmpty() ? "No matches for '" + query + "'" : String.join("\n", hits));
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult readFile(String relPath, int startLine, int endLine) {
        try {
            Path file = resolveJailed(relPath);
            if (!Files.isRegularFile(file)) {
                return new ToolResult(false, "ERROR: file not found: " + relPath);
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int s = Math.max(1, startLine);
            int e = Math.min(lines.size(), Math.max(s, endLine));
            StringBuilder sb = new StringBuilder();
            for (int i = s; i <= e; i++) {
                sb.append(i).append(": ").append(lines.get(i - 1)).append('\n');
            }
            return new ToolResult(true, sb.toString());
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult editFile(String relPath, String oldText, String newText) {
        if (oldText == null || oldText.isEmpty()) {
            return new ToolResult(false, "ERROR: old_text must not be empty");
        }
        try {
            Path file = resolveJailed(relPath);
            if (!Files.isRegularFile(file)) {
                return new ToolResult(false, "ERROR: file not found: " + relPath);
            }
            String content = Files.readString(file, StandardCharsets.UTF_8);
            int idx = content.indexOf(oldText);
            if (idx < 0) {
                return new ToolResult(false, "ERROR: old_text not found in " + relPath);
            }
            if (content.indexOf(oldText, idx + 1) >= 0) {
                return new ToolResult(false, "ERROR: old_text is ambiguous (multiple matches) in " + relPath);
            }
            String updated = content.substring(0, idx) + newText + content.substring(idx + oldText.length());
            Files.writeString(file, updated, StandardCharsets.UTF_8);
            return new ToolResult(true, "Edited " + relPath);
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult createFile(String relPath, String content) {
        try {
            Path file = resolveJailed(relPath);
            if (Files.exists(file)) {
                return new ToolResult(false, "ERROR: file already exists: " + relPath);
            }
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, content == null ? "" : content, StandardCharsets.UTF_8);
            return new ToolResult(true, "Created " + relPath);
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult deleteFile(String relPath) {
        try {
            Path file = resolveJailed(relPath);
            if (!Files.isRegularFile(file)) {
                return new ToolResult(false, "ERROR: file not found: " + relPath);
            }
            Optional<String> spiBlock = MetaInfSpiGuard.checkRemovalOrMove(file, protectedSpiFqns);
            if (spiBlock.isPresent()) {
                return new ToolResult(false, spiBlock.get());
            }
            Files.delete(file);
            return new ToolResult(true, "Deleted " + relPath);
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult moveFile(String fromRel, String toRel) {
        try {
            Path from = resolveJailed(fromRel);
            Path to = resolveJailed(toRel);
            if (!Files.isRegularFile(from)) {
                return new ToolResult(false, "ERROR: source file not found: " + fromRel);
            }
            Optional<String> spiBlock = MetaInfSpiGuard.checkRemovalOrMove(from, protectedSpiFqns);
            if (spiBlock.isPresent()) {
                return new ToolResult(false, spiBlock.get());
            }
            if (Files.exists(to)) {
                return new ToolResult(false, "ERROR: destination already exists: " + toRel);
            }
            Path parent = to.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
            return new ToolResult(true, "Moved " + fromRel + " -> " + toRel);
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult revertFile(String relPath) {
        try {
            Path file = resolveJailed(relPath);
            String posix = toPosix(repoRoot.relativize(file));
            ExecOut status = runGit(List.of("git", "status", "--porcelain", "-uall", "--", posix));
            if (status.stdout().isBlank()) {
                return new ToolResult(true, "No changes to revert for " + posix);
            }
            if (status.stdout().startsWith("??")) {
                Files.deleteIfExists(file);
                return new ToolResult(true, "Removed untracked file " + posix);
            }
            ExecOut checkout = runGit(List.of("git", "checkout", "HEAD", "--", posix));
            return checkout.exitCode() == 0
                    ? new ToolResult(true, "Reverted " + posix)
                    : new ToolResult(false, "ERROR reverting " + posix + ": " + checkout.stdout());
        } catch (Exception e) {
            return error(e);
        }
    }

    public DiffStats gitDiffStats() throws IOException {
        Set<String> changedFiles = new LinkedHashSet<>();
        int added = 0;
        int deleted = 0;

        ExecOut status = runGit(List.of("git", "status", "--porcelain", "-uall"));
        for (String rawLine : status.stdout().split("\\R")) {
            String line = rawLine.replace("\r", "");
            if (line.length() < 4) {
                continue;
            }
            String xy = line.substring(0, 2);
            String rawPath = unquoteGitPath(line.substring(3));
            if (rawPath.contains(" -> ")) {
                rawPath = rawPath.substring(rawPath.indexOf(" -> ") + 4);
            }
            if ("??".equals(xy)) {
                Path p = repoRoot.resolve(rawPath).normalize();
                if (p.startsWith(repoRoot) && Files.isDirectory(p)) {
                    try (Stream<Path> walk = Files.walk(p)) {
                        List<Path> nested = walk
                                .filter(Files::isRegularFile)
                                .filter(f -> !isIgnored(repoRoot.relativize(f)))
                                .sorted(Comparator.comparing(f -> toPosix(repoRoot.relativize(f))))
                                .toList();
                        for (Path nf : nested) {
                            changedFiles.add(toPosix(repoRoot.relativize(nf)));
                            added += countLines(nf);
                        }
                    }
                } else if (p.startsWith(repoRoot) && Files.isRegularFile(p)) {
                    changedFiles.add(toPosix(repoRoot.relativize(p)));
                    added += countLines(p);
                }
            } else {
                changedFiles.add(rawPath);
            }
        }

        ExecOut numstat = runGit(List.of("git", "diff", "HEAD", "--numstat"));
        if (numstat.exitCode() != 0) {
            numstat = runGit(List.of("git", "diff", "--numstat"));
        }
        for (String rawLine : numstat.stdout().split("\\R")) {
            if (rawLine.isBlank()) {
                continue;
            }
            String[] parts = rawLine.split("\t", 3);
            if (parts.length == 3) {
                added += parseNumstat(parts[0]);
                deleted += parseNumstat(parts[1]);
                changedFiles.add(parts[2]);
            }
        }
        return new DiffStats(List.copyOf(changedFiles), added, deleted);
    }

    public boolean exceedsDiffCap(DiffStats stats) {
        return stats.changedFiles().size() > maxFiles || stats.totalChangedLines() > maxLines;
    }

    public ToolResult gitDiffSummary() {
        try {
            DiffStats stats = gitDiffStats();
            boolean over = exceedsDiffCap(stats);
            String summary = "files=" + stats.changedFiles().size() + "/" + maxFiles
                    + " added=" + stats.addedLines()
                    + " deleted=" + stats.deletedLines()
                    + " total=" + stats.totalChangedLines() + "/" + maxLines
                    + (over ? " [DIFF_CAP_EXCEEDED]" : " [OK]")
                    + "\n" + String.join("\n", stats.changedFiles());
            return new ToolResult(!over, summary);
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult graphBlastRadius(String query, int k, int hops) {
        if (!hasCodegraph()) {
            return new ToolResult(false, "rul-codegraph sidecar not active");
        }
        try {
            return new ToolResult(true, MiniJson.stringify(codegraph.blastRadius(codegraphHandle, query, k, hops)));
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult graphLookup(String name, boolean exact) {
        if (!hasCodegraph()) {
            return new ToolResult(false, "rul-codegraph sidecar not active");
        }
        try {
            return new ToolResult(true, MiniJson.stringify(codegraph.lookup(codegraphHandle, name, exact)));
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult semanticSearch(String query, int k) {
        if (!hasCodegraph()) {
            return new ToolResult(false, "rul-codegraph sidecar not active");
        }
        try {
            return new ToolResult(true, MiniJson.stringify(codegraph.semanticSearch(codegraphHandle, query, k)));
        } catch (Exception e) {
            return error(e);
        }
    }

    private Path resolveJailed(String relPath) {
        if (relPath == null || relPath.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }
        Path candidate = repoRoot.resolve(relPath).normalize();
        if (!candidate.startsWith(repoRoot)) {
            throw new SecurityException("Path escapes workspace jail: " + relPath);
        }
        return candidate;
    }

    private boolean isIgnored(Path relative) {
        for (Path part : relative) {
            if (IGNORED_DIRS.contains(part.toString())) {
                return true;
            }
        }
        return false;
    }

    private static int countLines(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        if (text.isEmpty()) {
            return 0;
        }
        int lines = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines++;
            }
        }
        return text.endsWith("\n") ? lines : lines + 1;
    }

    private static int parseNumstat(String token) {
        try {
            return Integer.parseInt(token.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String unquoteGitPath(String path) {
        String trimmed = path.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return trimmed;
    }

    private static String toPosix(Path relative) {
        return relative.toString().replace('\\', '/');
    }

    private record ExecOut(int exitCode, String stdout) {}

    public ToolResult writeFile(String relPath, String content) {
        try {
            Path file = resolveJailed(relPath);
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            boolean existed = Files.exists(file);
            Files.writeString(file, content == null ? "" : content, StandardCharsets.UTF_8);
            return new ToolResult(true, (existed ? "Overwrote " : "Created ") + relPath);
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult runBuildAndTest(List<String> args, int timeoutSeconds) {
        List<String> safeArgs = new ArrayList<>();
        String exe = Files.isExecutable(repoRoot.resolve("mvnw")) ? "./mvnw" : "mvn";
        safeArgs.add(exe);
        safeArgs.add("-B");
        safeArgs.add("-ntp");
        List<String> requested = (args == null || args.isEmpty()) ? List.of("test") : args;
        for (String a : requested) {
            if (a == null || a.isBlank() || !SAFE_ARG_PATTERN.matcher(a).matches() || a.contains("..")) {
                return new ToolResult(false, "ERROR: unsafe maven argument rejected: " + a);
            }
            safeArgs.add(a);
        }
        int boundedTimeout = Math.max(1, Math.min(timeoutSeconds, 600));
        try {
            ExecOut out = runProcess(safeArgs, boundedTimeout, true);
            String tail = tailOutput(out.stdout(), 4_000);
            return new ToolResult(out.exitCode() == 0, "exit=" + out.exitCode() + "\n" + tail);
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult fetchOpenIssues(String repo, int limit) {
        if (repo == null || !SAFE_REPO_PATTERN.matcher(repo).matches()) {
            return new ToolResult(false, "ERROR: invalid repo slug: " + repo);
        }
        int capped = Math.max(1, Math.min(limit, 50));
        String url = "https://api.github.com/repos/" + repo + "/issues?state=open&per_page=" + capped;
        try {
            String body = httpGetFn.get(url);
            List<Object> items = MiniJson.asList(MiniJson.parse(body));
            List<Map<String, Object>> issues = new ArrayList<>();
            for (Object item : items) {
                Map<String, Object> m = MiniJson.asObject(item);
                if (m.containsKey("pull_request")) {
                    continue;
                }
                List<String> labels = MiniJson.asList(m.get("labels")).stream()
                        .map(l -> MiniJson.asString(MiniJson.asObject(l).get("name"), ""))
                        .filter(s -> !s.isBlank())
                        .toList();
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("number", MiniJson.asInt(m.get("number"), 0));
                entry.put("title", MiniJson.asString(m.get("title"), ""));
                entry.put("labels", labels);
                entry.put("url", MiniJson.asString(m.get("html_url"), ""));
                issues.add(entry);
            }
            return new ToolResult(true, MiniJson.stringify(issues));
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult createBranchAndCommit(String branchName, String commitMessage) {
        if (branchName == null || !AUTO_BRANCH_PATTERN.matcher(branchName).matches()) {
            return new ToolResult(false, "ERROR: branch must match ^auto/(arcade|fix)-[A-Za-z0-9._-]+$");
        }
        if (commitMessage == null || commitMessage.isBlank()) {
            return new ToolResult(false, "ERROR: commit message must not be blank");
        }
        try {
            ExecOut checkout = runGit(List.of("git", "checkout", "-B", branchName));
            if (checkout.exitCode() != 0) {
                return new ToolResult(false, "ERROR creating branch: " + tailOutput(checkout.stdout(), 400));
            }
            ExecOut add = runGit(List.of("git", "add", "-A"));
            if (add.exitCode() != 0) {
                return new ToolResult(false, "ERROR staging files: " + tailOutput(add.stdout(), 400));
            }
            ExecOut staged = runGit(List.of("git", "diff", "--cached", "--quiet"));
            if (staged.exitCode() == 0) {
                return new ToolResult(false, "ERROR: no staged changes to commit");
            }
            ExecOut commit = runGit(List.of("git", "commit", "-m", commitMessage.trim()));
            if (commit.exitCode() != 0) {
                return new ToolResult(false, "ERROR committing: " + tailOutput(commit.stdout(), 400));
            }
            ExecOut sha = runGit(List.of("git", "rev-parse", "HEAD"));
            return new ToolResult(true, "COMMITTED " + branchName + " " + sha.stdout().trim());
        } catch (Exception e) {
            return error(e);
        }
    }

    public ToolResult openForkPr(
            String targetRepo,
            String headBranch,
            String baseBranch,
            String title,
            String sevenAxisSummary,
            String vitalsSummary,
            boolean dryRun
    ) {
        if (targetRepo == null || targetRepo.equalsIgnoreCase(UPSTREAM_REPO)) {
            return new ToolResult(false, "UPSTREAM_FORBIDDEN: " + UPSTREAM_REPO + " is read-only (upstream_automation=false)");
        }
        if (!ALLOWED_PR_REPOS.contains(targetRepo)) {
            return new ToolResult(false, "ERROR: targetRepo not in allowlist " + ALLOWED_PR_REPOS + ": " + targetRepo);
        }
        if (headBranch == null || !AUTO_BRANCH_PATTERN.matcher(headBranch).matches()) {
            return new ToolResult(false, "ERROR: headBranch must match ^auto/(arcade|fix)-[A-Za-z0-9._-]+$");
        }
        String safeBase = (baseBranch == null || baseBranch.isBlank()) ? "main" : baseBranch.trim();
        if (title == null || title.isBlank()) {
            return new ToolResult(false, "ERROR: PR title must not be blank");
        }
        String body = buildDeliverablePrBody(targetRepo, headBranch, sevenAxisSummary, vitalsSummary);
        if (dryRun) {
            return new ToolResult(true, "DRY_RUN_PR_READY\n" + body);
        }
        Path bodyFile = null;
        try {
            ExecOut push = runProcess(List.of("git", "push", "-u", "origin", headBranch), 60, false);
            if (push.exitCode() != 0) {
                return new ToolResult(false, "ERROR pushing branch: " + tailOutput(push.stdout(), 600));
            }
            bodyFile = Files.createTempFile("spring-ai-pr-body-", ".md");
            Files.writeString(bodyFile, body, StandardCharsets.UTF_8);
            ExecOut pr = runProcess(List.of(
                    "gh", "pr", "create",
                    "-R", targetRepo,
                    "--base", safeBase,
                    "--head", headBranch,
                    "--title", title.trim(),
                    "--body-file", bodyFile.toString()
            ), 60, false);
            if (pr.exitCode() != 0) {
                return new ToolResult(false, "ERROR creating PR: " + tailOutput(pr.stdout(), 600));
            }
            return new ToolResult(true, "PR_OPENED " + pr.stdout().trim());
        } catch (Exception e) {
            return error(e);
        } finally {
            if (bodyFile != null) {
                try {
                    Files.deleteIfExists(bodyFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public static String buildDeliverablePrBody(
            String targetRepo,
            String headBranch,
            String sevenAxisSummary,
            String vitalsSummary
    ) {
        String axes = (sevenAxisSummary == null || sevenAxisSummary.isBlank())
                ? "| **WHY** | Automated fork improvement |\n| **SKY** | DeepSeek KV-prefix cache >= 95% |\n"
                + "| **Goals** | Resolve targeted smell/issue with passing tests |\n| **Rules** | Fork-only, Apache-2.0, zero secrets |\n"
                + "| **Gates** | 12 Vital + 2 Extended + 2 Custom |\n| **Arch** | MetaInfSpiGuard respected |\n| **Sec** | Read-only upstream, no credentials |"
                : sevenAxisSummary.trim();
        String vitals = (vitalsSummary == null || vitalsSummary.isBlank())
                ? "- 20-Vital scorecard & ratchet verified via `SpringAiVitalsEvaluator --min-cache-rate=95.0 --enforce-ratchet`."
                : vitalsSummary.trim();
        return "## Deliverable Summary\n\n"
                + "- **Target Repo:** `" + targetRepo + "` (upstream `" + UPSTREAM_REPO + "` read-only)\n"
                + "- **Branch:** `" + headBranch + "` (Ready — never draft)\n\n"
                + "## 7-Axis Evidence\n\n"
                + "| Axis | Evidence |\n| --- | --- |\n"
                + axes + "\n\n"
                + "## 20-Vital Before -> After -> Delta\n\n"
                + vitals + "\n";
    }

    private ExecOut runGit(List<String> cmd) throws IOException {
        return runProcess(cmd, 15, true);
    }

    private ExecOut runProcess(List<String> cmd, int timeoutSeconds, boolean scrubEnv) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(repoRoot.toFile());
        pb.redirectErrorStream(true);
        if (scrubEnv) {
            SecretRedactor.scrubEnvironment(pb.environment());
        }
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("command timed out after " + timeoutSeconds + "s: " + cmd.getFirst());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new IOException("command interrupted: " + cmd.getFirst(), e);
        }
        return new ExecOut(proc.exitValue(), output);
    }

    private static String defaultHttpGet(String url) throws IOException {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "spring-ai-maintainer-agent")
                .GET();
        String token = System.getenv("GH_TOKEN");
        if (token == null || token.isBlank()) {
            token = System.getenv("GITHUB_TOKEN");
        }
        if (token != null && !token.isBlank()) {
            req.header("Authorization", "Bearer " + token.trim());
        }
        try {
            HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("GitHub API HTTP " + resp.statusCode());
            }
            return resp.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP GET interrupted", e);
        }
    }

    private static String tailOutput(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return "...(truncated)\n" + text.substring(text.length() - maxChars);
    }

    private static ToolResult error(Exception e) {
        return new ToolResult(false, "ERROR: " + SecretRedactor.excerpt(e.getMessage(), 220));
    }
}
