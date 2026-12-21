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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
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

    public CodingWorkspaceTools(Path repoRoot) {
        this(repoRoot, DEFAULT_MAX_FILES, DEFAULT_MAX_LINES, null, null);
    }

    public CodingWorkspaceTools(
            Path repoRoot,
            int maxFiles,
            int maxLines,
            RulCodegraphStdioClient codegraph,
            String codegraphHandle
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
            case "delete_file" -> deleteFile(MiniJson.asString(args.get("path"), ""));
            case "move_file" -> moveFile(
                    MiniJson.asString(args.get("from"), ""),
                    MiniJson.asString(args.get("to"), ""));
            case "revert_file" -> revertFile(MiniJson.asString(args.get("path"), ""));
            case "git_diff_summary" -> gitDiffSummary();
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

    private ExecOut runGit(List<String> cmd) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(repoRoot.toFile());
        pb.redirectErrorStream(true);
        SecretRedactor.scrubEnvironment(pb.environment());
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (!proc.waitFor(15, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("git command timed out: " + String.join(" ", cmd));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new IOException("git command interrupted", e);
        }
        return new ExecOut(proc.exitValue(), output);
    }

    private static ToolResult error(Exception e) {
        return new ToolResult(false, "ERROR: " + SecretRedactor.excerpt(e.getMessage(), 220));
    }
}
