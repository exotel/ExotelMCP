package com.example.mcp_api.auth;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Caps the requests one account has in flight at once (CV-3871). The gateway is one process with a fixed pool
 * of request threads and upstream connections; without a cap, one slow or chatty client can hold all of them.
 * Counts live only while requests run: an idle account holds no entry.
 */
final class InFlightLimiter {

    private final int maxPerAccount;
    private final ConcurrentHashMap<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();

    InFlightLimiter(int maxPerAccount) {
        if (maxPerAccount < 1) {
            throw new IllegalArgumentException("max in-flight requests per account must be at least 1");
        }
        this.maxPerAccount = maxPerAccount;
    }

    int maxPerAccount() {
        return maxPerAccount;
    }

    /** Takes a slot for {@code account}. Returns false, taking nothing, when the account already has the maximum. */
    boolean tryAcquire(String account) {
        boolean[] taken = {false};
        inFlight.compute(account, (k, count) -> {
            AtomicInteger c = count == null ? new AtomicInteger() : count;
            if (c.get() < maxPerAccount) {
                c.incrementAndGet();
                taken[0] = true;
            }
            return c.get() == 0 ? null : c;
        });
        return taken[0];
    }

    /** Gives back a slot taken by {@link #tryAcquire}. */
    void release(String account) {
        inFlight.computeIfPresent(account, (k, c) -> c.decrementAndGet() <= 0 ? null : c);
    }

    int inFlight(String account) {
        AtomicInteger c = inFlight.get(account);
        return c == null ? 0 : c.get();
    }
}
