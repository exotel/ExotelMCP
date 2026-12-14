package com.example.mcp_api.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class LegsServiceTest {

    // ---------------------------------------------------------------- ExoML checks

    @Test
    void validExomlIsAcceptedAndItsActionsListed() {
        assertEquals(List.of("Say", "StartStream"), LegsService.validateExoml(
            "<Flow><Say>Hi</Say><StartStream streamType=\"bidirectional\" streamUrl=\"wss://bot/x?a=1&amp;b=2\"/></Flow>", false));
        assertEquals(List.of("Hold"), LegsService.validateExoml("<Flow><Hold><StartPlay>https://x/a.wav</StartPlay></Hold></Flow>", false));
    }

    @Test
    void badExomlIsRejectedBeforeAnythingIsSent() {
        assertThrows(IllegalArgumentException.class, () -> LegsService.validateExoml("<Response><Say>x</Say></Response>", false));
        assertThrows(IllegalArgumentException.class, () -> LegsService.validateExoml("<Flow><Speak>x</Speak></Flow>", false));
        assertThrows(IllegalArgumentException.class, () -> LegsService.validateExoml("<Flow></Flow>", false));
        assertThrows(IllegalArgumentException.class, () -> LegsService.validateExoml("<Flow><Say>x</Flow>", false));
        assertThrows(IllegalArgumentException.class, () -> LegsService.validateExoml("<Flow><StartStream streamUrl=\"ws://bot\"/></Flow>", false));
        assertThrows(IllegalArgumentException.class, () -> LegsService.validateExoml("<Flow><Dial contactUri=\"+91\" exophone=\"0\"/></Flow>", true), "Dial is not a bridge action");
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE f [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><Flow><Say>&x;</Say></Flow>";
        assertThrows(IllegalArgumentException.class, () -> LegsService.validateExoml(xxe, false), "DTDs and external entities are refused");
    }

    @Test
    void generatedExomlEscapesUrlsAndText() {
        String x = LegsService.streamXml("wss://bot.example/ws?a=1&b=\"2\"");
        assertTrue(x.contains("a=1&amp;b=&quot;2&quot;"));
        assertEquals(List.of("StartStream"), LegsService.validateExoml(x, false));
    }

    // ---------------------------------------------------------------- host

    @Test
    void legsRunOnlyOnTheMumbaiHost() {
        assertEquals("https://cpaas-api.in.exotel.com", LegsService.cpaasBase("https://api.in.exotel.com"));
        assertEquals("https://cpaas-api.in.exotel.com", LegsService.cpaasBase(null));
        assertThrows(IllegalStateException.class, () -> LegsService.cpaasBase("https://api.exotel.com"));
    }

    // ---------------------------------------------------------------- outbound bot call (poll-driven)

    /** Fake Legs API: plays back the event history step by step, records every request. */
    static class FakeLegs implements LegsService.Api {
        final List<String> requests = new CopyOnWriteArrayList<>();
        final List<String> history = new ArrayList<>();
        final List<String[]> script; // events that appear, one per poll
        int poll = 0;

        FakeLegs(List<String[]> script) { this.script = script; }

        @Override
        public LegsService.Resp call(String method, String path, String json) {
            requests.add(method + " " + path + (json != null && json.contains("exoml") ? " " + json.replaceAll(".*\"exoml\":\"(<Flow><[A-Za-z]+).*", "$1") : ""));
            if (method.equals("POST") && path.equals("/legs"))
                return new LegsService.Resp(202, "{\"response\":{\"data\":{\"leg_sid\":\"LEG123456789\"}}}", "r1");
            if (method.equals("POST")) return new LegsService.Resp(202, "{\"response\":{\"data\":{\"action_sid\":\"A1\",\"created_at\":\"2026-11-11 05:04:24.292345218 +0000 UTC\"}}}", "r2");
            if (poll == 0) { poll++; return new LegsService.Resp(404, "{}", "r3"); } // history not there yet
            if (poll - 1 < script.size()) for (String ev : script.get(poll - 1)) history.add(ev);
            poll++;
            StringBuilder b = new StringBuilder("{\"response\":{\"data\":{\"external_events\":[");
            for (int i = 0; i < history.size(); i++) {
                String[] p = history.get(i).split("@");
                if (i > 0) b.append(',');
                b.append("{\"date_created\":\"").append(p[1]).append("\",\"event_info\":{\"event_name\":\"").append(p[0]).append("\"}}");
            }
            return new LegsService.Resp(200, b.append("]}}}").toString(), "r4");
        }

        long actionsBefore(String marker) {
            int idx = -1;
            for (int i = 0; i < requests.size(); i++) if (requests.get(i).contains(marker)) { idx = i; break; }
            return requests.subList(0, Math.max(idx, 0)).stream().filter(r -> r.contains("/actions")).count();
        }
    }

    private static ObjectNode body() {
        ObjectNode b = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        b.put("contact_uri", "+919999999999");
        return b;
    }

    @Test
    void botIsStreamedOnlyAfterTheAnswerAndTheCallReportsTheLatency() throws Exception {
        FakeLegs api = new FakeLegs(List.of(
            new String[]{"channel_created@2026-11-11T05:04:17.903Z", "leg_ringing@2026-11-11T05:04:20.598Z"},
            new String[]{},
            new String[]{"leg_answered@2026-11-11T05:04:23.687Z"},
            new String[]{"stream_started@2026-11-11T05:04:25.781Z"}));
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertTrue(out.path("ok").asBoolean(), out.toString());
        assertTrue(out.path("botConnected").asBoolean());
        assertEquals(2094, out.path("answerToBotMs").asLong());
        assertEquals(605, out.path("answerToStartStreamMs").asLong(), "measured with Exotel's own timestamps");
        assertEquals("LEG123456789", out.path("legSid").asText());
        long streams = api.requests.stream().filter(r -> r.contains("<Flow><StartStream")).count();
        assertEquals(1, streams, "StartStream is sent exactly once: " + api.requests);
        int answeredPoll = 4; // 404, ringing, nothing, answered
        int firstAction = 0;
        for (int i = 0, gets = 0; i < api.requests.size(); i++) {
            if (api.requests.get(i).startsWith("GET")) gets++;
            if (api.requests.get(i).contains("/actions")) { firstAction = gets; break; }
        }
        assertEquals(answeredPoll, firstAction, "no action while ringing: " + api.requests);
    }


    @Test
    void exotelActionTimestampsAreParsed() {
        assertEquals(java.time.Instant.parse("2026-11-11T05:04:24.292345218Z"), LegsService.exotelTime("2026-11-11 05:04:24.292345218 +0000 UTC"));
        assertNull(LegsService.exotelTime("garbage"));
    }


    @Test
    void anUnansweredCallSendsNoActions() throws Exception {
        FakeLegs api = new FakeLegs(List.of(
            new String[]{"leg_ringing@2026-11-11T05:00:00Z"},
            new String[]{"leg_terminated@2026-11-11T05:00:30Z"}));
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertFalse(out.path("ok").asBoolean());
        assertFalse(out.path("answered").asBoolean());
        assertEquals("The call ended without an answer.", out.path("note").asText());
        assertEquals(0, api.requests.stream().filter(r -> r.contains("/actions")).count());
    }

    @Test
    void aFailedDialStopsAtOnce() throws Exception {
        LegsService.Api api = (m, p, j) -> new LegsService.Resp(401, "{\"response\":{\"error_data\":{\"message\":\"Unauthorized\"}}}", "rq");
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertFalse(out.path("ok").asBoolean());
        assertTrue(out.path("error").asText().contains("no Legs access"), out.toString());
    }

    private static LegsService.Resp dialed() {
        return new LegsService.Resp(202, "{\"response\":{\"data\":{\"leg_sid\":\"LEG123456789\"}}}", "rq");
    }

    @Test
    void aPermanentEventsErrorStopsAndKeepsTheLegSid() throws Exception {
        java.util.concurrent.atomic.AtomicInteger gets = new java.util.concurrent.atomic.AtomicInteger();
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m)) return dialed();
            gets.incrementAndGet();
            return new LegsService.Resp(403, "{\"response\":{\"error_data\":{\"message\":\"Forbidden\"}}}", "rq");
        };
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertEquals(1, gets.get(), "403 is not retried");
        assertEquals("LEG123456789", out.path("legSid").asText());
        assertTrue(out.path("error").asText().contains("403") || out.path("error").asText().toLowerCase().contains("forbidden"), out.toString());
        assertFalse(out.path("note").asText().contains("Still not answered"), out.toString());
    }

    @Test
    void throttlingIsRetriedNotFatal() throws Exception {
        java.util.concurrent.atomic.AtomicInteger gets = new java.util.concurrent.atomic.AtomicInteger();
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) return new LegsService.Resp(202, "{\"response\":{\"data\":{}}}", "rq");
            int n = gets.incrementAndGet();
            if (n == 1) return new LegsService.Resp(429, "{}", "rq");
            String ev = n == 2 ? "leg_answered" : "stream_started";
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":\"" + ev
                + "\"},\"date_created\":\"2026-11-11T05:04:2" + n + "Z\"}]}}}", "rq");
        };
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertTrue(out.path("botConnected").asBoolean(), out.toString());
        assertFalse(out.has("error"), out.toString());
    }

    @Test
    void aLostConnectionAfterDialKeepsTheLegSid() throws Exception {
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m)) return dialed();
            throw new java.io.IOException("connection reset");
        };
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertEquals("LEG123456789", out.path("legSid").asText());
        assertTrue(out.path("error").asText().contains("connection reset"), out.toString());
        assertTrue(out.path("note").asText().contains("Hangup"), out.toString());
    }

    @Test
    void a404AfterTheHistoryAppearedStops() throws Exception {
        java.util.concurrent.atomic.AtomicInteger gets = new java.util.concurrent.atomic.AtomicInteger();
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m)) return dialed();
            int n = gets.incrementAndGet();
            if (n == 1) return new LegsService.Resp(404, "{}", "rq");   // not there yet: keep polling
            if (n == 2) return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":"
                + "{\"event_name\":\"leg_ringing\"},\"date_created\":\"2026-11-11T05:04:20Z\"}]}}}", "rq");
            return new LegsService.Resp(404, "{}", "rq");               // gone after it existed: stop
        };
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertEquals(3, gets.get(), out.toString());
        assertTrue(out.path("error").asText().contains("404"), out.toString());
        assertEquals("LEG123456789", out.path("legSid").asText());
    }

    /** Dial, then the leg is answered on the first read; StartStream answers with the given statuses in turn; stream_started follows a 2xx. */
    private static LegsService.Api answeredThenStartStream(java.util.List<String> actions, int... startStreamStatuses) {
        java.util.concurrent.atomic.AtomicInteger tries = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();
        return (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) {
                actions.add(j.contains("Hangup") ? "Hangup" : "StartStream");
                if (j.contains("Hangup")) return new LegsService.Resp(202, "{\"response\":{\"data\":{}}}", "rq");
                int st = startStreamStatuses[Math.min(tries.getAndIncrement(), startStreamStatuses.length - 1)];
                if (st < 300) started.set(true);
                return new LegsService.Resp(st, "{\"response\":{\"data\":{}}}", "rq");
            }
            String ev = started.get() ? "leg_answered\"},\"date_created\":\"2026-11-11T05:04:21Z\"},{\"event_info\":{\"event_name\":\"stream_started" : "leg_answered";
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":\"" + ev
                + "\"},\"date_created\":\"2026-11-11T05:04:22Z\"}]}}}", "rq");
        };
    }

    @Test
    void startStreamIsRetriedOnThrottlingAndServerErrors() throws Exception {
        java.util.List<String> actions = new java.util.ArrayList<>();
        ObjectNode out = new LegsService().runBotCall(answeredThenStartStream(actions, 429, 503, 202), body(), LegsService.streamXml("wss://bot/x"), 5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertTrue(out.path("botConnected").asBoolean(), out.toString());
        assertEquals(java.util.List.of("StartStream", "StartStream", "StartStream"), actions);
        assertFalse(out.has("hungUp"), out.toString());
    }

    @Test
    void anAnsweredCallIsHungUpWhenStartStreamKeepsFailing() throws Exception {
        java.util.List<String> actions = new java.util.ArrayList<>();
        ObjectNode out = new LegsService().runBotCall(answeredThenStartStream(actions, 503), body(), LegsService.streamXml("wss://bot/x"), 5000, 0, 100, 0);
        assertFalse(out.path("botConnected").asBoolean());
        assertEquals(LegsService.START_STREAM_ATTEMPTS, actions.stream().filter("StartStream"::equals).count(), actions.toString());
        assertEquals("Hangup", actions.get(actions.size() - 1), "no dead air on a billed call: " + actions);
        assertTrue(out.path("hungUp").asBoolean(), out.toString());
        assertTrue(out.path("note").asText().contains("hung up"), out.toString());
    }

    @Test
    void aStartStreamRefusalIsNotRetried() throws Exception {
        java.util.List<String> actions = new java.util.ArrayList<>();
        ObjectNode out = new LegsService().runBotCall(answeredThenStartStream(actions, 400), body(), LegsService.streamXml("wss://bot/x"), 5000, 0, 100, 0);
        assertEquals(java.util.List.of("StartStream", "Hangup"), actions);
        assertTrue(out.path("hungUp").asBoolean(), out.toString());
    }

    @Test
    void anAnsweredCallIsHungUpWhenTheBotNeverConnects() throws Exception {
        java.util.List<String> actions = new java.util.ArrayList<>();
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) { actions.add(j.contains("Hangup") ? "Hangup" : "StartStream"); return new LegsService.Resp(202, "{}", "rq"); }
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":"
                + "\"leg_answered\"},\"date_created\":\"2026-11-11T05:04:22Z\"}]}}}", "rq");
        };
        // Budget is ample; the 100 ms stream window runs out without stream_started.
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, 100, 0);
        assertEquals(java.util.List.of("StartStream", "Hangup"), actions);
        assertTrue(out.path("hungUp").asBoolean(), out.toString());
    }

    @Test
    void theToolRunningOutOfTimeDoesNotHangUpABotThatMayStillBeConnecting() throws Exception {
        java.util.List<String> actions = new java.util.ArrayList<>();
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) { actions.add(j.contains("Hangup") ? "Hangup" : "StartStream"); return new LegsService.Resp(202, "{}", "rq"); }
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":"
                + "\"leg_answered\"},\"date_created\":\"2026-11-11T05:04:22Z\"}]}}}", "rq");
        };
        // The 200 ms budget ends while the 12 s stream window is still open.
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 200, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertEquals(java.util.List.of("StartStream"), actions, "no hangup on a budget exit: " + actions);
        assertFalse(out.has("hungUp"), out.toString());
        assertTrue(out.path("note").asText().contains("still connecting"), out.toString());
    }

    @Test
    void historyErrorsThroughTheStreamWindowDoNotHangUp() throws Exception {
        java.util.List<String> actions = new java.util.ArrayList<>();
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) { actions.add(j.contains("Hangup") ? "Hangup" : "StartStream"); return new LegsService.Resp(202, "{}", "rq"); }
            if (!actions.isEmpty()) return new LegsService.Resp(503, "{}", "rq"); // every read after StartStream fails
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":"
                + "\"leg_answered\"},\"date_created\":\"2026-11-11T05:04:22Z\"}]}}}", "rq");
        };
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, 100, 0);
        assertEquals(java.util.List.of("StartStream"), actions, "state unknown: no hangup");
        assertFalse(out.has("hungUp"), out.toString());
        assertTrue(out.path("note").asText().contains("Hangup"), "gives the hangup command: " + out);
    }

    @Test
    void aGatewayErrorOnStartStreamIsNotTakenAsNotConnected() throws Exception {
        // 502 (may have been applied), then the retry is refused as a duplicate; the bot then shows up.
        java.util.List<String> actions = new java.util.ArrayList<>();
        ObjectNode out = new LegsService().runBotCall(answeredThenStreamAfter(actions, 2, 502, 409), body(), LegsService.streamXml("wss://bot/x"),
            5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertTrue(out.path("botConnected").asBoolean(), out.toString());
        assertFalse(actions.contains("Hangup"), "no hangup on a call the bot may be on: " + actions);
    }

    @Test
    void aGatewayErrorOnStartStreamHangsUpOnlyOnceAbsenceIsSeen() throws Exception {
        java.util.List<String> actions = new java.util.ArrayList<>();
        ObjectNode out = new LegsService().runBotCall(answeredThenStreamAfter(actions, Integer.MAX_VALUE, 504), body(), LegsService.streamXml("wss://bot/x"),
            5000, 0, 100, 0);
        assertEquals("Hangup", actions.get(actions.size() - 1), "history read after the window shows no bot: " + actions);
        assertTrue(out.path("hungUp").asBoolean(), out.toString());
    }

    @Test
    void streamStartedShowingUpLateInTheHistoryIsNotHungUp() throws Exception {
        // stream_started appears in the history 250 ms after StartStream: past the 100 ms window, inside window + 300 ms lag.
        java.util.List<String> actions = new java.util.ArrayList<>();
        long[] acceptedAt = {0};
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) { actions.add(j.contains("Hangup") ? "Hangup" : "StartStream"); acceptedAt[0] = System.currentTimeMillis(); return new LegsService.Resp(202, "{}", "rq"); }
            boolean on = acceptedAt[0] > 0 && System.currentTimeMillis() - acceptedAt[0] > 250;
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":\"leg_answered\"},"
                + "\"date_created\":\"2026-11-11T05:04:22Z\"}" + (on ? ",{\"event_info\":{\"event_name\":\"stream_started\"},\"date_created\":\"2026-11-11T05:04:23Z\"}" : "")
                + "]}}}", "rq");
        };
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, 100, 0, 300);
        assertTrue(out.path("botConnected").asBoolean(), out.toString());
        assertEquals(java.util.List.of("StartStream"), actions);
    }

    /** Answered at once; StartStream answers with the given statuses in turn; stream_started appears after `readsUntilStream` reads following the first StartStream. */
    private static LegsService.Api answeredThenStreamAfter(java.util.List<String> actions, int readsUntilStream, int... statuses) {
        java.util.concurrent.atomic.AtomicInteger tries = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger readsAfter = new java.util.concurrent.atomic.AtomicInteger();
        return (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) {
                actions.add(j.contains("Hangup") ? "Hangup" : "StartStream");
                if (j.contains("Hangup")) return new LegsService.Resp(202, "{}", "rq");
                return new LegsService.Resp(statuses[Math.min(tries.getAndIncrement(), statuses.length - 1)], "{}", "rq");
            }
            boolean on = tries.get() > 0 && readsAfter.incrementAndGet() > readsUntilStream;
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":\"leg_answered\"},"
                + "\"date_created\":\"2026-11-11T05:04:22Z\"}" + (on ? ",{\"event_info\":{\"event_name\":\"stream_started\"},\"date_created\":\"2026-11-11T05:04:23Z\"}" : "")
                + "]}}}", "rq");
        };
    }

    @Test
    void aRefusedStartStreamWithUnreadableHistoryDoesNotHangUp() throws Exception {
        // 409 (the user's endpoint may have started the bot), then every history read fails: state unknown.
        java.util.List<String> actions = new java.util.ArrayList<>();
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) { actions.add(j.contains("Hangup") ? "Hangup" : "StartStream"); return new LegsService.Resp(409, "{}", "rq"); }
            if (!actions.isEmpty()) return new LegsService.Resp(503, "{}", "rq");
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":"
                + "\"leg_answered\"},\"date_created\":\"2026-11-11T05:04:22Z\"}]}}}", "rq");
        };
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, 100, 0);
        assertEquals(java.util.List.of("StartStream"), actions);
        assertFalse(out.has("hungUp"), out.toString());
        assertTrue(out.path("note").asText().contains("Hangup"), out.toString());
    }

    /** Answered at once; StartStream accepted as ACT1; after it the history shows the given stream events (name@action_sid). */
    private static LegsService.Api streamEventsAfterStart(java.util.List<String> actions, java.util.function.LongFunction<String[]> after) {
        long[] at = {0};
        return (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) {
                actions.add(j.contains("Hangup") ? "Hangup" : "StartStream");
                if (!j.contains("Hangup")) at[0] = System.currentTimeMillis();
                return new LegsService.Resp(202, "{\"response\":{\"data\":{\"action_sid\":\"" + (j.contains("Hangup") ? "ACT9" : "ACT1") + "\"}}}", "rq");
            }
            StringBuilder b = new StringBuilder("{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":\"leg_answered\"},\"date_created\":\"2026-11-11T05:04:22Z\"}");
            if (at[0] > 0) for (String ev : after.apply(System.currentTimeMillis() - at[0])) {
                String[] x = ev.split("@");
                b.append(",{\"event_info\":{\"event_name\":\"").append(x[0]).append("\",\"action_sid\":\"").append(x[1]).append("\"},\"date_created\":\"2026-11-11T05:04:29Z\"}");
            }
            return new LegsService.Resp(200, b.append("]}}}").toString(), "rq");
        };
    }

    @Test
    void ourStreamStoppingWithoutStreamStartedHangsUpAtOnce() throws Exception {
        // Live 3 Dec: an unreachable bot URL gave stream_initiated, then stream_stopped (same action_sid), and the leg stayed up.
        java.util.List<String> actions = new java.util.ArrayList<>();
        long t0 = System.currentTimeMillis();
        ObjectNode out = new LegsService().runBotCall(streamEventsAfterStart(actions, ms -> new String[]{"stream_initiated@ACT1", "stream_stopped@ACT1"}),
            body(), LegsService.streamXml("wss://bot/x"), 30_000, 0, LegsService.STREAM_WINDOW_MS, 0, LegsService.HISTORY_LAG_MS);
        assertEquals(java.util.List.of("StartStream", "Hangup"), actions);
        assertTrue(out.path("hungUp").asBoolean(), out.toString());
        assertTrue(System.currentTimeMillis() - t0 < 2_000, "hung up without waiting for the window");
    }

    @Test
    void anotherStreamStoppingIsNotProofOurBotIsOff() throws Exception {
        // The user's endpoint's own stream (another action_sid) stops; our bot comes on 150 ms later.
        java.util.List<String> actions = new java.util.ArrayList<>();
        ObjectNode out = new LegsService().runBotCall(streamEventsAfterStart(actions,
                ms -> ms > 150 ? new String[]{"stream_stopped@OTHER", "stream_started@ACT1"} : new String[]{"stream_stopped@OTHER"}),
            body(), LegsService.streamXml("wss://bot/x"), 5000, 0, 1000, 0);
        assertTrue(out.path("botConnected").asBoolean(), out.toString());
        assertEquals(java.util.List.of("StartStream"), actions, "no hangup on a stream that is not ours");
    }

    @Test
    void aShortBotIdIsRejectedBeforeAnyCall() {
        String r = new LegsService().callBot("+919999999999", "02048566332", "https://me.example/ev", "1333a954", null, null, null);
        assertTrue(r.contains("full ID"), r);
    }

    @Test
    void noRequestStartsThatCouldRunPastTheBudget() throws Exception {
        java.util.concurrent.atomic.AtomicInteger gets = new java.util.concurrent.atomic.AtomicInteger();
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            gets.incrementAndGet();
            Thread.sleep(40); // a slow API: each read takes up to the 50 ms request time
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":"
                + "\"leg_ringing\"},\"date_created\":\"2026-11-11T05:04:22Z\"}]}}}", "rq");
        };
        LegsService svc = new LegsService();
        long t0 = System.currentTimeMillis();
        svc.runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 300, 0, LegsService.STREAM_WINDOW_MS, 50);
        // No read starts later than budget - 50 ms; each takes 40 ms. Margin for a busy CI machine.
        assertTrue(System.currentTimeMillis() - t0 < 300 + 150, "returned after " + (System.currentTimeMillis() - t0) + " ms");
        assertTrue(gets.get() >= 3, "it did poll: " + gets.get());
    }

    @Test
    void aLostConnectionAfterTheAnswerDoesNotHangUp() throws Exception {
        java.util.List<String> actions = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger gets = new java.util.concurrent.atomic.AtomicInteger();
        LegsService.Api api = (m, p, j) -> {
            if ("POST".equals(m) && p.endsWith("/legs")) return dialed();
            if ("POST".equals(m)) { actions.add(j.contains("Hangup") ? "Hangup" : "StartStream"); return new LegsService.Resp(202, "{}", "rq"); }
            if (gets.incrementAndGet() > 1) throw new java.io.IOException("connection reset");
            return new LegsService.Resp(200, "{\"response\":{\"data\":{\"external_events\":[{\"event_info\":{\"event_name\":"
                + "\"leg_answered\"},\"date_created\":\"2026-11-11T05:04:22Z\"}]}}}", "rq");
        };
        ObjectNode out = new LegsService().runBotCall(api, body(), LegsService.streamXml("wss://bot/x"), 5000, 0, LegsService.STREAM_WINDOW_MS, 0);
        assertEquals(java.util.List.of("StartStream"), actions, "state unknown: the bot may be on the call");
        assertTrue(out.path("note").asText().contains("Hangup"), out.toString());
    }

    @Test
    void callBotReturnsBeforeCommonSixtySecondTimeouts() {
        assertTrue(LegsService.MAX_CALL_BOT_MS + 2 * LegsService.REQUEST_MS <= 50_000, "budget + StartStream + hangup stay well under ALB idle / MCP client timeouts");
        assertTrue(LegsService.MAX_CALL_BOT_RING_SEC * 1000L + 5_000 + LegsService.REQUEST_MS < LegsService.MAX_CALL_BOT_MS,
            "the leg stops ringing (plus history lag) before the tool returns, so a late answer never goes unhandled");
    }

    @Test
    void pollingStaysInsideTheAccountRateLimit() {
        assertTrue(60_000 / LegsService.POLL_MS <= 60, "at most ~60 event reads a minute per call (limit 100/min)");
    }

    @Test
    void phoneNumbersAreMaskedInLogs() {
        assertEquals("****3210", com.example.mcp_api.util.LogRedact.number("+919876543210"));
    }

    // ---------------------------------------------------------------- event endpoint: always the caller's own

    @Test
    void eventsUrlIsRequiredAndMustBeHttps() {
        for (String blank : new String[]{null, "", "  "}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> LegsService.eventsUrl(blank));
            assertTrue(e.getMessage().contains("eventsUrl is required"), e.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> LegsService.eventsUrl("http://example.com/events"));
        assertEquals("https://example.com/events", LegsService.eventsUrl(" https://example.com/events "));
    }

    @Test
    void toolsRefuseBeforeAnyRequestWhenEventsUrlIsMissing() {
        LegsService s = new LegsService();
        assertTrue(s.dial("+919999999999", "02048566332", "", null, null, null, null).contains("eventsUrl is required"));
        assertTrue(s.bridgeCreate("legsid0001,legsid0002", "", null, null).contains("eventsUrl is required"));
        assertTrue(s.callBot("+919999999999", "02048566332", "", null, "wss://bot.example.com/ws", null, null).contains("eventsUrl is required"));
    }
}
