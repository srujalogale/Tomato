package com.tomato.dispatch;

import com.tomato.dispatch.dto.RiderOffersResponse;
import com.tomato.rider.RiderLocationController;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/riders/{id}/offers")
@Tag(name = "Dispatch", description = "Rider delivery offers and atomic accept")
public class RiderOfferController {

    private final DispatchService dispatchService;

    public RiderOfferController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping
    @Operation(summary = "List open, unexpired offers for a rider (RIDER token must match :id)")
    public RiderOffersResponse getOffers(@PathVariable Long id, Authentication authentication) {
        RiderLocationController.requireMatchingRider(id, authentication);
        return dispatchService.getOpenOffersForRider(id);
    }

    @PostMapping("/{offerId}/accept")
    @Operation(summary = "Accept an open, unexpired offer atomically (RIDER token must match :id)")
    public Map<String, Object> acceptOffer(
            @PathVariable Long id,
            @PathVariable Long offerId,
            Authentication authentication
    ) {
        RiderLocationController.requireMatchingRider(id, authentication);
        return dispatchService.acceptOffer(id, offerId);
    }
}
