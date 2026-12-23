package com.example.tomato;

import com.example.tomato.auth.JwtService;
import com.example.tomato.auth.SecurityUtils;
import com.example.tomato.restaurant.Restaurant;
import com.example.tomato.restaurant.RestaurantRepository;
import com.example.tomato.rider.Rider;
import com.example.tomato.rider.RiderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@TestPropertySource(properties = "eval.mode=true")
@Transactional
class EvalEnabledIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    WebApplicationContext wac;

    @Autowired
    RiderRepository riderRepository;

    @Autowired
    RestaurantRepository restaurantRepository;

    MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void evalActors_createsPersistedActorsAndValidJwts() throws Exception {
        String body = """
                {"riders":2,"restaurants":1,"customers":1,"near":{"lat":18.5204,"lng":73.8567},"rider_capacity":2}
                """;

        String responseJson = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders.length()").value(2))
                .andExpect(jsonPath("$.riders[0].id").isNotEmpty())
                .andExpect(jsonPath("$.riders[0].token").isNotEmpty())
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andExpect(jsonPath("$.restaurants.length()").value(1))
                .andExpect(jsonPath("$.restaurants[0].id").isNotEmpty())
                .andExpect(jsonPath("$.restaurants[0].token").isNotEmpty())
                .andExpect(jsonPath("$.customers.length()").value(1))
                .andExpect(jsonPath("$.customers[0].id").isNotEmpty())
                .andExpect(jsonPath("$.customers[0].token").isNotEmpty())
                .andReturn().getResponse().getContentAsString();

        // Extract first rider id and token
        String riderId = responseJson.replaceAll(".*\"riders\":\\[\\{\"id\":\"([^\"]+)\".*", "$1");
        String riderToken = responseJson.replaceAll(".*\"riders\":\\[\\{\"id\":\"[^\"]+\",\"token\":\"([^\"]+)\".*", "$1");

        assertThat(riderRepository.findById(UUID.fromString(riderId))).isPresent();

        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("RIDER"));
    }

    @Test
    void evalActors_supports100Riders() throws Exception {
        String body = """
                {"riders":100,"restaurants":5,"customers":10,"near":{"lat":18.5204,"lng":73.8567},"rider_capacity":3}
                """;

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders.length()").value(100))
                .andExpect(jsonPath("$.restaurants.length()").value(5))
                .andExpect(jsonPath("$.customers.length()").value(10));
    }

    @Test
    void evalActors_profileIdsDifferFromJwtSubject_andOwnershipHelpersWork() throws Exception {
        String body = """
                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":18.5204,"lng":73.8567},"rider_capacity":2}
                """;

        String responseJson = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        String riderIdStr = responseJson.replaceAll(".*\"riders\":\\[\\{\"id\":\"([^\"]+)\".*", "$1");
        String riderToken = responseJson.replaceAll(".*\"riders\":\\[\\{\"id\":\"[^\"]+\",\"token\":\"([^\"]+)\".*", "$1");
        String restIdStr = responseJson.replaceAll(".*\"restaurants\":\\[\\{\"id\":\"([^\"]+)\".*", "$1");
        String restToken = responseJson.replaceAll(".*\"restaurants\":\\[\\{\"id\":\"[^\"]+\",\"token\":\"([^\"]+)\".*", "$1");

        JwtService jwtService = new JwtService("test-jwt-secret-for-integration-tests-only", 86400000L);
        UUID riderJwtUserId = jwtService.parseAndValidate(riderToken).userId();
        UUID restJwtUserId = jwtService.parseAndValidate(restToken).userId();

        Rider rider = riderRepository.findById(UUID.fromString(riderIdStr)).orElseThrow();
        Restaurant restaurant = restaurantRepository.findById(UUID.fromString(restIdStr)).orElseThrow();

        // Profile IDs differ from User IDs
        assertThat(rider.getId()).isNotEqualTo(riderJwtUserId);
        assertThat(rider.getUser().getId()).isEqualTo(riderJwtUserId);
        assertThat(restaurant.getId()).isNotEqualTo(restJwtUserId);
        assertThat(restaurant.getUser().getId()).isEqualTo(restJwtUserId);

        // Production secret validation rejects known dev secret
        assertThatThrownBy(() -> {
            var env = new org.springframework.mock.env.MockEnvironment()
                    .withProperty("jwt.require-strong-secret", "true");
            new JwtService("change-me-dev-only", 86400000L, env);
        }).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void evalActors_invalidCoordinatesRejected() throws Exception {
        String body = """
                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":95.0,"lng":200.0},"rider_capacity":2}
                """;

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details['near.lat']").exists())
                .andExpect(jsonPath("$.details['near.lng']").exists());
    }
}
