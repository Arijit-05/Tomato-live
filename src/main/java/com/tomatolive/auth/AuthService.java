package com.tomatolive.auth;

import com.tomatolive.shared.ApiException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private static final double DEFAULT_LAT = 12.9716;
    private static final double DEFAULT_LNG = 77.5946;

    private final JdbcClient jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(JdbcClient jdbc, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    public record AuthResult(UUID id, String email, Role role, String token) {}

    @Transactional
    public AuthResult register(
            String email,
            String password,
            Role role,
            String name,
            Double lat,
            Double lng,
            Integer capacity) {
        if (role == Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ADMIN_SELF_REGISTER_FORBIDDEN",
                    "Admin accounts cannot self-register");
        }

        boolean exists = jdbc.sql("SELECT 1 FROM users WHERE email = :email")
                .param("email", email)
                .query(Integer.class)
                .optional()
                .isPresent();
        if (exists) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_EXISTS", "Email is already registered");
        }

        double effectiveLat = lat != null ? lat : DEFAULT_LAT;
        double effectiveLng = lng != null ? lng : DEFAULT_LNG;
        String hash = passwordEncoder.encode(password);

        UUID userId = jdbc.sql("""
                INSERT INTO users (email, password_hash, role, name, lat, lng)
                VALUES (:email, :hash, :role, :name, :lat, :lng)
                RETURNING id
                """)
                .param("email", email)
                .param("hash", hash)
                .param("role", role.value())
                .param("name", name)
                .param("lat", effectiveLat)
                .param("lng", effectiveLng)
                .query(UUID.class)
                .single();

        if (role == Role.RIDER) {
            int cap = (capacity != null && capacity > 0) ? capacity : 2;
            jdbc.sql("INSERT INTO riders (id, capacity) VALUES (:id, :capacity)")
                    .param("id", userId)
                    .param("capacity", cap)
                    .update();
        }

        String token = jwtService.issueToken(userId, email, role);
        return new AuthResult(userId, email, role, token);
    }

    public AuthResult login(String email, String password) {
        var row = jdbc.sql("SELECT id, email, password_hash, role FROM users WHERE email = :email")
                .param("email", email)
                .query((rs, rowNum) -> new UserRow(
                        UUID.fromString(rs.getString("id")),
                        rs.getString("email"),
                        rs.getString("password_hash"),
                        Role.fromValue(rs.getString("role"))))
                .optional()
                .orElseThrow(() -> new ApiException(
                        HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password"));

        if (!passwordEncoder.matches(password, row.passwordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }

        String token = jwtService.issueToken(row.id(), row.email(), row.role());
        return new AuthResult(row.id(), row.email(), row.role(), token);
    }

    @Transactional
    public void seedAdminIfConfigured(String email, String password) {
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            return;
        }
        String hash = passwordEncoder.encode(password);
        jdbc.sql("""
                INSERT INTO users (email, password_hash, role, name)
                VALUES (:email, :hash, 'admin', 'Admin')
                ON CONFLICT (email) DO NOTHING
                """)
                .param("email", email)
                .param("hash", hash)
                .update();
    }

    private record UserRow(UUID id, String email, String passwordHash, Role role) {}
}

