package com.tomato.payment;

import com.tomato.common.error.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.payment.dto.PaymentWebhookPayload;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

@Service
public class PaymentWebhookService {

    private static final String PAYMENT_SUCCEEDED = "payment.succeeded";

    private final WebhookSignatureVerifier verifier;
    private final PaymentEventRepository paymentEventRepository;
    private final OrderRepository orderRepository;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate newTx;

    public PaymentWebhookService(
            WebhookSignatureVerifier verifier,
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager
    ) {
        this.verifier = verifier;
        this.paymentEventRepository = paymentEventRepository;
        this.orderRepository = orderRepository;
        this.objectMapper = objectMapper;
        this.newTx = new TransactionTemplate(transactionManager);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Map<String, Object> handleWebhook(String signatureHeader, byte[] rawBody) {
        // 1. Verify HMAC-SHA256 signature and timestamp on the exact raw bytes BEFORE parsing JSON.
        verifier.verify(signatureHeader, rawBody);

        // 2. Parse and validate the payload.
        PaymentWebhookPayload payload = parsePayload(rawBody);
        validatePayload(payload);

        // 3. Process once; reject repeated event IDs (including parallel replays).
        if (!PAYMENT_SUCCEEDED.equals(payload.type())) {
            return Map.of(
                    "status", "ignored",
                    "event_id", payload.id(),
                    "reason", "unsupported_event_type"
            );
        }

        try {
            return newTx.execute(status -> {
                if (paymentEventRepository.existsByEventId(payload.id())) {
                    throw duplicateEvent();
                }

                Order order = orderRepository.findByIdForUpdate(payload.data().orderId())
                        .orElseThrow(() -> ApiException.notFound("Order not found"));

                if (payload.data().amount().compareTo(order.getTotal()) != 0) {
                    throw ApiException.badRequest(
                            "VALIDATION_ERROR",
                            "Payment amount does not match order total"
                    );
                }

                paymentEventRepository.saveAndFlush(new PaymentEvent(
                        payload.id(),
                        order.getId(),
                        payload.type(),
                        payload.data().amount()
                ));
                order.markPaid();
                orderRepository.save(order);

                return Map.of(
                        "status", "processed",
                        "event_id", payload.id(),
                        "order_id", order.getId(),
                        "payment_status", order.getPaymentStatus().name()
                );
            });
        } catch (DataIntegrityViolationException ex) {
            throw duplicateEvent();
        }
    }

    private ApiException duplicateEvent() {
        return new ApiException(HttpStatus.CONFLICT, "DUPLICATE_EVENT", "Event already processed");
    }

    private PaymentWebhookPayload parsePayload(byte[] rawBody) {
        try {
            return objectMapper.readValue(rawBody, PaymentWebhookPayload.class);
        } catch (JacksonException ex) {
            throw ApiException.badRequest("MALFORMED_JSON", "Webhook body is not valid JSON");
        }
    }

    private void validatePayload(PaymentWebhookPayload payload) {
        if (payload == null) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Webhook body is required");
        }
        if (payload.id() == null || payload.id().isBlank() || payload.id().length() > 128) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Event id is required (max 128 characters)");
        }
        if (payload.type() == null || payload.type().isBlank()) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Event type is required");
        }
        if (PAYMENT_SUCCEEDED.equals(payload.type())) {
            if (payload.data() == null) {
                throw ApiException.badRequest("VALIDATION_ERROR", "data is required");
            }
            if (payload.data().orderId() == null || payload.data().orderId() <= 0) {
                throw ApiException.badRequest("VALIDATION_ERROR", "data.order_id must be positive");
            }
            if (payload.data().amount() == null || payload.data().amount().signum() < 0) {
                throw ApiException.badRequest("VALIDATION_ERROR", "data.amount must be >= 0");
            }
        }
    }
}
