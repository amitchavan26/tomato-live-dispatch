package com.example.tomato.support;

import com.example.tomato.auth.SecurityUtils;
import com.example.tomato.common.ForbiddenException;
import com.example.tomato.common.ResourceNotFoundException;
import com.example.tomato.order.Order;
import com.example.tomato.order.OrderRepository;
import com.example.tomato.order.OrderStatus;
import com.example.tomato.order.PaymentStatus;
import com.example.tomato.tracking.EtaEstimate;
import com.example.tomato.tracking.EtaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SupportService {

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);
    private static final int MAX_TOTAL_TOOL_CALLS = 8;

    private static final Pattern ETA_CLAIM_PATTERN = Pattern.compile(
            "(?i)\\b(?:arrive\\s+in|arriving\\s+in|eta\\s*(?:is|of|:)?|estimated\\s+(?:arrival|delivery|time)?\\s*(?:is|of|in)?|take\\s+(?:about|around|approximately)?|away\\s+in)\\b[^.\\n]{0,25}?\\b(\\d+)\\s*(?:min|minute|minutes)\\b");
    private static final Pattern FUTURE_ETA_ON_DELIVERED_PATTERN = Pattern.compile(
            "(?i)\\b(?:will\\s+arrive|arriving|eta|estimated\\s+arrival|estimated\\s+delivery)\\b[^.\\n]{0,25}?\\b[1-9]\\d*\\s*(?:min|minute|minutes)\\b");
    private static final Pattern DELIVERED_CLAIM_PATTERN = Pattern.compile(
            "(?i)\\b(has been delivered|was delivered|already delivered|order is delivered)\\b");
    private static final Pattern STILL_IN_TRANSIT_PATTERN = Pattern.compile(
            "(?i)\\b(will arrive in|estimated to arrive|on the way|waiting for pickup|being prepared|not yet delivered)\\b");
    private static final Pattern RIDER_EN_ROUTE_PATTERN = Pattern.compile(
            "(?i)\\b(rider has picked up|picked up your order|rider is on the way|rider is heading to you|rider is assigned)\\b");

    private final OrderRepository orderRepository;
    private final EtaService etaService;
    private final DelayClassificationService delayClassificationService;
    private final SupportToolExecutor toolExecutor;
    private final LlmClient llmClient;
    private final TransactionTemplate readOnlyTransactionTemplate;
    private final int maxToolIterations;

    @Autowired
    public SupportService(
            OrderRepository orderRepository,
            EtaService etaService,
            DelayClassificationService delayClassificationService,
            SupportToolExecutor toolExecutor,
            LlmClient llmClient,
            org.springframework.transaction.PlatformTransactionManager transactionManager,
            @Value("${ai.max-tool-iterations:4}") int maxToolIterations) {
        this.orderRepository = orderRepository;
        this.etaService = etaService;
        this.delayClassificationService = delayClassificationService;
        this.toolExecutor = toolExecutor;
        this.llmClient = llmClient;
        this.readOnlyTransactionTemplate = new TransactionTemplate(transactionManager);
        this.readOnlyTransactionTemplate.setReadOnly(true);
        this.maxToolIterations = Math.max(1, Math.min(maxToolIterations, 8));
    }

    public SupportAskResponse ask(SupportAskRequest request) {
        UUID orderId = request.orderId();
        String question = request.question().trim();

        // Authorization & initial snapshot happen in a quick read-only transaction before any external call.
        AuthoritativeOrderFacts initialFacts = loadAuthorizedOrderFacts(orderId);

        if (!llmClient.isConfigured()) {
            return buildFallbackResponse(orderId, question, initialFacts, List.of());
        }

        try {
            AiRunResult aiResult = executeToolCallingLoop(orderId, question);
            // Re-read authoritative backend facts so status/ETA/delay remain strictly ground-truth.
            AuthoritativeOrderFacts latestFacts = loadAuthorizedOrderFacts(orderId);

            if (aiResult.succeeded() && isAnswerGrounded(aiResult.answer(), question, latestFacts, aiResult.toolsUsed())) {
                return new SupportAskResponse(
                        orderId,
                        question,
                        aiResult.answer().trim(),
                        latestFacts.status(),
                        latestFacts.eta().etaMinutes(),
                        latestFacts.delay().delayReason(),
                        aiResult.toolsUsed(),
                        SupportResponseSource.AI_TOOL_CALLS
                );
            }

            log.info("Replacing ungrounded or incomplete AI support response for order {} with factual fallback", orderId);
            return buildFallbackResponse(orderId, question, latestFacts, aiResult.toolsUsed());
        } catch (AiProviderException ex) {
            log.warn("Falling back to deterministic support response for order {}: {}", orderId, ex.getMessage());
            AuthoritativeOrderFacts latestFacts = loadAuthorizedOrderFacts(orderId);
            return buildFallbackResponse(orderId, question, latestFacts, List.of());
        }
    }

    public DelayClassificationResult getDelayClassificationForAdmin(UUID orderId) {
        if (!SecurityUtils.isAdmin()) {
            throw new ForbiddenException("Only administrators can access operations delay diagnostics");
        }
        return readOnlyTransactionTemplate.execute(status -> {
            Order order = orderRepository.findByIdWithDetails(orderId)
                    .orElseThrow(() -> new ResourceNotFoundException("Order not found"));
            return delayClassificationService.classify(order);
        });
    }

    private AuthoritativeOrderFacts loadAuthorizedOrderFacts(UUID orderId) {
        return readOnlyTransactionTemplate.execute(status -> {
            Order order = orderRepository.findByIdWithDetails(orderId)
                    .orElseThrow(() -> new ResourceNotFoundException("Order not found"));
            SecurityUtils.requireCustomerOwnerOrAdmin(order);
            EtaEstimate eta = etaService.calculateEta(order);
            DelayClassificationResult delay = delayClassificationService.classify(order);
            return new AuthoritativeOrderFacts(
                    order.getId(),
                    order.getStatus(),
                    order.getPaymentStatus(),
                    order.getRider() != null,
                    eta,
                    delay
            );
        });
    }

    private AiRunResult executeToolCallingLoop(UUID orderId, String question) {
        List<LlmClient.LlmMessage> messages = new ArrayList<>();
        messages.add(LlmClient.LlmMessage.system(
                "You are Tomato Live customer support. Use the provided read-only tools to inspect the order "
                        + "before answering. Only state facts directly supported by tool outputs. "
                        + "Never invent ETA minutes, traffic, weather, restaurant incidents, or exact street addresses. "
                        + "If a question is unrelated to the customer's Tomato Live order, politely say you can help "
                        + "with order status, delivery ETA, and delays."));
        messages.add(LlmClient.LlmMessage.user(
                "Order ID: " + orderId + "\nCustomer question: " + question));

        List<LlmClient.LlmToolDefinition> tools = toolExecutor.getToolDefinitions();
        Set<String> toolsUsed = new LinkedHashSet<>();
        int totalToolCalls = 0;

        for (int iteration = 0; iteration < maxToolIterations; iteration++) {
            LlmClient.LlmResponse response = llmClient.chat(new LlmClient.LlmRequest(List.copyOf(messages), tools));
            if (!response.hasToolCalls()) {
                return new AiRunResult(true, response.content(), List.copyOf(toolsUsed));
            }

            if (totalToolCalls + response.toolCalls().size() > MAX_TOTAL_TOOL_CALLS) {
                log.warn("AI exceeded max allowed tool calls ({}) for order {}", MAX_TOTAL_TOOL_CALLS, orderId);
                return new AiRunResult(false, null, List.copyOf(toolsUsed));
            }

            messages.add(LlmClient.LlmMessage.assistant(
                    response.content(), response.toolCalls(), response.extraContent()));
            for (LlmClient.LlmToolCall call : response.toolCalls()) {
                totalToolCalls++;
                SupportToolExecutor.ToolExecutionOutcome outcome =
                        toolExecutor.execute(orderId, call.name(), call.argumentsJson());
                if (outcome.executed()) {
                    toolsUsed.add(outcome.toolName());
                }
                messages.add(LlmClient.LlmMessage.toolResult(call.id(), outcome.jsonResult()));
            }
        }

        return new AiRunResult(false, null, List.copyOf(toolsUsed));
    }

    private SupportAskResponse buildFallbackResponse(
            UUID orderId,
            String question,
            AuthoritativeOrderFacts facts,
            List<String> toolsUsed) {
        String answer = buildFactualAnswer(facts, question);
        return new SupportAskResponse(
                orderId,
                question,
                answer,
                facts.status(),
                facts.eta().etaMinutes(),
                facts.delay().delayReason(),
                toolsUsed,
                SupportResponseSource.FACTUAL_FALLBACK
        );
    }

    private String buildFactualAnswer(AuthoritativeOrderFacts facts, String question) {
        if (isClearlyOffTopic(question)) {
            return "I can help with your Tomato Live order status, delivery ETA, and any delays. "
                    + summarizeOrderFacts(facts);
        }
        return summarizeOrderFacts(facts);
    }

    private String summarizeOrderFacts(AuthoritativeOrderFacts facts) {
        DelayClassificationResult delay = facts.delay();
        EtaEstimate eta = facts.eta();

        return switch (facts.status()) {
            case PLACED -> facts.paymentStatus() == PaymentStatus.PENDING
                    ? "Your order is PLACED and waiting for payment confirmation before the restaurant can accept it."
                    : "Your order is PLACED and paid, and we are waiting for the restaurant to accept it. "
                      + delay.summary();

            case ACCEPTED -> delay.delayReason() == DelayReason.RESTAURANT_DELAY
                    ? "The restaurant has accepted your order and is preparing it, though preparation is taking longer than expected ("
                      + delay.minutesInCurrentState() + " minute(s) so far)."
                    : "The restaurant has accepted your order and is currently preparing it. Delivery ETA will be available once a rider is assigned.";

            case READY -> {
                if (!facts.riderAssigned()) {
                    if (delay.delayReason() == DelayReason.WAITING_FOR_RIDER_ACCEPTANCE) {
                        yield "Your order is READY at the restaurant, and a delivery offer has been sent to a nearby rider awaiting acceptance.";
                    }
                    if (delay.delayReason() == DelayReason.NO_AVAILABLE_RIDER) {
                        yield "Your order is READY at the restaurant, and we are currently waiting for an available nearby rider to assign.";
                    }
                    yield "Your order is READY at the restaurant and waiting for a rider to be assigned.";
                }
                if (delay.delayReason() == DelayReason.RIDER_OFFLINE) {
                    yield "Your order is READY and a rider is assigned, but the rider's live location is currently offline so ETA is unavailable.";
                }
                if (eta.available() && eta.etaMinutes() != null) {
                    yield "Your order is READY and a rider is assigned to pick it up. Estimated arrival is about "
                            + eta.etaMinutes() + " minute(s)"
                            + (delay.delayReason() == DelayReason.PICKUP_DELAY ? " (pickup is taking longer than expected)." : ".");
                }
                yield "Your order is READY and a rider is assigned, though live ETA is currently unavailable"
                        + (eta.reason() != null ? " (" + eta.reason() + ")." : ".");
            }

            case PICKED_UP -> {
                if (delay.delayReason() == DelayReason.RIDER_OFFLINE) {
                    yield "Your order has been picked up, but the rider's live location is currently offline so ETA is unavailable.";
                }
                if (eta.available() && eta.etaMinutes() != null) {
                    String prefix = delay.delayReason() == DelayReason.DELIVERY_DELAY
                            ? "Your order has been picked up and is taking longer than expected. "
                            : "Your order has been picked up and is on the way. ";
                    yield prefix + "Estimated arrival is about " + eta.etaMinutes() + " minute(s).";
                }
                yield "Your order has been picked up and is on the way, though live ETA is currently unavailable"
                        + (eta.reason() != null ? " (" + eta.reason() + ")." : ".");
            }

            case DELIVERED -> "Your order has already been delivered.";

            case CANCELLED -> "Your order has been cancelled, so no delivery or ETA applies.";
        };
    }

    private boolean isAnswerGrounded(
            String answer,
            String question,
            AuthoritativeOrderFacts facts,
            List<String> toolsUsed) {
        if (answer == null || answer.isBlank()) {
            return false;
        }
        if (toolsUsed.isEmpty() && !isClearlyOffTopic(question)) {
            return false;
        }

        if (facts.status() == OrderStatus.DELIVERED && STILL_IN_TRANSIT_PATTERN.matcher(answer).find()) {
            return false;
        }
        if (facts.status() == OrderStatus.CANCELLED && (STILL_IN_TRANSIT_PATTERN.matcher(answer).find()
                || DELIVERED_CLAIM_PATTERN.matcher(answer).find())) {
            return false;
        }
        if (facts.status() != OrderStatus.DELIVERED && DELIVERED_CLAIM_PATTERN.matcher(answer).find()) {
            return false;
        }
        if (!facts.riderAssigned() && RIDER_EN_ROUTE_PATTERN.matcher(answer).find()) {
            return false;
        }

        // Verify explicit OrderStatus token claims like "status is DELIVERED" or "currently PICKED_UP"
        for (OrderStatus candidate : OrderStatus.values()) {
            if (candidate != facts.status()) {
                Pattern wrongStatus = Pattern.compile(
                        "(?i)\\b(?:status\\s+is|currently|order\\s+is)\\s+" + candidate.name() + "\\b");
                if (wrongStatus.matcher(answer).find()) {
                    return false;
                }
            }
        }

        // Verify ETA numbers
        if (!facts.eta().available() || facts.eta().etaMinutes() == null) {
            if (ETA_CLAIM_PATTERN.matcher(answer).find()) {
                return false;
            }
        } else {
            Matcher matcher = ETA_CLAIM_PATTERN.matcher(answer);
            while (matcher.find()) {
                int claimedMinutes = Integer.parseInt(matcher.group(1));
                if (Math.abs(claimedMinutes - facts.eta().etaMinutes()) > 1) {
                    return false;
                }
            }
            if (facts.status() == OrderStatus.DELIVERED && FUTURE_ETA_ON_DELIVERED_PATTERN.matcher(answer).find()) {
                return false;
            }
        }

        return true;
    }

    private boolean isClearlyOffTopic(String question) {
        String lower = question.toLowerCase(Locale.ROOT);
        List<String> orderKeywords = List.of(
                "order", "delivery", "deliver", "eta", "rider", "driver", "food", "restaurant",
                "late", "delay", "status", "where", "when", "why", "cancel", "pay", "pickup", "pick up", "arrive"
        );
        return orderKeywords.stream().noneMatch(lower::contains);
    }

    private record AuthoritativeOrderFacts(
            UUID orderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            boolean riderAssigned,
            EtaEstimate eta,
            DelayClassificationResult delay
    ) {
    }

    private record AiRunResult(
            boolean succeeded,
            String answer,
            List<String> toolsUsed
    ) {
    }
}
