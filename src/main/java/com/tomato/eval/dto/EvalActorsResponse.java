package com.tomato.eval.dto;

import java.util.List;

public record EvalActorsResponse(
        List<RiderActor> riders,
        List<BasicActor> restaurants,
        List<BasicActor> customers
) {
    public record RiderActor(Long id, String token, int capacity) {
    }

    public record BasicActor(Long id, String token) {
    }
}
