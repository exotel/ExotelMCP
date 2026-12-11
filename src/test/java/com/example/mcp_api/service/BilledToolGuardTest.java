package com.example.mcp_api.service;

import com.example.mcp_api.auth.AuthCredentials;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Duplicate protection for billed tools: idempotency_key replay, exact-duplicate refusal, bounds and thread safety. */
class BilledToolGuardTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final BilledToolGuard guard = new BilledToolGuard(Duration.ofMinutes(10), Duration.ofSeconds(30), 100, 1024, now::get);

    private static Map<String, Object> sms(String to, String key) {
        Map<String, Object> args = new HashMap<>();
        args.put("toNumber", to);
        args.put("message", "Your OTP is 1234");
        if (key != null) args.put("idempotency_key", key);
        return args;
    }

    @Test
    void sameKeyReturnsTheFirstResultWithoutSendingAgain() {
        BilledToolGuard.Decision first = guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "k1"));
        assertTrue(first.proceed());
        first.complete("{\"SMSMessage\":{\"Sid\":\"SM1\"}}");

        now.addAndGet(Duration.ofMinutes(9).toMillis());
        BilledToolGuard.Decision again = guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "k1"));
        assertFalse(again.proceed(), "a repeat of the key must not send");
        assertFalse(again.isError());
        assertEquals("{\"SMSMessage\":{\"Sid\":\"SM1\"}}", again.response(), "the first result, unchanged");
        assertTrue(again.note().contains("Not sent again"), again.note());
    }

    @Test
    void keyExpiresAfterTheWindow() {
        BilledToolGuard.Decision first = guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "k1"));
        first.complete("r1");
        now.addAndGet(Duration.ofMinutes(10).toMillis());
        assertTrue(guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "k1")).proceed());
    }

    @Test
    void sameKeyWithOtherArgumentsIsRefused() {
        guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "k1")).complete("r1");
        BilledToolGuard.Decision other = guard.begin("acct:A", "exotel_sms_send_single", sms("+918888888888", "k1"));
        assertFalse(other.proceed());
        assertTrue(other.isError());
        assertTrue(other.response().contains("different request"), other.response());
        BilledToolGuard.Decision otherTool = guard.begin("acct:A", "exotel_voice_call_initiate", Map.of("toNumber", "+919999999999", "idempotency_key", "k1"));
        assertFalse(otherTool.proceed());
    }

    @Test
    void sameKeyWhileTheFirstIsRunningIsRefused() {
        assertTrue(guard.begin("acct:A", "exotel_legs_dial", sms("+919999999999", "k1")).proceed());
        BilledToolGuard.Decision running = guard.begin("acct:A", "exotel_legs_dial", sms("+919999999999", "k1"));
        assertFalse(running.proceed());
        assertTrue(running.isError());
        assertTrue(running.response().contains("still running"), running.response());
    }

    @Test
    void keysAreScopedPerCaller() {
        guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "k1")).complete("rA");
        assertTrue(guard.begin("acct:B", "exotel_sms_send_single", sms("+919999999999", "k1")).proceed());
    }

    @Test
    void exactDuplicateWithoutKeyIsRefusedWithinTheWindowOnly() {
        BilledToolGuard.Decision first = guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", null));
        assertTrue(first.proceed());
        first.complete("{\"SMSMessage\":{\"Sid\":\"SM1\"}}");

        now.addAndGet(10_000);
        BilledToolGuard.Decision dup = guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", null));
        assertFalse(dup.proceed());
        assertTrue(dup.isError());
        assertTrue(dup.response().contains("duplicate request refused") && dup.response().contains("idempotency_key"), dup.response());

        assertTrue(guard.begin("acct:A", "exotel_sms_send_single", sms("+918888888888", null)).proceed(), "other arguments are a new request");
        assertTrue(guard.begin("acct:B", "exotel_sms_send_single", sms("+919999999999", null)).proceed(), "another caller");
        BilledToolGuard.Decision deliberate = guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "deliberate"));
        assertTrue(deliberate.proceed(), "a new idempotency_key sends again on purpose");
        assertFalse(guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", null)).proceed(),
                "while the keyed send of the same request runs, an unkeyed copy is a duplicate");
        deliberate.complete("{\"SMSMessage\":{\"Sid\":\"SM2\"}}");

        now.addAndGet(30_000);
        assertTrue(guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", null)).proceed(), "after 30 s");
    }

    @Test
    void anUnkeyedRequestIsRefusedWhileRunningAndTheWindowCountsFromCompletion() {
        // exotel_legs_call_bot blocks ~40-50 s: a retry at 35 s must not place a second call.
        BilledToolGuard.Decision first = guard.begin("acct:A", "exotel_legs_call_bot", sms("+919999999999", null));
        assertTrue(first.proceed());
        now.addAndGet(35_000);
        BilledToolGuard.Decision retry = guard.begin("acct:A", "exotel_legs_call_bot", sms("+919999999999", null));
        assertFalse(retry.proceed());
        assertTrue(retry.response().contains("still running"), retry.response());
        now.addAndGet(15_000);
        first.complete("{\"legSid\":\"L1\",\"answered\":true}");
        now.addAndGet(29_000);
        assertFalse(guard.begin("acct:A", "exotel_legs_call_bot", sms("+919999999999", null)).proceed(),
                "29 s after completion (79 s after the start) is still a duplicate");
        now.addAndGet(1_000);
        assertTrue(guard.begin("acct:A", "exotel_legs_call_bot", sms("+919999999999", null)).proceed());
    }

    @Test
    void aRequestThatSentNothingLeavesNoTrace() {
        String[] notSent = {"{\"message\":\"Client error: HTTP 400 Bad Request for POST https://api.exotel.com/x: invalid From\"}",
                "Missing VoiceBot credentials.", "Error: toNumber is required", "Error 401: Authentication failed.",
                "{\"message\":\"Too many recipients: 500 in toNumbers. Nothing was sent.\"}",
                "Error: Dial failed (HTTP 400, invalid number)."};
        for (String result : notSent) {
            assertEquals(BilledToolGuard.Outcome.NOT_SENT, BilledToolGuard.classify(result, false), result);
            BilledToolGuard.Decision d = guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", null));
            assertTrue(d.proceed(), result);
            d.complete(result);
            BilledToolGuard.Decision k = guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "key1"));
            assertTrue(k.proceed(), result);
            k.complete(result);
        }
        assertTrue(guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "key1")).proceed(),
                "the error is not replayed on the same key: the corrected retry runs");
    }

    @Test
    void aMaybeSentFailureBlocksItsKeyInsteadOfReplayingTheError() {
        for (String result : new String[] {"{\"message\":\"Server error: HTTP 502 Bad Gateway for POST x\"}",
                "Error: Read timed out", "Error 503: exotel_voicebot_place_call — upstream service unavailable",
                "Error: Dial failed (HTTP 504).",
                // Unknown failures may come after the request was written.
                "{\"message\":\"Request failed after 3 attempts: Read timed out\"}",
                "{\"message\":\"Request failed after 3 attempts\"}",
                "{\"message\":\"The target server failed to respond\"}", "{\"message\":\"Connection closed by peer\"}",
                "Error: null", "{\"message\":\"null\"}", "Error: EOF reached while reading"}) {
            assertEquals(BilledToolGuard.Outcome.MAYBE_SENT, BilledToolGuard.classify(result, false), result);
        }
        assertEquals(BilledToolGuard.Outcome.MAYBE_SENT, BilledToolGuard.classify("anything", true));
        assertEquals(BilledToolGuard.Outcome.SENT, BilledToolGuard.classify("{\"Call\":{\"Sid\":\"CA1\"}}", false));

        BilledToolGuard.Decision first = guard.begin("acct:A", "exotel_voice_call_initiate", sms("+919999999999", "k9"));
        first.complete("{\"message\":\"Server error: HTTP 504 Gateway Timeout for POST x\"}");
        BilledToolGuard.Decision again = guard.begin("acct:A", "exotel_voice_call_initiate", sms("+919999999999", "k9"));
        assertFalse(again.proceed());
        assertTrue(again.isError());
        assertTrue(again.response().contains("may have been sent") && again.response().contains("new idempotency_key"), again.response());
        assertFalse(guard.begin("acct:A", "exotel_voice_call_initiate", sms("+919999999999", null)).proceed(),
                "the fingerprint is kept too");
    }

    @Test
    void argumentsAreNormalised() {
        Map<String, Object> camel = new HashMap<>(Map.of("toNumber", " +919999999999 ", "message", "hi", "callerId", ""));
        Map<String, Object> snake = new HashMap<>(Map.of("to_number", "+919999999999", "message", "hi"));
        assertTrue(guard.begin("acct:A", "exotel_sms_send_single", camel).proceed());
        assertFalse(guard.begin("acct:A", "exotel_sms_send_single", snake).proceed(),
                "camelCase vs snake_case, padding and empty optionals are the same request");
    }

    @Test
    void badKeysAreRefused() {
        assertFalse(guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "x".repeat(201))).proceed());
        assertFalse(guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "a\nb")).proceed());
        assertTrue(guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", "  ")).proceed(), "blank key = no key");
    }

    @Test
    void memoryIsBounded() {
        for (int i = 0; i < 1_000; i++) {
            guard.begin("acct:A", "exotel_sms_send_single", sms("+91" + (9_000_000_000L + i), "k" + i)).complete("r" + i);
        }
        assertTrue(guard.size() <= 200, "at most maxEntries per table, got " + guard.size());
    }

    /** one account must not fill a shared table and block or unprotect the others. */
    @Test
    void oneAccountAtItsKeyLimitDoesNotBlockAnother() {
        BilledToolGuard capped = new BilledToolGuard(Duration.ofMinutes(10), Duration.ofSeconds(30), 100, 10, 1024, now::get);
        for (int i = 0; i < 10; i++) {
            assertTrue(capped.begin("acct:A", "exotel_sms_send_single", sms("+91" + (9_000_000_000L + i), "k" + i)).proceed());
        }
        BilledToolGuard.Decision overA = capped.begin("acct:A", "exotel_sms_send_single", sms("+919100000000", "k-over"));
        assertFalse(overA.proceed(), "A is at its limit");
        assertTrue(overA.response().contains("from this account") && overA.response().contains("Nothing was sent"), overA.response());
        assertEquals("account_limit", BilledToolGuard.refusalReason(overA));
        assertTrue(capped.begin("acct:B", "exotel_sms_send_single", sms("+919100000000", "k-b")).proceed(), "B is unaffected");
        // A's slots come back once its keys leave the window.
        now.addAndGet(Duration.ofMinutes(10).toMillis());
        assertTrue(capped.begin("acct:A", "exotel_sms_send_single", sms("+919100000000", "k-over")).proceed());
    }

    @Test
    void aKeyThatSentNothingFreesItsSlot() {
        BilledToolGuard capped = new BilledToolGuard(Duration.ofMinutes(10), Duration.ofSeconds(30), 100, 2, 1024, now::get);
        capped.begin("acct:A", "exotel_sms_send_single", sms("+919000000001", "k1")).complete("r1");
        capped.begin("acct:A", "exotel_sms_send_single", sms("+919000000002", "k2"))
                .complete("Error: toNumber is required. Nothing was sent.");
        assertTrue(capped.begin("acct:A", "exotel_sms_send_single", sms("+919000000003", "k3")).proceed(),
                "a NOT_SENT key is forgotten and does not count");
    }

    @Test
    void oneAccountFloodingUnkeyedSendsCannotEvictAnotherAccountsDuplicateProtection() {
        BilledToolGuard capped = new BilledToolGuard(Duration.ofMinutes(10), Duration.ofSeconds(30), 20, 10, 1024, now::get);
        capped.begin("acct:B", "exotel_sms_send_single", sms("+918000000000", null)).complete("{\"SMSMessage\":{}}");
        int sentByA = 0;
        for (int i = 0; i < 100; i++) {
            BilledToolGuard.Decision d = capped.begin("acct:A", "exotel_sms_send_single", sms("+91" + (9_000_000_000L + i), null));
            if (d.proceed()) { sentByA++; d.complete("{\"SMSMessage\":{}}"); }
        }
        assertEquals(10, sentByA, "A is held to its own limit within the window");
        BilledToolGuard.Decision retryB = capped.begin("acct:B", "exotel_sms_send_single", sms("+918000000000", null));
        assertFalse(retryB.proceed(), "B's duplicate protection survived A's flood");
        assertEquals("duplicate_window", BilledToolGuard.refusalReason(retryB));
        now.addAndGet(Duration.ofSeconds(30).toMillis());
        assertTrue(capped.begin("acct:A", "exotel_sms_send_single", sms("+919999999998", null)).proceed(), "A recovers after the window");
    }

    @Test
    void aFullTableIsLoggedAsTableFullNotAsABadKey() {
        assertEquals("table_full", BilledToolGuard.refusalReason(BilledToolGuard.Decision.refuse(
                "Error: the server is handling too many billed requests right now. Nothing was sent.")));
    }

    @Test
    void aFullKeyTableRefusesNewKeysAndNeverEvictsALiveOne() {
        BilledToolGuard.Decision first = guard.begin("acct:B", "exotel_sms_send_single", sms("+919000000000", "first"));
        assertTrue(first.proceed()); // still in flight
        for (int i = 1; i < 100; i++) {
            guard.begin("acct:A", "exotel_sms_send_single", sms("+91" + (9_100_000_000L + i), "k" + i)).complete("r" + i);
        }
        BilledToolGuard.Decision overflow = guard.begin("acct:A", "exotel_sms_send_single", sms("+919200000000", "new"));
        assertFalse(overflow.proceed());
        assertTrue(overflow.response().contains("Nothing was sent"));
        // B's in-flight key survived: its retry is still refused, never sent twice.
        assertFalse(guard.begin("acct:B", "exotel_sms_send_single", sms("+919000000000", "first")).proceed());
    }

    @Test
    void storedResultsAreCapped() {
        BilledToolGuard.Decision first = guard.begin("acct:A", "exotel_legs_call_bot", sms("+919999999999", "big"));
        first.complete("x".repeat(5_000));
        BilledToolGuard.Decision again = guard.begin("acct:A", "exotel_legs_call_bot", sms("+919999999999", "big"));
        assertEquals(1024, again.response().length());
        assertTrue(again.note().contains("truncated"));
    }

    @Test
    void concurrentRetriesSendOnce() throws Exception {
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return guard.begin("acct:A", "exotel_voice_call_initiate", Map.of("toNumber", "+919999999999")).proceed();
                }));
            }
            start.countDown();
            int proceeded = 0;
            for (Future<Boolean> f : results) if (f.get()) proceeded++;
            assertEquals(1, proceeded);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void callerIsTheAccountNeverTheSecret() {
        AuthCredentials core = AuthCredentials.parse("{\"token\":\"dG9rOnNlY3JldA==\",\"account_sid\":\"acme1\"}");
        core.setProvenAccountIds(java.util.Set.of("acme1")); // as ExotelCredentialVerifier leaves it
        assertEquals("acct:acme1", BilledToolGuard.callerId(core));
        AuthCredentials bot = AuthCredentials.parse("{\"voicebot_api_key\":\"k\",\"voicebot_api_token\":\"t\",\"voicebot_account_id\":\"vb1\"}");
        bot.setProvenAccountIds(java.util.Set.of("vb1"));
        assertEquals("acct:vb1", BilledToolGuard.callerId(bot));
        assertEquals("anonymous", BilledToolGuard.callerId(AuthCredentials.parse(null)));
    }

    @Test
    void billedToolsCoverEverySendAndCallTool() {
        for (String tool : List.of("exotel_sms_send_single", "exotel_sms_send_bulk_same_message", "exotel_sms_send_bulk_personalized",
                "exotel_voice_call_initiate", "exotel_voice_connect_two_numbers", "exotel_voice_connect_to_call_flow",
                "exotel_connect_voice_ai", "exotel_whatsapp_send_message", "exotel_engage_create_sms_campaign",
                "exotel_voicebot_place_call", "exotel_legs_dial", "exotel_legs_call_bot")) {
            assertTrue(BilledToolGuard.isBilled(tool), tool);
        }
        assertFalse(BilledToolGuard.isBilled("exotel_voice_get_single_call_details"));
    }

    @Test
    void aPlacedCallOrSentMessageIsSentWhateverTextItCarries() throws Exception {
        // review C1: a dialled bot call whose StartStream or events read then got a 4xx is still a placed call.
        for (String result : new String[] {
                "{\"legSid\":\"abc123\",\"answered\":true,\"error\":\"Error: Reading the call's events failed (HTTP 403).\"}",
                "{\"legSid\":\"abc123\",\"startStreamNote\":\"Error: StartStream failed (HTTP 409, already streaming).\"}",
                "{\"SMSMessage\":{\"Sid\":\"s1\",\"Body\":\"Nothing was sent to you yet\"}}"}) {
            assertEquals(BilledToolGuard.Outcome.SENT, BilledToolGuard.classify(result, false), result);
        }
        String quoted = ExotelService.messageJson("bad \"From\" value: Client error: HTTP 400");
        assertEquals("bad \"From\" value: Client error: HTTP 400",
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(quoted).path("message").asText(), "valid JSON");
        assertEquals(BilledToolGuard.Outcome.NOT_SENT, BilledToolGuard.classify(quoted, false));
    }

    @Test
    void refusalsCarryAReasonForTheLog() {
        BilledToolGuard.Decision first = guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", null));
        assertEquals("inflight", BilledToolGuard.refusalReason(
                guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", null))));
        first.complete("{\"SMSMessage\":{\"Sid\":\"s1\"}}");
        assertEquals("duplicate_window", BilledToolGuard.refusalReason(
                guard.begin("acct:A", "exotel_sms_send_single", sms("+919999999999", null))));
    }

    @Test
    void preSendRefusalsAreNotSentAndCallerIdUsesOnlyProvenAccounts() {
        for (String r : new String[] {
                "{\"message\":\"toNumber must be a valid E.164 number\"}",
                "Error: Legs needs your Exotel API credentials (key, token, account_sid).",
                "Invalid argument: For input string: \"abc\""}) {
            assertEquals(BilledToolGuard.Outcome.NOT_SENT, BilledToolGuard.classify(r, false), r);
        }
        com.example.mcp_api.auth.AuthCredentials c = com.example.mcp_api.auth.AuthCredentials.parse(
                "{\"aiassist_username\":\"u\",\"aiassist_password\":\"p\",\"voicebot_account_id\":\"VICTIM\"}");
        assertFalse(BilledToolGuard.callerId(c).equals("acct:VICTIM"), "an unproven account id is not an identity");
        c.setProvenAccountIds(java.util.Set.of("VICTIM"));
        assertEquals("acct:VICTIM", BilledToolGuard.callerId(c));
    }
}
