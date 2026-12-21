package com.tomato.auth.dto;

import com.tomato.auth.Role;
import com.tomato.auth.User;

import java.time.Instant;

public record UserResponse(
        Long id,
        String name,
        String email,
        Role role,
        Integer capacity,
        Double lat,
        Double lng,
        Instant createdAt
) {
    public static UserResponse from(User user) {
        return new UserResponse(
                user.getId(),
                user.getName(),
                user.getEmail(),
                user.getRole(),
                user.getCapacity(),
                user.getLat(),
                user.getLng(),
                user.getCreatedAt()
        );
    }
}
