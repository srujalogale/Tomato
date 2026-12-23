package com.tomato.support;

import com.tomato.dispatch.Offer;
import com.tomato.dispatch.OfferRepository;
import com.tomato.dispatch.OfferStatus;
import com.tomato.order.*;
import com.tomato.rider.dto.RiderLocation;
import com.tomato.tracking.TrackingService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic read-only tools backed strictly by real MySQL and Redis data.
 * Both Gemini function calling and the rule-based fallback use these exact methods.
 */
@Component
public class SupportTools {

    public static final String TOOL_STATUS = "get_order_status";
    public static final String TOOL_RIDER_ETA = "get_rider_and_eta";
    public static final String TOOL_TIMELINE = "get_order_timeline";

    private static final long HIGH_ETA_DELAY_SECONDS = 600L; // 10 minutes

    private final OrderRepository orderRepository;
    private final OrderEventRepository orderEventRepository;
    private final OfferRepository offerRepository;
    private final TrackingService trackingService;

    public SupportTools(
            OrderRepository orderRepository,
            OrderEventRepository orderEventRepository,
            OfferRepository offerRepository,
            TrackingService trackingService
    ) {
        this.orderRepository = orderRepository;
        this.orderEventRepository = orderEventRepository;
        this.offerRepository = offerRepository;
        this.trackingService = trackingService;
    }

    public Map<String, Object> getOrderStatus(Order order) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_id", order.getId());
        out.put("status", order.getStatus().name());
        out.put("payment_status", order.getPaymentStatus().name());
        out.put("total", order.getTotal());
        out.put("created_at", order.getCreatedAt().toString());
        out.put("updated_at", order.getUpdatedAt().toString());
        return out;
    }

    public Map<String, Object> getRiderAndEta(Order order) {
        RiderLocation loc = trackingService.getRiderLocation(order);
        Long etaSeconds = trackingService.calculateEta(order, loc);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_id", order.getId());
        out.put("rider_id", order.getRiderId());
        if (loc != null) {
            Map<String, Object> locMap = new LinkedHashMap<>();
            locMap.put("lat", loc.lat());
            locMap.put("lng", loc.lng());
            out.put("rider_location", locMap);
        } else {
            out.put("rider_location", null);
        }
        out.put("eta_seconds", etaSeconds);
        return out;
    }

    public Map<String, Object> getOrderTimeline(Order order) {
        List<OrderEvent> events = orderEventRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        List<Offer> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        RiderLocation loc = trackingService.getRiderLocation(order);
        Long etaSeconds = trackingService.calculateEta(order, loc);
        DelayReason delayReason = classifyDelayReason(order, offers, etaSeconds);

        List<Map<String, Object>> eventList = new ArrayList<>();
        for (OrderEvent e : events) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("from_status", e.getFromStatus() != null ? e.getFromStatus().name() : null);
            item.put("to_status", e.getToStatus().name());
            item.put("actor_role", e.getActorRole().name());
            item.put("delay_reason", e.getDelayReason());
            item.put("at", e.getCreatedAt().toString());
            eventList.add(item);
        }

        List<Map<String, Object>> offerList = new ArrayList<>();
        for (Offer o : offers) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("offer_id", o.getId());
            item.put("rider_id", o.getRiderId());
            item.put("status", o.getStatus().name());
            item.put("expires_at", o.getExpiresAt().toString());
            offerList.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_id", order.getId());
        out.put("events", eventList);
        out.put("offers", offerList);
        out.put("delay_reason", delayReason.name());
        return out;
    }

    public DelayReason classifyDelayReason(Order order) {
        List<Offer> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        RiderLocation loc = trackingService.getRiderLocation(order);
        Long etaSeconds = trackingService.calculateEta(order, loc);
        return classifyDelayReason(order, offers, etaSeconds);
    }

    public DelayReason classifyDelayReason(Order order, List<Offer> offers, Long etaSeconds) {
        OrderStatus status = order.getStatus();
        if (status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED) {
            return DelayReason.UNKNOWN;
        }
        if (status == OrderStatus.PLACED && order.getPaymentStatus() == PaymentStatus.PENDING) {
            return DelayReason.PAYMENT_PENDING;
        }
        if (status == OrderStatus.PLACED || status == OrderStatus.ACCEPTED) {
            return DelayReason.RESTAURANT_DELAY;
        }
        if (status == OrderStatus.READY && order.getRiderId() == null) {
            boolean hasExpiredOffer = offers.stream().anyMatch(o -> o.getStatus() == OfferStatus.EXPIRED);
            return hasExpiredOffer ? DelayReason.OFFER_EXPIRED : DelayReason.NO_RIDER_AVAILABLE;
        }
        if ((status == OrderStatus.READY || status == OrderStatus.PICKED_UP) && order.getRiderId() != null) {
            if (etaSeconds != null && etaSeconds >= HIGH_ETA_DELAY_SECONDS) {
                return DelayReason.RIDER_DELAY;
            }
            return DelayReason.UNKNOWN;
        }
        return DelayReason.UNKNOWN;
    }

    public Map<String, Object> executeTool(String toolName, Order order) {
        return switch (toolName) {
            case TOOL_STATUS -> getOrderStatus(order);
            case TOOL_RIDER_ETA -> getRiderAndEta(order);
            case TOOL_TIMELINE -> getOrderTimeline(order);
            default -> Map.of("error", "unknown_tool");
        };
    }
}
