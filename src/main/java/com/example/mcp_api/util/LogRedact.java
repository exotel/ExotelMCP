package com.example.mcp_api.util;

import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;

/**
 * VO-6436: helpers that keep personal data and secrets out of log lines. Phone numbers keep only their last
 * 4 digits, URLs lose their query string and fragment (presigned signatures, searched numbers), and upstream
 * bodies are logged as a size or as a short, digit-masked snippet at DEBUG at most.
 */
public final class LogRedact {

    private static final Pattern LONG_DIGIT_RUN = Pattern.compile("(?<!\\d)\\d{3,}(\\d{4})(?!\\d)");
    private static final int SNIPPET_MAX = 200;

    private LogRedact() {}

    /** A phone number with only its last 4 digits: "+919876543210" -> "****3210"; 4 digits or fewer -> "****". */
    public static String number(String n) {
        if (n == null) return "";
        String d = n.replaceAll("\\D", "");
        return d.length() <= 4 ? "****" : "****" + d.substring(d.length() - 4);
    }

    /** {@link #number} for each element. */
    public static List<String> numbers(Collection<String> ns) {
        if (ns == null) return List.of();
        return ns.stream().map(LogRedact::number).toList();
    }

    /** Masks every run of 7 or more digits (phone numbers) in free text, keeping the last 4. */
    public static String digits(String text) {
        if (text == null) return "";
        return LONG_DIGIT_RUN.matcher(text).replaceAll("****$1");
    }

    /** A URL without its query string or fragment, so presigned signatures and searched numbers stay out of logs. */
    public static String url(String url) {
        if (url == null) return "";
        int cut = url.length();
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        if (q >= 0) cut = q;
        if (h >= 0 && h < cut) cut = h;
        // The path can carry a number too (Numbers/{number}).
        return digits(url.substring(0, cut)) + (cut < url.length() ? "?[redacted]" : "");
    }

    /** Size of an upstream body for an INFO/WARN/ERROR line, in place of the body itself. */
    public static String size(String body) {
        return body == null ? "no body" : body.length() + " chars";
    }

    /** A short, single-line, digit-masked form of an upstream body; for DEBUG lines only. */
    public static String snippet(String body) {
        if (body == null || body.isBlank()) return "";
        String b = digits(body.replaceAll("\\s+", " ").trim());
        return b.length() > SNIPPET_MAX ? b.substring(0, SNIPPET_MAX) + "…" : b;
    }
}
