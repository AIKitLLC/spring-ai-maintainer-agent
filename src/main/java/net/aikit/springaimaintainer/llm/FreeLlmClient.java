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
package net.aikit.springaimaintainer.llm;

import net.aikit.springaimaintainer.util.MiniJson;
import net.aikit.springaimaintainer.util.SecretRedactor;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ordered LLM fallback port: Priority 1 {@code meta-model-api} ({@code muse-ember-1.1}),
 * Priority 2 {@code openrouter}, Priority 3 {@code gemini}.
 */
public final class FreeLlmClient {

    public static final String OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1";
    public static final String OPENROUTER_DEFAULT_MODEL = "openrouter/free";
    public static final String GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai";
    public static final String GEMINI_DEFAULT_MODEL = "gemini-2.5-flash";

    public record ProviderEndpoint(
            String providerName,
            String baseUrl,
            String model,
            String apiKey,
            int maxTokens,
            boolean omitResponseFormat
    ) {
        @Override
        public String toString() {
            return providerName + "(" + model + "@" + baseUrl + ")";
        }
    }

    private final List<ProviderEndpoint> endpoints;
    private final Duration timeout;
    private final HttpClient httpClient;

    public FreeLlmClient(List<ProviderEndpoint> endpoints, Duration timeout) {
        this.endpoints = List.copyOf(endpoints);
        this.timeout = timeout == null ? Duration.ofSeconds(60) : timeout;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public static List<ProviderEndpoint> resolveEndpoints(Map<String, String> env) {
        List<ProviderEndpoint> out = new ArrayList<>();

        MetaMuseLlmClient.resolveApiKey(env).ifPresent(resolved -> {
            String base = MetaMuseLlmClient.resolveBaseUrl(env);
            for (String model : MetaMuseLlmClient.resolveModelChain(env)) {
                out.add(new ProviderEndpoint(
                        MetaMuseLlmClient.PROVIDER_NAME,
                        base,
                        model,
                        resolved.value(),
                        MetaMuseLlmClient.MAX_OUTPUT_TOKENS,
                        true
                ));
            }
        });

        String openRouterKey = nonBlank(env, "OPENROUTER_API_KEY");
        if (openRouterKey != null) {
            String base = stripTrailingSlash(orDefault(nonBlank(env, "OSM_OPENROUTER_BASE_URL"), OPENROUTER_BASE_URL));
            String model = orDefault(nonBlank(env, "OSM_OPENROUTER_MODEL"), OPENROUTER_DEFAULT_MODEL);
            out.add(new ProviderEndpoint("openrouter", base, model, openRouterKey, 8_192, false));
        }

        String geminiKey = nonBlank(env, "GEMINI_API_KEY");
        if (geminiKey != null) {
            String base = stripTrailingSlash(orDefault(nonBlank(env, "OSM_GEMINI_BASE_URL"), GEMINI_BASE_URL));
            String model = orDefault(nonBlank(env, "OSM_GEMINI_MODEL"), GEMINI_DEFAULT_MODEL);
            out.add(new ProviderEndpoint("gemini", base, model, geminiKey, 8_192, false));
        }

        return out;
    }

    public static FreeLlmClient fromEnv(Map<String, String> env, Duration timeout) {
        return new FreeLlmClient(resolveEndpoints(env), timeout);
    }

    public List<ProviderEndpoint> endpoints() {
        return endpoints;
    }

    public MetaMuseLlmClient.CompletionResult complete(String systemPrompt, String userPrompt) throws IOException {
        if (endpoints.isEmpty()) {
            throw new IllegalStateException("No LLM provider configured (META_API_KEY/MODEL_API_KEY, OPENROUTER_API_KEY, or GEMINI_API_KEY)");
        }
        IOException lastError = null;
        int attempts = 0;

        for (ProviderEndpoint ep : endpoints) {
            attempts++;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", ep.model());
            payload.put("messages", List.of(
                    Map.of("role", "system", "content", systemPrompt == null ? "" : systemPrompt),
                    Map.of("role", "user", "content", userPrompt == null ? "" : userPrompt)
            ));
            payload.put("max_tokens", ep.maxTokens());
            // Meta Model API omits response_format strictly; fallback providers accept OpenAI-compatible payloads without forcing it.
            URI endpoint = URI.create(stripTrailingSlash(ep.baseUrl()) + "/chat/completions");
            HttpRequest req = HttpRequest.newBuilder(endpoint)
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + ep.apiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MiniJson.stringify(payload), StandardCharsets.UTF_8))
                    .build();
            try {
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    String content = MetaMuseLlmClient.extractAssistantContent(resp.body());
                    if (!content.isBlank()) {
                        return new MetaMuseLlmClient.CompletionResult(ep.providerName(), ep.model(), content, attempts);
                    }
                    lastError = new IOException(ep.providerName() + " returned empty content for " + ep.model());
                } else {
                    lastError = new IOException(ep.providerName() + " HTTP " + resp.statusCode() + " for " + ep.model());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(ep.providerName() + " request interrupted", e);
            } catch (IOException e) {
                lastError = new IOException(ep.providerName() + " error: "
                        + SecretRedactor.excerpt(SecretRedactor.redact(e.getMessage(), ep.apiKey()), 180), e);
            }
        }
        throw lastError != null ? lastError : new IOException("All configured LLM providers failed");
    }

    private static String nonBlank(Map<String, String> env, String key) {
        if (env == null) {
            return null;
        }
        String v = env.get(key);
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static String orDefault(String value, String fallback) {
        return value != null ? value : fallback;
    }

    private static String stripTrailingSlash(String url) {
        String out = url;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
