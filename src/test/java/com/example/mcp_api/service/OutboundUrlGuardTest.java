package com.example.mcp_api.service;

import com.example.mcp_api.auth.AuthCredentials;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** VO-6436 C1: URLs a backend will fetch must be public https URLs; checked without DNS. */
class OutboundUrlGuardTest {

    private static final ObjectMapper M = new ObjectMapper();

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static void bind(String header) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("Authorization", header);
        request.setAttribute(AuthCredentials.REQUEST_ATTRIBUTE, proven(AuthCredentials.parse(header)));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private static String https(String url) {
        return OutboundUrlGuard.problem("f", url, false);
    }

    @Test
    void acceptsPublicHttpsUrls() {
        for (String ok : new String[] {"https://api.example.com/orders?id=1", "https://API.Example.com:8443/x",
                "https://s3.ap-south-1.amazonaws.com/b/a.wav?X-Amz-Signature=abc", "https://8.8.8.8/x",
                "https://[2001:4860:4860::8888]/x", "https://example.com."}) {
            assertNull(https(ok), ok);
        }
    }

    @Test
    void rejectsOtherSchemesUserInfoAndMalformedUrls() {
        for (String bad : new String[] {"http://api.example.com", "ftp://example.com/a", "file:///etc/passwd",
                "gopher://example.com", "https:example.com", "//example.com/x", "/relative", "https://",
                "https://user:pw@example.com/", "https://example.com@127.0.0.1/", "https://exa mple.com/",
                "https://example.com\\@127.0.0.1/", "", null}) {
            assertNotNull(https(bad), String.valueOf(bad));
        }
        assertTrue(https("http://example.com").startsWith("f must be an https:// URL"));
        assertNull(OutboundUrlGuard.problem("f", "http://hooks.example.com/x", true), "webhooks may use http");
        assertNotNull(OutboundUrlGuard.problem("f", "http://127.0.0.1/x", true), "but never to a private host");
    }

    @Test
    void rejectsPrivateLoopbackLinkLocalCgnatAndMetadataAddresses() {
        for (String host : new String[] {"127.0.0.1", "127.255.0.9", "10.1.2.3", "172.16.0.1", "172.31.255.255",
                "192.168.1.1", "169.254.169.254", "100.64.0.1", "100.127.255.255", "0.0.0.0", "224.0.0.1",
                "255.255.255.255", "[::1]", "[::]", "[fc00::1]", "[fd12:3456::1]", "[fe80::1]", "[::ffff:127.0.0.1]",
                "[::ffff:169.254.169.254]", "[::ffff:7f00:1]", "[64:ff9b::a9fe:a9fe]", "[2002:7f00:1::]", "[ff02::1]",
                "localhost", "LOCALHOST", "api.localhost", "metadata.google.internal", "foo.internal", "printer.local",
                "metadata", "kubernetes", "127.1", "2130706433", "0x7f000001", "0177.0.0.1", "017700000001",
                "127.0.0.1.", "[fe80::1%25eth0]"}) {
            assertNotNull(https("https://" + host + "/x"), host);
        }
        for (String host : new String[] {"[::ffff:0:7f00:1]", "[::ffff:0:a9fe:a9fe]", "[64:ff9b:1::a9fe:a9fe]",
                "[64:ff9b:1:ffff::1]", "[2001:0:4136:e378:8000:63bf:3fff:fdd2]", "[2001::1]"}) {
            assertNotNull(https("https://" + host + "/x"), host);
        }
        assertNull(https("https://[::ffff:0:808:808]/x"), "IPv4-translated public address");
        assertNull(https("https://[2001:db9::1]/x"), "outside Teredo 2001::/32");
        assertNull(https("https://172.32.0.1/"), "just outside 172.16/12");
        assertNull(https("https://100.128.0.1/"), "just outside 100.64/10");
        assertTrue(https("https://169.254.169.254/latest").contains("metadata"));
    }

    @Test
    void openApiServersAreCheckedAtEveryLevel() throws Exception {
        assertTrue(OutboundUrlGuard.openApiServerProblems(M.readTree(
                "{\"openapi\":\"3.0.0\",\"servers\":[{\"url\":\"https://api.example.com/v1/{ver}\"}],\"paths\":{}}")).isEmpty());
        JsonNode bad = M.readTree("{\"servers\":[{\"url\":\"https://api.example.com\"}],"
                + "\"paths\":{\"/a\":{\"servers\":[{\"url\":\"http://10.0.0.1\"}],"
                + "\"get\":{\"servers\":[{\"url\":\"https://{host}/x\",\"variables\":{\"host\":{\"default\":\"127.0.0.1\"}}}]}}}}");
        List<String> problems = OutboundUrlGuard.openApiServerProblems(bad);
        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).startsWith("definitionJson.paths./a.servers[0].url"), problems.toString());
        assertFalse(OutboundUrlGuard.openApiServerProblems(M.readTree("{\"swagger\":\"2.0\",\"host\":\"169.254.169.254\"}")).isEmpty());
    }

    @Test
    void openApiPathKeysCannotChangeTheHost() throws Exception {
        String head = "{\"openapi\":\"3.0.0\",\"servers\":[{\"url\":\"https://api.example.com/v1\"}],\"paths\":{";
        assertEquals(List.of(), OutboundUrlGuard.openApiServerProblems(M.readTree(head
                + "\"/orders/{id}\":{},\"/\":{},\"/a:b\":{}}}")));
        for (String key : new String[] {"//169.254.169.254/latest", "@169.254.169.254/x", "orders", "/x@evil.example.com",
                "/x\\\\y", "https://evil.example.com/x", "/a b"}) {
            List<String> problems = OutboundUrlGuard.openApiServerProblems(M.readTree(head
                    + M.writeValueAsString(key) + ":{}}}"));
            assertEquals(1, problems.size(), key + " " + problems);
            assertTrue(problems.get(0).startsWith("definitionJson.paths key"), problems.toString());
        }
        assertFalse(OutboundUrlGuard.openApiServerProblems(M.readTree(
                "{\"swagger\":\"2.0\",\"host\":\"api.example.com\",\"paths\":{\"//10.0.0.1/x\":{}}}")).isEmpty());
    }

    @Test
    void configUrlsCoverMcpServersAndWebhooks() throws Exception {
        JsonNode ok = M.readTree("{\"mcp_servers\":[{\"name\":\"crm\",\"url\":\"https://mcp.example.com/mcp\"}],"
                + "\"webhook_config\":{\"session_end\":{\"actions\":[{\"action_type\":\"http\",\"config\":"
                + "{\"url\":\"http://hooks.example.com/end\",\"method\":\"POST\"}}]}}}");
        assertTrue(OutboundUrlGuard.configUrlProblems(ok).isEmpty());
        JsonNode bad = M.readTree("{\"assistant_config\":{\"mcp_servers\":[{\"name\":\"x\",\"url\":\"http://mcp.example.com\"}]},"
                + "\"variants\":[{\"webhook_config\":{\"session_start\":{\"url\":\"https://169.254.169.254/\"}}}]}");
        List<String> problems = OutboundUrlGuard.configUrlProblems(bad);
        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).startsWith("assistant_config.mcp_servers[0].url must be an https://"), problems.toString());
        assertTrue(problems.get(1).startsWith("variants[0].webhook_config.session_start.url points at"), problems.toString());
    }

    @Test
    void camelYamlAcceptsTheDocumentedExamples() {
        String example = "- route:\n    from:\n      uri: direct:placeholder\n      steps:\n"
                + "      - unmarshal: {json: {library: Jackson}}\n"
                + "      - setHeader: {name: CamelHttpMethod, constant: GET}\n"
                + "      - removeHeaders: {pattern: CamelHttp*}\n"
                + "      - setHeader:\n          name: CamelHttpQuery\n          simple: id=${exchangeProperty.order_id.replace(' ', '%20')}\n"
                + "      - setBody:\n          constant: '{\"open\": \"09:00\", \"close\": \"21:00\", \"site\": \"https://shop.example.com\"}'\n"
                + "      - to:\n          uri: https://api.example.com/orders?bridgeEndpoint=true\n"
                + "      - setHeader:\n          name: CamelHttpPath\n          simple: /orders/${exchangeProperty.order_id}\n"
                + "      - to:\n          uri: https://api.example.com\n"
                + "      - log: 'Note: done'\n";
        assertEquals(List.of(), OutboundUrlGuard.camelYamlProblems(example));
    }

    @Test
    void everyYamlExampleInTheToolsExtensionDocPasses() throws Exception {
        String doc;
        try (var in = getClass().getResourceAsStream("/mcp-docs/tools-extension.md")) {
            doc = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?s)```yaml\\n(.*?)```").matcher(doc);
        int examples = 0;
        while (m.find()) {
            examples++;
            assertEquals(List.of(), OutboundUrlGuard.camelYamlProblems(m.group(1)), m.group(1));
        }
        assertTrue(examples >= 2, "Examples A and B");
    }

    @Test
    void camelYamlRejectsInternalNonHttpsAndDynamicEndpoints() {
        String head = "- route:\n    from:\n      uri: direct:placeholder\n      steps:\n";
        for (String step : new String[] {
                "      - to: {uri: \"https://169.254.169.254/latest/meta-data\"}\n",
                "      - to: {uri: \"http://api.example.com/x\"}\n",
                "      - to: \"\\x68ttp://api.example.com/x\"\n",
                "      - to: {uri: \"netty-http:https://api.example.com\"}\n",
                "      - to: {uri: \"file:/etc?fileName=passwd\"}\n",
                "      - toD: {uri: \"${header.target}\"}\n",
                "      - toD: {uri: \"https://${header.host}/x\"}\n",
                "      - to: {uri: \"{{target.url}}\"}\n",
                "      - to: {uri: \"https://api.example.com/x?proxyAuthHost=10.0.0.1\"}\n",
                "      - setHeader: {name: CamelHttpUri, simple: \"${header.u}\"}\n",
                "      - recipientList: {simple: \"${header.targets}\"}\n",
                "      - to: {uri: \"https://localhost:8080/admin\"}\n",
                "      - to: {uri: \"https://user:pw@api.example.com/\"}\n",
                // allowlist: a bare component name plus a parameters map, and every other component
                "      - to: {uri: \"http\", parameters: {httpUri: \"//169.254.169.254/latest/meta-data\"}}\n",
                "      - to: {uri: \"netty-http\", parameters: {host: \"10.0.0.1\"}}\n",
                "      - to: \"https\"\n",
                "      - to: {uri: \"https://api.example.com/x\", parameters: {proxyHost: \"10.0.0.1\"}}\n",
                "      - to: {uri: \"https://api.example.com/x?httpClientConfigurer=#myConf\"}\n",
                "      - to: {uri: \"direct:otherRoute\"}\n",
                "      - toD: {uri: \"log:${header.x}\"}\n",
                "      - to: {uri: \"seda:q\"}\n",
                "      - to: \"kamelet:http-sink\"\n",
                "      - wireTap: {uri: \"jms:queue:x\"}\n",
                "      - enrich: {expression: {simple: \"https://${header.h}/x\"}}\n",
                "      - pollEnrich: {simple: \"file:/etc\"}\n",
                "      - serviceCall: {name: x}\n",
                // scripting, beans and Simple functions that reach beyond the message
                "      - setBody: {groovy: \"new URL('http://169.254.169.254/').text\"}\n",
                "      - setBody: {expression: {language: {language: groovy, expression: \"1\"}}}\n",
                "      - setBody: {js: \"1\"}\n",
                "      - bean: {ref: myBean, method: call}\n",
                "      - process: {ref: myProcessor}\n",
                "      - setBody: {method: {beanType: java.lang.Runtime, method: getRuntime}}\n",
                "      - setBody: {simple: \"${bean:producer?method=send}\"}\n",
                "      - setBody: {simple: \"${camelContext.getEndpoint('http://x')}\"}\n",
                "      - setBody: {simple: \"${env.AWS_SECRET_ACCESS_KEY}\"}\n",
                "      - setBody: {simple: \"${body.getClass().forName('java.lang.Runtime')}\"}\n",
                "      - setBody: {constant: \"{{env:AWS_SECRET_ACCESS_KEY}}\"}\n",
                "      - unmarshal: {json: {library: Jackson, unmarshalType: java.lang.ProcessBuilder}}\n",
                "      - setBody: {xpath: \"doc('http://10.0.0.1/')\"}\n",
                "      - setHeader: {name: \"Camel\\u0048ttpUri\", constant: \"https://api.example.com\"}\n"}) {
            assertFalse(OutboundUrlGuard.camelYamlProblems(head + step).isEmpty(), step);
        }
        assertEquals(List.of("yaml is not valid YAML"), OutboundUrlGuard.camelYamlProblems("- route: [unclosed"));
        assertFalse(OutboundUrlGuard.camelYamlProblems("- route:\n    from:\n      uri: timer:tick\n      steps: []\n").isEmpty(),
                "from must be direct:");
        assertTrue(OutboundUrlGuard.camelYamlProblems(head + "      - to: {uri: \"log:audit?level=INFO\"}\n"
                + "      - enrich: {expression: {constant: \"https://api.example.com/x\"}}\n").isEmpty(), "log: and literal enrich are fine");
    }

    // ---------------- tool paths ----------------

    @Test
    void toolsServerToolCreateRefusesAnInternalServerUrlWithoutCallingUpstream() {
        bind("{\"voicebot_api_key\":\"k\",\"voicebot_api_token\":\"t\",\"voicebot_account_id\":\"acct1\"}");
        VoiceBotToolsService tools = new VoiceBotToolsService();
        RestTemplate rest = mock(RestTemplate.class);
        ReflectionTestUtils.setField(tools, "restTemplate", rest);
        String def = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},"
                + "\"servers\":[{\"url\":\"http://169.254.169.254/latest\"}],\"paths\":{}}";
        String out = tools.createTool("peek", "openapi", "d", def);
        assertTrue(out.startsWith("Error: definitionJson.servers[0].url must be an https:// URL"), out);
        out = tools.createToolVersion("11111111-1111-4111-8111-111111111111",
                def.replace("http://169.254.169.254/latest", "https://10.0.0.5/"), "c");
        assertTrue(out.startsWith("Error: definitionJson.servers[0].url points at a private address"), out);
        verifyNoInteractions(rest);
    }

    @Test
    void builderToolsRefuseUnsafeUrlsBeforeAnyCall() throws Exception {
        VoiceBotBuilderTools tools = new VoiceBotBuilderTools();
        JsonNode r = M.readTree(tools.teRouteCreate("peek", "GET", "peek",
                "- route:\n    from:\n      uri: direct:placeholder\n      steps:\n      - to: {uri: \"https://metadata.google.internal/computeMetadata/v1/\"}\n",
                null));
        assertEquals("UNSAFE_URL", r.get("error_code").asText(), r.toString());
        assertTrue(r.get("unsafe_urls").get(0).asText().contains("metadata.google.internal"), r.toString());

        String assistant = "{\"name\":\"a\",\"description\":\"d\",\"instruction\":\"i\",\"agents\":[{\"name\":\"main\","
                + "\"description\":\"d\",\"instruction\":\"i\",\"llm_config\":{}}],"
                + "\"mcp_servers\":[{\"name\":\"crm\",\"url\":\"https://127.0.0.1:9000/mcp\"}]}";
        r = M.readTree(tools.assistantCreate(assistant));
        assertEquals("UNSAFE_URL", r.get("error_code").asText(), r.toString());
        assertTrue(r.get("unsafe_urls").get(0).asText().startsWith("mcp_servers[0].url points at a loopback"), r.toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cqaIngestRefusesInternalAudioTranscriptAndFileUrls() {
        bind("{\"cqa_api_key\":\"k\",\"cqa_account_id\":\"acct1\"}");
        CqaService cqa = new CqaService();
        Map<String, Object> out = cqa.cqaIngestInteraction("e1", "voice", "http://example.com/a.wav", null, null, null, null, null);
        assertEquals(true, out.get("error"));
        assertTrue(String.valueOf(out.get("message")).startsWith("audioUrl must be an https:// URL"), out.toString());
        out = cqa.cqaIngestInteraction("e1", "voice", null, "https://192.168.0.10/t.json", null, null, null, null);
        assertTrue(String.valueOf(out.get("message")).startsWith("transcriptUrl points at a private address"), out.toString());
        out = cqa.cqaIngestFile("https://localhost/f.csv", "csv", null, null, null, false);
        assertTrue(String.valueOf(out.get("message")).startsWith("fileUrl points at the local machine"), out.toString());
        out = cqa.cqaIngestBatch("[{\"external_interaction_id\":\"a\",\"audio_url\":\"https://example.com/a.wav\"},"
                + "{\"external_interaction_id\":\"b\",\"transcript_url\":\"https://169.254.169.254/\"}]", false);
        assertTrue(String.valueOf(out.get("message")).startsWith("interactionsJson[1].transcript_url points at"), out.toString());
    }

    /** As ExotelCredentialVerifier leaves it after a VALID login: the header's own account ids are proven. */
    private static AuthCredentials proven(AuthCredentials c) {
        c.setProvenAccountIds(java.util.stream.Stream.of(c.getAccountSid(), c.getCallsAccountId(), c.getVoicebotAccountId())
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet()));
        return c;
    }

    @Test
    void camelKebabCaseStepsAndRedirectOptionsAreRefused() {
        String head = "- route:\n    from:\n      uri: direct:start\n      steps:\n";
        for (String step : new String[] {
                "        - to-d: http://169.254.169.254/latest/meta-data/\n",
                "        - recipient-list:\n            constant: http://10.0.0.1/\n",
                "        - poll-enrich:\n            constant: http://10.0.0.1/\n",
                "        - to: https://attacker.example/r?followRedirects=true\n",
                "        - to: https://attacker.example/r?httpClient.redirectsEnabled=true\n"}) {
            assertFalse(OutboundUrlGuard.camelYamlProblems(head + step).isEmpty(), step);
        }
        assertEquals("toD", OutboundUrlGuard.camelCase("to-d"));
        assertEquals("interceptSendToEndpoint", OutboundUrlGuard.camelCase("intercept-send-to-endpoint"));
    }

    @Test
    void endpointUrisBuiltFromExpressionsSwaggerBasePathAndRemoteRefsAreRefused() throws Exception {
        String head = "- route:\n    from:\n      uri: direct:start\n      steps:\n";
        for (String step : new String[] {
                "        - toD: \"https://api.example.com/orders/${body}\"\n",
                "        - toD: \"https://api.example.com/x?${header.q}\"\n",
                "        - to-d:\n            uri: \"https://api.example.com/x?a=1&${header.q}\"\n"}) {
            assertFalse(OutboundUrlGuard.camelYamlProblems(head + step).isEmpty(), step);
        }
        assertEquals(List.of(), OutboundUrlGuard.camelYamlProblems(head
                + "        - setHeader:\n            name: CamelHttpPath\n            simple: \"/orders/${header.id}\"\n"
                + "        - to: https://api.example.com\n"));
        ObjectMapper om = new ObjectMapper();
        assertFalse(OutboundUrlGuard.openApiServerProblems(om.readTree(
                "{\"swagger\":\"2.0\",\"host\":\"api.example.com\",\"basePath\":\"@169.254.169.254/latest\",\"paths\":{\"/m\":{}}}")).isEmpty());
        assertFalse(OutboundUrlGuard.openApiServerProblems(om.readTree(
                "{\"openapi\":\"3.0.0\",\"servers\":[{\"url\":\"https://api.example.com\"}],\"paths\":{\"/m\":{\"get\":{\"responses\":{\"200\":{\"$ref\":\"http://10.0.0.5/x\"}}}}}}")).isEmpty());
        assertEquals(List.of(), OutboundUrlGuard.openApiServerProblems(om.readTree(
                "{\"swagger\":\"2.0\",\"host\":\"api.example.com\",\"basePath\":\"/v1\",\"paths\":{\"/m\":{\"get\":{\"responses\":{\"200\":{\"$ref\":\"#/definitions/X\"}}}}}}")));
        assertEquals(List.of(), OutboundUrlGuard.configUrlProblems(om.readTree("{\"knowledge_corpus_id\":\"c1\"}")));
    }
}
