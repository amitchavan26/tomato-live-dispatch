package com.example.tomato.eval;

import java.util.List;
import java.util.UUID;

public record EvalActorsResponse(
        List<RiderActor> riders,
        List<Actor> restaurants,
        List<Actor> customers
) {
    public record RiderActor(UUID id, String token, int capacity) {}

    public record Actor(UUID id, String token) {}
}
