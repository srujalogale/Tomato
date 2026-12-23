package com.tomato.support;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.support.dto.SupportAskRequest;
import com.tomato.support.dto.SupportAskResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
@Tag(name = "Support", description = "Grounded AI support assistant with rule-based fallback")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @Operation(summary = "Ask about an order using real tool data (customer owner or ADMIN only)")
    public SupportAskResponse ask(@Valid @RequestBody SupportAskRequest request, Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        Role role = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith("ROLE_"))
                .map(a -> Role.valueOf(a.substring("ROLE_".length())))
                .findFirst()
                .orElseThrow(() -> ApiException.unauthorized("Missing role claim"));
        return supportService.ask(request, userId, role);
    }
}
