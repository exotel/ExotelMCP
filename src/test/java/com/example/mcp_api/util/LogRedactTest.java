package com.example.mcp_api.util;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** VO-6436: log redaction helpers. */
class LogRedactTest {

    @Test
    void numbersKeepOnlyTheLastFourDigits() {
        assertEquals("****3210", LogRedact.number("+919876543210"));
        assertEquals("****3210", LogRedact.number("09876543210"));
        assertEquals("****3210", LogRedact.number("+91 98765-43210"));
        assertEquals("****", LogRedact.number("1234"));
        assertEquals("****", LogRedact.number("abc"));
        assertEquals("", LogRedact.number(null));
        assertEquals(List.of("****3210", "****1111"), LogRedact.numbers(List.of("+919876543210", "08011111111")));
        assertEquals(List.of(), LogRedact.numbers(null));
    }

    @Test
    void digitRunsInTextAreMasked() {
        assertEquals("metadata:https://api.exotel.com:acme1:****3210", LogRedact.digits("metadata:https://api.exotel.com:acme1:09876543210"));
        assertEquals("To ****3210, code 400, year 2026", LogRedact.digits("To 9876543210, code 400, year 2026"));
        assertEquals("", LogRedact.digits(null));
    }

    @Test
    void urlsLoseQueryAndFragment() {
        assertEquals("https://bucket.s3.amazonaws.com/rec/a.mp3?[redacted]",
                LogRedact.url("https://bucket.s3.amazonaws.com/rec/a.mp3?X-Amz-Signature=abc&X-Amz-Credential=AKIA"));
        assertEquals("https://api.exotel.com/v1/Accounts/a/Calls.json?[redacted]",
                LogRedact.url("https://api.exotel.com/v1/Accounts/a/Calls.json?To=09876543210"));
        assertEquals("https://x.example/p?[redacted]", LogRedact.url("https://x.example/p#token=abc"));
        assertEquals("https://x.example/p", LogRedact.url("https://x.example/p"));
        assertEquals("", LogRedact.url(null));
    }

    @Test
    void bodiesAreSizedOrSnippedAndMasked() {
        assertEquals("12 chars", LogRedact.size("{\"a\":\"bcde\"}"));
        assertEquals("no body", LogRedact.size(null));
        String snippet = LogRedact.snippet("{\n \"To\": \"+919876543210\",\n \"Status\": \"failed\" }");
        assertEquals("{ \"To\": \"+****3210\", \"Status\": \"failed\" }", snippet);
        String longBody = "x".repeat(500);
        assertTrue(LogRedact.snippet(longBody).length() <= 201);
        assertEquals("", LogRedact.snippet("  "));
    }

    @org.junit.jupiter.api.Test
    void urlMasksNumbersInThePathToo() {
        String u = LogRedact.url("https://api.exotel.com/v1/Accounts/x/Numbers/+919876543210?a=1");
        org.junit.jupiter.api.Assertions.assertFalse(u.contains("9876543210"), u);
        org.junit.jupiter.api.Assertions.assertTrue(u.endsWith("?[redacted]"), u);
    }
}
