package com.tomato.rider;

import com.tomato.auth.Role;
import com.tomato.common.error.ApiException;
import com.tomato.rider.dto.UpdateLocationRequest;
import com.tomato.tracking.TrackingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Rider live location pings (Redis GEO only)")
public class RiderLocationController {

    private final RiderLocationService locationService;
    private final TrackingService trackingService;

    public RiderLocationController(RiderLocationService locationService, TrackingService trackingService) {
        this.locationService = locationService;
        this.trackingService = trackingService;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Update a rider's live location in Redis (RIDER token must match :id)")
    public Map<String, Object> updateLocation(
            @PathVariable Long id,
            @Valid @RequestBody UpdateLocationRequest request,
            Authentication authentication
    ) {
        requireMatchingRider(id, authentication);
        locationService.updateLocation(id, request.lat(), request.lng());
        trackingService.publishRiderLocation(id, request.lat(), request.lng());
        return Map.of(
                "rider_id", id,
                "lat", request.lat(),
                "lng", request.lng(),
                "updated_at", Instant.now().toString()
        );
    }

    public static void requireMatchingRider(Long pathRiderId, Authentication authentication) {
        boolean isRider = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(a -> a.equals("ROLE_" + Role.RIDER.name()));
        Long tokenUserId = (Long) authentication.getPrincipal();
        if (!isRider || !pathRiderId.equals(tokenUserId)) {
            throw ApiException.forbidden("Rider token must match rider id");
        }
    }
}
