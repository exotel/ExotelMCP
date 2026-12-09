package com.example.mcp_api.service;

import com.example.mcp_api.auth.AuthCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** VO-6436 C2: exotel_cqa_login is limited to 5 failed attempts per caller account in 15 minutes. */
class CqaLoginRateLimitTest {

    private static final long WINDOW = 15 * 60_000L;

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void fiveAttemptsPerWindowThenRetryAfterUntilTheOldestAgesOut() {
        AtomicLong now = new AtomicLong(1_000_000);
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(5, WINDOW, 100, now::get);
        for (int i = 0; i < 5; i++) {
            assertEquals(0, limiter.tryAcquire("core:acme1"), "attempt " + (i + 1));
            now.addAndGet(60_000);
        }
        long wait = limiter.tryAcquire("core:acme1");
        assertEquals(WINDOW - 5 * 60_000, wait, "until the first failure is 15 minutes old");
        assertEquals(0, limiter.tryAcquire("core:other"), "another account has its own window");
        now.addAndGet(wait);
        assertEquals(0, limiter.tryAcquire("core:acme1"), "one slot frees as the oldest failure ages out");
        assertTrue(limiter.tryAcquire("core:acme1") > 0);
    }

    @Test
    void refundedAttemptsDoNotCountButSuccessDoesNotClearFailures() {
        AtomicLong now = new AtomicLong(0);
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(5, WINDOW, 100, now::get);
        for (int i = 0; i < 4; i++) assertEquals(0, limiter.tryAcquire("k")); // 4 failures
        for (int i = 0; i < 10; i++) {                                     // successes are refunded
            assertEquals(0, limiter.tryAcquire("k"));
            limiter.refund("k");
        }
        assertEquals(0, limiter.tryAcquire("k"));                         // 5th failure
        assertTrue(limiter.tryAcquire("k") > 0, "the 4 earlier failures still count");
    }

    @Test
    void concurrentAttemptsCannotOvershootTheLimit() throws Exception {
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(5, WINDOW, 100, System::currentTimeMillis);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Long>> results = new ArrayList<>();
        for (int i = 0; i < 64; i++) results.add(pool.submit(() -> { start.await(); return limiter.tryAcquire("k"); }));
        start.countDown();
        int allowed = 0;
        for (Future<Long> f : results) if (f.get(10, TimeUnit.SECONDS) == 0) allowed++;
        pool.shutdownNow();
        assertEquals(5, allowed);
    }

    @Test
    void memoryIsBoundedByEvictingTheLeastRecentlyUsedKeys() {
        LoginAttemptLimiter limiter = new LoginAttemptLimiter(5, WINDOW, 3, () -> 0L);
        for (int i = 0; i < 50; i++) limiter.tryAcquire("k" + i);
        assertEquals(3, limiter.trackedKeys());
    }

    @Test
    void keyIsAnAccountTheVerifierProvedNeverARotatableId() {
        AuthCredentials core = AuthCredentials.parse(
                "{\"token\":\"a2V5OnRvaw==\",\"account_sid\":\"acme1\",\"voicebot_account_id\":\"other\",\"cqa_account_id\":\"c1\"}");
        core.setProvenAccountIds(java.util.Set.of("acme1"));
        assertEquals("core:acme1", CqaService.cqaLoginKey(core));
        assertEquals("anonymous", CqaService.cqaLoginKey(AuthCredentials.parse(
                "{\"voicebot_account_id\":\"other\",\"cqa_api_key\":\"k\",\"cqa_account_id\":\"c1\"}")),
                "CQA credentials are never verified, so cqa_account_id is not an identity");
        // VoiceBot switched off: the voicebot set was never probed, so its account id is not a key (review I2).
        AuthCredentials rotated = AuthCredentials.parse("{\"calls_api_key\":\"k\",\"calls_api_token\":\"t\",\"calls_account_id\":\"acme2\","
                + "\"voicebot_api_key\":\"k\",\"voicebot_api_token\":\"t\",\"voicebot_account_id\":\"random-1\"}");
        rotated.setProvenAccountIds(java.util.Set.of("acme2"));
        assertEquals("account:acme2", CqaService.cqaLoginKey(rotated));
        AuthCredentials vb = AuthCredentials.parse(
                "{\"voicebot_api_key\":\"k\",\"voicebot_api_token\":\"t\",\"voicebot_account_id\":\"vb1\"}");
        vb.setProvenAccountIds(java.util.Set.of("vb1"));
        assertEquals("account:vb1", CqaService.cqaLoginKey(vb));
    }

    @Test
    void theTargetUserHasItsOwnBucketAcrossCallersAndTheUsernameIsMaskedInLogs() {
        String header = "{\"token\":\"a2V5OnRvaw==\",\"account_sid\":\"acme1\",\"cqa_host\":\"https://cqa-console.in.exotel.com\"}";
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("Authorization", header);
        AuthCredentials verified = AuthCredentials.parse(header);
        verified.setProvenAccountIds(java.util.Set.of("acme1")); // as the verifier leaves it
        request.setAttribute(AuthCredentials.REQUEST_ATTRIBUTE, verified);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        CqaService cqa = new CqaService();
        AtomicLong now = new AtomicLong(0);
        cqa.cqaLoginTargetLimiter = new LoginAttemptLimiter(CqaService.CQA_LOGIN_TARGET_MAX_FAILURES, WINDOW, 100, now::get);
        String target = CqaService.cqaLoginTargetKey("https://cqa-console.in.exotel.com", " Tenant ", "Someone@Example.com ");
        assertEquals("https://cqa-console.in.exotel.com|tenant|someone@example.com", target, "normalised lower case");
        for (int i = 0; i < 10; i++) cqa.cqaLoginTargetLimiter.tryAcquire(target); // ten failures from many callers

        Map<String, Object> out = cqa.cqaLogin("someone@example.com", "guess", "TENANT");
        assertEquals("RATE_LIMITED", out.get("error_code"), out.toString());
        assertEquals(0, cqa.cqaLoginLimiter.tryAcquire("core:acme1") > 0 ? 1 : 0,
                "the caller's own bucket was refunded when the target bucket refused");

        assertEquals("s***@example.com", CqaService.maskUsername("someone@example.com"));
        assertEquals("a***", CqaService.maskUsername("admin"));
        assertEquals("(none)", CqaService.maskUsername(null));
    }

    @Test
    void cqaLoginAnswersRateLimitedWithRetryAfterAndSendsNothing() {
        String header = "{\"token\":\"a2V5OnRvaw==\",\"account_sid\":\"acme1\",\"cqa_host\":\"https://cqa-console.in.exotel.com\"}";
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("Authorization", header);
        AuthCredentials verified = AuthCredentials.parse(header);
        verified.setProvenAccountIds(java.util.Set.of("acme1")); // as the verifier leaves it
        request.setAttribute(AuthCredentials.REQUEST_ATTRIBUTE, verified);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        CqaService cqa = new CqaService();
        AtomicLong now = new AtomicLong(0);
        cqa.cqaLoginLimiter = new LoginAttemptLimiter(5, WINDOW, 100, now::get);
        for (int i = 0; i < 5; i++) cqa.cqaLoginLimiter.tryAcquire("core:acme1"); // five failed logins already
        now.set(60_000);

        // No upstream request is made: the limit answers first (a request would fail in this offline test).
        Map<String, Object> out = cqa.cqaLogin("someone@example.com", "guess", "tenant");
        assertEquals(true, out.get("error"));
        assertEquals("RATE_LIMITED", out.get("error_code"));
        assertEquals(840L, out.get("retry_after_seconds"));
        assertTrue(String.valueOf(out.get("message")).contains("Retry after 840 seconds"), out.toString());
    }
}
