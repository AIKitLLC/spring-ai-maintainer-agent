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
package net.aikit.springaimaintainer.springai;

import net.aikit.springaimaintainer.util.MiniJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Drift detection, {@code gen N -> gen N+1} rebuild, re-run, and fail-closed rollback state machine.
 * Computes deterministic {@code sha256:<hex>} tree digests matching the canonical runtime-manifest contract.
 */
public final class SpringAiSelfRebuildRunner {

    private static final Set<String> EXCLUDED_SEGMENTS = Set.of(
            ".git", "target", "node_modules", "__pycache__", ".dogfood-venv", ".pytest_cache", ".runtime-cache"
    );

    public record DriftCheck(boolean drifted, String reason, String liveSha, String liveTreeHash) {}

    public record RebuildResult(
            int generationBefore,
            int generationAfter,
            boolean rebuilt,
            boolean rerunPassed,
            boolean rolledBack,
            String status,
            String driftReason,
            String activeSha,
            String activeTreeHash
    ) {}

    @FunctionalInterface
    public interface RuntimeAction {
        boolean run(int nextGeneration) throws IOException;
    }

    public static String computeTreeHash(Path rootDir) throws IOException {
        return computeTreeHash(rootDir, List.of("."));
    }

    public static String computeTreeHash(Path rootDir, List<String> watchedPaths) throws IOException {
        if (rootDir == null || !Files.isDirectory(rootDir)) {
            return "sha256:missing";
        }
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        List<Path> matched;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            List<Path> collected = new java.util.ArrayList<>();
            for (String raw : watchedPaths) {
                String pattern = raw.trim().replaceAll("^\\./", "").replaceAll("/+$", "");
                if (pattern.isEmpty()) {
                    continue;
                }
                Path target = pattern.equals(".") ? normalizedRoot : normalizedRoot.resolve(pattern).normalize();
                if (!target.startsWith(normalizedRoot) || !Files.exists(target)) {
                    continue;
                }
                if (Files.isRegularFile(target)) {
                    collected.add(target);
                } else if (Files.isDirectory(target)) {
                    try (Stream<Path> walk = Files.walk(target)) {
                        walk.filter(Files::isRegularFile)
                                .filter(p -> !isExcluded(normalizedRoot.relativize(p)))
                                .forEach(collected::add);
                    }
                }
            }
            matched = collected.stream()
                    .distinct()
                    .sorted(Comparator.comparing(p -> toPosix(normalizedRoot.relativize(p))))
                    .toList();
            if (matched.isEmpty()) {
                md.update("EMPTY_TREE\n".getBytes(StandardCharsets.UTF_8));
            } else {
                for (Path file : matched) {
                    String rel = toPosix(normalizedRoot.relativize(file));
                    byte[] bytes = Files.readAllBytes(file);
                    md.update(rel.getBytes(StandardCharsets.UTF_8));
                    md.update((byte) 0);
                    md.update(String.valueOf(bytes.length).getBytes(StandardCharsets.UTF_8));
                    md.update((byte) 0);
                    md.update(bytes);
                    md.update((byte) '\n');
                }
            }
            return "sha256:" + HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static DriftCheck detectDrift(Map<String, Object> manifest, String liveSha, String liveTreeHash) {
        int gen = MiniJson.asInt(manifest.get("generation"), 0);
        String installedSha = MiniJson.asString(manifest.get("installed_fork_sha"), "");
        String installedHash = MiniJson.asString(manifest.get("installed_source_hash"), "");
        if (gen == 0 || installedSha.isBlank()) {
            return new DriftCheck(true, "UNBUILT_GENERATION_0", liveSha, liveTreeHash);
        }
        if (!liveSha.equals(installedSha)) {
            return new DriftCheck(true, "FORK_HEAD_ADVANCED", liveSha, liveTreeHash);
        }
        if (!liveTreeHash.equals(installedHash)) {
            return new DriftCheck(true, "WORKING_TREE_PATCHED", liveSha, liveTreeHash);
        }
        return new DriftCheck(false, "UP_TO_DATE", liveSha, liveTreeHash);
    }

    public static RebuildResult runDriftRebuildAndRerun(
            Path manifestPath,
            String liveSha,
            Path watchedDir,
            boolean rollbackOnFailure,
            RuntimeAction buildAction,
            RuntimeAction selfcheckAction
    ) throws IOException {
        Map<String, Object> manifest = Files.exists(manifestPath)
                ? new LinkedHashMap<>(MiniJson.parseObject(Files.readString(manifestPath, StandardCharsets.UTF_8)))
                : defaultManifest();

        int genBefore = MiniJson.asInt(manifest.get("generation"), 0);
        int lkgGen = MiniJson.asInt(manifest.get("last_known_good_generation"), 0);
        Object lkgSha = manifest.get("last_known_good_sha");
        String liveHash = computeTreeHash(watchedDir);
        DriftCheck drift = detectDrift(manifest, liveSha, liveHash);

        if (!drift.drifted()) {
            boolean rerunOk = selfcheckAction.run(genBefore);
            return new RebuildResult(
                    genBefore, genBefore, false, rerunOk, false,
                    rerunOk ? "ready" : "failed", drift.reason(), liveSha, liveHash
            );
        }

        int nextGen = genBefore + 1;
        boolean built = buildAction.run(nextGen);
        boolean rerunOk = built && selfcheckAction.run(nextGen);

        if (!rerunOk) {
            boolean rolledBack = rollbackOnFailure && lkgGen > 0 && lkgSha != null;
            manifest.put("status", rolledBack ? "rolled-back" : "failed");
            manifest.put("last_built_at", Instant.now().toString());
            if (rolledBack) {
                manifest.put("generation", lkgGen);
                manifest.put("installed_fork_sha", lkgSha);
            }
            writeManifest(manifestPath, manifest);
            return new RebuildResult(
                    genBefore, rolledBack ? lkgGen : nextGen, built, false, rolledBack,
                    rolledBack ? "rolled-back" : "failed", drift.reason(),
                    rolledBack ? String.valueOf(lkgSha) : liveSha, liveHash
            );
        }

        manifest.put("generation", nextGen);
        manifest.put("installed_fork_sha", liveSha);
        manifest.put("installed_source_hash", liveHash);
        manifest.put("last_built_at", Instant.now().toString());
        manifest.put("status", "ready");
        manifest.put("last_known_good_sha", liveSha);
        manifest.put("last_known_good_generation", nextGen);
        writeManifest(manifestPath, manifest);

        return new RebuildResult(
                genBefore, nextGen, true, true, false, "ready", drift.reason(), liveSha, liveHash
        );
    }

    public static Map<String, Object> defaultManifest() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema_version", "1.0");
        m.put("project", "spring-ai");
        m.put("runtime_name", "spring-ai-client-chat");
        m.put("generation", 0);
        m.put("installed_fork_sha", null);
        m.put("installed_source_hash", null);
        m.put("upstream_head_sha", null);
        m.put("last_built_at", null);
        m.put("status", "unbuilt");
        m.put("last_known_good_sha", null);
        m.put("last_known_good_generation", 0);
        return m;
    }

    private static void writeManifest(Path path, Map<String, Object> manifest) throws IOException {
        Path parent = path.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, MiniJson.prettyPrint(manifest), StandardCharsets.UTF_8);
    }

    private static boolean isExcluded(Path relative) {
        for (Path part : relative) {
            if (EXCLUDED_SEGMENTS.contains(part.toString())) {
                return true;
            }
        }
        return false;
    }

    private static String toPosix(Path relative) {
        return relative.toString().replace('\\', '/');
    }
}
