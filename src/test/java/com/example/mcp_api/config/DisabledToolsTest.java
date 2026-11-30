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

import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** A tool named in exotel.tools.disabled is neither listed nor run; every other tool stays as it was. */
class DisabledToolsTest {

    private static final String ROUTE_CREATE = "exotel_voicebot_te_route_create";
    private static final String CORPUS_CREATE = "exotel_tools_server_corpus_create";

    private StreamableHttpConfig config;
    private VoiceBotBuilderTools builderTools;
    private VoiceBotToolsService toolsService;

    @BeforeEach
    void setUp() {
        config = new StreamableHttpConfig();
        builderTools = mock(VoiceBotBuilderTools.class);
        toolsService = mock(VoiceBotToolsService.class);
        ReflectionTestUtils.setField(config, "exotelService", mock(ExotelService.class));
        ReflectionTestUtils.setField(config, "quickAudioService", mock(QuickAudioService.class));
        ReflectionTestUtils.setField(config, "cqaService", mock(CqaService.class));
        ReflectionTestUtils.setField(config, "voiceBotService", mock(VoiceBotService.class));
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
    void nothingIsDisabledWhenTheSettingIsEmpty() {
        assertTrue(listed().containsAll(Set.of(ROUTE_CREATE, CORPUS_CREATE)));
    }

    @Test
    void aDisabledToolIsNotListedAndNotRun() {
        Set<String> before = listed();
        ReflectionTestUtils.setField(config, "disabledTools", " " + ROUTE_CREATE + " , " + CORPUS_CREATE + ",");

        Set<String> after = listed();
        assertFalse(after.contains(ROUTE_CREATE));
        assertFalse(after.contains(CORPUS_CREATE));
        assertEquals(before.size() - 2, after.size(), "only the two named tools left the list");

        for (String tool : List.of(ROUTE_CREATE, CORPUS_CREATE)) {
            Map<String, Object> result = call(tool);
            assertEquals(true, result.get("isError"), tool);
            assertTrue(text(result).contains("is switched off on this server"), text(result));
        }
        verifyNoInteractions(builderTools, toolsService);
    }

    @Test
    void otherToolsStillRun() {
        ReflectionTestUtils.setField(config, "disabledTools", ROUTE_CREATE);

        Map<String, Object> result = call("exotel_setup_guide");

        assertEquals(false, result.get("isError"));
    }

    @Test
    void theShippedDefaultSwitchesOffTheRouteToolsAndTheTwoKnowledgeBaseWriteTools() throws Exception {
        Properties shipped = new Properties();
        // The test classpath has its own application.properties, so read the shipped file by path.
        try (InputStream in = java.nio.file.Files.newInputStream(java.nio.file.Path.of("src/main/resources/application.properties"))) {
            shipped.load(in);
        }
        String value = shipped.getProperty("exotel.tools.disabled");
        Set<String> off = Arrays.stream(value.substring(value.indexOf(':') + 1, value.lastIndexOf('}')).split(","))
                .collect(Collectors.toSet());

        assertTrue(listedWith("").containsAll(off), "every name in the default is a real tool: " + off);
        assertEquals(10, off.size());
        assertEquals(8, off.stream().filter(n -> n.startsWith("exotel_voicebot_te_")).count());
        assertTrue(off.containsAll(Set.of(CORPUS_CREATE, "exotel_tools_server_corpus_documents_update")));

        ReflectionTestUtils.setField(config, "disabledTools", String.join(",", off));
        assertTrue(listed().stream().noneMatch(n -> n.startsWith("exotel_voicebot_te_")));
    }

    // ---------------------------------------------------------------- helpers

    private Set<String> listedWith(String disabled) {
        Object saved = ReflectionTestUtils.getField(config, "disabledTools");
        ReflectionTestUtils.setField(config, "disabledTools", disabled);
        try {
            return listed();
        } finally {
            ReflectionTestUtils.setField(config, "disabledTools", saved);
        }
    }

    @SuppressWarnings("unchecked")
    private Set<String> listed() {
        Map<String, Object> response = ReflectionTestUtils.invokeMethod(config, "createToolsListResponse", (Object) 1);
        List<Map<String, Object>> tools = (List<Map<String, Object>>) ((Map<String, Object>) response.get("result")).get("tools");
        return tools.stream().map(t -> (String) t.get("name")).collect(Collectors.toSet());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(String tool) {
        Map<String, Object> response = ReflectionTestUtils.invokeMethod(config, "executeToolCall", 1,
                Map.of("name", tool, "arguments", Map.of()));
        return (Map<String, Object>) response.get("result");
    }

    @SuppressWarnings("unchecked")
    private static String text(Map<String, Object> result) {
        return (String) ((List<Map<String, Object>>) result.get("content")).get(0).get("text");
    }
}
