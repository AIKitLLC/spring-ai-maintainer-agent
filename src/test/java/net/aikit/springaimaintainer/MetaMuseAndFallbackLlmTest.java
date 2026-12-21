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
import net.aikit.springaimaintainer.llm.FreeLlmClient;
import net.aikit.springaimaintainer.llm.MetaMuseLlmClient;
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

class MetaMuseAndFallbackLlmTest {

    @Test
    void metaMuseWirePayloadAliasAndFallbackChain() throws Exception {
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
            if ("muse-ember-1.1".equals(model)) {
                byte[] err = "{\"error\":\"cold\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(503, err.length);
                try (var os = ex.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            byte[] ok = "{\"choices\":[{\"message\":{\"content\":\"meta-ok\"}}]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            try (var os = ex.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            String aliasVal = "meta-alias" + "-fixture";
            Map<String, String> env = Map.of(
                    "MODEL_API_KEY", aliasVal,
                    "OSM_META_MODELS", "muse-ember-1.1,muse-ember-1.0",
                    "OSM_META_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"
            );
            Map<String, Object> ready = MetaMuseLlmClient.readiness(env);
            assertEquals("meta-model-api", ready.get("provider"));
            assertEquals("muse-ember-1.1", ready.get("default_model"));
            assertEquals(262_144, ready.get("max_output_tokens"));
            assertEquals(true, ready.get("omit_json_object_response_format"));
            assertEquals("MODEL_API_KEY", ready.get("api_key_source"));
            assertFalse(MiniJson.stringify(ready).contains(aliasVal));

            var res = MetaMuseLlmClient.fromEnv(env, Duration.ofSeconds(5)).complete("sys", "usr");
            assertEquals("meta-model-api", res.provider());
            assertEquals("muse-ember-1.0", res.model());
            assertEquals("meta-ok", res.content());
            assertEquals(2, res.attempts());
            assertEquals(List.of("muse-ember-1.1", "muse-ember-1.0"), modelsSeen);
            assertEquals("Bearer " + aliasVal, lastAuth.get());
            assertTrue(lastBody.get().contains("\"max_tokens\":262144"));
            assertFalse(lastBody.get().contains("\"response_format\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void freeLlmClientOrdersMetaThenOpenRouterThenGeminiAndFallsBack() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/meta/chat/completions", ex -> {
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
                    "META_API_KEY", "meta" + "-dummy",
                    "OPENROUTER_API_KEY", "or" + "-dummy",
                    "GEMINI_API_KEY", "gem" + "-dummy",
                    "OSM_META_BASE_URL", base + "/meta",
                    "OSM_OPENROUTER_BASE_URL", base + "/or",
                    "OSM_GEMINI_BASE_URL", base + "/gem"
            );
            var eps = FreeLlmClient.resolveEndpoints(env);
            assertEquals("meta-model-api", eps.get(0).providerName());
            assertEquals("muse-ember-1.1", eps.get(0).model());
            assertEquals("meta-model-api", eps.get(1).providerName());
            assertEquals("muse-ember-1.0", eps.get(1).model());
            assertEquals("openrouter", eps.get(2).providerName());
            assertEquals("gemini", eps.get(3).providerName());

            var result = FreeLlmClient.fromEnv(env, Duration.ofSeconds(5)).complete("sys", "usr");
            assertEquals("openrouter", result.provider());
            assertEquals("openrouter-fallback-ok", result.content());
            assertEquals(3, result.attempts());
        } finally {
            server.stop(0);
        }
    }
}
