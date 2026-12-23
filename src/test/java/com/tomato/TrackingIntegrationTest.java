package com.tomato;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.dispatch.DispatchJobRepository;
import com.tomato.dispatch.OfferRepository;
import com.tomato.order.Order;
import com.tomato.order.OrderEventRepository;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import com.tomato.payment.PaymentEventRepository;
import com.tomato.rider.RiderLocationService;
import com.tomato.tracking.EtaCalculator;
import com.tomato.tracking.TrackingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class TrackingIntegrationTest {

    private static final double REST_LAT = 12.9716;
    private static final double REST_LNG = 77.5946;
    private static final double CUST_LAT = 12.9900;
    private static final double CUST_LNG = 77.6100;

    @LocalServerPort
    private int port;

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
    private DispatchJobRepository jobRepository;

    @Autowired
    private RiderLocationService locationService;

    @Autowired
    private TrackingService trackingService;

    @Autowired
    private JwtService jwtService;

    private HttpClient httpClient;
    private User customer;
    private User otherCustomer;
    private User restaurant;
    private User rider;
    private User otherRider;

    @BeforeEach
    void setUp() {
        cleanAll();
        httpClient = HttpClient.newHttpClient();
        customer = userRepository.save(new User("Cust Track", "cust@track.test", User.NO_PASSWORD_LOGIN, Role.CUSTOMER, null, CUST_LAT, CUST_LNG));
        otherCustomer = userRepository.save(new User("Other Cust", "other@track.test", User.NO_PASSWORD_LOGIN, Role.CUSTOMER, null, CUST_LAT, CUST_LNG));
        restaurant = userRepository.save(new User("Rest Track", "rest@track.test", User.NO_PASSWORD_LOGIN, Role.RESTAURANT, null, REST_LAT, REST_LNG));
        rider = userRepository.save(new User("Rider Track", "rider@track.test", User.NO_PASSWORD_LOGIN, Role.RIDER, 2, null, null));
        otherRider = userRepository.save(new User("Other Rider", "other-rider@track.test", User.NO_PASSWORD_LOGIN, Role.RIDER, 2, null, null));
    }

    @AfterEach
    void tearDown() {
        cleanAll();
    }

    private void cleanAll() {
        trackingService.clearAllSubscribers();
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
    void subscriberReceivesSnapshotStatusLocationAndEtaChangesOverSse() throws Exception {
        // Place rider ~2.2 km north of restaurant.
        double startLat = REST_LAT + 0.020;
        double startLng = REST_LNG;
        locationService.updateLocation(rider.getId(), startLat, startLng);

        Order order = new Order(customer.getId(), restaurant.getId(), "track-001", new BigDecimal("250.00"), "[]", CUST_LAT, CUST_LNG);
        order.markPaid();
        order.transitionTo(OrderStatus.ACCEPTED);
        order.transitionTo(OrderStatus.READY);
        order.assignRider(rider.getId());
        order = orderRepository.saveAndFlush(order);

        String customerToken = jwtService.generateToken(customer);
        HttpRequest sseReq = HttpRequest.newBuilder()
                .uri(URI.create(url("/api/orders/" + order.getId() + "/track?token=" + customerToken)))
                .header("Accept", "text/event-stream")
                .GET()
                .build();

        HttpResponse<InputStream> sseResp = httpClient.send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(sseResp.statusCode()).isEqualTo(200);
        assertThat(sseResp.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(sseResp.body(), StandardCharsets.UTF_8))) {
            // 1. Immediate snapshot event on connect
            SseEvent snapshot = readNextEvent(reader);
            assertThat(snapshot.name()).isEqualTo("snapshot");
            JsonNode snapData = objectMapper.readTree(snapshot.data());
            assertThat(snapData.get("status").asString()).isEqualTo("READY");
            assertThat(snapData.get("rider_location").get("lat").asDouble()).isCloseTo(startLat, org.assertj.core.data.Offset.offset(0.001));
            long initialEta = snapData.get("eta_seconds").asLong();
            assertThat(initialEta).isPositive();
            assertThat(trackingService.getSubscriberCount(order.getId())).isEqualTo(1);

            // 2. Rider pings closer to restaurant -> rider_location + lower eta
            double closerLat = REST_LAT + 0.005;
            postJson("/api/riders/" + rider.getId() + "/location", rider,
                    "{\"lat\":" + closerLat + ",\"lng\":" + REST_LNG + "}");

            SseEvent locEvent = readNextEvent(reader);
            assertThat(locEvent.name()).isEqualTo("rider_location");
            JsonNode locData = objectMapper.readTree(locEvent.data());
            assertThat(locData.get("lat").asDouble()).isCloseTo(closerLat, org.assertj.core.data.Offset.offset(0.0001));

            SseEvent etaEvent = readNextEvent(reader);
            assertThat(etaEvent.name()).isEqualTo("eta");
            long closerEta = objectMapper.readTree(etaEvent.data()).get("eta_seconds").asLong();
            assertThat(closerEta).isGreaterThanOrEqualTo(0).isLessThan(initialEta);

            // 3. Status moves to PICKED_UP -> status + eta (now rider -> customer delivery coords)
            postJson("/api/orders/" + order.getId() + "/status", rider, "{\"status\":\"PICKED_UP\"}");

            SseEvent statusEvent = readNextEvent(reader);
            assertThat(statusEvent.name()).isEqualTo("status");
            assertThat(objectMapper.readTree(statusEvent.data()).get("status").asString()).isEqualTo("PICKED_UP");

            SseEvent pickupEtaEvent = readNextEvent(reader);
            assertThat(pickupEtaEvent.name()).isEqualTo("eta");
            long pickupEta = objectMapper.readTree(pickupEtaEvent.data()).get("eta_seconds").asLong();
            long expectedPickupEta = EtaCalculator.estimateSeconds(
                    OrderStatus.PICKED_UP, closerLat, REST_LNG, REST_LAT, REST_LNG, CUST_LAT, CUST_LNG
            );
            assertThat(pickupEta).isEqualTo(expectedPickupEta).isGreaterThan(closerEta);

            // 4. Status moves to DELIVERED -> status + eta = 0
            postJson("/api/orders/" + order.getId() + "/status", rider, "{\"status\":\"DELIVERED\"}");

            SseEvent deliveredEvent = readNextEvent(reader);
            assertThat(deliveredEvent.name()).isEqualTo("status");
            assertThat(objectMapper.readTree(deliveredEvent.data()).get("status").asString()).isEqualTo("DELIVERED");

            SseEvent deliveredEta = readNextEvent(reader);
            assertThat(deliveredEta.name()).isEqualTo("eta");
            assertThat(objectMapper.readTree(deliveredEta.data()).get("eta_seconds").asLong()).isZero();
        }

        // Closing the stream and triggering a heartbeat/send cleans up the dead subscriber.
        long deadline = System.currentTimeMillis() + 3000;
        while (trackingService.getSubscriberCount(order.getId()) > 0 && System.currentTimeMillis() < deadline) {
            trackingService.sendHeartbeats();
            Thread.sleep(100);
        }
        assertThat(trackingService.getSubscriberCount(order.getId())).isZero();
    }

    @Test
    void unauthorizedAndForbiddenTrackRequestsAreRejected() throws Exception {
        Order order = orderRepository.saveAndFlush(new Order(
                customer.getId(), restaurant.getId(), "auth-track-001", new BigDecimal("100.00"), "[]", CUST_LAT, CUST_LNG
        ));

        // No token -> 401
        HttpResponse<String> noToken = httpClient.send(
                HttpRequest.newBuilder().uri(URI.create(url("/api/orders/" + order.getId() + "/track"))).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(noToken.statusCode()).isEqualTo(401);

        // Wrong customer with ?token= -> 403
        String otherCustToken = jwtService.generateToken(otherCustomer);
        HttpResponse<String> wrongCust = httpClient.send(
                HttpRequest.newBuilder().uri(URI.create(url("/api/orders/" + order.getId() + "/track?token=" + otherCustToken))).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(wrongCust.statusCode()).isEqualTo(403);

        // Unassigned rider with Authorization header -> 403
        HttpResponse<String> wrongRider = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url("/api/orders/" + order.getId() + "/track")))
                        .header("Authorization", "Bearer " + jwtService.generateToken(otherRider))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(wrongRider.statusCode()).isEqualTo(403);
    }

    @Test
    void getOrderIncludesRiderLocationAndEtaAndHandlesMissingCoords() throws Exception {
        // 1. Order with rider location and coords -> returns rider_location + eta_seconds
        locationService.updateLocation(rider.getId(), REST_LAT + 0.01, REST_LNG);
        Order order = new Order(customer.getId(), restaurant.getId(), "poll-001", new BigDecimal("150.00"), "[]", CUST_LAT, CUST_LNG);
        order.assignRider(rider.getId());
        order = orderRepository.saveAndFlush(order);

        HttpResponse<String> resp = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url("/api/orders/" + order.getId())))
                        .header("Authorization", "Bearer " + jwtService.generateToken(customer))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(resp.statusCode()).isEqualTo(200);
        JsonNode json = objectMapper.readTree(resp.body());
        assertThat(json.get("rider_location").get("lat").asDouble()).isCloseTo(REST_LAT + 0.01, org.assertj.core.data.Offset.offset(0.001));
        assertThat(json.get("eta_seconds").asLong()).isPositive();

        // 2. Order with missing coords and no rider -> eta_seconds is null (no crash)
        User restNoCoords = userRepository.save(new User("Rest No Coords", "nocoords@track.test", User.NO_PASSWORD_LOGIN, Role.RESTAURANT, null, null, null));
        Order bareOrder = orderRepository.saveAndFlush(new Order(
                customer.getId(), restNoCoords.getId(), "poll-null", new BigDecimal("50.00"), "[]", null, null
        ));
        HttpResponse<String> bareResp = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url("/api/orders/" + bareOrder.getId())))
                        .header("Authorization", "Bearer " + jwtService.generateToken(customer))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(bareResp.statusCode()).isEqualTo(200);
        JsonNode bareJson = objectMapper.readTree(bareResp.body());
        assertThat(bareJson.get("rider_location").isNull()).isTrue();
        assertThat(bareJson.get("eta_seconds").isNull()).isTrue();
    }

    @Test
    void orderWithoutDeliveryCoordsInheritsCustomerSavedLocation() throws Exception {
        String body = """
                {
                  "restaurant_id": %d,
                  "items": [{ "name": "Idli", "quantity": 2, "price": 40.00 }]
                }
                """.formatted(restaurant.getId());

        HttpResponse<String> resp = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url("/api/orders")))
                        .header("Authorization", "Bearer " + jwtService.generateToken(customer))
                        .header("Idempotency-Key", "inherit-loc-001")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(resp.statusCode()).isEqualTo(201);
        JsonNode json = objectMapper.readTree(resp.body());
        assertThat(json.get("delivery_lat").asDouble()).isEqualTo(CUST_LAT);
        assertThat(json.get("delivery_lng").asDouble()).isEqualTo(CUST_LNG);
    }

    @Test
    void closedSubscriberIsRemovedOnCompletion() {
        Order order = orderRepository.saveAndFlush(new Order(
                customer.getId(), restaurant.getId(), "cleanup-001", new BigDecimal("99.00"), "[]", CUST_LAT, CUST_LNG
        ));

        SseEmitter emitter = trackingService.subscribe(order.getId(), customer.getId(), Role.CUSTOMER);
        assertThat(trackingService.getSubscriberCount(order.getId())).isEqualTo(1);

        emitter.complete();
        trackingService.removeSubscriber(order.getId(), emitter);
        assertThat(trackingService.getSubscriberCount(order.getId())).isZero();
    }

    private void postJson(String path, User actor, String json) throws Exception {
        HttpResponse<String> resp = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url(path)))
                        .header("Authorization", "Bearer " + jwtService.generateToken(actor))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(resp.statusCode()).isBetween(200, 299);
    }

    private SseEvent readNextEvent(BufferedReader reader) throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            return single.submit(() -> {
                String eventName = "message";
                StringBuilder data = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        if (!data.isEmpty()) {
                            return new SseEvent(eventName, data.toString());
                        }
                        eventName = "message";
                        continue;
                    }
                    if (line.startsWith(":")) {
                        continue; // heartbeat comment
                    }
                    if (line.startsWith("event:")) {
                        eventName = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        if (!data.isEmpty()) {
                            data.append('\n');
                        }
                        data.append(line.substring(5).trim());
                    }
                }
                throw new IOException("SSE stream ended unexpectedly");
            }).get(5, TimeUnit.SECONDS);
        } finally {
            single.shutdownNow();
        }
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private record SseEvent(String name, String data) {
    }
}
