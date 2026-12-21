package com.tomato.common.error;

import java.util.List;

/**
 * Single error JSON shape used by every endpoint and security handler:
 * {"error":{"code":"...","message":"...","details":[]}}
 */
public record ErrorResponse(ErrorBody error) {

    public record ErrorBody(String code, String message, List<String> details) {
    }

    public static ErrorResponse of(String code, String message) {
        return new ErrorResponse(new ErrorBody(code, message, List.of()));
    }

    public static ErrorResponse of(String code, String message, List<String> details) {
        return new ErrorResponse(new ErrorBody(code, message, details == null ? List.of() : details));
    }
}
