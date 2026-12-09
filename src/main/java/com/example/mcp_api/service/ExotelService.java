package com.example.mcp_api.service;

import com.example.mcp_api.auth.AuthContext;
import com.example.mcp_api.auth.ExotelHostGuard;
import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.core5.util.Timeout;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.io.support.ClassicRequestBuilder;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.example.mcp_api.repository.SmsCallbackRepository;
import com.example.mcp_api.entity.SmsCallback;
import com.example.mcp_api.dto.AuthData;
import com.example.mcp_api.util.LogRedact;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.Optional;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;

@Service
public class ExotelService {
    
    private static final Logger logger = LoggerFactory.getLogger(ExotelService.class);
    
    @Autowired
    private SmsCallbackRepository smsCallbackRepository;

    // VO-6436: keyed owner id for sms_callbacks; replaced by the Spring bean, the default only serves objects built with new
    @Autowired
    private CallbackOwnerHash callbackOwnerHash = CallbackOwnerHash.withRandomKey();
    
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Most recipients one bulk SMS tool call may address; larger sends are split by the agent into several calls. */
    @org.springframework.beans.factory.annotation.Value("${exotel.sms.bulk.max-recipients:100}")
    int maxBulkSmsRecipients = 100;
    
    // In-memory cache for metadata (simple optimization without Redis)
    private final Map<String, CacheEntry> metadataCache = new ConcurrentHashMap<>();
    
    public ExotelService() {
        this.httpClient = createOptimizedHttpClient();
    }
    
    // Create optimized HTTP client with connection pooling and timeouts
    private CloseableHttpClient createOptimizedHttpClient() {
        // Configure connection pool
        PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();
        connectionManager.setMaxTotal(50); // Maximum total connections
        connectionManager.setDefaultMaxPerRoute(20); // Maximum connections per route
        // Connect timeout: without it an unreachable host holds the tool call until the OS gives up.
        connectionManager.setDefaultConnectionConfig(org.apache.hc.client5.http.config.ConnectionConfig.custom()
            .setConnectTimeout(Timeout.ofSeconds(10))
            .setSocketTimeout(Timeout.ofSeconds(30))
            .build());
        
        // Configure request timeouts
        RequestConfig requestConfig = RequestConfig.custom()
            .setConnectionRequestTimeout(Timeout.ofSeconds(5)) // Timeout for getting connection from pool
            .setResponseTimeout(Timeout.ofSeconds(30)) // Socket timeout for response
            .build();
        
        return HttpClients.custom()
            .disableRedirectHandling().addResponseInterceptorFirst(UpstreamRedirectGuard.apacheInterceptor())
            .disableAutomaticRetries() // the client's own retry resent POSTs on 503 (double call); executeWithRetry decides
            .setConnectionManager(connectionManager)
            .setDefaultRequestConfig(requestConfig)
            .setKeepAliveStrategy((response, context) -> Timeout.ofSeconds(30)) // Keep-alive for 30 seconds
            .build();
    }
    
    // Simple cache entry for in-memory caching
    private static class CacheEntry {
        private final String value;
        private final long expiryTime;
        
        public CacheEntry(String value, long ttlMillis) {
            this.value = value;
            this.expiryTime = System.currentTimeMillis() + ttlMillis;
        }
        
        public boolean isExpired() {
            return System.currentTimeMillis() > expiryTime;
        }
        
        public String getValue() {
            return value;
        }
    }
    
    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public String sendSmsToUserEndpoint(String toNumber, String message, String dltTemplateId, String dltEntityId) {
        return sendSmsToUser(toNumber, message, dltTemplateId, dltEntityId);
    }
    
    @Tool(name = "exotel_sms_send_single", 
          description = "Send an SMS message to a single user using DLT-compliant parameters. Requires phone number, DLT template ID, DLT entity ID, and message content. Authentication is handled automatically from the session.")
    public String sendSmsToUser(String toNumber, String message, String dltTemplateId, String dltEntityId) {
        logger.info("Sending SMS to: {}", LogRedact.number(toNumber));
        try {
            String authHeader = getCurrentAuthHeader();
            AuthData authData = parseAuthHeader(authHeader);
            
            Map<String, String> data = new HashMap<>();
            data.put("From", authData.fromNumber());
            data.put("To", toNumber);
            data.put("Body", message);
            data.put("SmsType", "promotional");
            data.put("DltTemplateId", dltTemplateId);
            data.put("DltEntityId", dltEntityId);
            
            String smsUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Sms/send.json";
            String response = makeHttpRequest(smsUrl, data, authData);
            logger.info("SMS response: {}", responseSummary(response));
            
            // Save initial SMS callback from response (async for better performance)
            CompletableFuture.runAsync(() -> {
                try {
            saveInitialSmsCallback(response, authData.tokenHash());
                } catch (Exception e) {
                    logger.warn("Async SMS callback save failed: {}", e.getMessage());
                }
            });
            
            return response;
        } catch (Exception e) {
            logger.error("Error sending SMS", e);
            return messageJson(e.getMessage());
        }
    }
    
    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public String sendVoiceCallToUserEndpoint(String toNumber) {
        return sendVoiceCallToUser(toNumber);
    }
    
    @Tool(name = "exotel_voice_call_initiate", 
          description = "Initiates a voice call to the specified user number using a fixed source number. Requires phone number. Authentication is handled automatically from the session.")
    public String sendVoiceCallToUser(String toNumber) {
        logger.info("Sending voice call to: {}", LogRedact.number(toNumber));
        try {
            String authHeader = getCurrentAuthHeader();
            AuthData authData = parseAuthHeader(authHeader);
            Map<String, String> data = new HashMap<>();
            data.put("From", toNumber);
            data.put("To", authData.fromNumber());
            data.put("CallerId", authData.callerId());
            data.put("Record", "true");
            
            String voiceUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Calls/connect.json";
            String response = makeHttpRequest(voiceUrl, data, authData);
            logger.info("Voice call response: {}", responseSummary(response));
            
            return response;
        } catch (Exception e) {
            logger.error("Error sending voice call", e);
            return messageJson(e.getMessage());
        }
    }
    
    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public String outgoingCallToConnectNumberEndpoint(String fromNumber, String toNumber) {
        return outgoingCallToConnectNumber(fromNumber, toNumber);
    }
    
    @Tool(name = "exotel_voice_connect_two_numbers", 
          description = "Initiates an outgoing voice call from a specified number to a target number. Requires from number and to number. Authentication is handled automatically from the session.")
    public String outgoingCallToConnectNumber(String fromNumber, String toNumber) {
        logger.info("Sending voice call from: {} to: {}", LogRedact.number(fromNumber), LogRedact.number(toNumber));
        try {
            String authHeader = getCurrentAuthHeader();
            AuthData authData = parseAuthHeader(authHeader);
            Map<String, String> data = new HashMap<>();
            data.put("From", fromNumber);
            data.put("To", toNumber);
            data.put("CallerId", authData.callerId());
            data.put("Record", "true");
            String voiceUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Calls/connect.json";
            String response = makeHttpRequest(voiceUrl, data, authData);
            logger.info("Voice call response: {}", responseSummary(response));
            
            return response;
        } catch (Exception e) {
            logger.error("Error connecting call", e);
            return messageJson(e.getMessage());
        }
    }
    
    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public String sendMessageToBulkNumbersEndpoint(List<String> toNumbers, String message) {
        return sendMessageToBulkNumbers(toNumbers, message);
    }
    
    @Tool(name = "exotel_sms_send_bulk_same_message", 
          description = "Send same SMS to multiple phone numbers at once. Requires phone numbers list and message. "
              + "At most 100 recipients per call by default (the server's exotel.sms.bulk.max-recipients); split larger "
              + "lists into several calls. BILLED: confirm the list and text with the user first. Authentication is handled automatically from the session.")
    public String sendMessageToBulkNumbers(List<String> toNumbers, String message) {
        String capError = bulkCapError(toNumbers == null ? 0 : toNumbers.size(), "toNumbers");
        if (capError != null) return capError;
        logger.info("Sending bulk SMS to {} numbers", toNumbers == null ? 0 : toNumbers.size());
        try {
            String authHeader = getCurrentAuthHeader();
            AuthData authData = parseAuthHeader(authHeader);
            
            Map<String, Object> data = new HashMap<>();
            data.put("From", authData.fromNumber());
            for (int i = 0; i < toNumbers.size(); i++) {
                data.put("To[" + i + "]", toNumbers.get(i));
            }
            data.put("Body", message);
            String smsUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Sms/send.json";
            String response = makeHttpRequest(smsUrl, data, authData);
            logger.info("Bulk SMS response: {}", responseSummary(response));
            
            // Save initial bulk SMS callbacks from response
            saveInitialBulkSmsCallback(response, authData.tokenHash());
            
            return response;
        } catch (Exception e) {
            logger.error("Error sending bulk SMS", e);
            return messageJson(e.getMessage());
        }
    }
    
    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public String connectNumberToCallFlowEndpoint(String appId, String fromNumber) {
        return connectNumberToCallFlow(appId, fromNumber);
    }
    
    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public String sendDynamicBulkSmsEndpoint(List<com.example.mcp_api.dto.Message> messages) {
        return sendDynamicBulkSms(messages);
    }
    
    @Tool(name = "exotel_sms_send_bulk_personalized", 
          description = "Send dynamic SMS to multiple numbers in one request. Each message can have different content. Requires list of messages with Body and To fields. "
              + "At most 100 messages per call by default (the server's exotel.sms.bulk.max-recipients); split larger "
              + "lists into several calls. BILLED: confirm the list and text with the user first. Authentication is handled automatically from the session.")
    public String sendDynamicBulkSms(List<com.example.mcp_api.dto.Message> messages) {
        String capError = bulkCapError(messages == null ? 0 : messages.size(), "messages");
        if (capError != null) return capError;
        logger.info("Sending dynamic bulk SMS with {} messages", messages.size());
        try {
            String authHeader = getCurrentAuthHeader();
            AuthData authData = parseAuthHeader(authHeader);
            
            Map<String, Object> data = new HashMap<>();
            data.put("From", authData.fromNumber());
            
            // Add dynamic message data in Message[idx][key] format
            for (int idx = 0; idx < messages.size(); idx++) {
                com.example.mcp_api.dto.Message message = messages.get(idx);
                data.put("Message[" + idx + "][Body]", message.Body());
                data.put("Message[" + idx + "][To]", message.To());
            }
            
            logger.info("Created dynamic bulk SMS data with {} messages", messages.size());
            String smsUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Sms/bulksend.json";
            String response = makeHttpRequest(smsUrl, data, authData);
            logger.info("Dynamic bulk SMS response: {}", responseSummary(response));
            
            // Save initial dynamic bulk SMS callbacks from response
            saveInitialBulkSmsCallback(response, authData.tokenHash());
            
            return response;
        } catch (Exception e) {
            logger.error("Error sending dynamic bulk SMS", e);
            return messageJson(e.getMessage());
        }
    }
    
    /** Null when a bulk SMS of this size may be sent; otherwise the error returned to the agent (nothing is sent). */
    String bulkCapError(int count, String param) {
        if (count < 1) return "{\"message\":\"" + param + " must hold at least one recipient. Nothing was sent.\"}";
        if (count > maxBulkSmsRecipients) {
            return "{\"message\":\"Too many recipients: " + count + " in " + param + ", the limit is " + maxBulkSmsRecipients
                + " per call. Nothing was sent. Split the list into batches of at most " + maxBulkSmsRecipients
                + " and send each batch with its own call (and its own idempotency_key).\"}";
        }
        return null;
    }

    @Tool(name = "exotel_voice_connect_to_call_flow", 
          description = "Call a number and connect it to an App Bazaar call flow (app ID from App Bazaar > My Apps). Use this to put a voice bot on a call through a flow: the flow holds a Voicebot applet with the bot's wss URL, plus any other applets (greeting, Gather, Passthru, Connect). For a direct bot connection without a flow use exotel_connect_voice_ai. BILLED and rings a real phone: confirm with the user first. Requires appId and fromNumber (the number to call). Authentication is handled automatically from the session.")
    public String connectNumberToCallFlow(String appId, String fromNumber) {
        logger.info("Connecting call flow: {}", appId);
        try {
            String authHeader = getCurrentAuthHeader();
            AuthData authData = parseAuthHeader(authHeader);
            ExotelHostGuard.requireSafeId("appId", appId);
            Map<String, String> data = new HashMap<>();
            data.put("From", fromNumber);
            data.put("CallerId", authData.callerId());
            data.put("Url", authData.exotelPortalUrl() + "/" + authData.accountSid() + "/exoml/start_voice/" + appId);
            data.put("Record", "true");
            String voiceUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Calls/connect.json";
            String response = makeHttpRequest(voiceUrl, data, authData);
            logger.info("Call flow response: {}", responseSummary(response));
            
            return response;
        } catch (Exception e) {
            logger.error("Error connecting call flow", e);
            return messageJson(e.getMessage());
        }
    }
    
    private static final java.util.regex.Pattern STREAM_URL_PATTERN =
        java.util.regex.Pattern.compile("^wss://[^\\s\"'<>]+$");
    private static final java.util.regex.Pattern SAMPLE_RATE_PARAM =
        java.util.regex.Pattern.compile("[?&]sample-rate=([^&]*)");

    @Tool(name = "exotel_connect_voice_ai",
          description = "Connect Voice AI: the standard way to put a voice bot on a phone call. Dials toNumber and streams the "
              + "call audio bidirectionally (16-bit PCM over WebSocket) to the user's own bot at streamUrl "
              + "(OpenAI Realtime, ElevenLabs, Gemini Live, Sarvam, Pipecat, etc.; reference bridges: github.com/exotel/Agent-Stream). "
              + "BILLED and rings a real phone: confirm number, caller ID and URL with the user first. "
              + "Required: toNumber (E.164), streamUrl (public wss:// URL under 600 chars; add ?sample-rate=8000|16000|24000). "
              + "Optional (pass empty string to skip): callerId (ExoPhone; defaults to caller_id from credentials), "
              + "record ('true'/'false'), recordingChannels ('single'/'dual'), timeLimit (seconds, max 14400), customField, "
              + "statusCallback (https URL of your own server for status events; status is also read live from Exotel), "
              + "statusCallbackEvents (comma list of answered,terminal,ringing; default terminal), streamName. "
              + "To use an App Bazaar flow with a Voicebot applet instead, call exotel_voice_connect_to_call_flow. "
              + "Returns the Exotel Call object; check it with exotel_voice_get_single_call_details. The call ends when the bot closes the socket.")
    public String connectVoiceAi(String toNumber, String streamUrl, String callerId, String record, String recordingChannels,
                                 String timeLimit, String customField, String statusCallback, String statusCallbackEvents,
                                 String streamName) {
        logger.info("Connect Voice AI call requested");
        try {
            if (toNumber == null || toNumber.isBlank()) return "{\"message\":\"toNumber is required\"}";
            if (streamUrl == null || streamUrl.isBlank()) return "{\"message\":\"streamUrl is required\"}";
            String url = streamUrl.trim();
            if (url.length() >= 600) return "{\"message\":\"streamUrl must be under 600 characters\"}";
            if (!STREAM_URL_PATTERN.matcher(url).matches())
                return "{\"message\":\"streamUrl must start with wss:// (call audio is never sent unencrypted) and contain no spaces or quotes\"}";
            java.util.regex.Matcher rate = SAMPLE_RATE_PARAM.matcher(url);
            if (rate.find() && !Set.of("8000", "16000", "24000").contains(rate.group(1)))
                return "{\"message\":\"sample-rate must be 8000, 16000 or 24000\"}";
            if (notBlank(recordingChannels) && !Set.of("single", "dual").contains(recordingChannels.trim()))
                return "{\"message\":\"recordingChannels must be single or dual\"}";
            if (notBlank(timeLimit)) {
                int tl;
                try { tl = Integer.parseInt(timeLimit.trim()); } catch (NumberFormatException e) { tl = -1; }
                if (tl < 1 || tl > 14400) return "{\"message\":\"timeLimit must be 1-14400 seconds\"}";
            }
            List<String> events = new ArrayList<>();
            if (notBlank(statusCallbackEvents)) {
                for (String ev : statusCallbackEvents.split(",")) {
                    String e = ev.trim();
                    if (!Set.of("answered", "terminal", "ringing").contains(e))
                        return "{\"message\":\"statusCallbackEvents must be a comma list of answered, terminal, ringing\"}";
                    events.add(e);
                }
            }
            if (notBlank(statusCallback) && !statusCallback.trim().startsWith("https://"))
                return "{\"message\":\"statusCallback must be an https URL\"}";

            AuthData authData = parseAuthHeader(getCurrentAuthHeader());
            String effectiveCallerId = notBlank(callerId) ? callerId.trim() : authData.callerId();
            // parseAuthHeader fills a missing caller_id with "default_caller"; treat that as not set.
            if (!notBlank(effectiveCallerId) || "default_caller".equals(effectiveCallerId))
                return "{\"message\":\"callerId is required (pass it, or set caller_id in the Authorization header)\"}";

            boolean useOwnCallback = notBlank(statusCallback);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("From", toNumber.trim());
            data.put("CallerId", effectiveCallerId);
            data.put("StreamType", "bidirectional");
            data.put("StreamUrl", url);
            data.put("Record", "true".equalsIgnoreCase(record) ? "true" : "false");
            if (notBlank(recordingChannels)) data.put("RecordingChannels", recordingChannels.trim());
            if (notBlank(timeLimit)) data.put("TimeLimit", timeLimit.trim());
            if (notBlank(customField)) data.put("CustomField", customField.trim());
            if (notBlank(streamName)) data.put("StreamName", streamName.trim());
            if (useOwnCallback) {
                data.put("StatusCallback", statusCallback.trim());
                data.put("StatusCallbackEvents[]", events.isEmpty() ? List.of("terminal") : events);
                data.put("StatusCallbackContentType", "application/json");
            }
            String voiceUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Calls/connect.json";
            String response = makeHttpRequest(voiceUrl, data, authData);
            String callSid = "";
            try { callSid = objectMapper.readTree(response).path("Call").path("Sid").asText(""); } catch (Exception ignored) { }
            logger.info("Connect Voice AI call placed: account={}, callSid={}", authData.accountSid(), callSid.isEmpty() ? "-" : callSid);
            return response;
        } catch (Exception e) {
            logger.error("Error placing Connect Voice AI call", e);
            return "{\"message\":\"" + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}";
        }
    }

    private static boolean notBlank(String v) {
        return v != null && !v.isBlank();
    }

    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public Map<String, Object> getSmsCallbacksEndpoint(String toNumber) {
        return getSmsCallbacks(toNumber);
    }
    
    @Tool(name = "exotel_sms_get_delivery_status", 
          description = "Fetch the delivery status of SMS messages sent through this MCP to the given phone number, read live from Exotel's SMS API for your account (newest 20). Requires phone number. Authentication is handled automatically from the session.")
    public Map<String, Object> getSmsCallbacks(String phoneNumber) {
        try {
            AuthData authData = parseAuthHeader(getCurrentAuthHeader());
            String formattedNumber = formatSearchNumber(phoneNumber);
            // Exotel's SMS API cannot search by number, so the SmsSids come from this caller's own sends (MSG-2804)
            List<SmsCallback> sent = smsCallbackRepository.findTop20ByUserIdAndToNumberOrderByIdDesc(authData.tokenHash(), formattedNumber);
            String messagesUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/SMS/Messages/";
            List<Map<String, Object>> messages = new ArrayList<>();
            int notFound = 0;
            for (SmsCallback row : sent) {
                String sid = row.getSmsSid();
                if (!isSafeSid(sid)) {
                    notFound++;
                    continue;
                }
                JsonNode message = readJsonOrMissing(makeGetRequest(messagesUrl + sid + ".json", authData)).path("SMSMessage");
                if (!message.isObject()) {
                    notFound++; // Exotel answers "No matching results" with HTTP 200
                    continue;
                }
                messages.add(objectMapper.convertValue(message, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
            }
            
            Map<String, Object> result = new HashMap<>();
            result.put("status_data", messages);
            result.put("search_info", Map.of(
                "phone_number", phoneNumber,
                "formatted_number", formattedNumber,
                "records_found", messages.size(),
                "not_found", notFound,
                "search_type", "Live: Exotel SMS API, messages sent through this MCP from your account"
            ));
            return result;
        } catch (Exception e) {
            logger.error("Error in getSmsCallbacks: {}", e.getMessage());
            Map<String, Object> error = new HashMap<>();
            error.put("status_data", "Not found because " + e.getMessage());
            error.put("error_details", e.getClass().getSimpleName() + ": " + e.getMessage());
            return error;
        }
    }
    
    // A stored SmsSid goes into a URL path, so only a safe id is looked up.
    private static boolean isSafeSid(String sid) {
        try {
            ExotelHostGuard.requireSafeId("SmsSid", sid);
            return true;
        } catch (ExotelHostGuard.InvalidCredentialException e) {
            return false;
        }
    }

    // Parses an Exotel answer that may be plain text (e.g. "No matching results"); plain text reads as a missing node.
    private JsonNode readJsonOrMissing(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
        }
    }

    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public Map<String, Object> getVoiceCallCallbacksEndpoint(String toNumber) {
        return getVoiceCallCallbacks(toNumber);
    }
    
    @Tool(name = "exotel_voice_get_call_status_callbacks", 
          description = "Fetch the status of voice calls to or from the given phone number, read live from Exotel's Calls API for your account. Searches in BOTH To OR From. Requires phone number. Authentication is handled automatically from the session.")
    public Map<String, Object> getVoiceCallCallbacks(String phoneNumber) {
        try {
            AuthData authData = parseAuthHeader(getCurrentAuthHeader());
            String formattedNumber = formatSearchNumber(phoneNumber);
            List<Map<String, Object>> calls = fetchCalls(authData, formattedNumber, "To", "From");
            
            Map<String, Object> result = new HashMap<>();
            result.put("status_data", calls);
            result.put("search_info", Map.of(
                "phone_number", phoneNumber,
                "formatted_number", formattedNumber,
                "records_found", calls.size(),
                "search_type", "Live: Exotel Calls API, To OR From, your account"
            ));
            return result;
        } catch (Exception e) {
            logger.error("Error in getVoiceCallCallbacks: {}", e.getMessage());
            Map<String, Object> error = new HashMap<>();
            error.put("status_data", "Not found because " + e.getMessage());
            error.put("error_details", e.getClass().getSimpleName() + ": " + e.getMessage());
            return error;
        }
    }
    
    // Validates a caller-supplied number and formats it the way the store and the bulk tool did (digits only).
    private String formatSearchNumber(String phoneNumber) {
        return formatPhoneNumberForQuery(ExotelHostGuard.requirePhoneNumber("phoneNumber", phoneNumber));
    }

    // Lists the caller's own calls from Exotel's Calls API, one request per filter (To, From), merged by Sid.
    private List<Map<String, Object>> fetchCalls(AuthData authData, String formattedNumber, String... filters) throws Exception {
        String callsUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Calls.json";
        Map<String, Map<String, Object>> bySid = new LinkedHashMap<>();
        for (String filter : filters) {
            JsonNode calls = objectMapper.readTree(makeGetRequest(callsUrl + "?" + filter + "=" + formattedNumber, authData)).path("Calls");
            if (!calls.isArray()) {
                throw new IllegalStateException("Exotel Calls API returned no Calls list");
            }
            for (JsonNode call : calls) {
                Map<String, Object> fields = objectMapper.convertValue(call, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                bySid.putIfAbsent(call.path("Sid").asText(String.valueOf(bySid.size())), fields);
            }
        }
        return new ArrayList<>(bySid.values());
    }

    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public String getBulkCallDetailsEndpoint(String fromNumber) {
        return getBulkCallDetails(fromNumber);
    }
    
    @Tool(name = "exotel_voice_get_bulk_call_details", 
          description = "Fetch bulk voice call details based on passed from number. Requires from number. Authentication is handled automatically from the session.")
    public String getBulkCallDetails(String fromNumber) {
        logger.info("Fetching bulk voice call details...");
        try {
            String authHeader = getCurrentAuthHeader();
            AuthData authData = parseAuthHeader(authHeader);
            if (fromNumber != null) fromNumber = ExotelHostGuard.requirePhoneNumber("fromNumber", fromNumber);
            String bulkCallUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Calls";
            String url = bulkCallUrl + "?From=0" + (fromNumber != null ? fromNumber.replace("+91", "") : "");
            
            String response = makeGetRequest(url, authData);
            return response;
        } catch (Exception e) {
            return "{\"data\":\"Not able to fetch bulk call details due to " + e.getMessage() + "\"}";
        }
    }
    
    // HTTP endpoint method (uses session-based auth) - calls the Tool method
    public String getNumberMetadataEndpoint(String number) {
        return getNumberMetadata(number);
    }
    
    @Tool(name = "exotel_number_get_metadata", 
          description = "Retrieve metadata details for a given phone number with caching for better performance. Requires phone number. Authentication is handled automatically from the session.")
    public String getNumberMetadata(String number) {
        logger.info("Fetching number metadata for: {}", LogRedact.number(number));
        try {
            String authHeader = getCurrentAuthHeader();
            AuthData authData = parseAuthHeader(authHeader);
            String phoneNumber = ExotelHostGuard.requirePhoneNumber("number", number);
            String numberMetaUrl = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Numbers/" + phoneNumber;
            
            // Use caching with 15-minute TTL for metadata
            String cacheKey = metadataCacheKey(authData.apiDomain(), authData.accountSid(), phoneNumber);
            return getCachedMetadata(cacheKey, 
                () -> makeGetRequest(numberMetaUrl, authData), 
                15); // 15 minutes TTL
                
        } catch (Exception e) {
            logger.error("Error fetching number metadata for {}: {}", LogRedact.number(number), e.getMessage());
            return "Not able to fetch number metadata due to " + e.getMessage();
        }
    }
    
    /** Cache key for number metadata; includes the API host so a body fetched from one host is never served for another. */
    static String metadataCacheKey(String apiDomain, String accountSid, String number) {
        return "metadata:" + apiDomain + ":" + accountSid + ":" + number;
    }

    // Helper method to parse authorization header
    private AuthData parseAuthHeader(String authHeader) throws Exception {
        logger.debug("=== AUTH HEADER PARSING DEBUG ===");
        
        if (authHeader == null || authHeader.trim().isEmpty()) {
            logger.error("AUTH PARSING ERROR: Authorization header is null or empty");
            throw new IllegalArgumentException("Authorization header is required");
        }
        
        try {
            logger.debug("Parsing auth string from header...");
            Map<String, String> authMap = parseAuthString(authHeader);
            logger.debug("Parsed auth map: {}", authMap.keySet()); // Log keys only for security
            
            String token = authMap.getOrDefault("token", "default_token");
            logger.debug("Extracted token: {}", maskTokenForLogging(token));
            
            // Validate required fields
            if (token == null || token.equals("default_token")) {
                logger.warn("AUTH WARNING: Using default token as auth header parsing returned null/default");
            }
            
            String tokenHash = callbackOwnerHash.hash(token);
            
            String authType = authMap.getOrDefault("auth_type", "Basic");
            
            // Caller-supplied host and path values must be Exotel-only and URL-safe (SL-3868).
            // Same pin as the login check (ExotelHostGuard.requireApiHost); the pinned https://host is what gets used.
            String apiDomain = authMap.containsKey("api_domain")
                ? ExotelHostGuard.requireApiHost("api_domain", authMap.get("api_domain"))
                : "https://api.exotel.com";
            if (authMap.containsKey("exotel_portal_url")) ExotelHostGuard.requireAllowedBaseUrl("exotel_portal_url", authMap.get("exotel_portal_url"));
            if (authMap.containsKey("account_sid")) ExotelHostGuard.requireSafeId("account_sid", authMap.get("account_sid"));

            AuthData authData = new AuthData(
                token,
                tokenHash,
                authMap.getOrDefault("from_number", "default_from"),
                authMap.getOrDefault("caller_id", "default_caller"),
                apiDomain,
                authMap.getOrDefault("account_sid", "default_account"),
                authMap.getOrDefault("exotel_portal_url", "https://my.exotel.com"),
                authType
            );
            
            logger.debug("Created AuthData: fromNumber={}, callerId={}, apiDomain={}, accountSid={}", 
                        LogRedact.number(authData.fromNumber()), LogRedact.number(authData.callerId()), authData.apiDomain(), authData.accountSid());
            
            return authData;
        } catch (ExotelHostGuard.InvalidCredentialException e) {
            throw e;
        } catch (Exception e) {
            logger.error("AUTH PARSING ERROR: Error parsing auth header: {}", e.getMessage(), e);
            logger.debug("Falling back to default auth data due to parsing error");
            // Return default auth data to prevent complete failure
            return createDefaultAuthData();
        }
    }
    
    // Helper method to create default auth data
    private AuthData createDefaultAuthData() throws Exception {
        String defaultToken = "default_token_" + System.currentTimeMillis();
        return new AuthData(
            defaultToken,
            callbackOwnerHash.hash(defaultToken),
            "default_from",
            "default_caller",
            "https://api.exotel.com",
            "default_account",
            "https://my.exotel.com"
        );
    }
    
    // Enhanced HTTP POST with retry mechanism and circuit breaker
    String makeHttpRequest(String url, Map<String, ?> data, AuthData authData) throws Exception {
        // POSTs place calls and send messages: resend only when the request never reached Exotel (see isRetryable).
        return executeWithRetry(() -> performHttpRequest(url, data, authData, "POST"), 3, "POST");
    }
    
    // Enhanced HTTP GET with retry mechanism
    String makeGetRequest(String url, AuthData authData) throws Exception {
        return executeWithRetry(() -> performHttpRequest(url, null, authData, "GET"), 3, "GET");
    }
    
    // Backward compatibility methods (deprecated)
    @Deprecated
    private String makeHttpRequest(String url, Map<String, ?> data, String token) throws Exception {
        AuthData authData = new AuthData(token, "", "", "", "", "", "", "Basic");
        return makeHttpRequest(url, data, authData);
    }
    
    @Deprecated  
    private String makeGetRequest(String url, String token) throws Exception {
        AuthData authData = new AuthData(token, "", "", "", "", "", "", "Basic");
        return makeGetRequest(url, authData);
    }
    
    // Generic retry mechanism with exponential backoff
    private String executeWithRetry(HttpOperation operation, int maxAttempts, String method) throws Exception {
        Exception lastException = null;
        
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                String result = operation.execute();
                if (attempt > 1) {
                    logger.info("Request succeeded on attempt {}/{}", attempt, maxAttempts);
                }
                return result;
            } catch (Exception e) {
                lastException = e;
                
                if (attempt == maxAttempts) {
                    logger.error("Request failed after {} attempts. Final error: {}", maxAttempts, e.getMessage());
                    break;
                }
                
                // Check if error is retryable
                if (!isRetryable(e, method)) {
                    logger.warn("Non-retryable error encountered: {}", e.getMessage());
                    throw e;
                }
                
                // Calculate backoff delay (exponential with jitter)
                long baseDelay = 1000 * (long) Math.pow(2, attempt - 1); // 1s, 2s, 4s...
                long jitter = (long) (Math.random() * 500); // Add 0-500ms jitter
                long delay = baseDelay + jitter;
                
                logger.warn("Request attempt {}/{} failed: {}. Retrying in {}ms", 
                           attempt, maxAttempts, e.getMessage(), delay);
                
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Interrupted during retry", ie);
                }
            }
        }
        
        // Keep the cause in the text: callers (and BilledToolGuard.classify) only see the message.
        throw new RuntimeException("Request failed after " + maxAttempts + " attempts: "
                + (lastException == null ? "unknown error" : LogRedact.digits(String.valueOf(lastException.getMessage()))), lastException);
    }
    
    /** {"message": text} built by Jackson: an exception text holding quotes must still be valid JSON (VO-6436 review). */
    static String messageJson(String text) {
        return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("message", String.valueOf(text)).toString();
    }

    /**
     * GET: retry network errors, timeouts and 5xx. POST (creates calls, sends SMS): retry only when the request
     * certainly never reached Exotel (connection refused, connect timeout, no pooled connection); a reset, read
     * timeout or 5xx after sending could otherwise place the call or send the message twice.
     */
    static boolean isRetryable(Exception e, String method) {
        if ("POST".equals(method)) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof java.net.ConnectException
                        || t instanceof org.apache.hc.client5.http.ConnectTimeoutException
                        || t instanceof org.apache.hc.core5.http.ConnectionRequestTimeoutException) return true;
            }
            return false;
        }
        String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT); // getMessage() may be null
        return message.contains("timeout") || message.contains("timed out")
               || message.contains("connection")
               || message.contains("socket")
               || message.startsWith("server error");
    }

    private static final ObjectMapper LOG_JSON = new ObjectMapper();

    /**
     * VO-6436: an Exotel send/call response for an INFO line: each message or call's Sid and Status and the body
     * size, never the numbers or the message Body. Not JSON (or no Sid): the size only.
     */
    static String responseSummary(String body) {
        if (body == null) return "no body";
        List<String> items = new ArrayList<>();
        int total = 0;
        try {
            JsonNode root = LOG_JSON.readTree(body);
            for (JsonNode item : root.isArray() ? root : List.of(root)) {
                JsonNode n = item.has("SMSMessage") ? item.get("SMSMessage") : item.get("Call");
                if (n == null || !n.isObject()) continue;
                total++;
                if (items.size() < 10) items.add(n.path("Sid").asText("-") + "/" + n.path("Status").asText("-"));
            }
        } catch (Exception ignored) {
            // not JSON: size only
        }
        if (items.isEmpty()) return LogRedact.size(body);
        return "sid/status=" + items + (total > items.size() ? " +" + (total - items.size()) + " more" : "")
                + " (" + LogRedact.size(body) + ")";
    }

    /** Exotel's error body for a 4xx, short and with long digit runs (phone numbers) masked, for the tool result. */
    static String errorDetail(String body) {
        if (body == null || body.isBlank()) return "";
        String b = body.replaceAll("\\s+", " ").trim();
        b = b.replaceAll("(?<!\\d)\\d{3,}(\\d{4})(?!\\d)", "****$1"); // 7+ digits: keep the last 4
        return b.length() > 300 ? b.substring(0, 300) + "…" : b;
    }
    
    // Functional interface for HTTP operations
    @FunctionalInterface
    private interface HttpOperation {
        String execute() throws Exception;
    }
    
    // Unified HTTP request execution with Bearer/Basic auth support
    private String performHttpRequest(String url, Map<String, ?> data, AuthData authData, String method) throws Exception {
        if (logger.isDebugEnabled()) {
            logger.debug("=== HTTP {} REQUEST DEBUG ===", method);
        logger.debug("Request URL: {}", LogRedact.url(url));
            logger.debug("Request Token (masked): {}", maskTokenForLogging(authData.token()));
            logger.debug("Auth Type: {}", authData.authType());
        }
        
        // Prepare authorization header based on auth type
        String authorizationHeader;
        // if ("Bearer".equals(authData.authType())) {
        //     authorizationHeader = "Bearer " + authData.token();
        //     logger.debug("Using Bearer authentication");
        // } else {
        //     authorizationHeader = "Basic " + authData.token();
        //     logger.debug("Using Basic authentication");
        // }
        authorizationHeader = "Basic " + authData.token();
        
        ClassicHttpRequest request;
        
        if ("POST".equals(method) && data != null) {
        String formData = buildFormData(data);
            if (logger.isDebugEnabled()) {
        logger.debug("Request Body: {} fields, {}", data.size(), LogRedact.size(formData));
            }
        
            request = ClassicRequestBuilder.post(url)
                .setHeader("Authorization", authorizationHeader)
            .setHeader("accept", "application/json")
            .setHeader("Content-Type", "application/x-www-form-urlencoded")
            .setEntity(new StringEntity(formData))
            .build();
        } else {
            request = ClassicRequestBuilder.get(url)
                .setHeader("Authorization", authorizationHeader)
                .setHeader("accept", "application/json")
                .build();
        }
        
        if (logger.isDebugEnabled()) {
            logger.debug("Authorization Header: {}", maskAuthHeader(authorizationHeader));
        }
        
        long startTime = System.currentTimeMillis();
        
        return httpClient.execute(request, response -> {
            long duration = System.currentTimeMillis() - startTime;
            int statusCode = response.getCode();
            String reasonPhrase = response.getReasonPhrase();
            
            if (logger.isDebugEnabled()) {
                logger.debug("=== HTTP {} RESPONSE DEBUG ===", method);
                logger.debug("Response Status: {} {} ({}ms)", statusCode, reasonPhrase, duration);
            }
            
            // Check for HTTP errors
            if (statusCode >= 400) {
                // The query string can carry a searched phone number; keep it out of errors and logs (VO-6235)
                // The path can carry one too (Numbers/{number}): mask digit runs (VO-6436 review).
                String errorMessage = String.format("HTTP %d %s for %s %s",
                                                   statusCode, reasonPhrase, method, LogRedact.digits(url.split("\\?", 2)[0]));
                if (statusCode >= 500) {
                    throw new RuntimeException("Server error: " + errorMessage);
                } else {
                    // Keep Exotel's reason (e.g. invalid caller ID): without it the user only sees "HTTP 400".
                    String body = "";
                    try {
                        HttpEntity err = response.getEntity();
                        if (err != null) body = new String(err.getContent().readNBytes(4096), StandardCharsets.UTF_8);
                    } catch (Exception ignored) { }
                    String detail = errorDetail(body);
                    throw new IllegalArgumentException("Client error: " + errorMessage + (detail.isEmpty() ? "" : ": " + detail));
                }
            }
            
            HttpEntity entity = response.getEntity();
            if (entity != null) {
                String responseBody = new String(entity.getContent().readAllBytes(), StandardCharsets.UTF_8);
                if (logger.isDebugEnabled()) {
                    logger.debug("Response Body: {} ({}ms)", LogRedact.size(responseBody), duration);
                }
                return responseBody;
            }
            
            if (logger.isDebugEnabled()) {
                logger.debug("Response Body: Empty (null entity) ({}ms)", duration);
            }
            return "{}";
        });
    }
    
    // In-memory caching for metadata and auth tokens (without Redis)
    private String getCachedMetadata(String cacheKey, HttpOperation supplier, long ttlMinutes) {
        try {
            CacheEntry cached = metadataCache.get(cacheKey);
            if (cached != null && !cached.isExpired()) {
                logger.debug("Cache HIT for metadata key: {}", LogRedact.digits(cacheKey));
                return cached.getValue();
            }
            
            // Cache miss or expired - fetch fresh data
            logger.debug("Cache MISS for metadata key: {}", LogRedact.digits(cacheKey));
            String freshData = supplier.execute();
            
            // Store in cache with TTL
            metadataCache.put(cacheKey, new CacheEntry(freshData, ttlMinutes * 60 * 1000));
            
            // Clean up expired entries periodically (simple cleanup)
            if (metadataCache.size() > 100) {
                cleanupExpiredCacheEntries(metadataCache);
            }
            
            return freshData;
        } catch (Exception e) {
            logger.warn("Error in cached metadata fetch for key {}: {}", LogRedact.digits(cacheKey), e.getMessage());
            throw new RuntimeException("Failed to fetch metadata", e);
        }
    }
    
    // Simple cache cleanup (removes expired entries)
    private void cleanupExpiredCacheEntries(Map<String, CacheEntry> cache) {
        cache.entrySet().removeIf(entry -> entry.getValue().isExpired());
        logger.debug("Cleaned up expired cache entries. Cache size: {}", cache.size());
    }
    
    // ===== PHONE NUMBER FORMATTING UTILITIES =====
    
    /**
     * Smart phone number formatter for database queries
     * Handles various input formats and ensures consistent 11-digit format with leading 0
     * 
     * Examples:
     * - "9876543210" -> "09876543210" (add leading 0)
     * - "9876543210" -> "09876543210" (already correct)
     * - "+919876543210" -> "09876543210" (remove country code, ensure single leading 0)
     * - "919876543210" -> "09876543210" (remove country code, add leading 0)
     * - "008826795046" -> "09876543210" (remove extra leading 0)
     */
    private String formatPhoneNumberForQuery(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.trim().isEmpty()) {
            logger.warn("Phone number is null or empty");
            return "";
        }
        
        String original = phoneNumber;
        logger.debug("Formatting phone number: original='{}'", LogRedact.number(original));
        
        // Remove all non-digits
        String cleanNumber = phoneNumber.replaceAll("\\D", "");
        logger.debug("After removing non-digits: '{}'", LogRedact.number(cleanNumber));
        
        // Handle different lengths
        String formatted;
        if (cleanNumber.length() == 10) {
            // Standard 10-digit number, add leading 0
            formatted = "0" + cleanNumber;
            logger.debug("10-digit number, added leading 0: '{}'", LogRedact.number(formatted));
        } else if (cleanNumber.length() == 11 && cleanNumber.startsWith("0")) {
            // Already has leading 0, use as-is
            formatted = cleanNumber;
            logger.debug("11-digit number with leading 0, using as-is: '{}'", LogRedact.number(formatted));
        } else if (cleanNumber.length() == 11 && !cleanNumber.startsWith("0")) {
            // 11 digits without leading 0, likely missing 0
            formatted = "0" + cleanNumber.substring(cleanNumber.length() - 10);
            logger.debug("11-digit number without leading 0, extracted last 10 and added 0: '{}'", LogRedact.number(formatted));
        } else if (cleanNumber.length() == 12 && cleanNumber.startsWith("91")) {
            // Country code 91 prefix, extract 10 digits and add 0
            String last10 = cleanNumber.substring(2);
            formatted = "0" + last10;
            logger.debug("12-digit with country code 91, extracted last 10 and added 0: '{}'", LogRedact.number(formatted));
        } else if (cleanNumber.length() == 13 && cleanNumber.startsWith("91")) {
            // Country code 91 + 11 digits, extract last 10 and add 0
            String last10 = cleanNumber.substring(cleanNumber.length() - 10);
            formatted = "0" + last10;
            logger.debug("13-digit with country code, extracted last 10 and added 0: '{}'", LogRedact.number(formatted));
        } else if (cleanNumber.length() > 11) {
            // Too many digits, extract last 10 and add leading 0
            String last10 = cleanNumber.substring(cleanNumber.length() - 10);
            formatted = "0" + last10;
            logger.debug("Number too long ({}), extracted last 10 and added 0: '{}'", cleanNumber.length(), LogRedact.number(formatted));
        } else {
            // Shorter than expected, pad with 0s if needed
            formatted = "0" + cleanNumber;
            logger.warn("Unusual phone number length ({}), adding leading 0: '{}'", cleanNumber.length(), LogRedact.number(formatted));
        }
        
        // Validation
        if (formatted.length() != 11 || !formatted.startsWith("0")) {
            logger.error("Phone number formatting failed: original='{}' -> formatted='{}' (expected 11 digits starting with 0)", LogRedact.number(original), LogRedact.number(formatted));
        } else {
            logger.debug("Phone number formatting success: '{}' -> '{}'", LogRedact.number(original), LogRedact.number(formatted));
        }
        
        return formatted;
    }
    
    /**
     * Format phone number for display/storage (without leading 0)
     * Returns clean 10-digit number
     */
    private String formatPhoneNumberForDisplay(String phoneNumber) {
        String queryFormat = formatPhoneNumberForQuery(phoneNumber);
        if (queryFormat.length() == 11 && queryFormat.startsWith("0")) {
            return queryFormat.substring(1); // Remove leading 0
        }
        return queryFormat;
    }
    
    // Helper method to build form data
    /**
     * application/x-www-form-urlencoded body. Every key and value is percent-encoded, so a value cannot add
     * parameters (VO-6235), a '+' in "+91…" is not read as a space, and '&' cannot split a field. Collection
     * values become repeated keys (e.g. StatusCallbackEvents[]=answered&StatusCallbackEvents[]=terminal).
     * Null values are skipped.
     */
    static String buildFormData(Map<String, ?> data) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, ?> entry : data.entrySet()) {
            Object value = entry.getValue();
            if (value == null) continue;
            Iterable<?> values = value instanceof Iterable<?> it ? it : List.of(value);
            for (Object v : values) {
                if (v == null) continue;
                if (sb.length() > 0) sb.append('&');
                sb.append(java.net.URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                  .append('=')
                  .append(java.net.URLEncoder.encode(String.valueOf(v), StandardCharsets.UTF_8));
            }
        }
        return sb.toString();
    }
    
    // Enhanced method to parse auth string with Bearer and Basic support
    private Map<String, String> parseAuthString(String authHeader) {
        Map<String, String> result = new HashMap<>();
        
        logger.debug("=== AUTH STRING PARSING DEBUG ===");
        logger.debug("Input auth header: {}", maskAuthHeader(authHeader));
        
        if (authHeader == null || authHeader.trim().isEmpty()) {
            logger.debug("Auth header is null or empty, returning empty map");
            return result;
        }
        
        try {
            String jsonString = authHeader.trim();
            String authType = "Basic"; // Default auth type
            
            // Check for Bearer token format
            if (jsonString.startsWith("Bearer ")) {
                logger.debug("Detected Bearer token format");
                authType = "Bearer";
                jsonString = jsonString.substring(7); // Remove "Bearer " prefix
                logger.debug("After Bearer prefix removal: {}", maskAuthHeader(jsonString));
            }
            
            // Check for Basic token format
            else if (jsonString.startsWith("Basic ")) {
                logger.debug("Detected Basic token format");
                authType = "Basic";
                jsonString = jsonString.substring(6); // Remove "Basic " prefix
                logger.debug("After Basic prefix removal: {}", maskAuthHeader(jsonString));
            }
            
            // Convert single quotes to double quotes for valid JSON
            if (jsonString.contains("'")) {
                logger.debug("Converting single quotes to double quotes for JSON parsing");
                jsonString = jsonString.replaceAll("'", "\"");
                logger.debug("After quote conversion: {}", maskAuthHeader(jsonString));
            }
            
            // Ensure it looks like a JSON object
            if (!jsonString.startsWith("{")) {
                jsonString = "{" + jsonString + "}";
            }
            
            // Parse JSON using ObjectMapper
            ObjectMapper objectMapper = new ObjectMapper();
            JsonNode jsonNode = objectMapper.readTree(jsonString);
            
            // Extract all fields from JSON
            Iterator<String> fieldNames = jsonNode.fieldNames();
            while (fieldNames.hasNext()) {
                String key = fieldNames.next();
                String value = jsonNode.get(key).asText();
                    result.put(key, value);
                    logger.debug("Parsed key: {}", key); // MSG-2807: never log credential values
            }
            
            // Store the detected auth type
            result.put("auth_type", authType);
            logger.debug("Auth type detected: {}", authType);
            
            logger.debug("Successfully parsed {} fields using JSON parser", result.size());
            
            // If parsing failed, try basic authorization header
            if (result.isEmpty() && authHeader.startsWith("Basic ")) {
                logger.debug("Detected Basic auth format");
                String token = authHeader.substring(6);
                result.put("token", token);
                // Add some default values for testing
                result.put("from_number", "default_from");
                result.put("caller_id", "default_caller");
                result.put("api_domain", "https://api.exotel.com");
                result.put("account_sid", "default_account");
                result.put("exotel_portal_url", "https://my.exotel.com");
                logger.debug("Added Basic auth token and default values");
            }
            
            // If still empty, use the whole header as token
            if (result.isEmpty()) {
                logger.debug("No specific format detected, using entire header as token");
                result.put("token", authHeader);
                result.put("from_number", "default_from");
                result.put("caller_id", "default_caller");
                result.put("api_domain", "https://api.exotel.com");
                result.put("account_sid", "default_account");
                result.put("exotel_portal_url", "https://my.exotel.com");
                logger.debug("Added fallback token and default values");
            }
            
            logger.debug("Final parsed result contains {} keys: {}", result.size(), result.keySet());
            
        } catch (Exception e) {
            // MSG-2807: the parser's message can quote part of the header, so only its type is logged.
            logger.warn("AUTH PARSING ERROR: Failed to parse auth header ({}), using fallback defaults",
                    e.getClass().getSimpleName());
            // Fallback: use the header as token
            result.put("token", authHeader != null ? authHeader : "default_token");
            result.put("from_number", "default_from");
            result.put("caller_id", "default_caller");
            result.put("api_domain", "https://api.exotel.com");
            result.put("account_sid", "default_account");
            result.put("exotel_portal_url", "https://my.exotel.com");
            logger.debug("Exception fallback: added token and defaults");
        }
        
        return result;
    }
    
    /**
     * The caller's Authorization header, taken only from the credentials AuthFilter verified for this
     * request (MSG-2807). Null when there is no request context or the request was not verified, so
     * parseAuthHeader fails with "Authorization header is required". Nothing is stored between requests,
     * and no servlet session is created.
     */
    private String getCurrentAuthHeader() {
        return AuthContext.current().getRawHeader();
    }
    
    // Helper method to mask auth header for logging
    // VO-6436: the scheme word and the length only; no characters of the credential itself.
    private String maskAuthHeader(String authHeader) {
        if (authHeader == null) {
            return "[NULL]";
        }
        String h = authHeader.trim();
        String scheme = h.startsWith("Bearer ") ? "Bearer " : h.startsWith("Basic ") ? "Basic " : "";
        return scheme + "[" + (h.length() - scheme.length()) + " chars]";
    }
    
    // Helper method to mask token for logging (more detailed for debugging)
    private String maskTokenForLogging(String token) {
        if (token == null) {
            return "[NULL]";
        }
        if (token.trim().isEmpty()) {
            return "[EMPTY]";
        }
        return "[" + token.length() + " chars]"; // VO-6436: no characters of the token itself
    }
    
    // Method to save initial SMS callback from SMS response
    public void saveInitialSmsCallback(String smsResponse, String userId) {
        try {
            JsonNode jsonNode = objectMapper.readTree(smsResponse);
            JsonNode smsNode = jsonNode.get("SMSMessage");
            
            if (smsNode != null) {
                String toNumber = smsNode.has("To") ? smsNode.get("To").asText() : "";
                String formattedToNumber = formatPhoneNumberForQuery(toNumber);
                logger.debug("Initial SMS callback: original to_number='{}' -> formatted='{}'", LogRedact.number(toNumber), LogRedact.number(formattedToNumber));
                
                SmsCallback callback = new SmsCallback();
                callback.setUserId(userId);
                callback.setSmsSid(smsNode.has("Sid") ? smsNode.get("Sid").asText() : "");
                callback.setToNumber(formattedToNumber);
                callback.setStatus(smsNode.has("Status") ? smsNode.get("Status").asText() : "");
                callback.setDetailedStatus(smsNode.has("DetailedStatus") ? smsNode.get("DetailedStatus").asText() : "");
                callback.setDetailedStatusCode(smsNode.has("DetailedStatusCode") ? smsNode.get("DetailedStatusCode").asText() : "");
                callback.setSmsUnits(smsNode.has("SmsUnits") ? smsNode.get("SmsUnits").asText() : "");
                callback.setDateSent(smsNode.has("DateCreated") ? smsNode.get("DateCreated").asText() : "");
                
                smsCallbackRepository.save(callback);
                logger.info("Saved initial SMS callback with SmsSid: {} and to_number: {}", callback.getSmsSid(), LogRedact.number(formattedToNumber));
            }
        } catch (Exception e) {
            logger.error("Error saving initial SMS callback", e);
        }
    }
    
    // Method to save initial bulk SMS callbacks from bulk SMS response array
    public void saveInitialBulkSmsCallback(String bulkSmsResponse, String userId) {
        try {
            JsonNode jsonNode = objectMapper.readTree(bulkSmsResponse);
            
            // Check if response is an array
            if (jsonNode.isArray()) {
                logger.info("Processing bulk SMS response with {} messages", jsonNode.size());
                
                for (JsonNode messageNode : jsonNode) {
                    JsonNode smsNode = messageNode.get("SMSMessage");
                    
                    if (smsNode != null) {
                        String toNumber = smsNode.has("To") ? smsNode.get("To").asText() : "";
                        String formattedToNumber = formatPhoneNumberForQuery(toNumber);
                        logger.debug("Bulk SMS callback: original to_number='{}' -> formatted='{}'", LogRedact.number(toNumber), LogRedact.number(formattedToNumber));
                        
                        SmsCallback callback = new SmsCallback();
                        callback.setUserId(userId);
                        callback.setSmsSid(smsNode.has("Sid") ? smsNode.get("Sid").asText() : "");
                        callback.setToNumber(formattedToNumber);
                        callback.setStatus(smsNode.has("Status") ? smsNode.get("Status").asText() : "");
                        callback.setDetailedStatus(smsNode.has("DetailedStatus") ? smsNode.get("DetailedStatus").asText() : "");
                        callback.setDetailedStatusCode(smsNode.has("DetailedStatusCode") ? smsNode.get("DetailedStatusCode").asText() : "");
                        callback.setSmsUnits(smsNode.has("SmsUnits") ? smsNode.get("SmsUnits").asText() : "");
                        callback.setDateSent(smsNode.has("DateCreated") ? smsNode.get("DateCreated").asText() : "");
                        
                        smsCallbackRepository.save(callback);
                        logger.info("Saved bulk SMS callback with SmsSid: {} for number: {}", 
                                   callback.getSmsSid(), LogRedact.number(formattedToNumber));
                    }
                }
            } else {
                logger.warn("Bulk SMS response is not an array, falling back to single SMS parsing");
                // Fallback to single SMS parsing if it's not an array
                saveInitialSmsCallback(bulkSmsResponse, userId);
            }
        } catch (Exception e) {
            logger.error("Error saving bulk SMS callbacks", e);
        }
    }
    
    @Tool(name = "exotel_voice_search_callbacks_by_number", description = "Search your account's voice calls by phone number in BOTH To OR From, read live from Exotel (limited results)")
    public String searchVoiceCallbacksByNumber(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.trim().isEmpty()) {
            return "Error: Phone number is required";
        }
        
        try {
            AuthData authData = parseAuthHeader(getCurrentAuthHeader());
            String formattedNumber = formatSearchNumber(phoneNumber);
            List<Map<String, Object>> calls = fetchCalls(authData, formattedNumber, "To", "From");
        
            StringBuilder result = new StringBuilder();
            result.append("Search Results for Phone Number: ").append(phoneNumber).append("\n");
            result.append("Formatted Number: ").append(formattedNumber).append("\n");
            result.append("Search Type: To OR From, live from Exotel for your account\n");
            result.append("Found ").append(calls.size()).append(" records\n\n");

            if (calls.isEmpty()) {
                result.append("No voice calls found for this phone number.\n");
                return result.toString();
            }
            
            // Limit to 5 records to prevent buffer overflow
            int limit = Math.min(5, calls.size());
            for (int i = 0; i < limit; i++) {
                Map<String, Object> call = calls.get(i);
                // Exotel may return 0XXXXXXXXXX or +91XXXXXXXXXX; compare in the same normalised form
                String direction = formattedNumber.equals(formatPhoneNumberForQuery(String.valueOf(call.get("To")))) ? "OUTGOING" : "INCOMING";
                Object recording = call.get("RecordingUrl");
                
                result.append(String.format("=== Record %d (%s Call) ===\n", i+1, direction));
                result.append(String.format("CallSid: %s\n", call.get("Sid")));
                result.append(String.format("Status: %s\n", call.get("Status")));
                result.append(String.format("From: %s\n", call.get("From")));
                result.append(String.format("To: %s\n", call.get("To")));
                result.append(String.format("Date: %s\n", call.get("DateUpdated")));
                result.append(String.format("Recording: %s\n", 
                    recording != null && !String.valueOf(recording).isEmpty() ? "Available" : "Not available"));
                result.append("\n");
            }
            
            if (calls.size() > 5) {
                result.append("... and ").append(calls.size() - 5).append(" more records\n");
                result.append("Use exotel_voice_get_call_status_callbacks('").append(phoneNumber).append("') for complete list\n");
            }
            
            return result.toString();
            
        } catch (Exception e) {
            return "Search Error: " + e.getMessage();
        }
    }
    
    @Tool(name = "exotel_voice_get_single_call_details", description = "Get detailed information for a specific CallSid in your account, read live from Exotel")
    public String getCallDetails(String callSid) {
        if (callSid == null || callSid.trim().isEmpty()) {
            return "Error: CallSid is required";
        }
        
        JsonNode call;
        try {
            ExotelHostGuard.requireSafeId("callSid", callSid);
            AuthData authData = parseAuthHeader(getCurrentAuthHeader());
            String url = authData.apiDomain() + "/v1/Accounts/" + authData.accountSid() + "/Calls/" + callSid + ".json";
            String response;
            try {
                response = makeGetRequest(url, authData);
            } catch (IllegalArgumentException e) {
                // Exotel answers 404 (or 400) for a CallSid that is not in the caller's account; other 4xx are real errors
                String message = String.valueOf(e.getMessage());
                if (message.contains("HTTP 404") || message.contains("HTTP 400")) {
                    return "No record found for CallSid: " + callSid;
                }
                return "Error: " + message;
            }
            call = objectMapper.readTree(response).path("Call");
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
        if (call.isMissingNode() || call.isNull()) {
            return "No record found for CallSid: " + callSid;
        }
        
        StringBuilder result = new StringBuilder();
        result.append("Call Details for CallSid: ").append(callSid).append("\n");
        result.append("=====================================\n");
        result.append("Status: ").append(call.path("Status").asText()).append("\n");
        result.append("From Number: ").append(call.path("From").asText()).append("\n");
        result.append("To Number: ").append(call.path("To").asText()).append("\n");
        result.append("Start Time: ").append(call.path("StartTime").asText()).append("\n");
        result.append("End Time: ").append(call.path("EndTime").asText()).append("\n");
        result.append("Duration: ").append(call.path("Duration").asText()).append("\n");
        result.append("Direction: ").append(call.path("Direction").asText()).append("\n");
        result.append("Answered By: ").append(call.path("AnsweredBy").asText()).append("\n");
        result.append("Date Created: ").append(call.path("DateCreated").asText()).append("\n");
        result.append("Date Updated: ").append(call.path("DateUpdated").asText()).append("\n");
        String recording = call.path("RecordingUrl").asText();
        result.append("Recording URL: ").append(recording.isEmpty() || "null".equals(recording) ? "Not available" : recording).append("\n");
        result.append("Price: ").append(call.path("Price").asText()).append("\n");
        
        return result.toString();
    }
    
    // Public method to get the caller's calls from a number, read live from Exotel (for controller)
    public Map<String, Object> getCallFlowCallbacks(String fromNumber) {
        try {
            AuthData authData = parseAuthHeader(getCurrentAuthHeader());
            String formattedNumber = formatSearchNumber(fromNumber);
            List<Map<String, Object>> calls = fetchCalls(authData, formattedNumber, "From");
            
            Map<String, Object> result = new HashMap<>();
            result.put("status_data", calls);
            result.put("search_info", Map.of(
                "from_number", fromNumber,
                "formatted_number", formattedNumber,
                "records_found", calls.size(),
                "search_type", "Live: Exotel Calls API, From, your account"
            ));
            return result;
        } catch (Exception e) {
            logger.error("Error in getCallFlowCallbacks: {}", e.getMessage());
            Map<String, Object> error = new HashMap<>();
            error.put("status_data", "Not found because " + e.getMessage());
            error.put("error_details", e.getClass().getSimpleName() + ": " + e.getMessage());
            return error;
        }
    }
}
