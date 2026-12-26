package com.example.tomato.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight OpenAI-compatible Chat Completions HTTP client supporting function/tool calling.
 */
@Component
public class OpenAiCompatibleLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient.class);

    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final Duration timeout;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public OpenAiCompatibleLlmClient(
            @Value("${ai.enabled:false}") boolean enabled,
            @Value("${ai.base-url:https://api.openai.com/v1}") String baseUrl,
            @Value("${ai.api-key:}") String apiKey,
            @Value("${ai.model:gpt-4o-mini}") String model,
            @Value("${ai.timeout-seconds:10}") long timeoutSeconds,
            ObjectMapper objectMapper) {
        this(enabled, baseUrl, apiKey, model, Duration.ofSeconds(Math.max(1L, timeoutSeconds)), objectMapper, null);
    }

    OpenAiCompatibleLlmClient(
            boolean enabled,
            String baseUrl,
            String apiKey,
            String model,
            Duration timeout,
            ObjectMapper objectMapper,
            HttpClient customHttpClient) {
        this.enabled = enabled;
        this.baseUrl = baseUrl != null ? baseUrl.trim() : "";
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.model = model != null ? model.trim() : "";
        this.timeout = timeout;
        this.objectMapper = objectMapper;
        this.httpClient = customHttpClient != null
                ? customHttpClient
                : HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    @Override
    public boolean isConfigured() {
        return enabled && !baseUrl.isEmpty() && !apiKey.isEmpty() && !model.isEmpty();
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public boolean hasApiKey() {
        return !apiKey.isEmpty();
    }

    @Override
    public LlmResponse chat(LlmRequest request) {
        if (!isConfigured()) {
            throw new AiProviderException("AI provider is disabled or not configured");
        }

        String endpoint = normalizeEndpoint(baseUrl);
        String bodyJson = serializeRequest(request);

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson))
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AiProviderException("AI provider request was interrupted", ex, 0, null, false, false);
        } catch (HttpTimeoutException ex) {
            log.warn("AI provider request timed out after {}s", timeout.toSeconds());
            throw new AiProviderException("AI provider request timed out", ex, 0, null, false, true);
        } catch (IOException ex) {
            log.warn("AI provider communication failure: {}", ex.getClass().getSimpleName());
            throw new AiProviderException("AI provider request failed", ex, 0, null, true, false);
        }

        int statusCode = response.statusCode();
        if (statusCode < 200 || statusCode >= 300) {
            Long retryAfterSeconds = parseRetryAfterSeconds(
                    response.headers().firstValue("Retry-After").orElse(null));
            if (statusCode == 429) {
                log.warn("AI provider rate limit or quota exceeded (HTTP 429, retry_after_s={})", retryAfterSeconds);
                throw new AiProviderException(
                        "AI provider rate limit or quota exceeded (HTTP 429)", null, 429, retryAfterSeconds, false, false);
            }
            if (statusCode == 401 || statusCode == 403) {
                log.warn("AI provider authentication/authorization failed (HTTP {})", statusCode);
                throw new AiProviderException(
                        "AI provider authentication failed (HTTP " + statusCode + ")", null, statusCode, null, false, false);
            }
            if (statusCode >= 500) {
                boolean retryable = statusCode == 502 || statusCode == 503 || statusCode == 504;
                log.warn("AI provider temporarily unavailable (HTTP {})", statusCode);
                throw new AiProviderException(
                        "AI provider temporarily unavailable (HTTP " + statusCode + ")", null, statusCode, retryAfterSeconds, retryable, false);
            }
            log.warn("AI provider returned non-success status code {}", statusCode);
            throw new AiProviderException(
                    "AI provider returned HTTP " + statusCode, null, statusCode, null, false, false);
        }

        return parseResponse(response.body());
    }

    static Long parseRetryAfterSeconds(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        String trimmed = headerValue.trim();
        try {
            long seconds = Long.parseLong(trimmed);
            return seconds > 0 ? Math.min(seconds, 300L) : null;
        } catch (NumberFormatException ignored) {
        }
        try {
            Instant retryInstant = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            long diff = Duration.between(Instant.now(), retryInstant).getSeconds();
            return diff > 0 ? Math.min(diff, 300L) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private String normalizeEndpoint(String rawBaseUrl) {
        String trimmed = rawBaseUrl.endsWith("/")
                ? rawBaseUrl.substring(0, rawBaseUrl.length() - 1)
                : rawBaseUrl;
        if (trimmed.endsWith("/chat/completions")) {
            return trimmed;
        }
        return trimmed + "/chat/completions";
    }

    private String serializeRequest(LlmRequest request) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("temperature", 0.1);
            payload.put("messages", request.messages().stream().map(this::toMessageMap).toList());
            if (request.tools() != null && !request.tools().isEmpty()) {
                payload.put("tools", request.tools().stream().map(this::toToolMap).toList());
                payload.put("tool_choice", "auto");
            }
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            throw new AiProviderException("Failed to serialize AI provider request", ex);
        }
    }

    private Map<String, Object> toMessageMap(LlmMessage message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("role", message.role());
        if (message.content() != null) {
            map.put("content", message.content());
        }
        if (message.toolCallId() != null) {
            map.put("tool_call_id", message.toolCallId());
        }
        if (message.extraContent() != null && !message.extraContent().isEmpty()) {
            map.put("extra_content", message.extraContent());
        }
        if (message.toolCalls() != null && !message.toolCalls().isEmpty()) {
            map.put("tool_calls", message.toolCalls().stream().map(tc -> {
                Map<String, Object> tcMap = new LinkedHashMap<>();
                tcMap.put("id", tc.id());
                tcMap.put("type", "function");
                tcMap.put("function", Map.of(
                        "name", tc.name(),
                        "arguments", tc.argumentsJson() != null ? tc.argumentsJson() : "{}"
                ));
                if (tc.extraContent() != null && !tc.extraContent().isEmpty()) {
                    tcMap.put("extra_content", tc.extraContent());
                }
                return tcMap;
            }).toList());
        }
        return map;
    }

    private Map<String, Object> toToolMap(LlmToolDefinition def) {
        return Map.of(
                "type", "function",
                "function", Map.of(
                        "name", def.name(),
                        "description", def.description(),
                        "parameters", def.parameters()
                )
        );
    }

    private LlmResponse parseResponse(String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new AiProviderException("AI provider returned no choices");
            }
            JsonNode first = choices.get(0);
            JsonNode message = first.path("message");
            String finishReason = first.path("finish_reason").isMissingNode() || first.path("finish_reason").isNull()
                    ? null : first.path("finish_reason").asString(null);
            String content = message.path("content").isNull() || message.path("content").isMissingNode()
                    ? null : message.path("content").asString(null);
            Map<String, Object> msgExtraContent = extractObjectMap(message.path("extra_content"));

            List<LlmToolCall> toolCalls = new ArrayList<>();
            JsonNode rawToolCalls = message.path("tool_calls");
            if (rawToolCalls.isArray()) {
                for (JsonNode tc : rawToolCalls) {
                    String id = tc.path("id").asString("");
                    JsonNode fn = tc.path("function");
                    String name = fn.path("name").asString("");
                    JsonNode argsNode = fn.path("arguments");
                    String argsJson = argsNode.isString() ? argsNode.asString("{}") : argsNode.toString();
                    Map<String, Object> tcExtraContent = extractObjectMap(tc.path("extra_content"));
                    if (!name.isBlank()) {
                        toolCalls.add(new LlmToolCall(
                                id.isBlank() ? "call_" + toolCalls.size() : id,
                                name,
                                argsJson,
                                tcExtraContent
                        ));
                    }
                }
            }

            return new LlmResponse(content, List.copyOf(toolCalls), finishReason, msgExtraContent);
        } catch (AiProviderException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AiProviderException("Failed to parse AI provider response", ex);
        }
    }

    private Map<String, Object> extractObjectMap(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isObject()) {
            return null;
        }
        return objectMapper.convertValue(node, new TypeReference<>() {});
    }
}
