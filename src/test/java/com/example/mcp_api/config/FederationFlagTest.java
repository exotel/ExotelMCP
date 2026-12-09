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
 * CV-3871: VOICEBOT_LEGACY_TOOLS=false = federated (the endpoints' tools, each built-in tool whose replacement is
 * offered hidden); true, the default = the built-in tools only. Built-in tools no endpoint replaces, and other
 * products' tools, are offered either way.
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
        when(remote.callTool(eq("exotel_voicebot_list_voicebots"), anyMap())).thenReturn(
                Map.of("content", List.of(Map.of("type", "text", "text", "[]")), "isError", false));
        when(remote.callTool(eq("exotel_voicebot_list_tables"), anyMap())).thenReturn(
                Map.of("content", List.of(Map.of("type", "text", "text", "[]")), "isError", false));
        when(remote.prefix()).thenReturn("exotel_voicebot_");
        // The per-call checks and the tools/list snapshot all answer from the same stand-in endpoints.
        when(remote.snapshot()).thenAnswer(invocation -> listing());
        when(remote.listTools()).thenAnswer(invocation -> listing().tools());
        when(remote.serves(any())).thenAnswer(invocation -> listing().serves(invocation.getArgument(0)));
        when(remote.namesFrom(any())).thenAnswer(invocation -> listing().namesFrom(invocation.getArgument(0)));
        ReflectionTestUtils.setField(config, "remoteVoicebotTools", remote);
        ReflectionTestUtils.setField(config, "legacyVoicebotTools", false);
    }

    private boolean voicebotServes = true;
    private boolean toolsServerServes = true;
    /** Endpoint tools (with the prefix) the stand-in endpoints leave out, as a deny list or an older build would. */
    private final Set<String> withheld = new java.util.HashSet<>();

    /** Which endpoints offer this caller tools. */
    private void endpoints(boolean voicebot, boolean toolsServer) {
        voicebotServes = voicebot;
        toolsServerServes = toolsServer;
    }

    /** Every replacement tool of one source, with the prefix: what a current service build lists. */
    private static Set<String> endpointNames(String source) {
        return FederatedToolNames.REPLACEMENTS.entrySet().stream()
                .filter(e -> FederatedToolNames.source(e.getKey()).equals(source))
                .map(e -> "exotel_voicebot_" + e.getValue()).collect(Collectors.toCollection(TreeSet::new));
    }

    private List<Map<String, Object>> tools(String source, boolean serves) {
        if (!serves) return List.of();
        return endpointNames(source).stream().filter(n -> !withheld.contains(n))
                .map(n -> Map.<String, Object>of("name", n, "description", "d", "inputSchema", Map.of("type", "object")))
                .toList();
    }

    private RemoteVoicebotTools.Listing listing() {
        List<Map<String, Object>> voicebot = tools("voicebot", voicebotServes);
        List<Map<String, Object>> toolsServer = tools("tools-server", toolsServerServes);
        Map<String, List<Map<String, Object>>> bySource = new java.util.LinkedHashMap<>();
        bySource.put("voicebot", voicebot);
        bySource.put("tools-server", toolsServer);
        List<Map<String, Object>> all = new java.util.ArrayList<>(voicebot);
        all.addAll(toolsServer);
        return new RemoteVoicebotTools.Listing(bySource, all);
    }

    @Test
    void everyBuiltInVoicebotToolIsEitherReplacedOrKept() {
        Set<String> builtIn = builtInVoicebotTools();
        assertEquals(49, builtIn.size(), "built-in voicebot and Tools Server tools on main");
        assertTrue(builtIn.containsAll(StreamableHttpConfig.REPLACED_BY_FEDERATED),
                "a replaced name that is not a built-in tool: " + diff(StreamableHttpConfig.REPLACED_BY_FEDERATED, builtIn));
        assertEquals(44, StreamableHttpConfig.REPLACED_BY_FEDERATED.size());
        assertEquals(Set.of("exotel_voicebot_place_call", "exotel_voicebot_call_status", "exotel_voicebot_list_phone_numbers",
                "exotel_voicebot_guide", "exotel_tools_server_tenant_create"), kept());
    }

    @Test
    void unsetFlagIsFederated() {
        Set<String> tools = listed();
        for (String replaced : StreamableHttpConfig.REPLACED_BY_FEDERATED) {
            assertFalse(tools.contains(replaced), "hidden when federated: " + replaced);
        }
        assertTrue(tools.containsAll(Set.of("exotel_voicebot_list_voicebots", "exotel_voicebot_list_tables")), "endpoint tools offered");
        assertTrue(tools.containsAll(kept()), "built-in tools no endpoint replaces stay: " + diff(kept(), tools));
        assertTrue(otherProducts(tools) > 0, "other products' tools stay");

        Map<String, Object> answer = call("exotel_voicebot_list_voicebots");
        assertEquals(false, answer.get("isError"));
        Map<String, Object> hidden = call("exotel_voicebot_list_all");
        assertEquals(true, hidden.get("isError"));
        assertTrue(text(hidden).contains("Call exotel_voicebot_list_voicebots instead"), text(hidden));
    }

    @Test
    void oneToolsListReadsTheEndpointsOnce() {
        listed();

        // One snapshot answers everything: which endpoints serve, the Tools Server's names and the endpoint tools.
        // Not a lookup per replaced built-in tool (44), and not a second round at the end of the answer.
        verify(remote, org.mockito.Mockito.times(1)).snapshot();
        verify(remote, never()).serves(any());
        verify(remote, never()).namesFrom(any());
        verify(remote, never()).listTools();
    }

    @Test
    void theToolserverToolsetTakesTheToolsServerEndpointTools() {
        assertEquals(endpointNames("tools-server"), endpointTools(listedWith("toolserver")));
        assertEquals(endpointNames("voicebot"), endpointTools(listedWith("voicebot")));
        assertEquals(Set.of(), endpointTools(listedWith("cqa")));
    }

    @Test
    void aBuiltInStaysWhenItsOwnReplacementIsNotOffered() {
        // A deny-listed or read-only-filtered replacement, or a service build without it: the endpoint still lists
        // other tools, but this one built-in must stay, and nothing may send the caller to a tool it cannot call.
        withheld.add("exotel_voicebot_get_voicebot_config");
        withheld.add("exotel_voicebot_list_tables");

        Set<String> tools = listed();
        assertTrue(tools.contains("exotel_voicebot_get_details"), "its replacement is not offered");
        assertTrue(tools.contains("exotel_tools_server_table_list"), "its replacement is not offered");
        assertFalse(tools.contains("exotel_voicebot_list_all"), "its replacement is offered");
        assertFalse(tools.contains("exotel_tools_server_table_get"), "its replacement is offered");

        String builtIn = String.valueOf(call("exotel_voicebot_get_details"));
        assertFalse(builtIn.contains("instead") || builtIn.contains("switched off"), "the built-in runs, no redirect: " + builtIn);
        assertTrue(text(call("exotel_voicebot_list_all")).contains("Call exotel_voicebot_list_voicebots instead"));

        String page = "Use exotel_voicebot_get_details, then exotel_voicebot_list_all.";
        when(((VoiceBotGuideTools) ReflectionTestUtils.getField(config, "voiceBotGuideTools")).guide(any())).thenReturn(page);
        assertTrue(text(call("exotel_voicebot_guide")).endsWith("Use exotel_voicebot_get_details, then exotel_voicebot_list_voicebots."),
                "only a name whose replacement is offered is rewritten");
    }

    @Test
    void theDefaultIsTheBuiltInTools() {
        StreamableHttpConfig fresh = new StreamableHttpConfig();
        assertEquals(true, ReflectionTestUtils.getField(fresh, "legacyVoicebotTools"),
                "a deploy that sets nothing keeps the built-in tools until VOICEBOT_LEGACY_TOOLS=false");
    }

    @Test
    void anEmptyVoicebotUrlLeavesTheToolsServerEndpointUsable() {
        // VOICEBOT_BASE_URL empty, TOOLS_SERVER_BASE_URL set: the voicebot endpoint is off, the Tools Server's is on.
        ReflectionTestUtils.setField(config, "voicebotBaseUrl", "");
        endpoints(false, true);

        Set<String> tools = listed();
        assertTrue(tools.contains("exotel_voicebot_list_tables"), "the Tools Server endpoint's tools are listed");
        assertFalse(tools.contains("exotel_tools_server_table_list"), "and replace their built-ins");
        Map<String, Object> result = call("exotel_voicebot_list_tables");
        assertEquals(false, result.get("isError"), "an endpoint tool is not switched off by its prefix: " + text(result));
        verify(remote).callTool(eq("exotel_voicebot_list_tables"), anyMap());
        assertTrue(text(call("exotel_voicebot_bot_create")).contains("is switched off on this server"),
                "the voicebot built-ins are off");
    }

    @Test
    void descriptionsAndGuidePagesShowTheCallersToolNames() {
        String placeCall = description("exotel_voicebot_place_call");
        assertTrue(placeCall.contains("exotel_voicebot_list_voicebots"), placeCall);
        assertFalse(placeCall.contains("exotel_voicebot_list_all"), placeCall);

        String page = "Call exotel_voicebot_list_all, then `tool_create`. exotel_voicebot_place_call stays.";
        when(((VoiceBotGuideTools) ReflectionTestUtils.getField(config, "voiceBotGuideTools")).guide(any())).thenReturn(page);
        String federated = text(call("exotel_voicebot_guide"));
        assertTrue(federated.startsWith(StreamableHttpConfig.FEDERATED_GUIDE_NOTE), federated);
        assertTrue(federated.endsWith("Call exotel_voicebot_list_voicebots, then `create_tool`. exotel_voicebot_place_call stays."), federated);

        endpoints(true, false);
        assertTrue(text(call("exotel_voicebot_guide")).endsWith("Call exotel_voicebot_list_voicebots, then `tool_create`. exotel_voicebot_place_call stays."));

        ReflectionTestUtils.setField(config, "legacyVoicebotTools", true);
        assertEquals(page, text(call("exotel_voicebot_guide")), "the legacy setup shows the page as written");
        assertTrue(description("exotel_voicebot_place_call").contains("exotel_voicebot_list_all"));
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
        endpoints(false, true);
        Set<String> tools = listed();
        Set<String> voicebotReplaced = StreamableHttpConfig.REPLACED_BY_FEDERATED.stream()
                .filter(n -> n.startsWith("exotel_voicebot_")).collect(Collectors.toSet());
        assertTrue(tools.containsAll(voicebotReplaced), "voicebot built-ins stay: " + diff(voicebotReplaced, tools));
        assertFalse(tools.contains("exotel_tools_server_table_list"), "the Tools Server endpoint still serves, so its built-ins stay hidden");
        assertFalse(String.valueOf(call("exotel_voicebot_list_all")).contains("switched off"), "the built-in is not refused");

        endpoints(false, false);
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

    private Set<String> listedWith(String toolsets) {
        org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setParameter("toolsets", toolsets);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            return listed();
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    private static Set<String> endpointTools(Set<String> tools) {
        Set<String> all = new TreeSet<>(endpointNames("voicebot"));
        all.addAll(endpointNames("tools-server"));
        return intersection(tools, all);
    }

    @SuppressWarnings("unchecked")
    private String description(String tool) {
        Map<String, Object> response = ReflectionTestUtils.invokeMethod(config, "createToolsListResponse", (Object) 1);
        List<Map<String, Object>> tools = (List<Map<String, Object>>) ((Map<String, Object>) response.get("result")).get("tools");
        return tools.stream().filter(t -> tool.equals(t.get("name"))).map(t -> (String) t.get("description")).findFirst().orElseThrow();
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
