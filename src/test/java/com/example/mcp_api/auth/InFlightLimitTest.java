package com.example.mcp_api.auth;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** CV-3871: one account has at most N calls in flight at the gateway; other accounts are not affected. */
class InFlightLimitTest {

    private static String header(String account) {
        String token = Base64.getEncoder().encodeToString("key:tok".getBytes());
        return "{\"token\":\"" + token + "\",\"account_sid\":\"" + account + "\"}";
    }

    private static AuthFilter filter(int max) {
        ExotelCredentialVerifier verifier = new ExotelCredentialVerifier(
                "https://api.exotel.com", "https://api.in.exotel.com",
                (url, headers) -> ExotelCredentialVerifier.ProbeResponse.json(200),
                System::currentTimeMillis);
        return new AuthFilter(verifier, max);
    }

    private static MockHttpServletResponse run(AuthFilter filter, String method, String account, FilterChain chain)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/mcp");
        request.setServletPath("/mcp");
        request.setRemoteAddr("10.0.0.5");
        request.addHeader("Authorization", header(account));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    @Test
    void limiterCountsPerAccountAndForgetsIdleAccounts() {
        InFlightLimiter limiter = new InFlightLimiter(2);
        assertTrue(limiter.tryAcquire("a"));
        assertTrue(limiter.tryAcquire("a"));
        assertFalse(limiter.tryAcquire("a"), "third call of the same account");
        assertTrue(limiter.tryAcquire("b"), "another account has its own slots");
        limiter.release("a");
        assertTrue(limiter.tryAcquire("a"), "a finished call frees its slot");
        limiter.release("a");
        limiter.release("a");
        limiter.release("b");
        assertEquals(0, limiter.inFlight("a"));
        assertThrows(IllegalArgumentException.class, () -> new InFlightLimiter(0));
    }

    @Test
    void theCallOverTheLimitIs429WithRetryAfterAndOtherAccountsStillRun() throws Exception {
        AuthFilter filter = filter(2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        AtomicInteger ran = new AtomicInteger();
        FilterChain slow = (req, res) -> {
            ran.incrementAndGet();
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MockHttpServletResponse> first = pool.submit(() -> run(filter, "POST", "acme1", slow));
            Future<MockHttpServletResponse> second = pool.submit(() -> run(filter, "POST", "acme1", slow));
            assertTrue(started.await(5, TimeUnit.SECONDS), "two calls are in flight");

            MockHttpServletResponse third = run(filter, "POST", "acme1", (req, res) -> ran.incrementAndGet());
            assertEquals(429, third.getStatus());
            assertEquals("1", third.getHeader("Retry-After"));
            assertTrue(third.getContentAsString().contains("too_many_concurrent_requests"), third.getContentAsString());

            MockHttpServletResponse other = run(filter, "POST", "other1", (req, res) -> ran.incrementAndGet());
            assertEquals(200, other.getStatus(), "another account is not held back");

            MockHttpServletResponse stream = run(filter, "GET", "acme1", (req, res) -> ran.incrementAndGet());
            assertEquals(200, stream.getStatus(), "a GET event stream takes no slot and is not refused");

            release.countDown();
            assertEquals(200, first.get(5, TimeUnit.SECONDS).getStatus());
            assertEquals(200, second.get(5, TimeUnit.SECONDS).getStatus());
            assertEquals(4, ran.get(), "two slow calls, the other account's call, the GET; not the refused one");

            MockHttpServletResponse after = run(filter, "POST", "acme1", (req, res) -> ran.incrementAndGet());
            assertEquals(200, after.getStatus(), "slots come back when calls finish");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void aCallThatThrowsStillGivesItsSlotBack() throws Exception {
        AuthFilter filter = filter(1);
        assertThrows(RuntimeException.class, () -> run(filter, "POST", "acme1", (req, res) -> {
            throw new RuntimeException("route failed");
        }));
        assertEquals(200, run(filter, "POST", "acme1", (req, res) -> { }).getStatus());
    }
}
