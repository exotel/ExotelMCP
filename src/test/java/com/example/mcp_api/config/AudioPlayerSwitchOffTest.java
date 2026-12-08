package com.example.mcp_api.config;

import com.example.mcp_api.service.QuickAudioService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** VO-6436: exotel_audio_* tools and the open_audio_player prompt exist only when exotel.audio.player.enabled=true. */
class AudioPlayerSwitchOffTest {

    @Test
    void offByDefault() {
        StreamableHttpConfig config = new StreamableHttpConfig();
        ReflectionTestUtils.setField(config, "quickAudioService", null); // not a bean when off
        assertTrue(config.isSwitchedOff("exotel_audio_open_player"));
        assertFalse(listed(config).contains("exotel_audio_open_player"));
        assertFalse(prompts(config).contains("open_audio_player"));
        assertNull(ReflectionTestUtils.invokeMethod(config, "getPromptByName", "open_audio_player"));

        Map<String, Object> result = call(config, "exotel_audio_open_player");
        assertEquals(true, result.get("isError"));
        assertTrue(text(result).contains("is switched off on this server"), text(result));
    }

    @Test
    void onWhenEnabled() {
        StreamableHttpConfig config = new StreamableHttpConfig();
        ReflectionTestUtils.setField(config, "audioPlayerEnabled", true);
        ReflectionTestUtils.setField(config, "quickAudioService", new QuickAudioService());
        assertFalse(config.isSwitchedOff("exotel_audio_open_player"));
        assertTrue(listed(config).contains("exotel_audio_open_player"));
        assertTrue(prompts(config).contains("open_audio_player"));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> listed(StreamableHttpConfig config) {
        Map<String, Object> response = ReflectionTestUtils.invokeMethod(config, "createToolsListResponse", (Object) 1);
        List<Map<String, Object>> tools = (List<Map<String, Object>>) ((Map<String, Object>) response.get("result")).get("tools");
        return tools.stream().map(t -> (String) t.get("name")).collect(Collectors.toSet());
    }

    @SuppressWarnings("unchecked")
    private static Set<String> prompts(StreamableHttpConfig config) {
        Map<String, Object> response = ReflectionTestUtils.invokeMethod(config, "createPromptsListResponse", (Object) 1);
        List<Map<String, Object>> list = (List<Map<String, Object>>) ((Map<String, Object>) response.get("result")).get("prompts");
        return list.stream().map(p -> (String) p.get("name")).collect(Collectors.toSet());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> call(StreamableHttpConfig config, String tool) {
        return (Map<String, Object>) ((Map<String, Object>) ReflectionTestUtils.invokeMethod(
                config, "executeToolCall", 1, Map.of("name", tool, "arguments", Map.of()))).get("result");
    }

    @SuppressWarnings("unchecked")
    private static String text(Map<String, Object> result) {
        return (String) ((List<Map<String, Object>>) result.get("content")).get(0).get("text");
    }
}
