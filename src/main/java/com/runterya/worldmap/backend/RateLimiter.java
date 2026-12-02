package com.runterya.worldmap.backend;

import java.util.Map;
import java.util.UUID;

/**
 * Fixed-window per-player counter used by every packet receiver.
 *
 * <p>The clock is passed in so the behaviour can be tested without waiting. A limit of zero
 * rejects everything, which is what a server admin writing {@code 0} in the config asks for.
 * All calls happen on the server thread, so the window itself needs no locking.
 */
public final class RateLimiter {
    /** Mutable bucket; one per player and packet family. */
    public static final class Window {
        long windowStart;
        int count;
    }

    private RateLimiter() {}

    public static boolean allow(Map<UUID, Window> windows, UUID player, int limit,
            long windowMillis) {
        return allow(windows, player, limit, System.currentTimeMillis(), windowMillis);
    }

    static boolean allow(Map<UUID, Window> windows, UUID player, int limit, long now,
            long windowMillis) {
        Window window = windows.computeIfAbsent(player, ignored -> new Window());
        if (now - window.windowStart >= windowMillis) {
            window.windowStart = now;
            window.count = 0;
        }
        if (window.count >= limit) return false;
        window.count++;
        return true;
    }
}
