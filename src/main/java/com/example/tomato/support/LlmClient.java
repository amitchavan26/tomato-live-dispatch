package com.example.tomato.support;

import java.util.List;
import java.util.Map;

public interface LlmClient {

    boolean isConfigured();

    default boolean isEnabled() {
        return true;
    }

    default boolean hasApiKey() {
        return true;
    }

    LlmResponse chat(LlmRequest request);

    record LlmRequest(
            List<LlmMessage> messages,
            List<LlmToolDefinition> tools
    ) {
    }

    record LlmMessage(
            String role,
            String content,
            String toolCallId,
            List<LlmToolCall> toolCalls,
            Map<String, Object> extraContent
    ) {
        public LlmMessage(String role, String content, String toolCallId, List<LlmToolCall> toolCalls) {
            this(role, content, toolCallId, toolCalls, null);
        }

        public static LlmMessage system(String content) {
            return new LlmMessage("system", content, null, null, null);
        }

        public static LlmMessage user(String content) {
            return new LlmMessage("user", content, null, null, null);
        }

        public static LlmMessage assistant(String content, List<LlmToolCall> toolCalls) {
            return new LlmMessage("assistant", content, null, toolCalls, null);
        }

        public static LlmMessage assistant(
                String content,
                List<LlmToolCall> toolCalls,
                Map<String, Object> extraContent) {
            return new LlmMessage("assistant", content, null, toolCalls, extraContent);
        }

        public static LlmMessage toolResult(String toolCallId, String content) {
            return new LlmMessage("tool", content, toolCallId, null, null);
        }
    }

    record LlmToolDefinition(
            String name,
            String description,
            Map<String, Object> parameters
    ) {
    }

    record LlmToolCall(
            String id,
            String name,
            String argumentsJson,
            Map<String, Object> extraContent
    ) {
        public LlmToolCall(String id, String name, String argumentsJson) {
            this(id, name, argumentsJson, null);
        }
    }

    record LlmResponse(
            String content,
            List<LlmToolCall> toolCalls,
            String finishReason,
            Map<String, Object> extraContent
    ) {
        public LlmResponse(String content, List<LlmToolCall> toolCalls, String finishReason) {
            this(content, toolCalls, finishReason, null);
        }

        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }
}
