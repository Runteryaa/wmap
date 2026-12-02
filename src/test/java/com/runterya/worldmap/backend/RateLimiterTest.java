package com.runterya.worldmap.backend;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimiterTest {
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final long WINDOW = 1_000L;

    @Test
    void acceptsUpToTheLimitAndThenRejects() {
        Map<UUID, RateLimiter.Window> windows = new ConcurrentHashMap<>();
        for (int i = 0; i < 3; i++) {
            assertTrue(RateLimiter.allow(windows, PLAYER, 3, 10_000L, WINDOW));
        }
        assertFalse(RateLimiter.allow(windows, PLAYER, 3, 10_000L, WINDOW));
    }

    @Test
    void resetsOnceTheWindowElapsed() {
        Map<UUID, RateLimiter.Window> windows = new ConcurrentHashMap<>();
        assertTrue(RateLimiter.allow(windows, PLAYER, 1, 10_000L, WINDOW));
        assertFalse(RateLimiter.allow(windows, PLAYER, 1, 10_500L, WINDOW));
        assertTrue(RateLimiter.allow(windows, PLAYER, 1, 11_000L, WINDOW));
    }

    @Test
    void countsEachPlayerSeparately() {
        Map<UUID, RateLimiter.Window> windows = new ConcurrentHashMap<>();
        assertTrue(RateLimiter.allow(windows, PLAYER, 1, 10_000L, WINDOW));
        assertFalse(RateLimiter.allow(windows, PLAYER, 1, 10_000L, WINDOW));
        assertTrue(RateLimiter.allow(windows, OTHER, 1, 10_000L, WINDOW));
    }

    @Test
    void zeroLimitRejectsEverything() {
        Map<UUID, RateLimiter.Window> windows = new ConcurrentHashMap<>();
        assertFalse(RateLimiter.allow(windows, PLAYER, 0, 10_000L, WINDOW));
        assertFalse(RateLimiter.allow(windows, PLAYER, 0, 20_000L, WINDOW));
    }
}
