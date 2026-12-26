package com.tomatolive.auth;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth", description = "Registration and JWT login")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    public record RegisterRequest(
            @NotBlank @Email String email,
            @NotBlank @Size(min = 6, max = 128) String password,
            @NotNull Role role,
            String name,
            Double lat,
            Double lng,
            @Positive Integer capacity) {}

    public record LoginRequest(
            @NotBlank @Email String email,
            @NotBlank String password) {}

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Register a customer, restaurant, or rider")
    public AuthService.AuthResult register(@Valid @RequestBody RegisterRequest req) {
        return authService.register(
                req.email(), req.password(), req.role(), req.name(), req.lat(), req.lng(), req.capacity());
    }

    @PostMapping("/login")
    @Operation(summary = "Login with email and password")
    public AuthService.AuthResult login(@Valid @RequestBody LoginRequest req) {
        return authService.login(req.email(), req.password());
    }
}

