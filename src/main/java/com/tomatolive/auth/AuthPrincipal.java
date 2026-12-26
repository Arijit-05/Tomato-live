package com.tomatolive.auth;

import java.util.UUID;

public record AuthPrincipal(UUID userId, String email, Role role) {}

