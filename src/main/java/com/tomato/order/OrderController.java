package com.tomato.order;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.order.dto.CreateOrderRequest;
import com.tomato.order.dto.OrderResponse;
import com.tomato.order.dto.UpdateOrderStatusRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Idempotent order creation, status transitions, and order lookup")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @Operation(summary = "Create an order (CUSTOMER only, idempotent via Idempotency-Key header)")
    public ResponseEntity<OrderResponse> createOrder(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request,
            Authentication authentication
    ) {
        Role role = extractRole(authentication);
        if (role != Role.CUSTOMER) {
            throw ApiException.forbidden("Only CUSTOMER accounts can place orders");
        }
        Long customerId = (Long) authentication.getPrincipal();
        OrderService.CreateResult result = orderService.createOrder(customerId, idempotencyKey, request);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(result.order());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get an order (owner, restaurant, assigned rider, or ADMIN only)")
    public OrderResponse getOrder(@PathVariable Long id, Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        Role role = extractRole(authentication);
        return orderService.getOrder(id, userId, role);
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Move an order to a new legal status (role- and payment-gated)")
    public OrderResponse updateStatus(
            @PathVariable Long id,
            @Valid @RequestBody UpdateOrderStatusRequest request,
            Authentication authentication
    ) {
        Long userId = (Long) authentication.getPrincipal();
        Role role = extractRole(authentication);
        return orderService.updateStatus(id, request.status(), userId, role);
    }

    private Role extractRole(Authentication authentication) {
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith("ROLE_"))
                .map(a -> Role.valueOf(a.substring("ROLE_".length())))
                .findFirst()
                .orElseThrow(() -> ApiException.unauthorized("Missing role claim"));
    }
}
