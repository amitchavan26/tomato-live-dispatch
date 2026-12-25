package com.example.tomato.support;

import java.util.List;
import java.util.Map;

public interface LlmClient {

    boolean isConfigured();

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
            List<LlmToolCall> toolCalls
    ) {
        public static LlmMessage system(String content) {
            return new LlmMessage("system", content, null, null);
        }

        public static LlmMessage user(String content) {
            return new LlmMessage("user", content, null, null);
        }

        public static LlmMessage assistant(String content, List<LlmToolCall> toolCalls) {
            return new LlmMessage("assistant", content, null, toolCalls);
        }

        public static LlmMessage toolResult(String toolCallId, String content) {
            return new LlmMessage("tool", content, toolCallId, null);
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
            String argumentsJson
    ) {
    }

    record LlmResponse(
            String content,
            List<LlmToolCall> toolCalls,
            String finishReason
    ) {
        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }
}
