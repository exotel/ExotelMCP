package com.example.mcp_api.service;

import com.example.mcp_api.auth.AuthCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * VO-6436 B1: even with every former server-default credential property set, a caller is served only with its own
 * credentials. voicebot_account_id alone (next to valid core credentials) is refused and the server key, token,
 * account or session cookie never reach an upstream request.
 */
@SpringBootTest(properties = {
        "exotel.voicebot.api.key=SERVERKEY",
        "exotel.voicebot.api.token=SERVERTOKEN",
        "exotel.voicebot.account.id=serveracct",
        "exotel.calls.api.key=SERVERCALLSKEY",
        "exotel.calls.api.token=SERVERCALLSTOKEN",
        "exotel.calls.account.sid=servercalls",
        "exotel.voicebot.session.cookie=SERVERCOOKIE",
        "exotel.voicebot.device.session.cookie=SERVERDEVICECOOKIE",
        "exotel.tools.server.api.key=SERVERTSKEY",
        "exotel.tools.server.api.token=SERVERTSTOKEN",
        "exotel.tools.server.tenant.id=servertenant"})
class NoServerDefaultCredentialsTest {

    /** Valid-looking core credentials plus someone else's voicebot account id, and nothing else. */
    private static final String ACCOUNT_ID_ONLY = "{\"token\":\"a2V5OnRvaw==\",\"account_sid\":\"acme1\",\"voicebot_account_id\":\"victim1\"}";
    private static final String OWN_VOICEBOT = "{\"voicebot_api_key\":\"ckey\",\"voicebot_api_token\":\"ctok\",\"voicebot_account_id\":\"acct2\"}";
    private static final List<String> SERVER_SECRETS = List.of("SERVERKEY", "SERVERTOKEN", "serveracct", "SERVERCALLSKEY",
            "SERVERCALLSTOKEN", "servercalls", "SERVERCOOKIE", "SERVERDEVICECOOKIE", "SERVERTSKEY", "SERVERTSTOKEN", "servertenant");

    @Autowired VoiceBotService voiceBotService;
    @Autowired VoiceBotToolsService toolsService;
    @Autowired VoiceBotAdminTools adminTools;
    @Autowired EngageService engageService;

    private RestTemplate rest;

    @BeforeEach
    void mockUpstream() {
        rest = mock(RestTemplate.class);
        when(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{}"));
        for (Object bean : List.of(voiceBotService, toolsService, adminTools, engageService)) {
            ReflectionTestUtils.setField(bean, "restTemplate", rest);
        }
    }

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

    @Test
    void voicebotAccountIdAloneIsRefusedByEveryVoicebotAndCallsTool() {
        bind(ACCOUNT_ID_ONLY);
        assertTrue(voiceBotService.listVoiceBots(null, null, null).startsWith("Missing VoiceBot credentials"));
        assertTrue(voiceBotService.deleteVoiceBot("11111111-1111-4111-8111-111111111111", true).startsWith("Missing VoiceBot credentials"));
        assertTrue(voiceBotService.makeOutboundBotCall("+919999999999", "11111111-1111-4111-8111-111111111111",
                null, null, null, null).startsWith("Missing VoiceBot credentials"));
        assertTrue(voiceBotService.getBotCallDetails("CA123").startsWith("Missing Calls API credentials"));
        assertTrue(voiceBotService.listAccountPhoneNumbers().startsWith("Missing Calls API credentials"));
        assertThrows(IllegalStateException.class, () -> voiceBotService.botStreamUrl("11111111-1111-4111-8111-111111111111"));
        verifyNoInteractions(rest);
    }

    @Test
    void voicebotAccountIdAloneIsRefusedByToolsServerAdminAndEngage() {
        bind(ACCOUNT_ID_ONLY);
        assertTrue(toolsService.listTools(null, null, null, null).startsWith("Missing Tools Server credentials"));
        assertTrue(adminTools.listPersonas(null, null).startsWith("Missing VoiceBot credentials"));
        verifyNoInteractions(rest);

        bind("{\"voicebot_account_id\":\"victim1\",\"calls_account_id\":\"victim1\"}");
        String engage = engageService.createSmsCampaign("n", List.of("l"), "EXOTEL", "transactional", "t", "1", "2",
                null, null, null, null, null, null, null, null);
        assertTrue(engage.startsWith("Missing credentials for Engage"), engage);
        verifyNoInteractions(rest);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aCallerWithItsOwnCredentialsIsServedWithThoseOnly() {
        bind(OWN_VOICEBOT);
        voiceBotService.listVoiceBots(null, null, null);
        voiceBotService.getBotCallDetails("CA123"); // calls fall back to the caller's voicebot set, never the server's
        toolsService.listTools(null, null, null, null);

        ArgumentCaptor<String> urls = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<HttpEntity> entities = ArgumentCaptor.forClass(HttpEntity.class);
        verify(rest, times(3)).exchange(urls.capture(), any(HttpMethod.class), entities.capture(), eq(String.class));
        String own = "Basic " + Base64.getEncoder().encodeToString("ckey:ctok".getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 3; i++) {
            String url = urls.getAllValues().get(i);
            Map<String, List<String>> headers = entities.getAllValues().get(i).getHeaders();
            assertTrue(url.contains("/acct2/") || url.contains("/acct2?") || url.contains("/Accounts/acct2/"), url);
            assertEquals(List.of(own), headers.get("Authorization"), url);
            assertFalse(headers.containsKey("Cookie"), url);
            for (String secret : SERVER_SECRETS) {
                assertFalse(url.contains(secret), url);
                assertFalse(headers.toString().contains(secret), url);
            }
        }
    }

    /** As ExotelCredentialVerifier leaves it after a VALID login: the header's own account ids are proven. */
    private static AuthCredentials proven(AuthCredentials c) {
        c.setProvenAccountIds(java.util.stream.Stream.of(c.getAccountSid(), c.getCallsAccountId(), c.getVoicebotAccountId())
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet()));
        return c;
    }
}
