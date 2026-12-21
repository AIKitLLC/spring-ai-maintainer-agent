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
package net.aikit.springaimaintainer.util;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Environment scrubbing and secret redaction helpers used across subprocess, HTTP, and MCP boundaries.
 */
public final class SecretRedactor {

    private static final Pattern SECRET_ENV_PATTERN = Pattern.compile(
            "(TOKEN|KEY|SECRET|PASS|AUTH|CREDENTIAL|JDBC|DATABASE_URL|DSN|COOKIE|PRIVATE)",
            Pattern.CASE_INSENSITIVE
    );

    private SecretRedactor() {}

    public static void scrubEnvironment(Map<String, String> env) {
        List<String> keysToRemove = env.keySet().stream()
                .filter(k -> SECRET_ENV_PATTERN.matcher(k).find())
                .toList();
        keysToRemove.forEach(env::remove);
    }

    public static String redact(String raw, String secret) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        if (secret == null || secret.isBlank()) {
            return raw;
        }
        return raw.replace(secret, "[REDACTED]");
    }

    public static String excerpt(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        String singleLine = raw.replace('\n', ' ').replace('\r', ' ').trim();
        return singleLine.length() <= maxLen ? singleLine : singleLine.substring(0, maxLen) + "...";
    }
}
