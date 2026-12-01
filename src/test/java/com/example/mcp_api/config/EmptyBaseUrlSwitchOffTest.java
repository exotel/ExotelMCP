package com.example.mcp_api.config;

import com.example.mcp_api.service.AiAssistService;
import com.example.mcp_api.service.CqaService;
import com.example.mcp_api.service.EngageService;
import com.example.mcp_api.service.ExotelService;
import com.example.mcp_api.service.QuickAudioService;
import com.example.mcp_api.service.VoiceBotAdminTools;
import com.example.mcp_api.service.VoiceBotBuilderTools;
import com.example.mcp_api.service.VoiceBotGuideTools;
import com.example.mcp_api.service.VoiceBotService;
import com.example.mcp_api.service.VoiceBotToolsService;
import com.example.mcp_api.service.WhatsAppService;
import com.example.mcp_api.service.setup.SetupTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** A product's base URL set empty (VOICEBOT, TOOLS_SERVER, TE) takes its tools out of tools/list and refuses calls. */
class EmptyBaseUrlSwitchOffTest {

    private StreamableHttpConfig config;
    private VoiceBotBuilderTools builderTools;
    private VoiceBotToolsService toolsService;
    private VoiceBotService voiceBotService;

    @BeforeEach
    void setUp() {
        config = new StreamableHttpConfig();
        builderTools = mock(VoiceBotBuilderTools.class);
        toolsService = mock(VoiceBotToolsService.class);
        voiceBotService = mock(VoiceBotService.class);
        ReflectionTestUtils.setField(config, "exotelService", mock(ExotelService.class));
        ReflectionTestUtils.setField(config, "quickAudioService", mock(QuickAudioService.class));
        ReflectionTestUtils.setField(config, "cqaService", mock(CqaService.class));
        ReflectionTestUtils.setField(config, "voiceBotService", voiceBotService);
        ReflectionTestUtils.setField(config, "voiceBotAdminTools", mock(VoiceBotAdminTools.class));
        ReflectionTestUtils.setField(config, "setupTools", new SetupTools());
        ReflectionTestUtils.setField(config, "voiceBotToolsService", toolsService);
        ReflectionTestUtils.setField(config, "engageService", mock(EngageService.class));
        ReflectionTestUtils.setField(config, "whatsAppService", mock(WhatsAppService.class));
        ReflectionTestUtils.setField(config, "voiceBotBuilderTools", builderTools);
        ReflectionTestUtils.setField(config, "voiceBotGuideTools", mock(VoiceBotGuideTools.class));
        ReflectionTestUtils.setField(config, "aiAssistService", mock(AiAssistService.class));
    }

    @Test
    void byDefaultVoicebotAndToolsServerAreOnAndToolsExtensionIsOff() {
        Set<String> tools = listed();
        assertTrue(tools.contains("exotel_voicebot_bot_create") && count(tools, "exotel_tools_server_") > 0);
        assertEquals(0, count(tools, "exotel_voicebot_te_"), "TE has no default base");
    }

    @Test
    void emptyVoicebotUrlTakesEveryVoicebotToolIncludingTe() {
        Set<String> before = listed();
        urls("", "https://tools-server-prod.mum1.exotel.com", "https://voicebot-te.in.exotel.com/voicebot");

        Set<String> after = listed();
        assertEquals(Set.of("exotel_voicebot_guide"), prefixed(after, "exotel_voicebot_"), "only the read-only guide stays");
        assertEquals(count(before, "exotel_tools_server_"), count(after, "exotel_tools_server_"));
        assertOff("exotel_voicebot_bot_create");
        assertOff("exotel_voicebot_te_route_list");
        verifyNoInteractions(builderTools, voiceBotService);
    }

    @Test
    void emptyToolsServerUrlTakesTheToolsServerTools() {
        urls("https://voicebot.in.exotel.com/voicebot/api/v2", "", "https://voicebot-te.in.exotel.com/voicebot");

        Set<String> after = listed();
        assertEquals(0, count(after, "exotel_tools_server_"));
        assertTrue(after.contains("exotel_voicebot_bot_create") && count(after, "exotel_voicebot_te_") > 0);
        assertOff("exotel_tools_server_tool_list");
        verifyNoInteractions(toolsService);
    }

    @Test
    void emptyTeUrlTakesOnlyTheTeTools() {
        urls("https://voicebot.in.exotel.com/voicebot/api/v2", "https://tools-server-prod.mum1.exotel.com", "");

        Set<String> after = listed();
        assertEquals(0, count(after, "exotel_voicebot_te_"));
        assertTrue(after.contains("exotel_voicebot_bot_create") && count(after, "exotel_tools_server_") > 0);
        assertOff("exotel_voicebot_te_route_create");
        verifyNoInteractions(builderTools);
    }

    @Test
    void allThreeEmptyLeavesEveryOtherProductUntouched() {
        Set<String> before = listed();
        urls("", " ", "");

        Set<String> others = before.stream()
                .filter(n -> !n.startsWith("exotel_voicebot_") && !n.startsWith("exotel_tools_server_"))
                .collect(Collectors.toSet());
        Set<String> after = listed();
        after.remove("exotel_voicebot_guide");
        assertFalse(others.isEmpty());
        assertEquals(others, after);
    }

    // ---------------------------------------------------------------- helpers

    private void urls(String voicebot, String toolsServer, String te) {
        ReflectionTestUtils.setField(config, "voicebotBaseUrl", voicebot);
        ReflectionTestUtils.setField(config, "toolsServerBaseUrl", toolsServer);
        ReflectionTestUtils.setField(config, "teBaseUrl", te);
    }

    @SuppressWarnings("unchecked")
    private void assertOff(String tool) {
        Map<String, Object> result = (Map<String, Object>) ((Map<String, Object>) ReflectionTestUtils.invokeMethod(
                config, "executeToolCall", 1, Map.of("name", tool, "arguments", Map.of()))).get("result");
        assertEquals(true, result.get("isError"), tool);
        String text = (String) ((List<Map<String, Object>>) result.get("content")).get(0).get("text");
        assertTrue(text.contains("is switched off on this server"), text);
    }

    private static long count(Set<String> tools, String prefix) {
        return tools.stream().filter(n -> n.startsWith(prefix)).count();
    }

    private static Set<String> prefixed(Set<String> tools, String prefix) {
        return tools.stream().filter(n -> n.startsWith(prefix)).collect(Collectors.toSet());
    }

    @SuppressWarnings("unchecked")
    private Set<String> listed() {
        Map<String, Object> response = ReflectionTestUtils.invokeMethod(config, "createToolsListResponse", (Object) 1);
        List<Map<String, Object>> tools = (List<Map<String, Object>>) ((Map<String, Object>) response.get("result")).get("tools");
        return tools.stream().map(t -> (String) t.get("name")).collect(Collectors.toSet());
    }
}
