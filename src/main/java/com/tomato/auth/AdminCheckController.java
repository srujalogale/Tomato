package com.tomato.auth;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Minimal ADMIN-only endpoint for verifying role checks in Step 1.
 */
@RestController
@RequestMapping("/api/admin")
@Tag(name = "Admin", description = "ADMIN-only endpoints")
public class AdminCheckController {

    @GetMapping("/ping")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Verify the caller holds the ADMIN role")
    public Map<String, Object> ping(Authentication authentication) {
        return Map.of(
                "status", "ok",
                "user_id", authentication.getPrincipal(),
                "role", Role.ADMIN.name()
        );
    }
}
