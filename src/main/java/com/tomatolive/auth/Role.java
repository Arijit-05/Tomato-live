package com.tomatolive.auth;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum Role {
    CUSTOMER("customer"),
    RESTAURANT("restaurant"),
    RIDER("rider"),
    ADMIN("admin");

    private final String value;

    Role(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static Role fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        for (Role r : values()) {
            if (r.value.equalsIgnoreCase(raw)) {
                return r;
            }
        }
        throw new IllegalArgumentException("Unknown role: " + raw);
    }
}

