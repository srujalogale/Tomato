package com.tomato;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.dispatch.*;
import com.tomato.order.*;
import com.tomato.payment.PaymentEventRepository;
import com.tomato.rider.RiderLocationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DispatchIntegrationTest {

    private static final double REST_LAT = 12.9716;
    private static final double REST_LNG = 77.5946;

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
    private DispatchService dispatchService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private User customer;
    private User restaurant;

    @BeforeEach
    void setUp() {
        cleanAll();
        customer = userRepository.save(new User("Cust", "cust@dispatch.test", User.NO_PASSWORD_LOGIN, Role.CUSTOMER, null, null, null));
        restaurant = userRepository.save(new User("Rest", "rest@dispatch.test", User.NO_PASSWORD_LOGIN, Role.RESTAURANT, null, REST_LAT, REST_LNG));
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
    void locationEndpointWritesToRedisAndRejectsMismatchedToken() throws Exception {
        User riderA = createRider("ra@dispatch.test", 2);
        User riderB = createRider("rb@dispatch.test", 2);

        // Wrong rider token -> 403
        mockMvc.perform(post("/api/riders/" + riderA.getId() + "/location")
                        .header("Authorization", bearer(riderB))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9720,\"lng\":77.5950}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        // Matching rider token -> 200 and stored in Redis GEO
        mockMvc.perform(post("/api/riders/" + riderA.getId() + "/location")
                        .header("Authorization", bearer(riderA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9720,\"lng\":77.5950}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rider_id").value(riderA.getId()));

        assertThat(locationService.findNearestOnlineRiders(REST_LAT, REST_LNG, 5.0))
                .containsExactly(riderA.getId());

        // MySQL users row was NOT modified by location ping
        User reloaded = userRepository.findById(riderA.getId()).orElseThrow();
        assertThat(reloaded.getLat()).isNull();
        assertThat(reloaded.getLng()).isNull();
    }

    @Test
    void twentyRidersAcceptSameOrderInParallelExactlyOneWins() throws Exception {
        Order order = createReadyOrder("race-order-1");
        List<User> riders = new ArrayList<>();
        List<Offer> offers = new ArrayList<>();

        Instant expiresAt = offerRepository.dbTimePlusSeconds(30).toInstant();
        for (int i = 0; i < 19; i++) {
            User r = createRider("r" + i + "@dispatch.test", 2);
            riders.add(r);
            Offer expired = new Offer(order.getId(), r.getId(), expiresAt);
            expired.expire();
            offers.add(offerRepository.saveAndFlush(expired));
        }
        User winnerRider = createRider("r19@dispatch.test", 2);
        riders.add(winnerRider);
        Offer openOffer = offerRepository.saveAndFlush(new Offer(order.getId(), winnerRider.getId(), expiresAt));
        offers.add(openOffer);

        // DB invariant: a second simultaneous OPEN offer for the same order is rejected.
        assertThatThrownBy(() -> offerRepository.saveAndFlush(new Offer(order.getId(), riders.get(0).getId(), expiresAt)))
                .isInstanceOf(DataIntegrityViolationException.class);

        // All 20 riders hit accept concurrently.
        ExecutorService executor = Executors.newFixedThreadPool(20);
        CountDownLatch ready = new CountDownLatch(20);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger expiredCount = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < 20; i++) {
            User r = riders.get(i);
            Offer o = offers.get(i);
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                MvcResult res = mockMvc.perform(post("/api/riders/" + r.getId() + "/offers/" + o.getId() + "/accept")
                                .header("Authorization", bearer(r)))
                        .andReturn();
                int code = res.getResponse().getStatus();
                if (code == 200) {
                    wins.incrementAndGet();
                } else if (code == 410) {
                    expiredCount.incrementAndGet();
                } else {
                    throw new AssertionError("Unexpected status: " + code + " body=" + res.getResponse().getContentAsString());
                }
                return null;
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        executor.shutdownNow();

        assertThat(wins.get()).isEqualTo(1);
        assertThat(expiredCount.get()).isEqualTo(19);
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getRiderId()).isEqualTo(winnerRider.getId());

        // Also test 20 parallel accepts on the same OPEN offer -> still strictly 1 win.
        Order order2 = createReadyOrder("race-same-offer");
        Offer singleOffer = offerRepository.saveAndFlush(new Offer(order2.getId(), winnerRider.getId(), offerRepository.dbTimePlusSeconds(30).toInstant()));
        ExecutorService exec2 = Executors.newFixedThreadPool(20);
        CountDownLatch ready2 = new CountDownLatch(20);
        CountDownLatch start2 = new CountDownLatch(1);
        AtomicInteger wins2 = new AtomicInteger();
        AtomicInteger conflict2 = new AtomicInteger();
        List<Future<?>> futures2 = new ArrayList<>();

        for (int i = 0; i < 20; i++) {
            futures2.add(exec2.submit(() -> {
                ready2.countDown();
                start2.await(5, TimeUnit.SECONDS);
                int code = mockMvc.perform(post("/api/riders/" + winnerRider.getId() + "/offers/" + singleOffer.getId() + "/accept")
                                .header("Authorization", bearer(winnerRider)))
                        .andReturn().getResponse().getStatus();
                if (code == 200) wins2.incrementAndGet();
                else if (code == 409) conflict2.incrementAndGet();
                else throw new AssertionError("Unexpected status: " + code);
                return null;
            }));
        }
        assertThat(ready2.await(5, TimeUnit.SECONDS)).isTrue();
        start2.countDown();
        for (Future<?> f : futures2) f.get(15, TimeUnit.SECONDS);
        exec2.shutdownNow();

        assertThat(wins2.get()).isEqualTo(1);
        assertThat(conflict2.get()).isEqualTo(19);
    }

    @Test
    void riderWithCapacity2Accepts5OffersInParallelExactly2Win() throws Exception {
        User rider = createRider("cap2@dispatch.test", 2);
        List<Offer> offers = new ArrayList<>();
        Instant expiresAt = offerRepository.dbTimePlusSeconds(30).toInstant();
        for (int i = 0; i < 5; i++) {
            Order order = createReadyOrder("cap-order-" + i);
            offers.add(offerRepository.saveAndFlush(new Offer(order.getId(), rider.getId(), expiresAt)));
        }

        ExecutorService executor = Executors.newFixedThreadPool(5);
        CountDownLatch ready = new CountDownLatch(5);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (Offer offer : offers) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                int code = mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + offer.getId() + "/accept")
                                .header("Authorization", bearer(rider)))
                        .andReturn().getResponse().getStatus();
                if (code == 200) {
                    wins.incrementAndGet();
                } else if (code == 409) {
                    rejected.incrementAndGet();
                } else {
                    throw new AssertionError("Unexpected status: " + code);
                }
                return null;
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        executor.shutdownNow();

        assertThat(wins.get()).isEqualTo(2);
        assertThat(rejected.get()).isEqualTo(3);
        assertThat(orderRepository.countActiveByRiderId(rider.getId())).isEqualTo(2);
    }

    @Test
    void acceptAfter30SecondsFailsEvenBeforeExpiryJobRuns() throws Exception {
        User rider1 = createRider("late1@dispatch.test", 2);
        User rider2 = createRider("late2@dispatch.test", 2);
        locationService.updateLocation(rider1.getId(), REST_LAT, REST_LNG);
        locationService.updateLocation(rider2.getId(), REST_LAT + 0.005, REST_LNG);

        Order order = createReadyOrder("late-order");
        dispatchService.enqueueDispatchJob(order.getId());
        assertThat(dispatchService.processNextJob()).isTrue();

        Offer offer = offerRepository.findOpenUnexpiredByRiderId(rider1.getId()).get(0);

        // Simulate 31 seconds passing in DB clock WITHOUT running expireOffers().
        jdbcTemplate.update(
                "UPDATE offers SET expires_at = DATE_SUB(NOW(6), INTERVAL 31 SECOND) WHERE id = ?",
                offer.getId()
        );

        // GET /offers hides expired offer
        mockMvc.perform(get("/api/riders/" + rider1.getId() + "/offers")
                        .header("Authorization", bearer(rider1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(0)));

        // Late accept fails with 410 even before expiry job runs
        mockMvc.perform(post("/api/riders/" + rider1.getId() + "/offers/" + offer.getId() + "/accept")
                        .header("Authorization", bearer(rider1)))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.error.code").value("OFFER_EXPIRED"));

        // Running expiry job marks it EXPIRED and dispatches to next rider
        assertThat(dispatchService.expireOffers()).isEqualTo(1);
        assertThat(dispatchService.processNextJob()).isTrue();

        mockMvc.perform(get("/api/riders/" + rider2.getId() + "/offers")
                        .header("Authorization", bearer(rider2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(1)))
                .andExpect(jsonPath("$.offers[0].order_id").value(order.getId()));
    }

    @Test
    void offlineRiderSilentFor60SecondsGetsNoOffer() throws Exception {
        User offlineRider = createRider("offline@dispatch.test", 2);
        User onlineRider = createRider("online@dispatch.test", 2);

        // Offline rider is closer, but last ping was 61 seconds ago.
        long sixtyOneSecondsAgo = Instant.now().toEpochMilli() - 61_000L;
        locationService.updateLocationAt(offlineRider.getId(), REST_LAT, REST_LNG, sixtyOneSecondsAgo);
        locationService.updateLocation(onlineRider.getId(), REST_LAT + 0.01, REST_LNG);

        Order order = createReadyOrder("offline-test");
        dispatchService.enqueueDispatchJob(order.getId());
        assertThat(dispatchService.processNextJob()).isTrue();

        assertThat(offerRepository.findOpenUnexpiredByRiderId(offlineRider.getId())).isEmpty();
        assertThat(offerRepository.findOpenUnexpiredByRiderId(onlineRider.getId())).hasSize(1);
    }

    @Test
    void nearestRiderIsOfferedFirstAndReadyEnqueuesJobWithoutInlineDispatch() throws Exception {
        User farRider = createRider("far@dispatch.test", 2);
        User nearRider = createRider("near@dispatch.test", 2);

        locationService.updateLocation(farRider.getId(), REST_LAT + 0.02, REST_LNG);    // ~2.2 km
        locationService.updateLocation(nearRider.getId(), REST_LAT + 0.002, REST_LNG);  // ~0.22 km

        Order order = new Order(customer.getId(), restaurant.getId(), "nearest-001", new BigDecimal("200.00"), "[]", 12.98, 77.60);
        order.markPaid();
        order.transitionTo(OrderStatus.ACCEPTED);
        order = orderRepository.saveAndFlush(order);

        // Move order to READY via HTTP endpoint
        mockMvc.perform(post("/api/orders/" + order.getId() + "/status")
                        .header("Authorization", bearer(restaurant))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        // Dispatch MUST NOT run inside the HTTP request: job queued, zero offers yet.
        assertThat(jobRepository.countByOrderIdAndStatus(order.getId(), DispatchJobStatus.PENDING)).isEqualTo(1);
        assertThat(offerRepository.count()).isZero();

        // Worker runs -> nearest rider gets offered first.
        assertThat(dispatchService.processNextJob()).isTrue();

        mockMvc.perform(get("/api/riders/" + nearRider.getId() + "/offers")
                        .header("Authorization", bearer(nearRider)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(1)))
                .andExpect(jsonPath("$.offers[0].offer_id").isNumber())
                .andExpect(jsonPath("$.offers[0].order_id").value(order.getId()));

        mockMvc.perform(get("/api/riders/" + farRider.getId() + "/offers")
                        .header("Authorization", bearer(farRider)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(0)));
    }

    @Test
    void orderWithNoRiderIsRetriedAndOfferedWhenRiderAppears() throws Exception {
        Order order = createReadyOrder("retry-order");
        dispatchService.enqueueDispatchJob(order.getId());

        // First attempt: no riders online -> job stays PENDING and attempts increments.
        assertThat(dispatchService.processNextJob()).isTrue();
        assertThat(offerRepository.count()).isZero();
        List<DispatchJob> jobs = jobRepository.findAll();
        assertThat(jobs).hasSize(1);
        assertThat(jobs.get(0).getStatus()).isEqualTo(DispatchJobStatus.PENDING);
        assertThat(jobs.get(0).getAttempts()).isEqualTo(1);

        // Rider appears via location ping.
        User rider = createRider("arriving@dispatch.test", 2);
        mockMvc.perform(post("/api/riders/" + rider.getId() + "/location")
                        .header("Authorization", bearer(rider))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":" + REST_LAT + ",\"lng\":" + REST_LNG + "}"))
                .andExpect(status().isOk());

        // Wait past retry-delay-seconds (1s in test profile) and run worker again.
        Thread.sleep(1150L);
        assertThat(dispatchService.processNextJob()).isTrue();

        assertThat(offerRepository.findOpenUnexpiredByRiderId(rider.getId())).hasSize(1);
        assertThat(jobRepository.findById(jobs.get(0).getId()).orElseThrow().getStatus()).isEqualTo(DispatchJobStatus.DONE);
    }

    @Test
    void concurrentAcceptAndExpiryDoNotDeadlockAndLeaveConsistentState() throws Exception {
        User rider = createRider("race-exp@dispatch.test", 5);
        int rounds = 20;
        ExecutorService executor = Executors.newFixedThreadPool(2);

        for (int i = 0; i < rounds; i++) {
            Order order = createReadyOrder("exp-race-" + i);
            Offer offer = offerRepository.saveAndFlush(
                    new Offer(order.getId(), rider.getId(), offerRepository.dbTimePlusSeconds(30).toInstant())
            );
            // Force DB expiry right before racing acceptOffer and expireOffers together.
            jdbcTemplate.update(
                    "UPDATE offers SET expires_at = DATE_SUB(NOW(6), INTERVAL 1 SECOND) WHERE id = ?",
                    offer.getId()
            );

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);

            Future<Integer> acceptFuture = executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + offer.getId() + "/accept")
                                .header("Authorization", bearer(rider)))
                        .andReturn().getResponse().getStatus();
            });

            Future<Integer> expireFuture = executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return dispatchService.expireOffers();
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int acceptStatus = acceptFuture.get(10, TimeUnit.SECONDS);
            int expiredCount = expireFuture.get(10, TimeUnit.SECONDS);

            // Must NEVER deadlock/500: late accept MUST return 410, and offer must end EXPIRED with order unassigned.
            assertThat(acceptStatus).isEqualTo(410);
            assertThat(expiredCount).isEqualTo(1);

            Offer finalOffer = offerRepository.findById(offer.getId()).orElseThrow();
            Order finalOrder = orderRepository.findById(order.getId()).orElseThrow();
            assertThat(finalOffer.getStatus()).isEqualTo(OfferStatus.EXPIRED);
            assertThat(finalOrder.getRiderId()).isNull();
            assertThat(jobRepository.countByOrderIdAndStatus(order.getId(), DispatchJobStatus.PENDING)).isEqualTo(1);
        }

        executor.shutdownNow();
    }

    @Test
    void concurrentAcceptAndExpiryOnSameActiveOfferExactlyOneWins() throws Exception {
        User rider = createRider("race-open-exp@dispatch.test", 20);
        int rounds = 10;
        ExecutorService executor = Executors.newFixedThreadPool(2);

        for (int i = 0; i < rounds; i++) {
            Order order = createReadyOrder("open-exp-race-" + i);
            Offer offer = offerRepository.saveAndFlush(
                    new Offer(order.getId(), rider.getId(), offerRepository.dbTimePlusSeconds(30).toInstant())
            );
            // Set expires_at to exact DB moment right before racing acceptOffer vs expireOffers.
            jdbcTemplate.update(
                    "UPDATE offers SET expires_at = DATE_ADD(NOW(6), INTERVAL 150000 MICROSECOND) WHERE id = ?",
                    offer.getId()
            );

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);

            Future<Integer> acceptFuture = executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(post("/api/riders/" + rider.getId() + "/offers/" + offer.getId() + "/accept")
                                .header("Authorization", bearer(rider)))
                        .andReturn().getResponse().getStatus();
            });

            Future<Integer> expireFuture = executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                Thread.sleep(160L);
                return dispatchService.expireOffers();
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int acceptStatus = acceptFuture.get(10, TimeUnit.SECONDS);
            int expiredCount = expireFuture.get(10, TimeUnit.SECONDS);

            Offer finalOffer = offerRepository.findById(offer.getId()).orElseThrow();
            Order finalOrder = orderRepository.findById(order.getId()).orElseThrow();

            if (acceptStatus == 200) {
                assertThat(expiredCount).isZero();
                assertThat(finalOffer.getStatus()).isEqualTo(OfferStatus.ACCEPTED);
                assertThat(finalOrder.getRiderId()).isEqualTo(rider.getId());
            } else {
                assertThat(acceptStatus).isEqualTo(410);
                assertThat(expiredCount).isEqualTo(1);
                assertThat(finalOffer.getStatus()).isEqualTo(OfferStatus.EXPIRED);
                assertThat(finalOrder.getRiderId()).isNull();
            }
        }

        executor.shutdownNow();
    }

    @Test
    void riderWithCapacity2IsNotFloodedWithMoreThan2OpenOffers() {
        User rider = createRider("no-flood@dispatch.test", 2);
        locationService.updateLocation(rider.getId(), REST_LAT, REST_LNG);

        for (int i = 0; i < 5; i++) {
            Order order = createReadyOrder("no-flood-" + i);
            dispatchService.enqueueDispatchJob(order.getId());
        }

        for (int i = 0; i < 5; i++) {
            dispatchService.processNextJob();
        }

        assertThat(offerRepository.findOpenUnexpiredByRiderId(rider.getId())).hasSize(2);
        assertThat(jobRepository.findAll().stream()
                .filter(j -> j.getStatus() == DispatchJobStatus.PENDING)
                .count()).isEqualTo(3);
    }

    private User createRider(String email, int capacity) {
        return userRepository.save(new User("Rider", email, User.NO_PASSWORD_LOGIN, Role.RIDER, capacity, null, null));
    }

    private Order createReadyOrder(String key) {
        Order order = new Order(customer.getId(), restaurant.getId(), key, new BigDecimal("100.00"), "[]", 12.98, 77.60);
        order.markPaid();
        order.transitionTo(OrderStatus.ACCEPTED);
        order.transitionTo(OrderStatus.READY);
        return orderRepository.saveAndFlush(order);
    }

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(user);
    }
}
