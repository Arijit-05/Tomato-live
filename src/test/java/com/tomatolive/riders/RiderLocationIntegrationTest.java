package com.tomatolive.riders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomatolive.auth.JwtService;
import com.tomatolive.auth.Role;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "rider.offline-timeout-ms=500"
})
class RiderLocationIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private RiderOfflineSweeper sweeper;

    @Test
    void pingWritesToRedisAndSweeperRemovesOfflineRiders() throws Exception {
        UUID rider1 = UUID.randomUUID();
        UUID rider2 = UUID.randomUUID();
        String rider1Token = jwtService.issueToken(rider1, "r1@test.local", Role.RIDER);
        String rider2Token = jwtService.issueToken(rider2, "r2@test.local", Role.RIDER);

        try {
            // Rider2 cannot update Rider1's location -> 403
            mockMvc.perform(post("/api/riders/" + rider1 + "/location")
                            .header("Authorization", "Bearer " + rider2Token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                    .andExpect(status().isForbidden());

            // Invalid lat -> 400
            mockMvc.perform(post("/api/riders/" + rider1 + "/location")
                            .header("Authorization", "Bearer " + rider1Token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"lat\":120.0,\"lng\":77.5946}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

            // Valid ping -> 200 and stored in Redis geo + lastseen
            mockMvc.perform(post("/api/riders/" + rider1 + "/location")
                            .header("Authorization", "Bearer " + rider1Token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true));

            assertThat(redis.opsForGeo().position(RiderLocationService.RIDERS_GEO_KEY, rider1.toString()))
                    .isNotEmpty();
            assertThat(redis.opsForZSet().score(RiderLocationService.RIDERS_LASTSEEN_KEY, rider1.toString()))
                    .isNotNull();

            // Wait past shortened offline timeout (500ms) and run sweeper
            Thread.sleep(600);
            int removed = sweeper.sweepOfflineRiders();
            assertThat(removed).isGreaterThanOrEqualTo(1);

            assertThat(redis.opsForZSet().score(RiderLocationService.RIDERS_LASTSEEN_KEY, rider1.toString()))
                    .isNull();
            assertThat(redis.opsForZSet().score(RiderLocationService.RIDERS_GEO_KEY, rider1.toString()))
                    .isNull();
        } finally {
            redis.opsForZSet().remove(RiderLocationService.RIDERS_GEO_KEY, rider1.toString());
            redis.opsForZSet().remove(RiderLocationService.RIDERS_LASTSEEN_KEY, rider1.toString());
        }
    }
}

