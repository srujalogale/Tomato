package com.tomato;

import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.rider.RiderLocationService;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "app.eval.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EvalEnabledIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RiderLocationService riderLocationService;

    @BeforeEach
    void cleanEvalUsers() {
        riderLocationService.clearAll();
        userRepository.findAll().stream()
                .filter(u -> u.getEmail().endsWith("@eval.local"))
                .forEach(userRepository::delete);
    }

    @Test
    void evalActorsCreatesActorsSavesNearCoordsSkipsBcryptAndIssuesWorkingJwts() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": 2,
                                  "restaurants": 1,
                                  "customers": 1,
                                  "near": { "lat": 12.9716, "lng": 77.5946 },
                                  "rider_capacity": 3
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(2)))
                .andExpect(jsonPath("$.restaurants", hasSize(1)))
                .andExpect(jsonPath("$.customers", hasSize(1)))
                .andExpect(jsonPath("$.riders[0].capacity").value(3))
                .andExpect(jsonPath("$.riders[0].token").isNotEmpty())
                .andExpect(jsonPath("$.restaurants[0].token").isNotEmpty())
                .andExpect(jsonPath("$.customers[0].token").isNotEmpty())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        long riderId = body.get("riders").get(0).get("id").asLong();
        String riderToken = body.get("riders").get(0).get("token").asString();
        long restaurantId = body.get("restaurants").get(0).get("id").asLong();
        String restaurantToken = body.get("restaurants").get(0).get("token").asString();
        long customerId = body.get("customers").get(0).get("id").asLong();
        String customerToken = body.get("customers").get(0).get("token").asString();

        // Check database state: sentinel password hash (no BCrypt), saved coordinates
        User rider = userRepository.findById(riderId).orElseThrow();
        User restaurant = userRepository.findById(restaurantId).orElseThrow();
        User customer = userRepository.findById(customerId).orElseThrow();

        assertThat(rider.getPasswordHash()).isEqualTo(User.NO_PASSWORD_LOGIN);
        assertThat(rider.getCapacity()).isEqualTo(3);
        assertThat(rider.getLat()).isEqualTo(12.9716);
        assertThat(rider.getLng()).isEqualTo(77.5946);
        assertThat(riderLocationService.findNearestOnlineRiders(12.9716, 77.5946, 5.0)).contains(riderId);

        assertThat(restaurant.getPasswordHash()).isEqualTo(User.NO_PASSWORD_LOGIN);
        assertThat(restaurant.getLat()).isEqualTo(12.9716);
        assertThat(restaurant.getLng()).isEqualTo(77.5946);

        assertThat(customer.getPasswordHash()).isEqualTo(User.NO_PASSWORD_LOGIN);
        assertThat(customer.getLat()).isEqualTo(12.9716);
        assertThat(customer.getLng()).isEqualTo(77.5946);

        // Eval actor cannot log in with a password (even with the sentinel itself)
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "!NO_PASSWORD_LOGIN!"
                                }
                                """.formatted(rider.getEmail())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        // Issued tokens work for /me and are blocked from /api/admin/ping
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("RIDER"));
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + restaurantToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("RESTAURANT"));
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("CUSTOMER"));

        mockMvc.perform(get("/api/admin/ping").header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void evalActorsValidatesInput() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": -1,
                                  "restaurants": 1,
                                  "customers": 1,
                                  "near": { "lat": 200.0, "lng": 77.5946 }
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.error.details").isArray());
    }
}
