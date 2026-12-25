package com.tomato;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.order.*;
import com.tomato.payment.PaymentEventRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PaymentWebhookIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderEventRepository orderEventRepository;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private JwtService jwtService;

    @Value("${app.webhook.secret}")
    private String webhookSecret;

    private User restaurant;
    private Order order;

    @BeforeEach
    void setUp() {
        orderEventRepository.deleteAll();
        paymentEventRepository.deleteAll();
        orderRepository.deleteAll();
        userRepository.findAll().stream()
                .filter(u -> !"admin@tomato.test".equals(u.getEmail()))
                .forEach(userRepository::delete);

        User customer = userRepository.save(new User("Pay Cust", "pay-cust@test.local", User.NO_PASSWORD_LOGIN, Role.CUSTOMER, null, null, null));
        restaurant = userRepository.save(new User("Pay Rest", "pay-rest@test.local", User.NO_PASSWORD_LOGIN, Role.RESTAURANT, null, 12.97, 77.59));
        order = orderRepository.save(new Order(
                customer.getId(),
                restaurant.getId(),
                "pay-order-001",
                new BigDecimal("250.00"),
                "[{\"name\":\"Pizza\",\"quantity\":1,\"price\":250.00}]",
                12.97,
                77.60
        ));
    }

    @AfterEach
    void tearDown() {
        orderEventRepository.deleteAll();
        paymentEventRepository.deleteAll();
        orderRepository.deleteAll();
    }

    @Test
    void validWebhookMarksOrderPaidAndAllowsAcceptedTransition() throws Exception {
        String rawBody = "{\"id\":\"evt_valid_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":" + order.getId() + ",\"amount\":250.00}}";
        String sig = sign(rawBody, Instant.now().getEpochSecond());

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"))
                .andExpect(jsonPath("$.payment_status").value("PAID"));

        Order updated = orderRepository.findById(order.getId()).orElseThrow();
        assertThat(updated.getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(updated.getPaidAt()).isNotNull();

        // Restaurant can now move order to ACCEPTED
        mockMvc.perform(post("/api/orders/" + order.getId() + "/status")
                        .header("Authorization", "Bearer " + jwtService.generateToken(restaurant))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }

    @Test
    void forgedSignatureReturns401AndOrderStaysPending() throws Exception {
        String rawBody = "{\"id\":\"evt_forged_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":" + order.getId() + ",\"amount\":250.00}}";
        long now = Instant.now().getEpochSecond();
        String forgedSig = "t=" + now + ",v1=" + "0".repeat(64);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", forgedSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"))
                .andExpect(jsonPath("$.error.details").isArray());

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(paymentEventRepository.count()).isZero();
    }

    @Test
    void tamperedRawBodyFailsSignatureVerification() throws Exception {
        String signedBody = "{\"id\":\"evt_tamper_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":" + order.getId() + ",\"amount\":250.00}}";
        // Same JSON meaning, extra whitespace -> raw body bytes differ!
        String sentBody = "{ \"id\":\"evt_tamper_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":" + order.getId() + ",\"amount\":250.00}}";
        String sig = sign(signedBody, Instant.now().getEpochSecond());

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sentBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void oldAndFutureTimestampsAreRejected() throws Exception {
        String rawBody = "{\"id\":\"evt_old_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":" + order.getId() + ",\"amount\":250.00}}";
        String oldSig = sign(rawBody, Instant.now().getEpochSecond() - 360);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", oldSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("TIMESTAMP_EXPIRED"));

        String futureSig = sign(rawBody, Instant.now().getEpochSecond() + 360);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", futureSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("TIMESTAMP_EXPIRED"));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void replayedEventIdIsIgnoredAndProcessedOnce() throws Exception {
        String rawBody = "{\"id\":\"evt_replay_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":" + order.getId() + ",\"amount\":250.00}}";
        String sig = sign(rawBody, Instant.now().getEpochSecond());

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("DUPLICATE_EVENT"))
                .andExpect(jsonPath("$.error.message").value("Event already processed"));

        assertThat(paymentEventRepository.count()).isEqualTo(1);
    }

    @Test
    void missingSignatureReturns401() throws Exception {
        String rawBody = "{\"id\":\"evt_nosig_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":" + order.getId() + ",\"amount\":250.00}}";

        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));
    }

    @Test
    void amountMismatchReturns400AndOrderStaysPending() throws Exception {
        String rawBody = "{\"id\":\"evt_bad_amt\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":" + order.getId() + ",\"amount\":10.00}}";
        String sig = sign(rawBody, Instant.now().getEpochSecond());

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

        assertThat(orderRepository.findById(order.getId()).orElseThrow().getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(paymentEventRepository.count()).isZero();
    }

    private String sign(String rawBody, long timestamp) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + "." + rawBody).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal());
    }
}
