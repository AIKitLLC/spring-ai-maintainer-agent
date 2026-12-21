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

import com.sun.net.httpserver.HttpServer;
import net.aikit.springaimaintainer.llm.DeepSeekFlashLlmClient;
import net.aikit.springaimaintainer.llm.FreeLlmClient;
import net.aikit.springaimaintainer.util.MiniJson;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeepSeekFlashAndFallbackLlmTest {

    @Test
    void deepSeekFlashWirePayloadAndModelOverrideChain() throws Exception {
        List<String> modelsSeen = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<String> lastAuth = new AtomicReference<>("");
        AtomicReference<String> lastBody = new AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(body);
            String model = MiniJson.asString(MiniJson.parseObject(body).get("model"), "");
            modelsSeen.add(model);
            if ("deepseek-flash".equals(model)) {
                byte[] err = "{\"error\":\"cold\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(503, err.length);
                try (var os = ex.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            byte[] ok = "{\"choices\":[{\"message\":{\"content\":\"deepseek-ok\"}}],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":50,\"prompt_cache_hit_tokens\":960,\"prompt_cache_miss_tokens\":40}}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            try (var os = ex.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            String keyVal = "ds-unit" + "-fixture";
            Map<String, String> env = Map.of(
                    "DEEPSEEK_API_KEY", keyVal,
                    "OSM_DEEPSEEK_MODELS", "deepseek-flash,deepseek-chat",
                    "OSM_DEEPSEEK_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"
            );
            Map<String, Object> ready = DeepSeekFlashLlmClient.readiness(env);
            assertEquals("deepseek", ready.get("provider"));
            assertEquals("deepseek-flash", ready.get("default_model"));
            assertEquals("osm-spring-ai", ready.get("cache_routing_key"));
            assertEquals(262_144, ready.get("max_output_tokens"));
            assertEquals(true, ready.get("omit_json_object_response_format"));
            assertEquals("DEEPSEEK_API_KEY", ready.get("api_key_source"));
            assertFalse(MiniJson.stringify(ready).contains(keyVal));

            var res = DeepSeekFlashLlmClient.fromEnv(env, Duration.ofSeconds(5)).complete("sys", "usr");
            assertEquals("deepseek", res.provider());
            assertEquals("deepseek-chat", res.model());
            assertEquals("deepseek-ok", res.content());
            assertEquals(2, res.attempts());
            assertEquals(960, res.usage().promptCacheHitTokens());
            assertEquals(40, res.usage().promptCacheMissTokens());
            assertEquals(96.0, res.usage().promptCacheHitRatePct(), 0.01);
            assertEquals(List.of("deepseek-flash", "deepseek-chat"), modelsSeen);
            assertEquals("Bearer " + keyVal, lastAuth.get());
            assertTrue(lastBody.get().contains("\"max_tokens\":262144"));
            assertTrue(lastBody.get().contains("\"user_id\":\"osm-spring-ai\""));
            assertFalse(lastBody.get().contains("\"response_format\""));

            var openaiUsage = DeepSeekFlashLlmClient.parseTokenUsage(
                    "{\"usage\":{\"prompt_tokens\":500,\"completion_tokens\":25,\"prompt_tokens_details\":{\"cached_tokens\":480}}}");
            assertEquals(480, openaiUsage.promptCacheHitTokens());
            assertEquals(20, openaiUsage.promptCacheMissTokens());
            assertEquals(96.0, openaiUsage.promptCacheHitRatePct(), 0.01);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void freeLlmClientOrdersDeepSeekThenOpenRouterThenGeminiAndFallsBack() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ds/chat/completions", ex -> {
            byte[] err = "{\"error\":\"down\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(503, err.length);
            try (var os = ex.getResponseBody()) {
                os.write(err);
            }
        });
        server.createContext("/or/chat/completions", ex -> {
            byte[] ok = "{\"choices\":[{\"message\":{\"content\":\"openrouter-fallback-ok\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            try (var os = ex.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Map<String, String> env = Map.of(
                    "DEEPSEEK_API_KEY", "ds" + "-dummy",
                    "OPENROUTER_API_KEY", "or" + "-dummy",
                    "GEMINI_API_KEY", "gem" + "-dummy",
                    "DEEPSEEK_BASE_URL", base + "/ds",
                    "OSM_OPENROUTER_BASE_URL", base + "/or",
                    "OSM_GEMINI_BASE_URL", base + "/gem"
            );
            var eps = FreeLlmClient.resolveEndpoints(env);
            assertEquals("deepseek", eps.get(0).providerName());
            assertEquals("deepseek-flash", eps.get(0).model());
            assertEquals("openrouter", eps.get(1).providerName());
            assertEquals("gemini", eps.get(2).providerName());

            var result = FreeLlmClient.fromEnv(env, Duration.ofSeconds(5)).complete("sys", "usr");
            assertEquals("openrouter", result.provider());
            assertEquals("openrouter-fallback-ok", result.content());
            assertEquals(2, result.attempts());
        } finally {
            server.stop(0);
        }
    }
}
