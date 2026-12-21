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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Protects classes registered in {@code META-INF/spring.factories},
 * {@code META-INF/spring/*.imports}, and {@code META-INF/services/*} from accidental
 * deletion or relocation that would silently break Spring Boot auto-configuration or SPI loading.
 */
public final class MetaInfSpiGuard {

    private static final Pattern FQN_PATTERN = Pattern.compile("\\b([a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*)*\\.[A-Z][A-Za-z0-9_$]*)\\b");
    private static final Pattern PACKAGE_PATTERN = Pattern.compile("^\\s*package\\s+([a-zA-Z0-9_.]+)\\s*;?", Pattern.MULTILINE);
    private static final Pattern CLASS_PATTERN = Pattern.compile("\\b(?:class|interface|record|enum)\\s+([A-Z][A-Za-z0-9_]*)\\b");

    private MetaInfSpiGuard() {}

    public static Map<String, String> discoverRegistrations(Path repoRoot) {
        Map<String, String> fqnToSource = new LinkedHashMap<>();
        if (repoRoot == null || !Files.isDirectory(repoRoot)) {
            return fqnToSource;
        }
        Path root = repoRoot.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        String posix = root.relativize(p).toString().replace('\\', '/');
                        return !posix.contains("/target/") && !posix.startsWith("target/") && !posix.startsWith(".git/")
                                && isProtectedDescriptor(posix);
                    })
                    .sorted()
                    .forEach(p -> scanDescriptor(root, p, fqnToSource));
        } catch (IOException ignored) {
            return fqnToSource;
        }
        return fqnToSource;
    }

    public static boolean isProtectedDescriptor(String posixRelativePath) {
        return posixRelativePath.endsWith("/META-INF/spring.factories")
                || posixRelativePath.equals("META-INF/spring.factories")
                || posixRelativePath.matches(".*META-INF/spring/[^/]+\\.imports$")
                || posixRelativePath.matches(".*META-INF/services/[^/]+$");
    }

    public static Optional<String> checkRemovalOrMove(Path file, Map<String, String> protectedFqns) {
        if (protectedFqns.isEmpty() || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return Optional.empty();
        }
        Matcher pkgMatcher = PACKAGE_PATTERN.matcher(content);
        if (!pkgMatcher.find()) {
            return Optional.empty();
        }
        String pkg = pkgMatcher.group(1);
        Matcher clsMatcher = CLASS_PATTERN.matcher(content);
        while (clsMatcher.find()) {
            String fqn = pkg + "." + clsMatcher.group(1);
            String descriptor = protectedFqns.get(fqn);
            if (descriptor != null) {
                return Optional.of("BLOCKED by MetaInfSpiGuard: " + fqn + " is registered in " + descriptor);
            }
        }
        return Optional.empty();
    }

    private static void scanDescriptor(Path root, Path file, Map<String, String> out) {
        String rel = root.relativize(file).toString().replace('\\', '/');
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return;
        }
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            Matcher m = FQN_PATTERN.matcher(trimmed);
            while (m.find()) {
                out.putIfAbsent(m.group(1), rel);
            }
        }
    }
}
