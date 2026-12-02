package com.example.mcp_api.service;

import com.example.mcp_api.dto.AuthData;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Review of #20 (pre-existing in main): POSTs must not be resent once they may have reached Exotel. */
class HttpRetryPolicyTest {

    private static final AuthData AUTH = new AuthData("dG9rZW4=", "", "", "", "http://127.0.0.1", "acct", "");

    private static HttpServer serve(int status, String body, AtomicInteger hits) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
            if (b.length > 0) ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        return server;
    }

    @Test
    void aPostThatGotA5xxIsNotResent() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = serve(503, "", hits);
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/Accounts/acct/Calls/connect.json";
            assertThrows(Exception.class, () -> new ExotelService().makeHttpRequest(url, Map.of("From", "1"), AUTH));
            assertEquals(1, hits.get(), "a call could be placed twice");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void a4xxKeepsExotelsReasonWithPhoneNumbersMasked() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = serve(400, "{\"RestException\":{\"Status\":400,\"Message\":\"From 919876543210 is not an ExoPhone\"}}", hits);
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/x";
            Exception e = assertThrows(Exception.class, () -> new ExotelService().makeHttpRequest(url, Map.of("From", "1"), AUTH));
            assertTrue(e.getMessage().contains("is not an ExoPhone"), e.getMessage());
            assertFalse(e.getMessage().contains("919876543210"), e.getMessage());
            assertTrue(e.getMessage().contains("****3210"), e.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retryPolicy() {
        assertTrue(ExotelService.isRetryable(new java.net.ConnectException("refused"), "POST"), "never sent: safe to resend");
        assertTrue(ExotelService.isRetryable(new RuntimeException(new java.net.ConnectException("refused")), "POST"));
        assertFalse(ExotelService.isRetryable(new java.net.SocketTimeoutException("Read timed out"), "POST"), "may have been processed");
        assertFalse(ExotelService.isRetryable(new java.net.SocketException("Connection reset"), "POST"));
        assertFalse(ExotelService.isRetryable(new RuntimeException("Server error: HTTP 503"), "POST"));
        assertTrue(ExotelService.isRetryable(new RuntimeException("Server error: HTTP 503"), "GET"));
        assertTrue(ExotelService.isRetryable(new java.net.SocketTimeoutException("Read timed out"), "GET"));
        assertFalse(ExotelService.isRetryable(new RuntimeException((String) null), "GET"), "null message: no NPE");
        assertFalse(ExotelService.isRetryable(new IllegalArgumentException("Client error: HTTP 400"), "GET"));
    }
}
