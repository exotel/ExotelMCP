package com.example.mcp_api.controller;

import com.example.mcp_api.service.AudioPlayerService;
import com.example.mcp_api.service.ClientAudioService;
import com.example.mcp_api.service.QuickAudioService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** VO-6436: the demo audio player is off by default — no beans, and /audio/* is a 404 even past the auth filter. */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
class AudioPlayerDisabledTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mvc;

    @Test
    void noAudioBeansByDefault() {
        for (Class<?> type : new Class<?>[] {AudioController.class, AudioPlayerService.class,
                ClientAudioService.class, QuickAudioService.class}) {
            assertTrue(context.getBeanNamesForType(type).length == 0, type.getSimpleName() + " is a bean");
        }
    }

    @Test
    void audioPathsAre404() throws Exception {
        mvc.perform(get("/audio/player").param("url", "https://example.com/a.mp3")).andExpect(status().isNotFound());
        mvc.perform(get("/audio/status")).andExpect(status().isNotFound());
        mvc.perform(get("/audio/files")).andExpect(status().isNotFound());
    }
}
