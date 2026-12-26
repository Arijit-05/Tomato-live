package com.tomatolive.shared;

import java.util.Map;

/**
 * Standard API error envelope: {"error":{"code":"...","message":"...","details":{}}}.
 */
public record ErrorResponse(ErrorBody error) {

    public static ErrorResponse of(String code, String message, Map<String, Object> details) {
        return new ErrorResponse(new ErrorBody(code, message, details == null ? Map.of() : details));
    }

    public record ErrorBody(String code, String message, Map<String, Object> details) {}
}

