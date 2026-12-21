package com.tomato.auth.dto;

import com.tomato.auth.Role;
import jakarta.validation.constraints.*;

public record RegisterRequest(
        @NotBlank(message = "name is required")
        @Size(max = 120, message = "name must be at most 120 characters")
        String name,

        @NotBlank(message = "email is required")
        @Email(message = "email must be valid")
        @Size(max = 180, message = "email must be at most 180 characters")
        String email,

        @NotBlank(message = "password is required")
        @Size(min = 8, max = 72, message = "password must be between 8 and 72 characters")
        String password,

        @NotNull(message = "role is required")
        Role role,

        @Min(value = 1, message = "capacity must be at least 1")
        @Max(value = 20, message = "capacity must be at most 20")
        Integer capacity
) {
}
