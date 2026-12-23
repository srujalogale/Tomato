package com.tomato.support;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderEvent;
import com.tomato.order.OrderEventRepository;
import com.tomato.order.OrderRepository;
import com.tomato.support.dto.SupportAskRequest;
import com.tomato.support.dto.SupportAskResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class SupportService {

    private final OrderRepository orderRepository;
    private final OrderEventRepository orderEventRepository;
    private final SupportTools tools;
    private final GeminiSupportClient geminiClient;

    public SupportService(
            OrderRepository orderRepository,
            OrderEventRepository orderEventRepository,
            SupportTools tools,
            GeminiSupportClient geminiClient
    ) {
        this.orderRepository = orderRepository;
        this.orderEventRepository = orderEventRepository;
        this.tools = tools;
        this.geminiClient = geminiClient;
    }

    @Transactional
    public SupportAskResponse ask(SupportAskRequest request, Long actorId, Role actorRole) {
        if (request.orderId() == null) {
            return new SupportAskResponse(
                    null,
                    "Please provide an order_id so I can check your real order status.",
                    DelayReason.UNKNOWN,
                    List.of(),
                    "fallback",
                    Map.of()
            );
        }

        Order order = orderRepository.findById(request.orderId())
                .orElseThrow(() -> ApiException.notFound("Order not found"));

        boolean isOwner = actorRole == Role.CUSTOMER && order.getCustomerId().equals(actorId);
        if (!isOwner && actorRole != Role.ADMIN) {
            throw ApiException.forbidden("Only the order's customer or an ADMIN can ask support about this order");
        }

        // Always fetch authoritative tool outputs.
        Map<String, Object> statusData = tools.getOrderStatus(order);
        Map<String, Object> riderData = tools.getRiderAndEta(order);
        Map<String, Object> timelineData = tools.getOrderTimeline(order);
        DelayReason delayReason = DelayReason.valueOf((String) timelineData.get("delay_reason"));

        // Store the ops delay classification on the order's timeline.
        orderEventRepository.save(new OrderEvent(
                order.getId(),
                order.getStatus(),
                order.getStatus(),
                actorId,
                actorRole,
                delayReason.name(),
                "support_ask classification"
        ));

        Map<String, Object> summaryData = new LinkedHashMap<>();
        summaryData.put("status", statusData.get("status"));
        summaryData.put("payment_status", statusData.get("payment_status"));
        summaryData.put("rider_id", riderData.get("rider_id"));
        summaryData.put("rider_location", riderData.get("rider_location"));
        summaryData.put("eta_seconds", riderData.get("eta_seconds"));

        // Try Gemini first when configured; otherwise use deterministic rule-based answer.
        Optional<GeminiSupportClient.LlmReply> llmReply = geminiClient.answerWithTools(request.question(), order);
        if (llmReply.isPresent()) {
            return new SupportAskResponse(
                    order.getId(),
                    llmReply.get().answer(),
                    delayReason,
                    llmReply.get().toolsUsed(),
                    "gemini",
                    summaryData
            );
        }

        String ruleAnswer = buildRuleBasedAnswer(request.question(), order, statusData, riderData, delayReason);
        return new SupportAskResponse(
                order.getId(),
                ruleAnswer,
                delayReason,
                List.of(SupportTools.TOOL_STATUS, SupportTools.TOOL_RIDER_ETA, SupportTools.TOOL_TIMELINE),
                "fallback",
                summaryData
        );
    }

    private String buildRuleBasedAnswer(
            String question,
            Order order,
            Map<String, Object> statusData,
            Map<String, Object> riderData,
            DelayReason delayReason
    ) {
        String q = question.toLowerCase(Locale.ROOT);
        boolean isDelayQuestion = q.contains("late") || q.contains("delay") || q.contains("why")
                || q.contains("slow") || q.contains("long") || q.contains("stuck");

        String status = (String) statusData.get("status");
        Object riderId = riderData.get("rider_id");
        Long etaSeconds = riderData.get("eta_seconds") instanceof Number n ? n.longValue() : null;

        StringBuilder sb = new StringBuilder();
        sb.append("Order #").append(order.getId()).append(" is currently ").append(status).append(".");

        if (isDelayQuestion) {
            switch (delayReason) {
                case PAYMENT_PENDING -> sb.append(" It is waiting for payment confirmation before the restaurant can accept it.");
                case RESTAURANT_DELAY -> sb.append(" The restaurant has not marked the food ready yet.");
                case OFFER_EXPIRED -> sb.append(" A previous rider offer expired and the order is being re-offered to another rider.");
                case NO_RIDER_AVAILABLE -> sb.append(" No rider is free or has accepted the offer yet.");
                case RIDER_DELAY -> sb.append(" Rider #").append(riderId)
                        .append(" is assigned and still far away (ETA: ")
                        .append(formatEta(etaSeconds)).append(").");
                case UNKNOWN -> sb.append(" The delay reason is unknown from the available order data.");
            }
            return sb.toString();
        }

        if (riderId != null) {
            sb.append(" Rider #").append(riderId).append(" is assigned");
            if (etaSeconds != null) {
                sb.append(" with an estimated ETA of ").append(formatEta(etaSeconds)).append(".");
            } else {
                sb.append(", but live ETA is currently unavailable.");
            }
        } else {
            sb.append(" No rider is assigned yet.");
        }
        return sb.toString();
    }

    private String formatEta(Long etaSeconds) {
        if (etaSeconds == null) {
            return "unknown";
        }
        if (etaSeconds < 60) {
            return etaSeconds + " seconds";
        }
        long minutes = Math.round(etaSeconds / 60.0);
        return minutes + " min (" + etaSeconds + " seconds)";
    }
}
