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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Primary OpenAI-compatible client for DeepSeek Flash ({@code deepseek-flash} on
 * {@code https://api.deepseek.com/v1}). Resolves {@code DEEPSEEK_API_KEY}, supports
 * {@code OSM_DEEPSEEK_MODELS}/{@code OSM_DEEPSEEK_MODEL}/{@code DEEPSEEK_MODEL} overrides,
 * sends {@code max_tokens: 262144}, and strictly omits {@code response_format: json_object}.
 */
public final class DeepSeekFlashLlmClient {

    public static final String PROVIDER_NAME = "deepseek";
    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
    public static final String DEFAULT_MODEL = "deepseek-flash";
    public static final List<String> DEFAULT_MODEL_CHAIN = List.of("deepseek-flash");
    public static final int MAX_OUTPUT_TOKENS = 262_144;
    public static final String API_KEY_ENV = "DEEPSEEK_API_KEY";
    public static final String MODELS_ENV = "OSM_DEEPSEEK_MODELS";
    public static final String SINGLE_MODEL_ENV = "OSM_DEEPSEEK_MODEL";
    public static final String DIRECT_MODEL_ENV = "DEEPSEEK_MODEL";
    public static final String BASE_URL_ENV = "OSM_DEEPSEEK_BASE_URL";
    public static final String DIRECT_BASE_URL_ENV = "DEEPSEEK_BASE_URL";

    private final String baseUrl;
    private final List<String> modelChain;
    private final String apiKey;
    private final Duration timeout;
    private final HttpClient httpClient;

    public record CompletionResult(String provider, String model, String content, int attempts) {}

    public record ApiKeyResolution(String sourceEnv, String value) {}

    public DeepSeekFlashLlmClient(String baseUrl, List<String> modelChain, String apiKey, Duration timeout) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl must not be blank");
        }
        if (modelChain == null || modelChain.isEmpty()) {
            throw new IllegalArgumentException("modelChain must not be empty");
        }
        this.baseUrl = stripTrailingSlash(baseUrl.trim());
        this.modelChain = List.copyOf(modelChain);
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.timeout = timeout == null ? Duration.ofSeconds(60) : timeout;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public static DeepSeekFlashLlmClient fromEnv(Map<String, String> env, Duration timeout) {
        return new DeepSeekFlashLlmClient(
                resolveBaseUrl(env),
                resolveModelChain(env),
                resolveApiKey(env).map(ApiKeyResolution::value).orElse(""),
                timeout
        );
    }

    public static String resolveBaseUrl(Map<String, String> env) {
        String custom = nonBlank(env, BASE_URL_ENV);
        if (custom == null) {
            custom = nonBlank(env, DIRECT_BASE_URL_ENV);
        }
        return stripTrailingSlash(custom != null ? custom : DEFAULT_BASE_URL);
    }

    public static List<String> resolveModelChain(Map<String, String> env) {
        String raw = nonBlank(env, MODELS_ENV);
        if (raw == null) {
            raw = nonBlank(env, SINGLE_MODEL_ENV);
        }
        if (raw == null) {
            raw = nonBlank(env, DIRECT_MODEL_ENV);
        }
        if (raw == null) {
            return DEFAULT_MODEL_CHAIN;
        }
        List<String> parsed = Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        return parsed.isEmpty() ? DEFAULT_MODEL_CHAIN : parsed;
    }

    public static Optional<ApiKeyResolution> resolveApiKey(Map<String, String> env) {
        String key = nonBlank(env, API_KEY_ENV);
        if (key != null) {
            return Optional.of(new ApiKeyResolution(API_KEY_ENV, key));
        }
        return Optional.empty();
    }

    public static Map<String, Object> readiness(Map<String, String> env) {
        Optional<ApiKeyResolution> resolved = resolveApiKey(env);
        List<String> chain = resolveModelChain(env);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("provider", PROVIDER_NAME);
        info.put("base_url", resolveBaseUrl(env));
        info.put("default_model", chain.getFirst());
        info.put("model_chain", chain);
        info.put("max_output_tokens", MAX_OUTPUT_TOKENS);
        info.put("omit_json_object_response_format", true);
        info.put("api_key_present", resolved.isPresent());
        info.put("api_key_source", resolved.map(ApiKeyResolution::sourceEnv).orElse("none"));
        return info;
    }

    public static Map<String, Object> buildChatCompletionsPayload(
            String model,
            String systemPrompt,
            String userPrompt
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt == null ? "" : systemPrompt),
                Map.of("role", "user", "content", userPrompt == null ? "" : userPrompt)
        ));
        payload.put("max_tokens", MAX_OUTPUT_TOKENS);
        return payload;
    }

    public CompletionResult complete(String systemPrompt, String userPrompt) throws IOException {
        if (apiKey.isEmpty()) {
            throw new IllegalStateException("Missing DeepSeek API key: configure " + API_KEY_ENV);
        }
        URI endpoint = URI.create(baseUrl + "/chat/completions");
        IOException lastError = null;
        int attempts = 0;

        for (String model : modelChain) {
            attempts++;
            String body = MiniJson.stringify(buildChatCompletionsPayload(model, systemPrompt, userPrompt));
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            try {
                HttpResponse<String> response = httpClient.send(
                        request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    String content = extractAssistantContent(response.body());
                    if (!content.isBlank()) {
                        return new CompletionResult(PROVIDER_NAME, model, content, attempts);
                    }
                    lastError = new IOException("DeepSeek API returned empty content for model " + model);
                } else {
                    lastError = new IOException("DeepSeek API HTTP " + status + " for model " + model);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("DeepSeek API request interrupted for model " + model, e);
            } catch (IOException e) {
                lastError = new IOException("DeepSeek API transport error for model " + model
                        + ": " + SecretRedactor.excerpt(SecretRedactor.redact(e.getMessage(), apiKey), 180), e);
            }
        }
        throw lastError != null ? lastError : new IOException("DeepSeek API failed with no models attempted");
    }

    static String extractAssistantContent(String responseBody) {
        Map<String, Object> root = MiniJson.parseObject(responseBody);
        List<Object> choices = MiniJson.asList(root.get("choices"));
        if (choices.isEmpty()) {
            return "";
        }
        Map<String, Object> first = MiniJson.asObject(choices.getFirst());
        Map<String, Object> message = MiniJson.asObject(first.get("message"));
        return MiniJson.asString(message.get("content"), "");
    }

    private static String nonBlank(Map<String, String> env, String key) {
        if (env == null) {
            return null;
        }
        String value = env.get(key);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String stripTrailingSlash(String url) {
        String out = url;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
