package com.example.tomato.support;

import com.example.tomato.common.ResourceNotFoundException;
import com.example.tomato.common.ServiceUnavailableException;
import com.example.tomato.order.Order;
import com.example.tomato.order.OrderRepository;
import com.example.tomato.order.OrderStatusHistory;
import com.example.tomato.order.OrderStatusHistoryRepository;
import com.example.tomato.rider.RiderLocationResponse;
import com.example.tomato.rider.RiderLocationService;
import com.example.tomato.tracking.EtaEstimate;
import com.example.tomato.tracking.EtaService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Read-only backend tools available to the AI support agent.
 * Every execution is strictly bound to the already authorized order ID.
 */
@Service
public class SupportToolExecutor {

    public static final String TOOL_GET_ORDER_STATUS = "get_order_status";
    public static final String TOOL_GET_RIDER_LOCATION = "get_rider_location";
    public static final String TOOL_GET_ORDER_ETA = "get_order_eta";
    public static final String TOOL_CLASSIFY_DELAY_REASON = "classify_delay_reason";

    private static final Set<String> ALLOWED_TOOLS = Set.of(
            TOOL_GET_ORDER_STATUS,
            TOOL_GET_RIDER_LOCATION,
            TOOL_GET_ORDER_ETA,
            TOOL_CLASSIFY_DELAY_REASON
    );

    private final OrderRepository orderRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final RiderLocationService riderLocationService;
    private final EtaService etaService;
    private final DelayClassificationService delayClassificationService;
    private final ObjectMapper objectMapper;

    public SupportToolExecutor(
            OrderRepository orderRepository,
            OrderStatusHistoryRepository historyRepository,
            RiderLocationService riderLocationService,
            EtaService etaService,
            DelayClassificationService delayClassificationService,
            ObjectMapper objectMapper) {
        this.orderRepository = orderRepository;
        this.historyRepository = historyRepository;
        this.riderLocationService = riderLocationService;
        this.etaService = etaService;
        this.delayClassificationService = delayClassificationService;
        this.objectMapper = objectMapper;
    }

    public List<LlmClient.LlmToolDefinition> getToolDefinitions() {
        Map<String, Object> orderIdSchema = Map.of(
                "type", "object",
                "properties", Map.of(
                        "order_id", Map.of(
                                "type", "string",
                                "description", "UUID of the customer's authorized order"
                        )
                ),
                "required", List.of("order_id")
        );
        return List.of(
                new LlmClient.LlmToolDefinition(
                        TOOL_GET_ORDER_STATUS,
                        "Retrieve the authoritative order status, payment status, rider assignment state, and status timestamps from PostgreSQL.",
                        orderIdSchema
                ),
                new LlmClient.LlmToolDefinition(
                        TOOL_GET_RIDER_LOCATION,
                        "Retrieve the assigned rider's latest location coordinates, online status, and last ping timestamp from Redis.",
                        orderIdSchema
                ),
                new LlmClient.LlmToolDefinition(
                        TOOL_GET_ORDER_ETA,
                        "Calculate the current straight-line estimated arrival time in minutes and explain if ETA is unavailable.",
                        orderIdSchema
                ),
                new LlmClient.LlmToolDefinition(
                        TOOL_CLASSIFY_DELAY_REASON,
                        "Determine the operational delay classification and supporting evidence for the order.",
                        orderIdSchema
                )
        );
    }

    @Transactional(readOnly = true)
    public ToolExecutionOutcome execute(UUID authorizedOrderId, String toolName, String argumentsJson) {
        if (toolName == null || !ALLOWED_TOOLS.contains(toolName)) {
            return new ToolExecutionOutcome(false, toolName, toJson(Map.of(
                    "error", "Unsupported or disallowed tool requested"
            )));
        }

        String validationError = validateAuthorizedOrderArgument(authorizedOrderId, argumentsJson);
        if (validationError != null) {
            return new ToolExecutionOutcome(false, toolName, toJson(Map.of("error", validationError)));
        }

        Order order = orderRepository.findByIdWithDetails(authorizedOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found"));

        Map<String, Object> payload = switch (toolName) {
            case TOOL_GET_ORDER_STATUS -> buildOrderStatusResult(order);
            case TOOL_GET_RIDER_LOCATION -> buildRiderLocationResult(order);
            case TOOL_GET_ORDER_ETA -> buildOrderEtaResult(order);
            case TOOL_CLASSIFY_DELAY_REASON -> buildDelayReasonResult(order);
            default -> Map.of("error", "Unsupported tool");
        };

        return new ToolExecutionOutcome(true, toolName, toJson(payload));
    }

    private String validateAuthorizedOrderArgument(UUID authorizedOrderId, String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> args = objectMapper.readValue(argumentsJson, new TypeReference<>() {});
            if (args == null) {
                return null;
            }
            Object rawOrderId = args.get("order_id");
            if (rawOrderId == null) {
                return null;
            }
            String supplied = rawOrderId.toString().trim();
            if (supplied.isEmpty()) {
                return null;
            }
            UUID parsed;
            try {
                parsed = UUID.fromString(supplied);
            } catch (IllegalArgumentException ex) {
                return "Invalid order_id UUID format in tool arguments";
            }
            if (!authorizedOrderId.equals(parsed)) {
                return "Access denied: tool execution is restricted strictly to the authorized order";
            }
            return null;
        } catch (Exception ex) {
            return "Malformed tool arguments JSON";
        }
    }

    private Map<String, Object> buildOrderStatusResult(Order order) {
        List<OrderStatusHistory> history = historyRepository.findByOrderOrderByCreatedAtAsc(order);
        List<Map<String, Object>> timeline = history.stream()
                .map(h -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("from_status", h.getFromStatus() != null ? h.getFromStatus().name() : null);
                    entry.put("to_status", h.getToStatus().name());
                    DelayClassificationService.sanitizeCustomerVisibleReason(h.getReason())
                            .ifPresent(r -> entry.put("reason", r));
                    entry.put("timestamp", h.getCreatedAt() != null ? h.getCreatedAt().toString() : null);
                    return entry;
                })
                .toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.getId().toString());
        result.put("status", order.getStatus().name());
        result.put("payment_status", order.getPaymentStatus().name());
        result.put("rider_assigned", order.getRider() != null);
        result.put("rider_id", order.getRider() != null ? order.getRider().getId().toString() : null);
        appendEtaFacts(result, order);
        if (order.getStatus() == com.example.tomato.order.OrderStatus.CANCELLED) {
            result.put("cancellation_reason",
                    DelayClassificationService.findLatestCustomerVisibleCancelReason(history).orElse(null));
        }
        result.put("created_at", order.getCreatedAt() != null ? order.getCreatedAt().toString() : null);
        result.put("updated_at", order.getUpdatedAt() != null ? order.getUpdatedAt().toString() : null);
        result.put("status_history", timeline);
        return result;
    }

    private Map<String, Object> buildRiderLocationResult(Order order) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.getId().toString());
        result.put("status", order.getStatus().name());
        appendEtaFacts(result, order);
        if (order.getRider() == null) {
            result.put("rider_assigned", false);
            result.put("available", false);
            result.put("online", false);
            result.put("reason", "No rider assigned to this order yet");
            return result;
        }
        UUID riderId = order.getRider().getId();
        result.put("rider_assigned", true);
        result.put("rider_id", riderId.toString());
        try {
            Optional<RiderLocationResponse> location = riderLocationService.getLatestLocation(riderId);
            if (location.isEmpty()) {
                result.put("available", false);
                result.put("online", false);
                result.put("reason", "Rider location is currently unavailable or offline");
                return result;
            }
            RiderLocationResponse loc = location.get();
            result.put("available", true);
            result.put("online", loc.online());
            result.put("lat", loc.lat());
            result.put("lng", loc.lng());
            result.put("updated_at_epoch_ms", loc.updatedAtEpochMs());
            return result;
        } catch (ServiceUnavailableException ex) {
            result.put("available", false);
            result.put("online", false);
            result.put("reason", "Location service is temporarily unavailable");
            return result;
        }
    }

    private void appendEtaFacts(Map<String, Object> result, Order order) {
        EtaEstimate eta = etaService.calculateEta(order);
        result.put("eta_available", eta.available());
        result.put("eta_minutes", eta.etaMinutes());
        if (eta.reason() != null) {
            result.put("eta_reason", eta.reason());
        }
    }

    private Map<String, Object> buildOrderEtaResult(Order order) {
        EtaEstimate eta = etaService.calculateEta(order);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.getId().toString());
        result.put("status", order.getStatus().name());
        result.put("available", eta.available());
        result.put("eta_minutes", eta.etaMinutes());
        result.put("distance_km", eta.distanceKm());
        result.put("reason", eta.reason());
        return result;
    }

    private Map<String, Object> buildDelayReasonResult(Order order) {
        DelayClassificationResult classification = delayClassificationService.classify(order);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", classification.orderId().toString());
        result.put("order_status", classification.orderStatus().name());
        result.put("delay_reason", classification.delayReason().name());
        result.put("minutes_in_current_state", classification.minutesInCurrentState());
        result.put("delayed", classification.delayed());
        result.put("summary", classification.summary());
        if (classification.cancellationReason() != null) {
            result.put("cancellation_reason", classification.cancellationReason());
        }
        result.put("evidence", classification.evidence());
        result.put("evaluated_at", classification.evaluatedAt().toString());
        return result;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "{\"error\":\"Serialization failed\"}";
        }
    }

    public record ToolExecutionOutcome(boolean executed, String toolName, String jsonResult) {
    }
}
