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
package net.aikit.springaimaintainer.mcp;

import net.aikit.springaimaintainer.llm.DeepSeekFlashLlmClient;
import net.aikit.springaimaintainer.springai.SpringAiAdvisorDogfoodHarness;
import net.aikit.springaimaintainer.springai.SpringAiSelfRebuildRunner;
import net.aikit.springaimaintainer.util.MiniJson;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Inbound stdio JSON-RPC 2.0 MCP server ({@code oss-maintainer-mcp}) exposing the 6 standard
 * {@code osm.*} tools scoped to {@code AIKitLLC/spring-ai}.
 */
public final class OsmMcpServer {

    public static final String SERVER_NAME = "oss-maintainer-mcp";
    public static final String SERVER_VERSION = "0.1.0";
    public static final List<String> SUPPORTED_PROTOCOLS = List.of("2025-06-18", "2025-03-26", "2024-11-05");
    public static final List<String> EXPOSED_TOOLS = List.of(
            "osm.list_pairs",
            "osm.detect_drift",
            "osm.run_dogfood_selfcheck",
            "osm.self_rebuild_rerun",
            "osm.cross_compare",
            "osm.query_lessons"
    );

    private final Path repoRoot;
    private final Map<String, String> env;

    public OsmMcpServer(Path repoRoot) {
        this(repoRoot, System.getenv());
    }

    public OsmMcpServer(Path repoRoot, Map<String, String> env) {
        this.repoRoot = repoRoot.toAbsolutePath().normalize();
        this.env = env;
    }

    public void serveStdio(InputStream in, OutputStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String response = handleMessage(trimmed);
            if (response != null) {
                writer.write(response);
                writer.newLine();
                writer.flush();
            }
        }
    }

    public String handleMessage(String rawJson) {
        Map<String, Object> req = MiniJson.parseObject(rawJson);
        String method = MiniJson.asString(req.get("method"), "");
        Object id = req.get("id");
        Map<String, Object> params = MiniJson.asObject(req.get("params"));

        if (id == null) {
            // Notification (e.g. notifications/initialized)
            return null;
        }

        try {
            Map<String, Object> result = switch (method) {
                case "initialize" -> handleInitialize(params);
                case "tools/list" -> handleToolsList();
                case "tools/call" -> handleToolsCall(params);
                case "ping" -> Map.of();
                default -> {
                    yield null;
                }
            };
            if (result == null) {
                return errorResponse(id, -32601, "Method not found: " + method);
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("jsonrpc", "2.0");
            resp.put("id", id);
            resp.put("result", result);
            return MiniJson.stringify(resp);
        } catch (Exception e) {
            return errorResponse(id, -32000, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private Map<String, Object> handleInitialize(Map<String, Object> params) {
        String requested = MiniJson.asString(params.get("protocolVersion"), SUPPORTED_PROTOCOLS.getFirst());
        String negotiated = SUPPORTED_PROTOCOLS.contains(requested) ? requested : SUPPORTED_PROTOCOLS.getFirst();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", negotiated);
        result.put("capabilities", Map.of("tools", Map.of()));
        result.put("serverInfo", Map.of("name", SERVER_NAME, "version", SERVER_VERSION));
        return result;
    }

    private Map<String, Object> handleToolsList() {
        List<Map<String, Object>> tools = EXPOSED_TOOLS.stream()
                .map(name -> {
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("name", name);
                    t.put("description", "Spring AI Maintainer tool: " + name);
                    t.put("inputSchema", Map.of("type", "object", "properties", Map.of()));
                    return t;
                })
                .toList();
        return Map.of("tools", tools);
    }

    private Map<String, Object> handleToolsCall(Map<String, Object> params) throws IOException {
        String name = MiniJson.asString(params.get("name"), "");
        Map<String, Object> args = MiniJson.asObject(params.get("arguments"));
        Map<String, Object> payload = switch (name) {
            case "osm.list_pairs" -> Map.of(
                    "pairs", List.of(Map.of(
                            "project", "spring-ai",
                            "upstream_repo", "spring-projects/spring-ai",
                            "fork_repo", "AIKitLLC/spring-ai",
                            "language", "jvm-java",
                            "upstream_automation", false
                    ))
            );
            case "osm.detect_drift" -> {
                String liveSha = MiniJson.asString(args.get("fork_sha"), "local");
                String hash = SpringAiSelfRebuildRunner.computeTreeHash(repoRoot.resolve("src/main/java"));
                var drift = SpringAiSelfRebuildRunner.detectDrift(
                        SpringAiSelfRebuildRunner.defaultManifest(), liveSha, hash);
                yield Map.of(
                        "project", "spring-ai",
                        "drifted", drift.drifted(),
                        "reason", drift.reason(),
                        "live_source_hash", drift.liveTreeHash()
                );
            }
            case "osm.run_dogfood_selfcheck" -> runSelfcheck();
            case "osm.self_rebuild_rerun" -> Map.of(
                    "project", "spring-ai",
                    "dry_run", MiniJson.asBoolean(args.get("dry_run"), true),
                    "status", "planned",
                    "max_generations", 3
            );
            case "osm.cross_compare" -> Map.of(
                    "project", "spring-ai",
                    "guild_channel", "OSS/Agent-Harness Guild (JVM+Cross)",
                    "shared_problems", List.of("PROB-ALL-CONTEXT-DROP", "PROB-ALL-EMPTY-STREAM")
            );
            case "osm.query_lessons" -> {
                Path lessonsFile = repoRoot.resolve("lessons.json");
                String text = Files.isRegularFile(lessonsFile)
                        ? Files.readString(lessonsFile, StandardCharsets.UTF_8)
                        : MiniJson.stringify(Map.of(
                                "project", "spring-ai",
                                "lessons", List.of(
                                        "LESSON-SPRINGAI-MULTI-SYSTEM-CONTEXT-DROP",
                                        "LESSON-SPRINGAI-EMPTY-STREAM-CONTEXT-LOSS"
                                )
                        ));
                yield MiniJson.parseObject(text);
            }
            default -> throw new IllegalArgumentException("Unknown tool: " + name);
        };

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of("type", "text", "text", MiniJson.stringify(payload))));
        result.put("structuredContent", payload);
        result.put("isError", false);
        return result;
    }

    private Map<String, Object> runSelfcheck() {
        SpringAiAdvisorDogfoodHarness harness = new SpringAiAdvisorDogfoodHarness();
        var g1 = harness.verifyMultiSystemMessageGate(new SpringAiAdvisorDogfoodHarness.ToolCallingAdvisorModel(true));
        var g2 = harness.verifyEmptyStreamContextGate(new SpringAiAdvisorDogfoodHarness.SessionMemoryStreamAdvisorModel(true));
        var bridge = harness.inspectLinkedForkClass();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", "spring-ai");
        out.put("passed", g1.passed() && g2.passed());
        out.put("fork_linked", bridge.linked());
        out.put("llm_provider", DeepSeekFlashLlmClient.readiness(env));
        out.put("gates", List.of(
                Map.of("id", g1.gateId(), "passed", g1.passed(), "detail", g1.detail()),
                Map.of("id", g2.gateId(), "passed", g2.passed(), "detail", g2.detail())
        ));
        return out;
    }

    private static String errorResponse(Object id, int code, String message) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("error", Map.of("code", code, "message", message));
        return MiniJson.stringify(resp);
    }
}
