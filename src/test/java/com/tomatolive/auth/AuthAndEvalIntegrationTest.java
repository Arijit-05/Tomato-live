package com.tomatolive.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "admin.email=admin-test@tomatolive.local",
        "admin.password=AdminPass123!",
        "enable-eval-hooks=true"
})
class AuthAndEvalIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcClient jdbc;

    @Test
    void registerLoginAndRoleChecksWork() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String email = "cust-" + suffix + "@test.local";

        // Register customer
        String regResp = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"secret123","role":"customer","name":"Alice"}
                                """.formatted(email)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.role").value("customer"))
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andReturn().getResponse().getContentAsString();

        UUID custId = UUID.fromString(objectMapper.readTree(regResp).get("id").asText());

        // Duplicate email -> 409
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"secret123","role":"customer"}
                                """.formatted(email)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("EMAIL_EXISTS"));

        // Admin cannot self-register -> 403
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"bad-admin-%s@test.local","password":"secret123","role":"admin"}
                                """.formatted(suffix)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ADMIN_SELF_REGISTER_FORBIDDEN"));

        // Login succeeds
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"secret123"}
                                """.formatted(email)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty());

        // Wrong password -> 401
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"wrong"}
                                """.formatted(email)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));

        // Seeded admin can log in
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"admin-test@tomatolive.local","password":"AdminPass123!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("admin"));

        // Protected route without token -> 401
        mockMvc.perform(get("/api/orders/" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        // Cleanup
        jdbc.sql("DELETE FROM users WHERE id = :id").param("id", custId).update();
    }

    @Test
    void evalHookBulkCreatesActorsAndIssuesTokens() throws Exception {
        String body = """
                {"riders":3,"restaurants":2,"customers":2,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":3}
                """;

        String resp = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders.length()").value(3))
                .andExpect(jsonPath("$.riders[0].capacity").value(3))
                .andExpect(jsonPath("$.restaurants.length()").value(2))
                .andExpect(jsonPath("$.customers.length()").value(2))
                .andReturn().getResponse().getContentAsString();

        JsonNode root = objectMapper.readTree(resp);
        UUID firstRiderId = UUID.fromString(root.get("riders").get(0).get("id").asText());
        Integer dbCap = jdbc.sql("SELECT capacity FROM riders WHERE id = :id")
                .param("id", firstRiderId)
                .query(Integer.class)
                .single();
        assertThat(dbCap).isEqualTo(3);

        // Cleanup created eval users
        for (String group : new String[] {"riders", "restaurants", "customers"}) {
            for (JsonNode node : root.get(group)) {
                UUID id = UUID.fromString(node.get("id").asText());
                jdbc.sql("DELETE FROM users WHERE id = :id").param("id", id).update();
            }
        }
    }
}

