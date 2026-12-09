package com.example.mcp_api.service;

import com.example.mcp_api.auth.AuthCredentials;
import com.example.mcp_api.dto.AuthData;
import com.example.mcp_api.dto.Message;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Bulk SMS recipient cap and the confirm gate on the delete tools. */
class SpendGuardToolsTest {

    private static final String HEADER = "{\"token\":\"a2V5OnRvaw==\",\"account_sid\":\"acme1\",\"from_number\":\"08000000000\","
            + "\"voicebot_api_key\":\"k\",\"voicebot_api_token\":\"t\",\"voicebot_account_id\":\"vb1\"}";
    private static final ObjectMapper M = new ObjectMapper();
    private static final String ID = "11111111-1111-4111-8111-111111111111";
    private static final String ROW = "22222222-2222-4222-8222-222222222222";

    @BeforeEach
    void bind() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("Authorization", HEADER);
        request.setAttribute(AuthCredentials.REQUEST_ATTRIBUTE, proven(AuthCredentials.parse(HEADER)));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    // ------------------------------------------------------------------ bulk SMS cap

    static class RecordingExotelService extends ExotelService {
        final List<Map<String, ?>> posts = new ArrayList<>();

        @Override
        String makeHttpRequest(String url, Map<String, ?> data, AuthData authData) {
            posts.add(data);
            return "{\"SMSMessage\":[]}";
        }
    }

    private static List<String> numbers(int n) {
        return IntStream.range(0, n).mapToObj(i -> "+9190000" + String.format("%05d", i)).toList();
    }

    @Test
    void bulkSmsOverTheCapIsRefusedAndNothingIsSent() {
        RecordingExotelService service = new RecordingExotelService();
        ReflectionTestUtils.setField(service, "smsCallbackRepository", mock(com.example.mcp_api.repository.SmsCallbackRepository.class));

        String same = service.sendMessageToBulkNumbers(numbers(101), "hello");
        assertTrue(same.contains("Too many recipients: 101") && same.contains("limit is 100") && same.contains("Split"), same);
        List<Message> msgs = numbers(101).stream().map(n -> new Message("hi", n)).toList();
        String personalised = service.sendDynamicBulkSms(msgs);
        assertTrue(personalised.contains("Too many recipients: 101"), personalised);
        assertTrue(service.posts.isEmpty(), "nothing reaches Exotel");

        service.sendMessageToBulkNumbers(numbers(100), "hello");
        assertEquals(1, service.posts.size(), "exactly the cap is allowed");
    }

    @Test
    void theCapIsConfigurableAndEmptyListsAreRefused() {
        RecordingExotelService service = new RecordingExotelService();
        ReflectionTestUtils.setField(service, "maxBulkSmsRecipients", 2);
        assertTrue(service.sendMessageToBulkNumbers(numbers(3), "hi").contains("limit is 2"));
        assertTrue(service.sendMessageToBulkNumbers(List.of(), "hi").contains("at least one recipient"));
        assertTrue(service.sendMessageToBulkNumbers(null, "hi").contains("at least one recipient"));
        assertTrue(service.sendDynamicBulkSms(null).contains("at least one recipient"));
        assertTrue(service.posts.isEmpty());
    }

    // ------------------------------------------------------------------ delete confirm gates

    private RestTemplate toolsServerRest(VoiceBotToolsService service) {
        RestTemplate rest = mock(RestTemplate.class);
        ReflectionTestUtils.setField(service, "restTemplate", rest);
        ReflectionTestUtils.setField(service, "defaultBaseUrl", "https://tools-server-prod.mum1.exotel.com");
        when(rest.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"id\":\"" + ID + "\",\"name\":\"Orders\",\"row_count\":42}"));
        when(rest.exchange(anyString(), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(""));
        return rest;
    }

    private static void assertPreview(String out, String expectedId) throws Exception {
        JsonNode n = M.readTree(out);
        assertFalse(n.path("ok").asBoolean(true));
        assertEquals("CONFIRM_REQUIRED", n.path("error_code").asText());
        assertTrue(n.path("human_readable_reason").asText().contains("Nothing was changed"));
        assertTrue(n.path("preview").path("effects").isArray());
        assertEquals(expectedId, n.path("preview").path("current").path("id").asText());
    }

    @Test
    void toolsServerDeletesNeedConfirmAndShowWhatWouldGo() throws Exception {
        VoiceBotToolsService service = new VoiceBotToolsService();
        RestTemplate rest = toolsServerRest(service);

        String table = service.deleteTable(ID, null);
        assertPreview(table, ID);
        assertEquals("Orders", M.readTree(table).at("/preview/current/name").asText());
        assertPreview(service.deleteTable(ID, false), ID);
        assertPreview(service.deleteTableRow(ID, ROW, null), ID);
        assertPreview(service.deleteCorpus(ID, null), ID);
        verify(rest, never()).exchange(anyString(), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class));

        assertTrue(service.deleteTable(ID, true).contains("deleted successfully"));
        assertTrue(service.deleteTableRow(ID, ROW, true).contains("deleted from table"));
        assertTrue(service.deleteCorpus(ID, true).contains("deleted successfully"));
        verify(rest, times(3)).exchange(anyString(), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class));
    }

    @Test
    void aPreviewOfAMissingResourceIsTheUpstreamError() {
        VoiceBotToolsService service = new VoiceBotToolsService();
        RestTemplate rest = toolsServerRest(service);
        when(rest.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(org.springframework.web.client.HttpClientErrorException.create(
                        org.springframework.http.HttpStatus.NOT_FOUND, "Not Found", null, "{\"detail\":\"not found\"}".getBytes(), null));
        assertTrue(service.deleteCorpus(ID, null).startsWith("Error 404"));
        verify(rest, never()).exchange(anyString(), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class));
    }

    @Test
    void largePreviewsKeepOnlyTopLevelValues() throws Exception {
        String big = "{\"data\":{\"id\":\"" + ID + "\",\"name\":\"Big\",\"rows\":[\"" + "x".repeat(VoiceBotToolsService.PREVIEW_MAX_CHARS) + "\"]}}";
        JsonNode n = M.readTree(VoiceBotToolsService.confirmRequiredJson("delete it", Map.of("table_id", ID), big, List.of("gone")));
        assertEquals(ID, n.at("/preview/current/id").asText());
        assertTrue(n.at("/preview/current/rows").isMissingNode());
        assertTrue(n.at("/preview/current/preview_note").asText().contains("left out"));
    }

    @Test
    void voicebotDeleteNeedsConfirm() throws Exception {
        VoiceBotService service = new VoiceBotService();
        RestTemplate rest = mock(RestTemplate.class);
        ReflectionTestUtils.setField(service, "restTemplate", rest);
        ReflectionTestUtils.setField(service, "voicebotBaseUrl", "https://voicebot.in.exotel.com/voicebot/api/v2");
        when(rest.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"id\":\"" + ID + "\",\"name\":\"Support bot\"}"));
        when(rest.exchange(anyString(), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(""));

        String preview = service.deleteVoiceBot(ID, null);
        assertPreview(preview, ID);
        assertEquals("Support bot", M.readTree(preview).at("/preview/current/name").asText());
        verify(rest, never()).exchange(anyString(), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class));

        assertTrue(service.deleteVoiceBot(ID, true).contains("deleted successfully"));
        verify(rest).exchange(eq("https://voicebot.in.exotel.com/voicebot/api/v2/accounts/vb1/voicebots/" + ID),
                eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class));
    }

    /** As ExotelCredentialVerifier leaves it after a VALID login: the header's own account ids are proven. */
    private static AuthCredentials proven(AuthCredentials c) {
        c.setProvenAccountIds(java.util.stream.Stream.of(c.getAccountSid(), c.getCallsAccountId(), c.getVoicebotAccountId())
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet()));
        return c;
    }
}
