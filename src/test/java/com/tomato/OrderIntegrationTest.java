package com.tomato;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.dispatch.DispatchJobRepository;
import com.tomato.dispatch.OfferRepository;
import com.tomato.order.*;
import com.tomato.payment.PaymentEventRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OrderIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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
    private DispatchJobRepository dispatchJobRepository;

    @Autowired
    private JwtService jwtService;

    private User customer;
    private User otherCustomer;
    private User restaurant;
    private User otherRestaurant;
    private User rider;
    private User otherRider;
    private User admin;

    @BeforeEach
    void setUp() {
        dispatchJobRepository.deleteAll();
        offerRepository.deleteAll();
        orderEventRepository.deleteAll();
        paymentEventRepository.deleteAll();
        orderRepository.deleteAll();
        userRepository.findAll().stream()
                .filter(u -> !"admin@tomato.test".equals(u.getEmail()))
                .forEach(userRepository::delete);

        admin = userRepository.findByEmail("admin@tomato.test").orElseThrow();
        customer = userRepository.save(new User("Customer A", "cust-a@order.test", User.NO_PASSWORD_LOGIN, Role.CUSTOMER, null, null, null));
        otherCustomer = userRepository.save(new User("Customer B", "cust-b@order.test", User.NO_PASSWORD_LOGIN, Role.CUSTOMER, null, null, null));
        restaurant = userRepository.save(new User("Rest A", "rest-a@order.test", User.NO_PASSWORD_LOGIN, Role.RESTAURANT, null, 12.97, 77.59));
        otherRestaurant = userRepository.save(new User("Rest B", "rest-b@order.test", User.NO_PASSWORD_LOGIN, Role.RESTAURANT, null, 12.98, 77.60));
        rider = userRepository.save(new User("Rider A", "rider-a@order.test", User.NO_PASSWORD_LOGIN, Role.RIDER, 2, 12.97, 77.59));
        otherRider = userRepository.save(new User("Rider B", "rider-b@order.test", User.NO_PASSWORD_LOGIN, Role.RIDER, 2, 12.98, 77.60));
    }

    @AfterEach
    void tearDown() {
        dispatchJobRepository.deleteAll();
        offerRepository.deleteAll();
        orderEventRepository.deleteAll();
        paymentEventRepository.deleteAll();
        orderRepository.deleteAll();
    }

    @Test
    void duplicateIdempotencyKeyReturnsSameOrderWithoutDuplicates() throws Exception {
        String body = orderBody(restaurant.getId());

        MvcResult first = mockMvc.perform(post("/api/orders")
                        .header("Authorization", bearer(customer))
                        .header("Idempotency-Key", "idem-key-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(350.00))
                .andExpect(jsonPath("$.payment_status").value("PENDING"))
                .andReturn();

        long firstId = extractId(first);

        MvcResult second = mockMvc.perform(post("/api/orders")
                        .header("Authorization", bearer(customer))
                        .header("Idempotency-Key", "idem-key-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(firstId))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(350.00))
                .andReturn();

        assertThat(extractId(second)).isEqualTo(firstId);
        assertThat(orderRepository.count()).isEqualTo(1);
    }

    @Test
    void parallelCreatesWithSameIdempotencyKeyCreateExactlyOneOrder() throws Exception {
        int threads = 10;
        String body = orderBody(restaurant.getId());
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MvcResult>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(post("/api/orders")
                                .header("Authorization", bearer(customer))
                                .header("Idempotency-Key", "parallel-key-999")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andReturn();
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();

        Set<Long> returnedIds = new HashSet<>();
        int createdCount = 0;
        for (Future<MvcResult> f : futures) {
            MvcResult res = f.get(10, TimeUnit.SECONDS);
            int code = res.getResponse().getStatus();
            assertThat(code).isIn(200, 201);
            if (code == 201) {
                createdCount++;
            }
            returnedIds.add(extractId(res));
        }
        executor.shutdownNow();

        assertThat(returnedIds).hasSize(1);
        assertThat(createdCount).isEqualTo(1);
        assertThat(orderRepository.count()).isEqualTo(1);
    }

    @Test
    void missingIdempotencyKeyReturns400StandardError() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", bearer(customer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody(restaurant.getId())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("MISSING_HEADER"))
                .andExpect(jsonPath("$.error.details").isArray());
    }

    @Test
    void getOrderEnforcesOwnerRestaurantAssignedRiderOrAdmin() throws Exception {
        long orderId = createOrder(customer, restaurant.getId(), "access-001");
        Order order = orderRepository.findById(orderId).orElseThrow();
        order.assignRider(rider.getId());
        orderRepository.save(order);

        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", bearer(customer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(350.00));

        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", bearer(restaurant)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", bearer(rider)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", bearer(admin)))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", bearer(otherCustomer)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", bearer(otherRestaurant)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", bearer(otherRider)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void fullLegalLifecycleRequiresPaymentBeforeAccepted() throws Exception {
        long orderId = createOrder(customer, restaurant.getId(), "flow-001");

        // Cannot accept before payment
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", bearer(restaurant))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_REQUIRED"));

        // Mark paid & assign rider
        Order order = orderRepository.findById(orderId).orElseThrow();
        order.markPaid();
        order.assignRider(rider.getId());
        orderRepository.save(order);

        moveStatus(orderId, restaurant, "ACCEPTED");
        moveStatus(orderId, restaurant, "READY");
        moveStatus(orderId, rider, "PICKED_UP");
        moveStatus(orderId, rider, "DELIVERED");

        assertThat(orderEventRepository.findByOrderIdOrderByCreatedAtAsc(orderId)).hasSize(5);
    }

    @Test
    void cancelAllowedOnlyFromPlacedOrAccepted() throws Exception {
        long placedId = createOrder(customer, restaurant.getId(), "cancel-placed");
        moveStatus(placedId, customer, "CANCELLED");

        long acceptedId = createOrder(customer, restaurant.getId(), "cancel-accepted");
        Order accepted = orderRepository.findById(acceptedId).orElseThrow();
        accepted.markPaid();
        orderRepository.save(accepted);
        moveStatus(acceptedId, restaurant, "ACCEPTED");
        moveStatus(acceptedId, customer, "CANCELLED");

        long readyId = createOrder(customer, restaurant.getId(), "cancel-ready");
        Order ready = orderRepository.findById(readyId).orElseThrow();
        ready.markPaid();
        ready.assignRider(rider.getId());
        orderRepository.save(ready);
        moveStatus(readyId, restaurant, "ACCEPTED");
        moveStatus(readyId, restaurant, "READY");

        mockMvc.perform(post("/api/orders/" + readyId + "/status")
                        .header("Authorization", bearer(customer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ILLEGAL_TRANSITION"));

        moveStatus(readyId, rider, "PICKED_UP");
        mockMvc.perform(post("/api/orders/" + readyId + "/status")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ILLEGAL_TRANSITION"));
    }

    @Test
    void illegalTransitionsReturn409StandardError() throws Exception {
        long orderId = createOrder(customer, restaurant.getId(), "illegal-001");

        // Skipping ACCEPTED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", bearer(restaurant))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ILLEGAL_TRANSITION"))
                .andExpect(jsonPath("$.error.details").isArray());

        // Skipping directly to DELIVERED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ILLEGAL_TRANSITION"));

        // Moving out of CANCELLED
        moveStatus(orderId, customer, "CANCELLED");
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ILLEGAL_TRANSITION"));
    }

    @Test
    void roleChecksEnforcedOnCreateAndTransitions() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", bearer(restaurant))
                        .header("Idempotency-Key", "rest-cant-create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody(restaurant.getId())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        long orderId = createOrder(customer, restaurant.getId(), "roles-001");
        Order order = orderRepository.findById(orderId).orElseThrow();
        order.markPaid();
        order.assignRider(rider.getId());
        orderRepository.save(order);

        // Customer and wrong restaurant cannot ACCEPT
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", bearer(customer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", bearer(otherRestaurant))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        moveStatus(orderId, restaurant, "ACCEPTED");
        moveStatus(orderId, restaurant, "READY");

        // Restaurant and unassigned rider cannot PICKED_UP
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", bearer(restaurant))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", bearer(otherRider))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    private long createOrder(User cust, Long restId, String idemKey) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/orders")
                        .header("Authorization", bearer(cust))
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody(restId)))
                .andExpect(status().isCreated())
                .andReturn();
        return extractId(result);
    }

    private void moveStatus(long orderId, User actor, String status) throws Exception {
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", bearer(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"" + status + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(status));
    }

    private String orderBody(Long restaurantId) {
        return """
                {
                  "restaurant_id": %d,
                  "items": [
                    { "name": "Margherita Pizza", "quantity": 1, "price": 250.00 },
                    { "name": "Garlic Bread", "quantity": 2, "price": 50.00 }
                  ],
                  "delivery_lat": 12.9750,
                  "delivery_lng": 77.6000
                }
                """.formatted(restaurantId);
    }

    private long extractId(MvcResult result) throws Exception {
        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        return root.get("id").asLong();
    }

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(user);
    }
}
