package com.example.mcp_api.service;

import com.example.mcp_api.auth.AuthCredentials;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The VoiceBot and Tools Server tools against a stand-in for the services' MCP endpoints (CV-3871). */
class RemoteVoicebotToolsTest {

    private static final String HEADER =
            "{\"voicebot_api_key\":\"key1\",\"voicebot_api_token\":\"tok1\",\"voicebot_account_id\":\"acme\"}";
    private static final String TOOLS = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":["
            + "{\"name\":\"list_voicebots\",\"description\":\"d\",\"inputSchema\":{\"type\":\"object\"},\"annotations\":{\"readOnlyHint\":true}},"
            + "{\"name\":\"create_persona\",\"description\":\"d\",\"inputSchema\":{\"type\":\"object\"},\"annotations\":{\"readOnlyHint\":false}},"
            + "{\"name\":\"no_hint\",\"description\":\"d\",\"inputSchema\":{\"type\":\"object\"}},"
            + "{\"name\":\"bad name!\",\"description\":\"d\"}]}}";

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final List<String> authHeaders = new CopyOnWriteArrayList<>();
    private final List<JsonNode> calls = new CopyOnWriteArrayList<>();
    private final AtomicInteger listStatus = new AtomicInteger(200);
    private final AtomicInteger callStatus = new AtomicInteger(200);
    /** How long the stand-in waits before it answers a tools/list. */
    private final AtomicInteger listDelayMillis = new AtomicInteger(0);
    /** How long the stand-in waits before it answers a tools/call. */
    private final AtomicInteger callDelayMillis = new AtomicInteger(0);
    private HttpServer server;
    private RemoteVoicebotTools remote;
    /** The Tools Server source is off (empty base URL) unless a test sets this on {@code remote}. */
    private String toolsServerBaseUrl;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            JsonNode request = mapper.readTree(exchange.getRequestBody().readAllBytes());
            String answer;
            int status = 200;
            if ("tools/list".equals(request.path("method").asText())) {
                try {
                    Thread.sleep(listDelayMillis.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                status = listStatus.get();
                answer = TOOLS;
            } else {
                try {
                    Thread.sleep(callDelayMillis.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                calls.add(request.path("params"));
                status = callStatus.get();
                answer = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"isError\":false}}";
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        // One thread per request, so a stand-in that is still waiting does not hold the next request back.
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();

        remote = new RemoteVoicebotTools();
        remote.prefix = "exotel_voicebot_";
        remote.readOnly = true;
        remote.allowTools = "";
        remote.denyTools = "";
        remote.refreshSeconds = 60;
        remote.sslVerify = true;
        remote.defaultBaseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/voicebot/api/v2";
        remote.toolsServerAllowTools = "";
        remote.toolsServerDenyTools = "";
        toolsServerBaseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/ts";
        remote.toolsServerDefaultBaseUrl = "";
        remote.init();

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthCredentials.REQUEST_ATTRIBUTE, AuthCredentials.parse(HEADER));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        server.stop(0);
    }

    private List<Object> offeredNames() {
        return remote.listTools().stream().map(tool -> tool.get("name")).toList();
    }

    @Test
    void passThroughOffersEveryToolTheServiceLists() {
        remote.readOnly = false;

        assertEquals(List.of("exotel_voicebot_list_voicebots", "exotel_voicebot_create_persona", "exotel_voicebot_no_hint"),
                offeredNames(), "a tool with no read-only hint is offered too");
    }

    @Test
    void passThroughIsTheDefaultSetting() throws Exception {
        java.util.Properties properties = new java.util.Properties();
        try (var in = java.nio.file.Files.newInputStream(java.nio.file.Path.of("src/main/resources/application.properties"))) {
            properties.load(in);
        }
        assertEquals("${REMOTE_VOICEBOT_READ_ONLY:false}", properties.getProperty("exotel.remote.voicebot.allow.read-only"));
        assertEquals("${REMOTE_MAX_CONNECTIONS_PER_HOST:50}", properties.getProperty("exotel.remote.max-connections-per-host"));
        assertEquals("${REMOTE_MAX_CONNECTIONS:100}", properties.getProperty("exotel.remote.max-connections"));
    }

    @Test
    void theUpstreamPoolHasTheConfiguredLimits() throws Exception {
        var pool = RemoteVoicebotTools.connectionManager(true, 50, 100);
        assertEquals(50, pool.getDefaultMaxPerRoute());
        assertEquals(100, pool.getMaxTotal());
        pool.close();
        var defaults = RemoteVoicebotTools.connectionManager(true,
                RemoteVoicebotTools.DEFAULT_MAX_CONNECTIONS_PER_HOST, RemoteVoicebotTools.DEFAULT_MAX_CONNECTIONS);
        assertTrue(defaults.getDefaultMaxPerRoute() > 5, "not the HttpClient default of 5 per host");
        defaults.close();
        assertThrows(IllegalArgumentException.class, () -> RemoteVoicebotTools.connectionManager(true, 0, 10));
        assertThrows(IllegalArgumentException.class, () -> RemoteVoicebotTools.connectionManager(true, 50, 10));
    }

    @Test
    void offersOnlyReadOnlyToolsInReadOnlyModeWithThePrefix() {
        assertEquals(List.of("exotel_voicebot_list_voicebots"), offeredNames());
        assertEquals("/voicebot/api/v1/accounts/acme/mcp", paths.get(0));
        assertEquals("Basic " + Base64.getEncoder().encodeToString("key1:tok1".getBytes(StandardCharsets.UTF_8)),
                authHeaders.get(0), "the caller's own key is sent");
    }

    @Test
    void allowListAddsAWriteToolAndDenyListRemovesATool() {
        remote.allowTools = "create_persona";
        remote.denyTools = "list_voicebots";

        assertEquals(List.of("exotel_voicebot_create_persona"), offeredNames());
    }

    @Test
    void bothSourcesShareThePrefixAndEachHasItsOwnEndpointAndAllowList() {
        remote.toolsServerDefaultBaseUrl = toolsServerBaseUrl;
        remote.toolsServerAllowTools = "create_persona";

        // Both endpoints serve list_voicebots here: it is listed once. create_persona is allowed for the Tools Server only.
        assertEquals(List.of("exotel_voicebot_list_voicebots", "exotel_voicebot_create_persona"), offeredNames());
        assertEquals(List.of("/voicebot/api/v1/accounts/acme/mcp", "/ts/tools/api/v1/tenants/acme/mcp"), paths);

        String callersKey = "Basic " + Base64.getEncoder().encodeToString("key1:tok1".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(callersKey, callersKey), authHeaders, "every source gets the caller's key");

        remote.callTool("exotel_voicebot_create_persona", Map.of());
        assertEquals("/ts/tools/api/v1/tenants/acme/mcp", paths.get(paths.size() - 1), "run by the source that offers it");
        assertEquals("create_persona", calls.get(0).path("name").asText());

        remote.callTool("exotel_voicebot_list_voicebots", Map.of());
        assertEquals("/voicebot/api/v1/accounts/acme/mcp", paths.get(paths.size() - 1), "a name both serve goes to VoiceBot");
        assertNull(remote.callTool("exotel_tools_server_create_persona", Map.of()), "the old prefix is gone");
    }

    @Test
    void everyRemoteCallWritesOneUsageLine() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RemoteVoicebotTools.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            remote.callTool("exotel_voicebot_list_voicebots", Map.of());
        } finally {
            logger.detachAppender(appender);
        }

        List<String> lines = appender.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(line -> line.startsWith("[MCP] remote_tool_call ")).toList();
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("source=voicebot tool=list_voicebots account=acme status=ok is_error=false"),
                lines.get(0));
    }

    @Test
    void listIsCachedBetweenRefreshes() {
        offeredNames();
        offeredNames();

        assertEquals(1, paths.size());
    }

    @Test
    void callForwardsTheUnprefixedNameAndArguments() {
        Map<String, Object> result = remote.callTool("exotel_voicebot_list_voicebots", Map.of("limit", 5));

        assertNotNull(result);
        assertEquals(false, result.get("isError"));
        assertEquals("list_voicebots", calls.get(0).path("name").asText());
        assertEquals(5, calls.get(0).path("arguments").path("limit").asInt());
    }

    @Test
    void aRefusedCallIsSentOnce() {
        remote.readOnly = false;
        for (int status : new int[] {503, 429}) {
            calls.clear();
            callStatus.set(status);
            remote.callTool("exotel_voicebot_create_persona", Map.of("name", "p"));
            assertEquals(1, calls.size(), "a write is not sent again after HTTP " + status);
        }
    }

    @Test
    void namesFromListsOneSourcesTools() {
        remote.readOnly = false;
        assertEquals(Set.of("exotel_voicebot_list_voicebots", "exotel_voicebot_create_persona", "exotel_voicebot_no_hint"),
                remote.namesFrom("voicebot"));
        assertEquals(Set.of(), remote.namesFrom("tools-server"), "a source that is off offers nothing");
    }

    @Test
    void aToolThatIsNotOfferedIsNotForwarded() {
        assertNull(remote.callTool("exotel_voicebot_create_persona", Map.of("name", "x")));
        assertNull(remote.callTool("exotel_voicebot_does_not_exist", Map.of()));
        assertNull(remote.callTool("exotel_send_sms", Map.of()));
        assertTrue(calls.isEmpty());
    }

    @Test
    void aFailureWithNoEarlierListOffersNothingAndACallSaysWhy() {
        listStatus.set(429);

        assertTrue(remote.listTools().isEmpty());
        assertFalse(remote.serves("voicebot"));
        Map<String, Object> result = remote.callTool("exotel_voicebot_list_voicebots", Map.of());
        assertNotNull(result, "not 'unknown tool'");
        assertEquals(true, result.get("isError"));
        assertTrue(result.toString().contains("not available right now") && result.toString().contains("HTTP 429"),
                result.toString());
        assertTrue(calls.isEmpty(), "nothing is forwarded");
        assertNull(remote.callTool("exotel_send_sms", Map.of()), "another product's name is still unknown here");
    }

    @Test
    void aFailureSlowerThanTheFailureTimeIsStillRemembered() {
        // The endpoint fails after 400 ms; a failure is remembered for 200 ms from when it came back. Counted from
        // when the request started, the entry would be stored already expired and every lookup would call again.
        remote.failureCacheMillis = 200;
        listDelayMillis.set(400);
        listStatus.set(503);

        assertFalse(remote.serves("voicebot"));
        assertFalse(remote.serves("voicebot"));
        assertFalse(remote.serves("voicebot"));

        assertEquals(1, paths.size(), "one upstream request for three lookups");
    }

    @Test
    void aToolsListSlowerThanTheListTimeoutFailsAtTheListTimeout() {
        remote.listTimeoutMillis = 300;
        remote.init();
        listDelayMillis.set(2_000);

        long start = System.currentTimeMillis();
        assertFalse(remote.serves("voicebot"));
        long took = System.currentTimeMillis() - start;

        assertTrue(took < 1_500, "failed at the list timeout, not after the endpoint's 2 s: " + took + " ms");
        assertEquals(1, paths.size());
    }

    @Test
    void aToolCallKeepsTheLongerCallTimeout() {
        remote.listTimeoutMillis = 300;
        remote.init();
        callDelayMillis.set(800);

        Map<String, Object> result = remote.callTool("exotel_voicebot_list_voicebots", Map.of());

        assertEquals(false, result.get("isError"), "a call slower than the list timeout still gets its answer");
    }

    @Test
    void bothEndpointsHangingAreEachAskedOnceForOneListing() {
        // Both endpoints on and neither answering in time: one snapshot asks each once, and a second snapshot
        // right after asks neither (the failures are remembered).
        remote.toolsServerDefaultBaseUrl = toolsServerBaseUrl;
        remote.listTimeoutMillis = 300;
        remote.init();
        listDelayMillis.set(2_000);

        long start = System.currentTimeMillis();
        RemoteVoicebotTools.Listing listing = remote.snapshot();
        long took = System.currentTimeMillis() - start;

        assertEquals(Set.of(), listing.servedSources());
        assertTrue(listing.tools().isEmpty());
        assertEquals(2, paths.size(), "one tools/list to each endpoint: " + paths);
        assertTrue(took < 1_500, "two list timeouts, not two endpoint delays: " + took + " ms");

        RemoteVoicebotTools.Listing again = remote.snapshot();
        assertEquals(Set.of(), again.servedSources());
        assertEquals(2, paths.size(), "no further request while the failures are remembered");
    }

    @Test
    void aSnapshotGivesEachSourcesToolsAndTheMergedList() {
        remote.readOnly = false;
        remote.toolsServerDefaultBaseUrl = toolsServerBaseUrl;

        RemoteVoicebotTools.Listing listing = remote.snapshot();

        assertEquals(Set.of("voicebot", "tools-server"), listing.servedSources());
        assertTrue(listing.serves("voicebot") && listing.serves("tools-server"));
        assertEquals(Set.of("exotel_voicebot_list_voicebots", "exotel_voicebot_create_persona", "exotel_voicebot_no_hint"),
                listing.namesFrom("tools-server"));
        assertEquals(3, listing.tools().size(), "both stand-ins list the same names: the voicebot copy is kept");
        assertEquals(2, paths.size());
    }

    @Test
    void aFailedRefreshKeepsServingTheLastList() {
        remote.refreshSeconds = 0;
        assertEquals(List.of("exotel_voicebot_list_voicebots"), offeredNames());

        listStatus.set(429);
        assertEquals(List.of("exotel_voicebot_list_voicebots"), offeredNames());
        assertTrue(remote.serves("voicebot"));
        Map<String, Object> result = remote.callTool("exotel_voicebot_list_voicebots", Map.of());
        assertEquals(false, result.get("isError"));
        assertEquals("list_voicebots", calls.get(0).path("name").asText());
    }

    @Test
    void servesIsPerSource() {
        assertTrue(remote.serves("voicebot"));
        assertFalse(remote.serves("tools-server"), "an empty base URL switches that source off");
    }

    @Test
    void anEmptyBaseUrlSwitchesThatSourceOff() {
        String voicebotBaseUrl = remote.defaultBaseUrl;
        remote.defaultBaseUrl = " ";
        assertTrue(remote.listTools().isEmpty());
        assertNull(remote.callTool("exotel_voicebot_list_voicebots", Map.of()));
        assertTrue(paths.isEmpty(), "a switched-off source is never called");

        remote.toolsServerDefaultBaseUrl = toolsServerBaseUrl;
        assertEquals(List.of("exotel_voicebot_list_voicebots"), offeredNames(), "the other source still works");
        assertEquals("/ts/tools/api/v1/tenants/acme/mcp", paths.get(paths.size() - 1));

        remote.defaultBaseUrl = voicebotBaseUrl;
        remote.toolsServerDefaultBaseUrl = "";
        assertEquals(List.of("exotel_voicebot_list_voicebots"), offeredNames());
        remote.callTool("exotel_voicebot_list_voicebots", Map.of());
        assertEquals("/voicebot/api/v1/accounts/acme/mcp", paths.get(paths.size() - 1));
    }

    @Test
    void withoutVoicebotCredentialsNothingIsCalled() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthCredentials.REQUEST_ATTRIBUTE, AuthCredentials.parse("{\"token\":\"a2V5OnRvaw==\",\"account_sid\":\"acme\"}"));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        assertTrue(remote.listTools().isEmpty());

        assertTrue(paths.isEmpty());
    }
}
