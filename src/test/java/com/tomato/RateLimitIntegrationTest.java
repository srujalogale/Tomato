package com.tomato;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.common.config.RateLimitFilter;
import com.tomato.dispatch.DispatchJobRepository;
import com.tomato.dispatch.OfferRepository;
import com.tomato.order.OrderEventRepository;
import com.tomato.order.OrderRepository;
import com.tomato.payment.PaymentEventRepository;
import com.tomato.rider.RiderLocationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "app.rate-limit.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RateLimitIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RateLimitFilter rateLimitFilter;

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

    private User customer;
    private User restaurant;
    private User rider;

    @BeforeEach
    void setUp() {
        cleanAll();
        rateLimitFilter.reset();
        customer = userRepository.save(new User("RL Cust", "rl-cust@test.local", User.NO_PASSWORD_LOGIN, Role.CUSTOMER, null, 12.97, 77.59));
        restaurant = userRepository.save(new User("RL Rest", "rl-rest@test.local", User.NO_PASSWORD_LOGIN, Role.RESTAURANT, null, 12.97, 77.59));
        rider = userRepository.save(new User("RL Rider", "rl-rider@test.local", User.NO_PASSWORD_LOGIN, Role.RIDER, 2, 12.97, 77.59));
    }

    @AfterEach
    void tearDown() {
        rateLimitFilter.reset();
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
    void loginIsRateLimitedTo10PerMinutePerIp() throws Exception {
        String body = "{\"email\":\"nobody@example.com\",\"password\":\"Password123!\"}";
        for (int i = 0; i < 10; i++) {
            mockMvc.perform(post("/api/auth/login")
                            .header("X-Forwarded-For", "203.0.113.10")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isUnauthorized());
        }

        // 11th request from same IP -> 429 in standard error format
        mockMvc.perform(post("/api/auth/login")
                        .header("X-Forwarded-For", "203.0.113.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.error.message").isNotEmpty())
                .andExpect(jsonPath("$.error.details").isArray());

        // Different IP is NOT blocked
        mockMvc.perform(post("/api/auth/login")
                        .header("X-Forwarded-For", "203.0.113.11")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void supportAskIsRateLimitedTo10PerMinutePerIp() throws Exception {
        String token = "Bearer " + jwtService.generateToken(customer);
        String body = "{\"question\":\"where is my order?\"}";
        for (int i = 0; i < 10; i++) {
            mockMvc.perform(post("/api/support/ask")
                            .header("X-Forwarded-For", "203.0.113.20")
                            .header("Authorization", token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(post("/api/support/ask")
                        .header("X-Forwarded-For", "203.0.113.20")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.error.details").isArray());
    }

    @Test
    void threeHundredOrdersFromOneIpAcrossDifferentCustomersAllSucceed() throws Exception {
        String sameIp = "203.0.113.50";
        String body = "{\"restaurant_id\":" + restaurant.getId()
                + ",\"items\":[{\"name\":\"Tea\",\"quantity\":1,\"price\":20.00}]}";

        for (int i = 0; i < 300; i++) {
            User cust = userRepository.save(new User(
                    "Cust " + i,
                    "rl-batch-" + i + "@test.local",
                    User.NO_PASSWORD_LOGIN,
                    Role.CUSTOMER,
                    null,
                    12.97,
                    77.59
            ));
            String token = "Bearer " + jwtService.generateToken(cust);
            mockMvc.perform(post("/api/orders")
                            .header("X-Forwarded-For", sameIp)
                            .header("Authorization", token)
                            .header("Idempotency-Key", "rl-multi-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isCreated());
        }
    }

    @Test
    void singleCustomerSendingMoreThan600OrdersInAMinuteGets429() throws Exception {
        String token = "Bearer " + jwtService.generateToken(customer);
        String body = "{\"restaurant_id\":" + restaurant.getId()
                + ",\"items\":[{\"name\":\"Tea\",\"quantity\":1,\"price\":20.00}]}";

        for (int i = 0; i < 600; i++) {
            mockMvc.perform(post("/api/orders")
                            .header("X-Forwarded-For", "203.0.113.60")
                            .header("Authorization", token)
                            .header("Idempotency-Key", "rl-cust-" + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isCreated());
        }

        // 601st order from the same customer (even from a different IP!) -> 429 standard error
        mockMvc.perform(post("/api/orders")
                        .header("X-Forwarded-For", "203.0.113.61")
                        .header("Authorization", token)
                        .header("Idempotency-Key", "rl-cust-601")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.error.message").isNotEmpty())
                .andExpect(jsonPath("$.error.details").isArray());
    }

    @Test
    void locationAndWebhookAreNotRateLimited() throws Exception {
        String riderToken = "Bearer " + jwtService.generateToken(rider);
        for (int i = 0; i < 15; i++) {
            mockMvc.perform(post("/api/riders/" + rider.getId() + "/location")
                            .header("X-Forwarded-For", "203.0.113.40")
                            .header("Authorization", riderToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                    .andExpect(status().isOk());
        }

        for (int i = 0; i < 15; i++) {
            mockMvc.perform(post("/api/payments/webhook")
                            .header("X-Forwarded-For", "203.0.113.40")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isUnauthorized());
        }
    }
}
