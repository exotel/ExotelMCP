package com.example.mcp_api.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.example.mcp_api.service.AudioPlayerService;
import com.example.mcp_api.service.QuickAudioService;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** VO-6436: with the player switched on, /audio/player?url= only takes https URLs and never reflects markup. */
@SpringBootTest(properties = "exotel.audio.player.enabled=true")
class AudioPlayerEnabledTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private AudioController controller;

    private MockMvc mvc;

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void beansExistWhenEnabled() {
        assertTrue(context.getBeanNamesForType(AudioPlayerService.class).length == 1);
        assertTrue(context.getBeanNamesForType(QuickAudioService.class).length == 1);
    }

    @Test
    void xssPayloadsAreRejected() throws Exception {
        for (String url : new String[] {
                "\"><script>alert(1)</script>",
                "https://example.com/a.mp3\"><script>alert(1)</script>",
                "https://example.com/'onmouseover='alert(1)",
                "javascript:alert(1)",
                "JavaScript://example.com/%0aalert(1)",
                "data:text/html,<script>alert(1)</script>",
                "http://example.com/a.mp3",
                "https:///nohost",
                "https://example.com/a b.mp3"}) {
            mvc.perform(get("/audio/player").param("url", url))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().string(not(containsString("<script>"))));
        }
    }

    @Test
    void httpsUrlIsEscapedIntoThePage() throws Exception {
        mvc.perform(get("/audio/player").param("url", "https://example.com/a.mp3?x=1&y=2"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("value=\"https://example.com/a.mp3?x=1&amp;y=2\"")));
        mvc.perform(get("/audio/player")).andExpect(status().isOk());
    }

    @Test
    void safeUrlCheck() {
        assertTrue(AudioController.isSafeAudioUrl("https://cdn.example.com/x.mp3"));
        assertTrue(AudioController.isSafeAudioUrl("HTTPS://cdn.example.com/x.mp3"));
        assertFalse(AudioController.isSafeAudioUrl("https://cdn.example.com/x.mp3<"));
        assertFalse(AudioController.isSafeAudioUrl("https://cdn.example.com/\u0000"));
        assertFalse(AudioController.isSafeAudioUrl("vbscript:x"));
        assertFalse(AudioController.isSafeAudioUrl("//cdn.example.com/x.mp3"));
    }
}
