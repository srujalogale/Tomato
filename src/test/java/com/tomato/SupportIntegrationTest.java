package com.tomato;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.dispatch.DispatchJobRepository;
import com.tomato.dispatch.Offer;
import com.tomato.dispatch.OfferRepository;
import com.tomato.order.*;
import com.tomato.payment.PaymentEventRepository;
import com.tomato.rider.RiderLocationService;
import com.tomato.support.DelayReason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsStringIgnoringCase;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SupportIntegrationTest {

    private static final double REST_LAT = 12.9716;
    private static final double REST_LNG = 77.5946;
    private static final double CUST_LAT = 12.9750;
    private static final double CUST_LNG = 77.5950;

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
    private OfferRepository offerRepository;

    @Autowired
    private DispatchJobRepository jobRepository;

    @Autowired
    private RiderLocationService locationService;

    @Autowired
    private JwtService jwtService;

    private User admin;
    private User customer;
    private User otherCustomer;
    private User restaurant;
    private User rider;

    @BeforeEach
    void setUp() {
        cleanAll();
        admin = userRepository.findByEmail("admin@tomato.test").orElseThrow();
        customer = userRepository.save(new User("Sup Cust", "cust@support.test", User.NO_PASSWORD_LOGIN, Role.CUSTOMER, null, CUST_LAT, CUST_LNG));
        otherCustomer = userRepository.save(new User("Other Cust", "other@support.test", User.NO_PASSWORD_LOGIN, Role.CUSTOMER, null, CUST_LAT, CUST_LNG));
        restaurant = userRepository.save(new User("Sup Rest", "rest@support.test", User.NO_PASSWORD_LOGIN, Role.RESTAURANT, null, REST_LAT, REST_LNG));
        rider = userRepository.save(new User("Sup Rider", "rider@support.test", User.NO_PASSWORD_LOGIN, Role.RIDER, 2, null, null));
    }

    @AfterEach
    void tearDown() {
        cleanAll();
    }

    private void cleanAll() {
        locationService.clearAll();
        jobRepository.deleteAll();
        offerRepository.deleteAll();
        orderEventRepository.deleteAll();
        paymentEventRepository.deleteAll();
        orderRepository.deleteAll();
        userRepository.findAll().stream()
                .filter(u -> !"admin@tomato.test".equals(u.getEmail()))
                .forEach(userRepository::delete);
    }

    @Test
    void whereIsMyOrderReturnsRealStatusRiderAndEtaViaFallback() throws Exception {
        locationService.updateLocation(rider.getId(), REST_LAT + 0.01, REST_LNG);
        Order order = new Order(customer.getId(), restaurant.getId(), "sup-where-1", new BigDecimal("200.00"), "[]", CUST_LAT, CUST_LNG);
        order.markPaid();
        order.transitionTo(OrderStatus.ACCEPTED);
        order.transitionTo(OrderStatus.READY);
        order.assignRider(rider.getId());
        order = orderRepository.saveAndFlush(order);

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", bearer(customer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"where is my order?\",\"order_id\":" + order.getId() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("fallback"))
                .andExpect(jsonPath("$.data.status").value("READY"))
                .andExpect(jsonPath("$.data.rider_id").value(rider.getId()))
                .andExpect(jsonPath("$.data.eta_seconds").isNumber())
                .andExpect(jsonPath("$.answer", containsStringIgnoringCase("READY")))
                .andExpect(jsonPath("$.answer", containsStringIgnoringCase("Rider #" + rider.getId())));
    }

    @Test
    void delayReasonsAreClassifiedAndSavedOnOrderTimeline() throws Exception {
        // 1. PAYMENT_PENDING
        Order unpaid = saveOrder("sup-pay", false, OrderStatus.PLACED, null);
        askWhyLate(unpaid.getId(), customer, DelayReason.PAYMENT_PENDING, "payment");

        // 2. RESTAURANT_DELAY
        Order accepted = saveOrder("sup-rest", true, OrderStatus.ACCEPTED, null);
        askWhyLate(accepted.getId(), customer, DelayReason.RESTAURANT_DELAY, "restaurant");

        // 3. NO_RIDER_AVAILABLE
        Order noRider = saveOrder("sup-norider", true, OrderStatus.READY, null);
        askWhyLate(noRider.getId(), customer, DelayReason.NO_RIDER_AVAILABLE, "no rider");

        // 4. OFFER_EXPIRED
        Order expiredOrder = saveOrder("sup-expired", true, OrderStatus.READY, null);
        Offer expiredOffer = new Offer(expiredOrder.getId(), rider.getId(), Instant.now().minusSeconds(60));
        expiredOffer.expire();
        offerRepository.saveAndFlush(expiredOffer);
        askWhyLate(expiredOrder.getId(), customer, DelayReason.OFFER_EXPIRED, "expired");

        // 5. RIDER_DELAY (rider far away -> ~22 km -> ETA > 3000s)
        locationService.updateLocation(rider.getId(), CUST_LAT + 0.2, CUST_LNG);
        Order farRiderOrder = saveOrder("sup-farrider", true, OrderStatus.PICKED_UP, rider.getId());
        askWhyLate(farRiderOrder.getId(), customer, DelayReason.RIDER_DELAY, "far away");

        // 6. UNKNOWN (DELIVERED — no delay evidence)
        Order delivered = saveOrder("sup-delivered", true, OrderStatus.DELIVERED, rider.getId());
        askWhyLate(delivered.getId(), customer, DelayReason.UNKNOWN, "unknown");
    }

    @Test
    void noInventedStatusAcrossEveryOrderStatus() throws Exception {
        for (OrderStatus st : OrderStatus.values()) {
            Order order = saveOrder("sup-status-" + st.name(), st != OrderStatus.PLACED, st, null);
            String res = mockMvc.perform(post("/api/support/ask")
                            .header("Authorization", bearer(customer))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"what is my order status?\",\"order_id\":" + order.getId() + "}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value(st.name()))
                    .andExpect(jsonPath("$.answer", containsStringIgnoringCase(st.name())))
                    .andReturn().getResponse().getContentAsString();

            for (OrderStatus other : OrderStatus.values()) {
                if (other != st) {
                    assertThat(res).doesNotContain("is currently " + other.name());
                }
            }
        }
    }

    @Test
    void accessControlAllowsCustomerAndAdminAndRejectsOthers() throws Exception {
        Order order = saveOrder("sup-acl", true, OrderStatus.ACCEPTED, rider.getId());
        String body = "{\"question\":\"where is my order?\",\"order_id\":" + order.getId() + "}";

        mockMvc.perform(post("/api/support/ask").header("Authorization", bearer(customer))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/support/ask").header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/support/ask").header("Authorization", bearer(otherCustomer))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/support/ask").header("Authorization", bearer(restaurant))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/support/ask").header("Authorization", bearer(rider))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/support/ask").header("Authorization", bearer(customer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"where is my order?\",\"order_id\":9999999}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        // Missing order_id asks politely without inventing a status
        mockMvc.perform(post("/api/support/ask").header("Authorization", bearer(customer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"where is my order?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_id").isEmpty())
                .andExpect(jsonPath("$.delay_reason").value("UNKNOWN"));
    }

    private void askWhyLate(Long orderId, User actor, DelayReason expectedReason, String expectedWord) throws Exception {
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", bearer(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"why is it late?\",\"order_id\":" + orderId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_reason").value(expectedReason.name()))
                .andExpect(jsonPath("$.source").value("fallback"))
                .andExpect(jsonPath("$.answer", containsStringIgnoringCase(expectedWord)));

        List<OrderEvent> events = orderEventRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
        assertThat(events).anyMatch(e -> expectedReason.name().equals(e.getDelayReason()));
    }

    private Order saveOrder(String key, boolean paid, OrderStatus status, Long riderId) {
        Order order = new Order(customer.getId(), restaurant.getId(), key, new BigDecimal("150.00"), "[]", CUST_LAT, CUST_LNG);
        if (paid) {
            order.markPaid();
        }
        order.transitionTo(status);
        if (riderId != null) {
            order.assignRider(riderId);
        }
        return orderRepository.saveAndFlush(order);
    }

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(user);
    }
}
