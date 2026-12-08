package com.example.mcp_api.service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * VO-6436 C2: a sliding-window limit on failed login attempts per caller, in memory.
 *
 * <p>{@link #tryAcquire} charges an attempt before it is made, so concurrent attempts cannot overshoot the limit;
 * {@link #refund} takes the charge back when the attempt did not count as a failure (it succeeded, or never reached
 * a password check). A success does not clear earlier failures, so a caller cannot interleave a known good login to
 * keep guessing. Memory is bounded: at most {@code maxAttempts} timestamps per key and {@code maxKeys} keys (least
 * recently used dropped, which can only hand a dropped caller a fresh window).
 */
final class LoginAttemptLimiter {

    private final int maxAttempts;
    private final long windowMs;
    private final LongSupplier clock;
    private final Map<String, Deque<Long>> attempts;

    LoginAttemptLimiter(int maxAttempts, long windowMs, int maxKeys, LongSupplier clock) {
        if (maxAttempts < 1 || windowMs < 1 || maxKeys < 1) throw new IllegalArgumentException("limits must be at least 1");
        this.maxAttempts = maxAttempts;
        this.windowMs = windowMs;
        this.clock = clock;
        this.attempts = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> eldest) {
                return size() > maxKeys;
            }
        };
    }

    /** Charges one attempt for {@code key}. Returns 0 when allowed, else the milliseconds until one is. */
    synchronized long tryAcquire(String key) {
        long now = clock.getAsLong();
        Deque<Long> mine = attempts.computeIfAbsent(key, k -> new ArrayDeque<>());
        while (!mine.isEmpty() && mine.peekFirst() <= now - windowMs) mine.pollFirst();
        if (mine.size() >= maxAttempts) return Math.max(1, mine.peekFirst() + windowMs - now);
        mine.addLast(now);
        return 0;
    }

    /** Takes back the most recent charge for {@code key} (the attempt succeeded or never ran). */
    synchronized void refund(String key) {
        Deque<Long> mine = attempts.get(key);
        if (mine == null) return;
        mine.pollLast();
        if (mine.isEmpty()) attempts.remove(key);
    }

    synchronized int trackedKeys() {
        return attempts.size();
    }
}
