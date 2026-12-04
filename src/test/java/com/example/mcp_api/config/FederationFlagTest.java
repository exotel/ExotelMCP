package com.example.mcp_api.config;

import com.example.mcp_api.service.AiAssistService;
import com.example.mcp_api.service.CqaService;
import com.example.mcp_api.service.EngageService;
import com.example.mcp_api.service.ExotelService;
import com.example.mcp_api.service.QuickAudioService;
import com.example.mcp_api.service.RemoteVoicebotTools;
import com.example.mcp_api.service.VoiceBotAdminTools;
import com.example.mcp_api.service.VoiceBotBuilderTools;
import com.example.mcp_api.service.VoiceBotGuideTools;
import com.example.mcp_api.service.VoiceBotService;
import com.example.mcp_api.service.VoiceBotToolsService;
import com.example.mcp_api.service.WhatsAppService;
import com.example.mcp_api.service.setup.SetupTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CV-3871: VOICEBOT_LEGACY_TOOLS unset = federated (the endpoints' tools, the built-in tools they replace hidden);
 * set = the built-in tools only. Built-in tools no endpoint replaces, and other products' tools, are offered either way.
 */
class FederationFlagTest {

    private static final Class<?>[] VOICEBOT_SERVICES = {VoiceBotService.class, VoiceBotAdminTools.class,
            VoiceBotBuilderTools.class, VoiceBotToolsService.class, VoiceBotGuideTools.class};

    private StreamableHttpConfig config;
    private RemoteVoicebotTools remote;

    @BeforeEach
    void setUp() {
        config = new StreamableHttpConfig();
        ReflectionTestUtils.setField(config, "exotelService", mock(ExotelService.class));
        ReflectionTestUtils.setField(config, "quickAudioService", mock(QuickAudioService.class));
        ReflectionTestUtils.setField(config, "cqaService", mock(CqaService.class));
        ReflectionTestUtils.setField(config, "voiceBotService", mock(VoiceBotService.class));
        ReflectionTestUtils.setField(config, "voiceBotAdminTools", mock(VoiceBotAdminTools.class));
        ReflectionTestUtils.setField(config, "setupTools", new SetupTools());
        ReflectionTestUtils.setField(config, "voiceBotToolsService", mock(VoiceBotToolsService.class));
        ReflectionTestUtils.setField(config, "engageService", mock(EngageService.class));
        ReflectionTestUtils.setField(config, "whatsAppService", mock(WhatsAppService.class));
        ReflectionTestUtils.setField(config, "voiceBotBuilderTools", mock(VoiceBotBuilderTools.class));
        ReflectionTestUtils.setField(config, "voiceBotGuideTools", mock(VoiceBotGuideTools.class));
        ReflectionTestUtils.setField(config, "aiAssistService", mock(AiAssistService.class));
        remote = mock(RemoteVoicebotTools.class);
        when(remote.listTools()).thenReturn(List.of(
                Map.of("name", "exotel_voicebot_list_voicebots", "description", "Lists voicebots", "inputSchema", Map.of("type", "object")),
                Map.of("name", "exotel_voicebot_list_tables", "description", "Lists tables", "inputSchema", Map.of("type", "object"))));
        when(remote.callTool(eq("exotel_voicebot_list_voicebots"), anyMap())).thenReturn(
                Map.of("content", List.of(Map.of("type", "text", "text", "[]")), "isError", false));
        when(remote.serves(any())).thenReturn(true);
        ReflectionTestUtils.setField(config, "remoteVoicebotTools", remote);
    }

    @Test
    void everyBuiltInVoicebotToolIsEitherReplacedOrKept() {
        Set<String> builtIn = builtInVoicebotTools();
        assertEquals(57, builtIn.size(), "built-in voicebot and Tools Server tools on main");
        assertTrue(builtIn.containsAll(StreamableHttpConfig.REPLACED_BY_FEDERATED),
                "a replaced name that is not a built-in tool: " + diff(StreamableHttpConfig.REPLACED_BY_FEDERATED, builtIn));
        assertEquals(38, StreamableHttpConfig.REPLACED_BY_FEDERATED.size());
    }

    @Test
    void unsetFlagIsFederated() {
        Set<String> tools = listed();
        for (String replaced : StreamableHttpConfig.REPLACED_BY_FEDERATED) {
            assertFalse(tools.contains(replaced), "hidden when federated: " + replaced);
        }
        assertTrue(tools.containsAll(Set.of("exotel_voicebot_list_voicebots", "exotel_voicebot_list_tables")), "endpoint tools offered");
        assertTrue(tools.containsAll(kept()), "built-in tools no endpoint replaces stay: " + diff(kept(), tools));
        for (String must : List.of("exotel_voicebot_place_call", "exotel_voicebot_call_status", "exotel_voicebot_guide",
                "exotel_voicebot_te_route_list", "exotel_tools_server_corpus_create", "exotel_tools_server_tenant_create")) {
            assertTrue(tools.contains(must), must);
        }
        assertTrue(otherProducts(tools) > 0, "other products' tools stay");

        Map<String, Object> answer = call("exotel_voicebot_list_voicebots");
        assertEquals(false, answer.get("isError"));
        Map<String, Object> hidden = call("exotel_voicebot_list_all");
        assertEquals(true, hidden.get("isError"));
        assertTrue(text(hidden).contains("is switched off on this server"), text(hidden));
    }

    @Test
    void setFlagIsTheOldSetup() {
        ReflectionTestUtils.setField(config, "legacyVoicebotTools", true);
        Set<String> tools = listed();
        assertTrue(tools.containsAll(builtInVoicebotTools()), "every built-in tool: " + diff(builtInVoicebotTools(), tools));
        assertFalse(tools.contains("exotel_voicebot_list_voicebots"), "no endpoint tools");
        assertFalse(tools.contains("exotel_voicebot_list_tables"));
        assertTrue(text(call("exotel_voicebot_list_voicebots")).startsWith("Unknown tool"), "an endpoint tool is not run");
        verify(remote, never()).listTools();
        verify(remote, never()).callTool(any(), anyMap());
    }

    @Test
    void otherProductsAreTheSameEitherWay() {
        Set<String> federated = listed();
        ReflectionTestUtils.setField(config, "legacyVoicebotTools", true);
        Set<String> legacy = listed();
        assertEquals(others(legacy), others(federated));
        assertEquals(kept(), intersection(kept(), federated));
        assertEquals(kept(), intersection(kept(), legacy));
    }

    @Test
    void anEndpointThatOffersThisCallerNothingLeavesItsBuiltInsInPlace() {
        // Prod before its endpoints are switched on, an endpoint that is down, or a caller with admin credentials only.
        when(remote.serves("voicebot")).thenReturn(false);
        Set<String> tools = listed();
        Set<String> voicebotReplaced = StreamableHttpConfig.REPLACED_BY_FEDERATED.stream()
                .filter(n -> n.startsWith("exotel_voicebot_")).collect(Collectors.toSet());
        assertTrue(tools.containsAll(voicebotReplaced), "voicebot built-ins stay: " + diff(voicebotReplaced, tools));
        assertFalse(tools.contains("exotel_tools_server_table_list"), "the Tools Server endpoint still serves, so its built-ins stay hidden");
        assertFalse(String.valueOf(call("exotel_voicebot_list_all")).contains("switched off"), "the built-in is not refused");

        when(remote.serves("tools-server")).thenReturn(false);
        assertTrue(listed().containsAll(StreamableHttpConfig.REPLACED_BY_FEDERATED));
    }

    @Test
    void withoutTheRemoteServiceTheBuiltInsStay() {
        ReflectionTestUtils.setField(config, "remoteVoicebotTools", null);
        assertTrue(listed().containsAll(builtInVoicebotTools()));
    }

    private Set<String> kept() {
        Set<String> kept = new TreeSet<>(builtInVoicebotTools());
        kept.removeAll(StreamableHttpConfig.REPLACED_BY_FEDERATED);
        return kept;
    }

    private static Set<String> builtInVoicebotTools() {
        Set<String> names = new TreeSet<>();
        for (Class<?> c : VOICEBOT_SERVICES) {
            for (Method m : c.getDeclaredMethods()) {
                Tool t = m.getAnnotation(Tool.class);
                if (t != null) names.add(t.name());
            }
        }
        return names;
    }

    private static long otherProducts(Set<String> tools) {
        return others(tools).size();
    }

    private static Set<String> others(Set<String> tools) {
        return tools.stream().filter(n -> !n.startsWith("exotel_voicebot_") && !n.startsWith("exotel_tools_server_"))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static Set<String> intersection(Set<String> a, Set<String> b) {
        Set<String> out = new TreeSet<>(a);
        out.retainAll(b);
        return out;
    }

    private static Set<String> diff(Set<String> a, Set<String> b) {
        Set<String> out = new TreeSet<>(a);
        out.removeAll(b);
        return out;
    }

    @SuppressWarnings("unchecked")
    private Set<String> listed() {
        Map<String, Object> response = ReflectionTestUtils.invokeMethod(config, "createToolsListResponse", (Object) 1);
        List<Map<String, Object>> tools = (List<Map<String, Object>>) ((Map<String, Object>) response.get("result")).get("tools");
        return tools.stream().map(t -> (String) t.get("name")).collect(Collectors.toSet());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(String tool) {
        return (Map<String, Object>) ((Map<String, Object>) ReflectionTestUtils.invokeMethod(
                config, "executeToolCall", 1, Map.of("name", tool, "arguments", Map.of()))).get("result");
    }

    @SuppressWarnings("unchecked")
    private static String text(Map<String, Object> result) {
        return (String) ((List<Map<String, Object>>) result.get("content")).get(0).get("text");
    }
}
