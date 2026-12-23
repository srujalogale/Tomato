package com.tomato.dispatch.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public record RiderOffersResponse(List<OfferItem> offers) {

    public record OfferItem(
            @JsonProperty("offer_id") Long offerId,
            @JsonProperty("order_id") Long orderId
    ) {
    }
}
