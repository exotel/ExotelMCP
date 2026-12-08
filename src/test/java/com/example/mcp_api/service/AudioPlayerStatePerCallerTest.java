package com.example.mcp_api.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.*;

/** VO-6436: player state is keyed by caller, so one tenant cannot see or change another's playback. */
class AudioPlayerStatePerCallerTest {

    private final AudioPlayerService service = new AudioPlayerService();

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static void as(String authorization) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("Authorization", authorization);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @Test
    void volumeOfOneCallerIsNotSeenByAnother() {
        as("Bearer tenant-a");
        service.setVolume(9);
        assertEquals(9, service.state().volume);

        as("Bearer tenant-b");
        assertEquals(5, service.state().volume);
        service.setVolume(1);

        as("Bearer tenant-a");
        assertEquals(9, service.state().volume);
    }

    @Test
    void callerKeyIsAHashNotTheHeader() {
        as("Bearer secret-value");
        String key = AudioPlayerService.callerKey();
        assertEquals(64, key.length());
        assertFalse(key.contains("secret"));
        RequestContextHolder.resetRequestAttributes();
        assertEquals("local", AudioPlayerService.callerKey());
    }
}
