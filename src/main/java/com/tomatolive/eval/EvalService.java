package com.tomatolive.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.auth.JwtService;
import com.tomatolive.auth.Role;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EvalService {

    private static final Duration EVAL_TOKEN_TTL = Duration.ofDays(60);
    private static final String NO_HASH_PASSWORD = "!eval-no-hash!";

    private final JdbcTemplate jdbcTemplate;
    private final JwtService jwtService;

    public EvalService(JdbcTemplate jdbcTemplate, JwtService jwtService) {
        this.jdbcTemplate = jdbcTemplate;
        this.jwtService = jwtService;
    }

    public record RiderActor(UUID id, String token, int capacity) {
    }

    public record ActorToken(UUID id, String token) {
    }

    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<ActorToken> restaurants,
            List<ActorToken> customers) {
    }

    private record UserInsert(UUID id, String email, Role role, String name, Double lat, Double lng) {
    }

    @Transactional
    public EvalActorsResponse createActors(
            int ridersCount,
            int restaurantsCount,
            int customersCount,
            double nearLat,
            double nearLng,
            int riderCapacity) {

        List<UserInsert> allUsers = new ArrayList<>(ridersCount + restaurantsCount + customersCount);
        List<RiderActor> riderActors = new ArrayList<>(ridersCount);
        List<ActorToken> restaurantActors = new ArrayList<>(restaurantsCount);
        List<ActorToken> customerActors = new ArrayList<>(customersCount);

        String batchTag = UUID.randomUUID().toString().substring(0, 8);

        for (int i = 0; i < ridersCount; i++) {
            UUID id = UUID.randomUUID();
            String email = "eval-rider-" + batchTag + "-" + i + "@eval.local";
            allUsers.add(new UserInsert(id, email, Role.RIDER, "Eval Rider " + i, null, null));
            riderActors.add(
                    new RiderActor(id, jwtService.issueToken(id, email, Role.RIDER, EVAL_TOKEN_TTL), riderCapacity));
        }

        for (int i = 0; i < restaurantsCount; i++) {
            UUID id = UUID.randomUUID();
            String email = "eval-rest-" + batchTag + "-" + i + "@eval.local";
            double[] coords = randomPointWithin2Km(nearLat, nearLng);
            allUsers.add(new UserInsert(id, email, Role.RESTAURANT, "Eval Restaurant " + i, coords[0], coords[1]));
            restaurantActors.add(new ActorToken(id, jwtService.issueToken(id, email, Role.RESTAURANT, EVAL_TOKEN_TTL)));
        }

        for (int i = 0; i < customersCount; i++) {
            UUID id = UUID.randomUUID();
            String email = "eval-cust-" + batchTag + "-" + i + "@eval.local";
            double[] coords = randomPointWithin2Km(nearLat, nearLng);
            allUsers.add(new UserInsert(id, email, Role.CUSTOMER, "Eval Customer " + i, coords[0], coords[1]));
            customerActors.add(new ActorToken(id, jwtService.issueToken(id, email, Role.CUSTOMER, EVAL_TOKEN_TTL)));
        }

        if (!allUsers.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    "INSERT INTO users (id, email, password_hash, role, name, lat, lng) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    allUsers,
                    500,
                    (ps, u) -> {
                        ps.setObject(1, u.id());
                        ps.setString(2, u.email());
                        ps.setString(3, NO_HASH_PASSWORD);
                        ps.setString(4, u.role().value());
                        ps.setString(5, u.name());
                        if (u.lat() != null) {
                            ps.setDouble(6, u.lat());
                            ps.setDouble(7, u.lng());
                        } else {
                            ps.setNull(6, Types.DOUBLE);
                            ps.setNull(7, Types.DOUBLE);
                        }
                    });
        }

        if (!riderActors.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    "INSERT INTO riders (id, capacity) VALUES (?, ?)",
                    riderActors,
                    500,
                    (ps, r) -> {
                        ps.setObject(1, r.id());
                        ps.setInt(2, r.capacity());
                    });
        }

        return new EvalActorsResponse(riderActors, restaurantActors, customerActors);
    }

    private static double[] randomPointWithin2Km(double lat, double lng) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        double rKm = 2.0 * Math.sqrt(rng.nextDouble());
        double theta = 2.0 * Math.PI * rng.nextDouble();
        double dLat = (rKm * Math.cos(theta)) / 111.32;
        double cosLat = Math.max(0.01, Math.cos(Math.toRadians(lat)));
        double dLng = (rKm * Math.sin(theta)) / (111.32 * cosLat);
        return new double[] { lat + dLat, lng + dLng };
    }
}
