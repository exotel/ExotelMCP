package com.example.mcp_api.service;

import com.example.mcp_api.auth.AuthContext;
import com.example.mcp_api.auth.AuthCredentials;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/**
 * Duplicate protection for the tools that cost money or ring a phone (SMS, WhatsApp, calls, campaigns).
 * An agent that times out and retries must not place a second call or send a second SMS.
 *
 * <ul>
 *   <li>With an {@code idempotency_key}: the same caller repeating the same key within {@link #keyWindow} gets the
 *       first result back and nothing is sent again. The same key with different arguments is refused.</li>
 *   <li>Without a key: the same caller sending the exact same request (same tool, same arguments) again while the
 *       first is still running, or within {@link #duplicateWindow} after it finished, is refused. Passing a new
 *       idempotency_key sends it deliberately.</li>
 * </ul>
 *
 * A request that clearly sent nothing (a validation error, missing credentials, an Exotel 4xx: see {@link #classify})
 * leaves no trace, so a corrected retry, or a retry with the same key, runs again. A request that may have been sent
 * (a timeout, a 5xx, an I/O error) keeps its fingerprint, and a repeat of its key is refused rather than replayed.
 *
 * A caller is the account (account SID, else the calls / voicebot account id, else a hash of the credentials).
 * State is in memory on this instance; all access is synchronized. Bounds: {@link #maxPerCaller} live entries per
 * caller in each table, so one account cannot fill a table and block or unprotect the others;
 * {@link #maxEntries} per table overall; {@link #maxStoredResultChars} per stored result. A live idempotency key is
 * never evicted (a full table refuses new keyed requests); the 30 s fingerprint table drops its oldest entries only when
 * the overall bound is hit.
 */
@Component
public class BilledToolGuard {

    private static final Logger logger = LoggerFactory.getLogger(BilledToolGuard.class);

    /** Tools that bill the account or ring a real phone. */
    public static final Set<String> BILLED_TOOLS = Set.of(
            "exotel_sms_send_single",
            "exotel_sms_send_bulk_same_message",
            "exotel_sms_send_bulk_personalized",
            "exotel_voice_call_initiate",
            "exotel_voice_connect_two_numbers",
            "exotel_voice_connect_to_call_flow",
            "exotel_connect_voice_ai",
            "exotel_whatsapp_send_message",
            "exotel_engage_create_sms_campaign",
            "exotel_voicebot_place_call",
            "exotel_legs_dial",
            "exotel_legs_call_bot");

    public static final String KEY_PARAM = "idempotency_key";
    private static final String KEY_PARAM_CAMEL = "idempotencyKey";
    static final int MAX_KEY_LENGTH = 200;


    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final Duration keyWindow;
    private final Duration duplicateWindow;
    private final int maxEntries;
    private final int maxPerCaller;
    private final int maxStoredResultChars;
    private final LongSupplier clock;

    /** caller + key -> entry */
    private final LinkedHashMap<String, Entry> byKey = new LinkedHashMap<>();
    /** request fingerprint (caller + tool + arguments) -> who sent it and when it finished */
    private final LinkedHashMap<String, Seen> byFingerprint = new LinkedHashMap<>();
    /** caller -> live entries in byKey / byFingerprint (for the per-caller bound) */
    private final Map<String, Integer> keysPerCaller = new java.util.HashMap<>();
    private final Map<String, Integer> fingerprintsPerCaller = new java.util.HashMap<>();

    private record Seen(String caller, long at) { }
    /** request fingerprint -> number of such requests running now (always removed when they finish) */
    private final Map<String, Integer> inFlight = new java.util.HashMap<>();

    /** What a finished billed tool call did. */
    public enum Outcome { SENT, NOT_SENT, MAYBE_SENT }

    private static final java.util.regex.Pattern MAYBE_SENT_TEXT = java.util.regex.Pattern.compile(
            "(?i)(time ?out|timed out|server error|service unavailable|\\b(http|error) 5\\d\\d\\b|connection reset|broken pipe"
                    + "|socket|i/o error|unexpected end|premature|tool execution failed)");
    private static final java.util.regex.Pattern NOT_SENT_TEXT = java.util.regex.Pattern.compile(
            "(?i)(nothing was sent|client error: http 4\\d\\d|\\(http 4\\d\\d|^error 4\\d\\d\\b)");
    /** Answers given before any request leaves this server (missing or malformed arguments, missing credentials). */
    private static final java.util.regex.Pattern PRE_SEND_TEXT = java.util.regex.Pattern.compile(
            "(?i)(^missing |^unknown tool|^error: [\\w .\\[\\]-]{1,60} (is|are) required\\b|\\bmust be (a |an |one of |at )|\\bneeds your\\b"
                    + "|^invalid argument:)");

    private static final class Entry {
        final String fingerprint;
        final String caller;
        final long createdAt;
        String result;      // null while the first request is still running
        boolean resultTruncated;
        boolean maybeSent;  // the first request failed in a way that may still have sent it

        Entry(String fingerprint, String caller, long createdAt) {
            this.fingerprint = fingerprint;
            this.caller = caller;
            this.createdAt = createdAt;
        }
    }

    /** What the dispatcher does with a billed call. */
    public static final class Decision {
        private final boolean proceed;
        private final String response;   // the text to return when not proceeding
        private final boolean isError;
        private final String note;       // extra line for the caller (replays)
        private final String entryKey;   // non-null when a keyed entry must be completed
        private final String fingerprint;
        private final BilledToolGuard owner;
        private String toolName = "";
        private String caller = "";
        private boolean done;

        private Decision(boolean proceed, String response, boolean isError, String note, String entryKey,
                         String fingerprint, BilledToolGuard owner) {
            this.proceed = proceed;
            this.response = response;
            this.isError = isError;
            this.note = note;
            this.entryKey = entryKey;
            this.fingerprint = fingerprint;
            this.owner = owner;
        }

        static Decision go(String entryKey, String fingerprint, BilledToolGuard owner) {
            return new Decision(true, null, false, null, entryKey, fingerprint, owner);
        }
        static Decision replay(String result, String note) { return new Decision(false, result, false, note, null, null, null); }
        static Decision refuse(String message) { return new Decision(false, message, true, null, null, null, null); }

        /** True: run the tool, then call {@link #complete(String)}. False: return {@link #response()} as is. */
        public boolean proceed() { return proceed; }
        public String response() { return response; }
        public boolean isError() { return isError; }
        public String note() { return note; }

        /**
         * Records how the tool finished (see {@link BilledToolGuard#classify}): a success is kept so a repeat of the
         * same idempotency_key gets it back; a request that sent nothing is forgotten. Only the first call counts.
         */
        public void complete(String result) {
            complete(result, false);
        }

        /** {@code threw}: the tool method threw instead of returning, which may have happened after sending. */
        public void complete(String result, boolean threw) {
            if (owner == null || done) return;
            done = true;
            Outcome outcome = classify(result, threw);
            if (outcome == Outcome.MAYBE_SENT) {
                logger.warn("Billed tool {} for {} ended in an error that may have sent it; retries with its key are blocked",
                        toolName, caller);
            }
            owner.finish(entryKey, fingerprint, caller, result, outcome);
        }
    }

    public BilledToolGuard() {
        this(Duration.ofMinutes(10), Duration.ofSeconds(30), 5_000, 200, 16_384, System::currentTimeMillis);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BilledToolGuard(
            @Value("${exotel.billed.idempotency-window-seconds:600}") long keyWindowSeconds,
            @Value("${exotel.billed.duplicate-window-seconds:30}") long duplicateWindowSeconds,
            @Value("${exotel.billed.max-entries:5000}") int maxEntries,
            @Value("${exotel.billed.max-per-account:200}") int maxPerCaller) {
        this(Duration.ofSeconds(keyWindowSeconds), Duration.ofSeconds(duplicateWindowSeconds), maxEntries, maxPerCaller,
                16_384, System::currentTimeMillis);
    }

    BilledToolGuard(Duration keyWindow, Duration duplicateWindow, int maxEntries, int maxStoredResultChars, LongSupplier clock) {
        this(keyWindow, duplicateWindow, maxEntries, maxEntries, maxStoredResultChars, clock);
    }

    BilledToolGuard(Duration keyWindow, Duration duplicateWindow, int maxEntries, int maxPerCaller, int maxStoredResultChars,
                    LongSupplier clock) {
        this.keyWindow = keyWindow;
        this.duplicateWindow = duplicateWindow;
        this.maxEntries = Math.max(1, maxEntries);
        this.maxPerCaller = Math.max(1, Math.min(maxPerCaller, this.maxEntries));
        this.maxStoredResultChars = Math.max(256, maxStoredResultChars);
        this.clock = clock;
    }

    public static boolean isBilled(String toolName) {
        return toolName != null && BILLED_TOOLS.contains(toolName);
    }

    /** Sentence appended to a billed tool's description in tools/list. */
    public String describe() {
        return " Duplicate guard (per server instance): the exact same request (same arguments) while the first is still "
                + "running, or within " + duplicateWindow.toSeconds() + " s after it finished, is refused, and an optional "
                + "idempotency_key makes retries safe (same key within " + keyWindow.toMinutes()
                + " min returns the first result; nothing is sent again).";
    }

    /** Schema description of the idempotency_key parameter. */
    public String keyParamDescription() {
        return "Optional. A unique string you choose for this send (e.g. a UUID), up to " + MAX_KEY_LENGTH + " characters. "
                + "Repeating a call with the same idempotency_key within " + keyWindow.toMinutes() + " min returns the "
                + "first result instead of sending again, so reuse it when you retry after a timeout. Use a new key to "
                + "send again on purpose.";
    }

    /** Decide for the current request's caller. */
    public Decision begin(String toolName, Map<String, Object> arguments) {
        return begin(callerId(AuthContext.current()), toolName, arguments);
    }

    public Decision begin(String caller, String toolName, Map<String, Object> arguments) {
        Decision d = decide(caller, toolName, arguments);
        d.toolName = toolName;
        d.caller = caller;
        // Every refusal or replay is a support question later ("my SMS was not sent"): one line, no arguments.
        if (!d.proceed()) logger.info("Billed tool {} not run for {}: {}", toolName, caller, refusalReason(d));
        return d;
    }

    static String refusalReason(Decision d) {
        if (!d.isError()) return "key_replay";
        String r = String.valueOf(d.response());
        if (r.contains("may have been sent")) return "key_maybe_sent";
        if (r.contains("is still running")) return "inflight";
        if (r.contains(" s ago")) return "duplicate_window";
        if (r.contains("different request")) return "key_reused";
        if (r.contains("from this account")) return "account_limit";
        if (r.contains("too many billed requests")) return "table_full";
        return "invalid_key";
    }

    private synchronized Decision decide(String caller, String toolName, Map<String, Object> arguments) {
        long now = clock.getAsLong();
        prune(now);
        Object rawKey = arguments == null ? null : arguments.get(KEY_PARAM);
        if (rawKey == null && arguments != null) rawKey = arguments.get(KEY_PARAM_CAMEL);
        String key = rawKey == null ? null : String.valueOf(rawKey).trim();
        if (key != null && key.isEmpty()) key = null;
        if (key != null && (key.length() > MAX_KEY_LENGTH || key.chars().anyMatch(Character::isISOControl))) {
            return Decision.refuse("Error: idempotency_key must be 1-" + MAX_KEY_LENGTH
                    + " printable characters. Nothing was sent.");
        }

        String fingerprint = fingerprint(caller, toolName, arguments);
        if (key == null) {
            if (inFlight.containsKey(fingerprint)) {
                return Decision.refuse("Error: duplicate request refused. The same " + toolName + " request with the same "
                        + "arguments is still running, so this looks like a retry and nothing was sent again. Wait for the "
                        + "first request's result. To send it again on purpose, call the tool with a new idempotency_key.");
            }
            Seen seen = byFingerprint.get(fingerprint);
            if (seen != null && now - seen.at() < duplicateWindow.toMillis()) {
                long ago = Math.max(0, (now - seen.at()) / 1000);
                return Decision.refuse("Error: duplicate request refused. The same " + toolName + " request with the same "
                        + "arguments finished " + ago + " s ago, so this looks like a retry and nothing was sent again. "
                        + "Check the first request's result (e.g. its status or delivery tool) before resending. To send it "
                        + "again on purpose, call the tool with a new idempotency_key.");
            }
            if (fingerprintsPerCaller.getOrDefault(caller, 0) >= maxPerCaller) {
                logger.warn("Billed tool duplicate table: {} has {} sends in the last {} s; refusing", caller,
                        maxPerCaller, duplicateWindow.toSeconds());
                return Decision.refuse(accountLimitMessage(duplicateWindow));
            }
            inFlight.merge(fingerprint, 1, Integer::sum);
            return Decision.go(null, fingerprint, this);
        }

        String entryKey = sha256(caller + "\u0000" + key);
        Entry entry = byKey.get(entryKey);
        if (entry != null) {
            if (!entry.fingerprint.equals(fingerprint)) {
                return Decision.refuse("Error: idempotency_key '" + key + "' was already used within the last "
                        + keyWindow.toMinutes() + " min for a different request (another tool or other arguments). "
                        + "Nothing was sent. Use a new idempotency_key for a new request.");
            }
            if (entry.maybeSent) {
                return Decision.refuse("Error: a previous attempt with idempotency_key '" + key + "' failed in a way that "
                        + "means it may have been sent. Nothing was sent again. Check its status (call or SMS details) "
                        + "before retrying with a new idempotency_key.");
            }
            if (entry.result == null) {
                return Decision.refuse("Error: the first request with idempotency_key '" + key + "' is still running. "
                        + "Nothing was sent again. Wait for it, then repeat this call with the same key to get its result.");
            }
            return Decision.replay(entry.result, "Not sent again: this is the stored result of the first " + toolName
                    + " request with idempotency_key '" + key + "'" + (entry.resultTruncated ? " (truncated)" : "")
                    + ". To send again on purpose, use a new idempotency_key.");
        }
        // Never evict a live key (in flight, maybe-sent or within its window): a retry would then send again.
        // prune() already removed expired keys, so a full table means every entry is live: refuse, nothing sent.
        if (keysPerCaller.getOrDefault(caller, 0) >= maxPerCaller) {
            logger.warn("Billed tool idempotency table: {} has {} live keys; refusing a new keyed request", caller, maxPerCaller);
            return Decision.refuse(accountLimitMessage(keyWindow));
        }
        if (byKey.size() >= maxEntries) {
            logger.warn("Billed tool idempotency table full ({} live keys): refusing a new keyed request", byKey.size());
            return Decision.refuse("Error: the server is handling too many billed requests right now. Nothing was sent. "
                    + "Retry in a minute with the same idempotency_key.");
        }
        Entry fresh = new Entry(fingerprint, caller, now);
        byKey.put(entryKey, fresh);
        keysPerCaller.merge(caller, 1, Integer::sum);
        inFlight.merge(fingerprint, 1, Integer::sum);
        return Decision.go(entryKey, fingerprint, this);
    }

    private String accountLimitMessage(Duration window) {
        return "Error: too many billed requests from this account in the last " + window.toSeconds() + " s (limit "
                + maxPerCaller + " per server instance). Nothing was sent. Wait a minute and retry with the same "
                + "idempotency_key, or spread the sends out.";
    }

    /**
     * How a billed tool call ended, from its result text. NOT_SENT only for answers this server or Exotel give before
     * anything is accepted: the server's own "Error..." / "Missing ..." / "Unknown tool" answers, a JSON object
     * holding only "message" (the send tools' local validation and error form), "Nothing was sent", or an Exotel 4xx.
     * MAYBE_SENT for timeouts, 5xx, I/O errors, exceptions and any other error, since an unknown failure may have
     * come after the request was written. Everything else is SENT.
     */
    public static Outcome classify(String result, boolean threw) {
        if (threw) return Outcome.MAYBE_SENT;
        if (result == null) return Outcome.NOT_SENT;
        String t = result.strip();
        boolean errorShaped = t.startsWith("Error") || t.startsWith("Missing ") || t.startsWith("Unknown tool")
                || t.startsWith("Invalid argument:")
                || onlyMessageField(t);
        // A result that is not an error (e.g. a placed bot call whose StartStream got 409) was sent, whatever text
        // it carries: only error-shaped answers can be NOT_SENT.
        if (!errorShaped) return Outcome.SENT;
        if (MAYBE_SENT_TEXT.matcher(t).find()) return Outcome.MAYBE_SENT;
        String text = onlyMessageField(t) ? messageField(t) : t;
        if (NOT_SENT_TEXT.matcher(text).find() || PRE_SEND_TEXT.matcher(text).find()) return Outcome.NOT_SENT;
        return Outcome.MAYBE_SENT;
    }

    private static String messageField(String t) {
        try {
            return CANONICAL.readTree(t).path("message").asText("");
        } catch (Exception e) {
            return t;
        }
    }

    private static boolean onlyMessageField(String t) {
        if (!t.startsWith("{")) return false;
        try {
            com.fasterxml.jackson.databind.JsonNode n = CANONICAL.readTree(t);
            return n.isObject() && n.size() == 1 && n.path("message").isTextual();
        } catch (Exception e) {
            return false;
        }
    }

    private synchronized void finish(String entryKey, String fingerprint, String caller, String result, Outcome outcome) {
        long now = clock.getAsLong();
        if (fingerprint != null) {
            inFlight.computeIfPresent(fingerprint, (k, n) -> n > 1 ? n - 1 : null);
            if (outcome != Outcome.NOT_SENT) remember(fingerprint, caller, now);
        }
        if (entryKey == null) return;
        Entry entry = byKey.get(entryKey);
        if (entry == null) return; // evicted meanwhile
        if (outcome == Outcome.NOT_SENT) {
            removeKey(entryKey); // nothing was sent: the same key may be used again
            return;
        }
        if (outcome == Outcome.MAYBE_SENT) {
            entry.maybeSent = true;
            return;
        }
        String text = result == null ? "" : result;
        if (text.length() > maxStoredResultChars) {
            entry.result = text.substring(0, maxStoredResultChars);
            entry.resultTruncated = true;
        } else {
            entry.result = text;
        }
    }

    /** Caller identity for the dedupe tables: an account id, never a secret. */
    static String callerId(AuthCredentials creds) {
        if (creds == null) return "anonymous";
        // Only an account a backend accepted in this request (as for the cqa_login key): an unproven id in the header
        // must not put a caller in another account's dedupe and idempotency namespace.
        java.util.Set<String> proven = creds.accountIdsVerifiedElsewhere();
        if (creds.getAccountSid() != null && proven.contains(creds.getAccountSid())) return "acct:" + creds.getAccountSid().trim();
        if (!proven.isEmpty()) return "acct:" + new java.util.TreeSet<>(proven).first().trim();
        String raw = creds.getRawHeader();
        return raw == null || raw.isBlank() ? "anonymous" : "hdr:" + sha256(raw);
    }

    static String fingerprint(String caller, String toolName, Map<String, Object> arguments) {
        Map<String, Object> normalized = new TreeMap<>();
        if (arguments != null) {
            for (Map.Entry<String, Object> e : arguments.entrySet()) {
                String name = e.getKey();
                if (name == null || KEY_PARAM.equals(name) || KEY_PARAM_CAMEL.equals(name)) continue;
                Object v = e.getValue();
                if (v == null || (v instanceof String s && s.isBlank())) continue; // empty optional == absent
                if (v instanceof String s) v = s.trim();
                normalized.put(snake(name), v);
            }
        }
        String canonical;
        try {
            canonical = CANONICAL.writeValueAsString(normalized);
        } catch (Exception e) {
            canonical = normalized.toString();
        }
        return sha256(caller + "\u0000" + toolName + "\u0000" + canonical);
    }

    /** Clients may send camelCase or snake_case for the same parameter: compare them as one. */
    private static String snake(String name) {
        StringBuilder sb = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (Character.isUpperCase(c)) sb.append('_').append(Character.toLowerCase(c));
            else sb.append(c);
        }
        return sb.toString();
    }

    private void prune(long now) {
        for (Iterator<Map.Entry<String, Entry>> it = byKey.entrySet().iterator(); it.hasNext(); ) {
            Entry e = it.next().getValue();
            if (now - e.createdAt < keyWindow.toMillis()) break; // insertion order == time order
            it.remove();
            decrement(keysPerCaller, e.caller);
        }
        long keep = duplicateWindow.toMillis();
        for (Iterator<Map.Entry<String, Seen>> it = byFingerprint.entrySet().iterator(); it.hasNext(); ) {
            Seen seen = it.next().getValue();
            if (now - seen.at() < keep) break;
            it.remove();
            decrement(fingerprintsPerCaller, seen.caller());
        }
    }

    private void removeKey(String entryKey) {
        Entry e = byKey.remove(entryKey);
        if (e != null) decrement(keysPerCaller, e.caller);
    }

    private void remember(String fingerprint, String caller, long now) {
        Seen old = byFingerprint.remove(fingerprint); // re-insert so the map stays in time order
        if (old != null) decrement(fingerprintsPerCaller, old.caller());
        byFingerprint.put(fingerprint, new Seen(caller, now));
        fingerprintsPerCaller.merge(caller, 1, Integer::sum);
        // Overall bound for the 30 s duplicate table (keys are never evicted; see decide()). Each caller is already
        // held to maxPerCaller, so reaching this takes many accounts at once.
        int dropped = 0;
        for (Iterator<Map.Entry<String, Seen>> it = byFingerprint.entrySet().iterator();
             byFingerprint.size() > maxEntries && it.hasNext(); ) {
            Seen s = it.next().getValue();
            it.remove();
            decrement(fingerprintsPerCaller, s.caller());
            dropped++;
        }
        if (dropped > 0) logger.warn("Billed tool duplicate table full: dropped {} unexpired fingerprint(s)", dropped);
    }

    private static void decrement(Map<String, Integer> counts, String caller) {
        counts.computeIfPresent(caller, (k, n) -> n > 1 ? n - 1 : null);
    }

    synchronized int size() {
        return byKey.size() + byFingerprint.size();
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
