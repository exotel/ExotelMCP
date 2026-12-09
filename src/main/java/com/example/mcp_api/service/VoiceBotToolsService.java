package com.example.mcp_api.service;

import com.example.mcp_api.util.LogRedact;
import com.example.mcp_api.auth.ExotelHostGuard;
import com.example.mcp_api.auth.AuthContext;
import com.example.mcp_api.auth.AuthCredentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactoryBuilder;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;

import javax.net.ssl.SSLContext;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * MCP tools for the Exotel Tools Server — manage callable tools, tables, and
 * knowledge corpora that VoiceBots can invoke during conversations.
 *
 * Credentials fall back in order:
 *   1. tools_server_* fields in the Authorization header (if provided)
 *   2. voicebot_* fields in the Authorization header (same key/token/account)
 * There are no server-default credentials: every call uses only the caller's own (VO-6436 B1).
 */
@Service
public class VoiceBotToolsService {

    private static final Logger logger = LoggerFactory.getLogger(VoiceBotToolsService.class);
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final int MAX_RESPONSE_BYTES = 5 * 1024 * 1024;
    private static final Pattern UUID_PATTERN = Pattern.compile("^[0-9a-fA-F\\-]{1,64}$");
    private static final Pattern NUMERIC_PATTERN = Pattern.compile("^[0-9]{1,5}$");

    private RestTemplate restTemplate;

    @Value("${exotel.voicebot.ssl.verify:true}")
    private boolean sslVerify;

    @Value("${exotel.tools.server.base.url:https://tools-server-prod.mum1.exotel.com}")
    private String defaultBaseUrl;

    @jakarta.annotation.PostConstruct
    void init() {
        try {
            var connMgrBuilder = PoolingHttpClientConnectionManagerBuilder.create();
            if (!sslVerify) {
                SSLContext sslCtx = SSLContextBuilder.create()
                        .loadTrustMaterial(null, (chain, authType) -> true).build();
                connMgrBuilder.setSSLSocketFactory(SSLConnectionSocketFactoryBuilder.create()
                        .setSslContext(sslCtx).setHostnameVerifier(NoopHostnameVerifier.INSTANCE).build());
            }
            var httpClient = HttpClients.custom().setConnectionManager(connMgrBuilder.build()).disableRedirectHandling().addResponseInterceptorFirst(UpstreamRedirectGuard.apacheInterceptor()).build();
            var factory = new HttpComponentsClientHttpRequestFactory(httpClient);
            factory.setConnectTimeout(10_000);
            factory.setReadTimeout(30_000);
            this.restTemplate = new RestTemplate(factory);
        } catch (Exception e) {
            throw new RuntimeException("Failed to create RestTemplate", e);
        }
    }

    // ======================== CREDENTIAL RESOLUTION ========================
    // Priority: tools_server_* header fields → voicebot_* header fields. Never a server default.

    private String getApiKey() {
        AuthCredentials creds = AuthContext.current();
        if (creds.getToolsServerApiKey() != null) return creds.getToolsServerApiKey();
        return creds.getVoicebotApiKey();
    }

    private String getApiToken() {
        AuthCredentials creds = AuthContext.current();
        if (creds.getToolsServerApiToken() != null) return creds.getToolsServerApiToken();
        return creds.getVoicebotApiToken();
    }

    private String getTenantId() {
        AuthCredentials creds = AuthContext.current();
        if (creds.getToolsServerTenantId() != null) return creds.getToolsServerTenantId();
        return creds.getVoicebotAccountId();
    }

    private String getBaseUrl() {
        AuthCredentials creds = AuthContext.current();
        return creds.effectiveToolsServerBaseUrl(defaultBaseUrl);
    }

    /** The answer when the envelope has no Tools Server credentials (UntrustedContent recognises it as ours). */
    static final String MISSING_CREDENTIALS = "Missing Tools Server credentials.\n\n"
            + "Add voicebot credentials (they are shared with the Tools Server):\n"
            + "  - voicebot_api_key\n"
            + "  - voicebot_api_token\n"
            + "  - voicebot_account_id\n\n"
            + "Or provide tools_server_* overrides if using a different account.\n"
            + "For setup help, use the tool: exotel_setup_guide";

    static final String TENANT_NOT_OWN = "Error: the Tools Server tenant must be your own account SID "
            + "(the account_sid or voicebot_account_id you authenticated with).";

    private String requireAuth() {
        String key = getApiKey();
        String tenantId = getTenantId();
        if (key == null || key.isBlank() || tenantId == null || tenantId.isBlank()) return MISSING_CREDENTIALS;
        return tenantProblem(AuthContext.current());
    }

    /** Defence in depth behind ExotelCredentialVerifier: never act on a tenant other than a verified account. */
    static String tenantProblem(AuthCredentials creds) {
        String tenant = creds.effectiveToolsServerTenantId();
        return tenant != null && creds.accountIdsVerifiedElsewhere().contains(tenant) ? null : TENANT_NOT_OWN;
    }

    /**
     * Code tools (type python) run in-process on the Tools Server (Wiz, VO-6436 App. F). This server never creates,
     * changes, tests or switches on one; they can still be read, listed and switched off.
     */
    static String existingToolTypeProblem(String type) {
        if (type == null || type.isBlank()) {
            return "Error: could not read this tool's type, so nothing was sent. Check the toolId with exotel_tools_server_tool_get.";
        }
        return "python".equalsIgnoreCase(type.trim())
                ? "Error: this is a code (python) tool. Code tools cannot be changed, tested or switched on through this "
                        + "server; use an OpenAPI tool instead. Nothing was sent."
                : null;
    }

    /** The tool's type from a Tools Server GET (response.data.type, data.type or type), or "" when absent. */
    static String toolTypeOf(JsonNode body) {
        for (JsonNode n : new JsonNode[] {body.path("response").path("data"), body.path("data"), body}) {
            if (n.path("type").isTextual()) return n.path("type").asText();
        }
        return "";
    }

    private String codeToolProblem(String toolId) throws Exception {
        String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId() + "/tools/" + toolId;
        ResponseEntity<String> r = restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(jsonHeaders()), String.class);
        String problem = existingToolTypeProblem(toolTypeOf(objectMapper.readTree(r.getBody() == null ? "{}" : r.getBody())));
        if (problem != null) logger.info("Code tool change refused for tenant {} tool {}", getTenantId(), sanitize(toolId));
        return problem;
    }

    /** Tool types this server creates. python runs code in-process (Wiz, VO-6436 App. F), so it is never offered. */
    static final java.util.Set<String> CREATABLE_TYPES = java.util.Set.of("openapi", "knowledge_base", "tabular_data");

    static String toolTypeProblem(String type) {
        String t = type == null ? "" : type.trim().toLowerCase(java.util.Locale.ROOT);
        return CREATABLE_TYPES.contains(t) ? null
                : "Error: type must be openapi, knowledge_base or tabular_data. Code (python) tools are not available "
                + "through this server. Nothing was created.";
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        String key = getApiKey();
        String token = getApiToken();
        if (key != null && !key.isBlank()) {
            String basic = Base64.getEncoder().encodeToString(
                    (key + ":" + (token != null ? token : "")).getBytes(StandardCharsets.UTF_8));
            headers.set("Authorization", "Basic " + basic);
        }
        return headers;
    }

    private void validateId(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        if (!UUID_PATTERN.matcher(value).matches())
            throw new IllegalArgumentException(name + " contains invalid characters");
    }

    private void validateNumericParam(String value, String name) {
        if (value != null && !value.isBlank() && !NUMERIC_PATTERN.matcher(value).matches())
            throw new IllegalArgumentException(name + " must be a number (1-99999)");
    }

    private String sanitize(String input) {
        if (input == null) return "null";
        return input.replaceAll("[\\r\\n\\t]", " ").substring(0, Math.min(input.length(), 200));
    }

    private String safeBody(ResponseEntity<String> response) {
        String body = response.getBody();
        if (body == null) return "{}";
        if (body.length() > MAX_RESPONSE_BYTES) return body.substring(0, MAX_RESPONSE_BYTES);
        return body;
    }

    private String errorMsg(String method, HttpClientErrorException e) {
        logger.error("{} API error: {} - {}", method, e.getStatusCode(), LogRedact.size(e.getResponseBodyAsString()));
        logger.debug("{} API error body: {}", method, LogRedact.snippet(e.getResponseBodyAsString()));
        return "Error " + e.getStatusCode().value() + ": " + method + " failed — " + e.getResponseBodyAsString();
    }

    private String serverError(String method, HttpServerErrorException e) {
        logger.error("{} server error: {} - {}", method, e.getStatusCode(), LogRedact.size(e.getResponseBodyAsString()));
        logger.debug("{} server error body: {}", method, LogRedact.snippet(e.getResponseBodyAsString()));
        return "Error " + e.getStatusCode().value() + ": " + method + " — upstream service unavailable";
    }

    // ======================== TENANT TOOLS ========================

    @Tool(name = "exotel_tools_server_tenant_create",
          description = "Creates a new tenant on the Exotel Tools Server. "
              + "Params: tenantId (unique string ID), name (human-readable name). "
              + "Create it once per account; tenantId must be your own account SID.")
    public String createTenant(String tenantId, String name) {
        logger.info("Creating Tools Server tenant: {}", sanitize(tenantId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            if (tenantId == null || tenantId.isBlank()) return "Error: tenantId is required";
            if (!tenantId.equals(getTenantId())) return TENANT_NOT_OWN;
            if (name == null || name.isBlank()) return "Error: name is required";

            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("tenant_id", tenantId);
            payload.put("name", name);

            String url = getBaseUrl() + "/tools/api/v1/tenants";
            HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(payload), jsonHeaders());
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_tenant_create", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_tenant_create", e);
        } catch (Exception e) { return "Error creating tenant: " + e.getMessage(); }
    }

    // ======================== TOOLS CRUD ========================

    @Tool(name = "exotel_tools_server_tool_list",
          description = "Lists all callable tools registered for the tenant. These are tools that VoiceBots invoke during conversations "
              + "(e.g. database lookups, API calls, knowledge searches). "
              + "Params: limit (default 20, max 100), offset, active ('true'/'false' to filter), type (tool type filter).")
    public String listTools(String limit, String offset, String active, String type) {
        logger.info("Listing Tools Server tools — tenant={}", sanitize(getTenantId()));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateNumericParam(limit, "limit");
            validateNumericParam(offset, "offset");
            if (active != null && !active.isBlank()) ExotelHostGuard.requireSafeQueryValue("active", active);
            if (type != null && !type.isBlank()) ExotelHostGuard.requireSafeQueryValue("type", type);

            StringBuilder url = new StringBuilder(getBaseUrl())
                    .append("/tools/api/v1/tenants/").append(getTenantId()).append("/tools?");
            url.append("limit=").append(limit != null && !limit.isBlank() ? limit : "20").append("&");
            if (offset != null && !offset.isBlank()) url.append("offset=").append(offset).append("&");
            if (active != null && !active.isBlank()) url.append("active=").append(active).append("&");
            if (type != null && !type.isBlank()) url.append("type=").append(type).append("&");

            ResponseEntity<String> response = restTemplate.exchange(url.toString(), HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_tool_list", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_tool_list", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error listing tools: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_tool_get",
          description = "Gets full details of a specific callable tool by its ID, including its current version definition (OpenAPI spec) and status.")
    public String getTool(String toolId) {
        logger.info("Getting tool: {}", sanitize(toolId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(toolId, "toolId");
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId() + "/tools/" + toolId;
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_tool_get", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_tool_get", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error getting tool: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_tool_create",
          description = "Creates a new callable tool in the Tools Server that VoiceBots can invoke during calls. "
              + "Params:\n"
              + "  - name: unique tool name (e.g. 'get_product_price')\n"
              + "  - type: always use 'openapi' — tools are defined as OpenAPI 3.0 specs\n"
              + "  - description: what the tool does (shown to the LLM to decide when to call it)\n"
              + "  - definitionJson: a full OpenAPI 3.0 JSON spec with 'openapi', 'info', 'servers', and 'paths'.\n"
              + "Example definitionJson: {\"openapi\":\"3.0.0\",\"info\":{\"title\":\"get_price\",\"version\":\"1.0.0\"},"
              + "\"servers\":[{\"url\":\"https://api.example.com\"}],\"paths\":{\"/price\":{\"get\":"
              + "{\"parameters\":[{\"name\":\"product_id\",\"in\":\"query\",\"schema\":{\"type\":\"string\"}}],"
              + "\"responses\":{\"200\":{\"description\":\"OK\"}}}}}}\n"
              + "The tool starts inactive: test it with exotel_tools_server_tool_version_test, activate it with exotel_tools_server_tool_update, then attach it to an agent's mcp_tools with exotel_voicebot_update_config.")
    public String createTool(String name, String type, String description, String definitionJson) {
        logger.info("Creating tool: {} type={}", sanitize(name), sanitize(type));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            if (name == null || name.isBlank()) return "Error: name is required";
            if (type == null || type.isBlank()) return "Error: type is required";
            String typeErr = toolTypeProblem(type); if (typeErr != null) return typeErr;
            if (definitionJson == null || definitionJson.isBlank()) return "Error: definitionJson is required";

            JsonNode definitionNode;
            try { definitionNode = objectMapper.readTree(definitionJson); }
            catch (Exception e) { return "Error: definitionJson is not valid JSON — " + e.getMessage(); }
            String toolType = type.trim().toLowerCase(java.util.Locale.ROOT);
            // Every type's definition is checked for URLs (openapi servers/paths; any URL a knowledge base or table
            // definition might name), so no type can point the Tools Server at an internal address.
            List<String> urlProblems = "openapi".equals(toolType)
                    ? OutboundUrlGuard.openApiServerProblems(definitionNode) : OutboundUrlGuard.configUrlProblems(definitionNode);
            if (!urlProblems.isEmpty()) {
                logger.info("Tool create refused for tenant {}: {} URL problem(s) in definitionJson", getTenantId(), urlProblems.size());
                return "Error: " + String.join("; ", urlProblems);
            }

            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("name", name);
            payload.put("type", toolType);
            if (description != null && !description.isBlank()) payload.put("description", description);
            payload.set("definition", definitionNode);

            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId() + "/tools";
            HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(payload), jsonHeaders());
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_tool_create", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_tool_create", e);
        } catch (Exception e) { return "Error creating tool: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_tool_update",
          description = "Updates a tool's status or switches its active version. "
              + "Params: toolId (UUID), status ('active' or 'inactive' — optional), currentVersionId (UUID of version to activate — optional). "
              + "At least one of status or currentVersionId must be provided.")
    public String updateTool(String toolId, String status, String currentVersionId) {
        logger.info("Updating tool: {}", sanitize(toolId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(toolId, "toolId");

            ObjectNode payload = objectMapper.createObjectNode();
            if (status != null && !status.isBlank()) {
                if (!Set.of("active", "inactive").contains(status.toLowerCase()))
                    return "Error: status must be 'active' or 'inactive'";
                payload.put("status", status.toLowerCase());
            }
            if (currentVersionId != null && !currentVersionId.isBlank()) {
                validateId(currentVersionId, "currentVersionId");
                payload.put("current_version_id", currentVersionId);
            }
            if (payload.isEmpty()) return "Error: provide at least status or currentVersionId to update";
            // Switching a tool off is always allowed; switching on or changing its version is not for code tools.
            if (payload.has("current_version_id") || "active".equals(payload.path("status").asText())) {
                String codeErr = codeToolProblem(toolId); if (codeErr != null) return codeErr;
            }

            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId() + "/tools/" + toolId;
            HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(payload), jsonHeaders());
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.PUT, entity, String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_tool_update", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_tool_update", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error updating tool: " + e.getMessage(); }
    }

    // ======================== TOOL VERSIONS ========================

    @Tool(name = "exotel_tools_server_tool_version_list",
          description = "Lists all versions of a callable tool. Use to review history or find the version ID to activate via exotel_tools_server_tool_update. "
              + "Params: toolId (UUID), limit, offset.")
    public String listToolVersions(String toolId, String limit, String offset) {
        logger.info("Listing versions for tool: {}", sanitize(toolId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(toolId, "toolId");
            validateNumericParam(limit, "limit");
            validateNumericParam(offset, "offset");

            StringBuilder url = new StringBuilder(getBaseUrl())
                    .append("/tools/api/v1/tenants/").append(getTenantId())
                    .append("/tools/").append(toolId).append("/versions?");
            if (limit != null && !limit.isBlank()) url.append("limit=").append(limit).append("&");
            if (offset != null && !offset.isBlank()) url.append("offset=").append(offset).append("&");

            ResponseEntity<String> response = restTemplate.exchange(url.toString(), HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_tool_version_list", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_tool_version_list", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error listing tool versions: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_tool_version_get",
          description = "Gets details of a specific tool version including its full OpenAPI 3.0 definition.")
    public String getToolVersion(String toolId, String versionId) {
        logger.info("Getting version {} for tool {}", sanitize(versionId), sanitize(toolId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(toolId, "toolId");
            validateId(versionId, "versionId");
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/tools/" + toolId + "/versions/" + versionId;
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_tool_version_get", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_tool_version_get", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error getting tool version: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_tool_version_create",
          description = "Creates a new version of an existing callable tool with an updated OpenAPI definition. "
              + "Params: toolId (UUID), definitionJson (updated OpenAPI 3.0 JSON spec), changelog (description of what changed). "
              + "After creating, activate it using exotel_tools_server_tool_update with the returned version ID.")
    public String createToolVersion(String toolId, String definitionJson, String changelog) {
        logger.info("Creating version for tool: {}", sanitize(toolId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(toolId, "toolId");
            if (definitionJson == null || definitionJson.isBlank()) return "Error: definitionJson is required";

            JsonNode definitionNode;
            try { definitionNode = objectMapper.readTree(definitionJson); }
            catch (Exception e) { return "Error: definitionJson is not valid JSON — " + e.getMessage(); }
            List<String> urlProblems = OutboundUrlGuard.openApiServerProblems(definitionNode);
            if (!urlProblems.isEmpty()) return "Error: " + String.join("; ", urlProblems);
            String codeErr = codeToolProblem(toolId); if (codeErr != null) return codeErr;

            ObjectNode payload = objectMapper.createObjectNode();
            payload.set("definition", definitionNode);
            if (changelog != null && !changelog.isBlank()) payload.put("changelog", changelog);

            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/tools/" + toolId + "/versions";
            HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(payload), jsonHeaders());
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_tool_version_create", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_tool_version_create", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error creating tool version: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_tool_version_test",
          description = "Tests a specific tool version by running it with sample inputs and returning the result. "
              + "Use this to validate a tool before activating it in production. "
              + "Params: toolId (UUID), versionId (UUID), testInputsJson (JSON object of input field names to values).")
    public String testToolVersion(String toolId, String versionId, String testInputsJson) {
        logger.info("Testing version {} for tool {}", sanitize(versionId), sanitize(toolId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(toolId, "toolId");
            validateId(versionId, "versionId");
            if (testInputsJson == null || testInputsJson.isBlank()) return "Error: testInputsJson is required";

            JsonNode testInputs;
            try { testInputs = objectMapper.readTree(testInputsJson); }
            catch (Exception e) { return "Error: testInputsJson is not valid JSON — " + e.getMessage(); }

            String codeErr = codeToolProblem(toolId); if (codeErr != null) return codeErr;

            ObjectNode payload = objectMapper.createObjectNode();
            payload.set("test_inputs", testInputs);

            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/tools/" + toolId + "/versions/" + versionId + "/tests";
            HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(payload), jsonHeaders());
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_tool_version_test", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_tool_version_test", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error testing tool version: " + e.getMessage(); }
    }

    // ======================== TABLES ========================

    @Tool(name = "exotel_tools_server_table_list",
          description = "Lists all data tables in the Tools Server. Tables store structured lookup data (e.g. product catalogs, pricing, FAQs) "
              + "that VoiceBot tools can query during calls. Params: limit, offset.")
    public String listTables(String limit, String offset) {
        logger.info("Listing tables — tenant={}", sanitize(getTenantId()));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateNumericParam(limit, "limit");
            validateNumericParam(offset, "offset");

            StringBuilder url = new StringBuilder(getBaseUrl())
                    .append("/tools/api/v1/tenants/").append(getTenantId()).append("/tables?");
            if (limit != null && !limit.isBlank()) url.append("limit=").append(limit).append("&");
            if (offset != null && !offset.isBlank()) url.append("offset=").append(offset).append("&");

            ResponseEntity<String> response = restTemplate.exchange(url.toString(), HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_list", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_list", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error listing tables: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_table_get",
          description = "Gets full details of a data table including its column schema and metadata.")
    public String getTable(String tableId) {
        logger.info("Getting table: {}", sanitize(tableId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(tableId, "tableId");
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId() + "/tables/" + tableId;
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_get", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_get", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error getting table: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_table_create",
          description = "Creates a new data table for VoiceBot tool lookups. "
              + "Params: name, description (optional), "
              + "columnsJson (JSON array of column defs, each with 'name', 'type' (string/number/boolean), optional 'description'). "
              + "Example columnsJson: [{\"name\":\"product_id\",\"type\":\"string\"},{\"name\":\"price\",\"type\":\"number\"}]")
    public String createTable(String name, String description, String columnsJson) {
        logger.info("Creating table: {}", sanitize(name));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            if (name == null || name.isBlank()) return "Error: name is required";
            if (columnsJson == null || columnsJson.isBlank()) return "Error: columnsJson is required";

            JsonNode columnsNode;
            try { columnsNode = objectMapper.readTree(columnsJson); }
            catch (Exception e) { return "Error: columnsJson is not valid JSON — " + e.getMessage(); }
            if (!columnsNode.isArray()) return "Error: columnsJson must be a JSON array";

            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("name", name);
            if (description != null && !description.isBlank()) payload.put("description", description);
            payload.set("columns", columnsNode);

            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId() + "/tables";
            HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(payload), jsonHeaders());
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_create", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_create", e);
        } catch (Exception e) { return "Error creating table: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_table_update",
          description = "Updates a table's name, description, or columns. At least one field must be provided. "
              + "Params: tableId (UUID), name (optional), description (optional), columnsJson (optional JSON array).")
    public String updateTable(String tableId, String name, String description, String columnsJson) {
        logger.info("Updating table: {}", sanitize(tableId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(tableId, "tableId");

            ObjectNode payload = objectMapper.createObjectNode();
            if (name != null && !name.isBlank()) payload.put("name", name);
            if (description != null && !description.isBlank()) payload.put("description", description);
            if (columnsJson != null && !columnsJson.isBlank()) {
                JsonNode columnsNode;
                try { columnsNode = objectMapper.readTree(columnsJson); }
                catch (Exception e) { return "Error: columnsJson is not valid JSON — " + e.getMessage(); }
                if (!columnsNode.isArray()) return "Error: columnsJson must be a JSON array";
                payload.set("columns", columnsNode);
            }
            if (payload.isEmpty()) return "Error: provide at least one of name, description, or columnsJson";

            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId() + "/tables/" + tableId;
            HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(payload), jsonHeaders());
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.PUT, entity, String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_update", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_update", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error updating table: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_table_delete",
          description = "Permanently deletes a data table and all its rows. This action cannot be undone. "
              + "Requires confirm=true: without it nothing is deleted and the result is a preview of the table. "
              + "Always get the user's approval of that preview before calling again with confirm=true.")
    public String deleteTable(String tableId,
            @ToolParam(required = false, description = "Must be true to delete. Without it nothing is deleted and the result "
                + "is a preview of what would be deleted; get the user's approval of that preview first.") Boolean confirm) {
        logger.info("Deleting table: {}", sanitize(tableId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(tableId, "tableId");
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId() + "/tables/" + tableId;
            if (!Boolean.TRUE.equals(confirm)) {
                return confirmRequired("permanently delete table " + tableId + " and all its rows", url,
                        Map.of("table_id", tableId),
                        List.of("The table and every row in it are deleted; there is no undo tool.",
                                "Every tabular_data tool on this table stops working, and bots naming those tools fail at call start."));
            }
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.DELETE,
                    new HttpEntity<>(jsonHeaders()), String.class);
            String body = response.getBody();
            return (body != null && !body.isBlank()) ? body : "Table " + tableId + " deleted successfully.";
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_delete", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_delete", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error deleting table: " + e.getMessage(); }
    }

    // ======================== TABLE ROWS ========================

    @Tool(name = "exotel_tools_server_table_row_list",
          description = "Lists rows in a data table. Params: tableId (UUID), limit (default 50, max 500), offset.")
    public String listTableRows(String tableId, String limit, String offset) {
        logger.info("Listing rows for table: {}", sanitize(tableId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(tableId, "tableId");
            validateNumericParam(limit, "limit");
            validateNumericParam(offset, "offset");

            StringBuilder url = new StringBuilder(getBaseUrl())
                    .append("/tools/api/v1/tenants/").append(getTenantId())
                    .append("/tables/").append(tableId).append("/rows?");
            url.append("limit=").append(limit != null && !limit.isBlank() ? limit : "50").append("&");
            if (offset != null && !offset.isBlank()) url.append("offset=").append(offset).append("&");

            ResponseEntity<String> response = restTemplate.exchange(url.toString(), HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_row_list", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_row_list", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error listing table rows: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_table_row_create",
          description = "Inserts one or more rows into a data table. "
              + "Params: tableId (UUID), rowsJson (JSON array of row data objects matching the table's column schema). "
              + "Example rowsJson: [{\"product_id\":\"P001\",\"price\":99.99},{\"product_id\":\"P002\",\"price\":49.99}]")
    public String createTableRows(String tableId, String rowsJson) {
        logger.info("Creating rows for table: {}", sanitize(tableId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(tableId, "tableId");
            if (rowsJson == null || rowsJson.isBlank()) return "Error: rowsJson is required";

            JsonNode rowsNode;
            try { rowsNode = objectMapper.readTree(rowsJson); }
            catch (Exception e) { return "Error: rowsJson is not valid JSON — " + e.getMessage(); }
            if (!rowsNode.isArray()) return "Error: rowsJson must be a JSON array";

            ObjectNode payload = objectMapper.createObjectNode();
            payload.set("rows", rowsNode);

            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/tables/" + tableId + "/rows";
            HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(payload), jsonHeaders());
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_row_create", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_row_create", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error creating table rows: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_table_row_get",
          description = "Gets a single row from a table by its row ID.")
    public String getTableRow(String tableId, String rowId) {
        logger.info("Getting row {} from table {}", sanitize(rowId), sanitize(tableId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(tableId, "tableId");
            validateId(rowId, "rowId");
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/tables/" + tableId + "/rows/" + rowId;
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_row_get", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_row_get", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error getting table row: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_table_row_update",
          description = "Updates a single table row by its ID. "
              + "Params: tableId (UUID), rowId (UUID), dataJson (JSON object with the updated field values).")
    public String updateTableRow(String tableId, String rowId, String dataJson) {
        logger.info("Updating row {} in table {}", sanitize(rowId), sanitize(tableId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(tableId, "tableId");
            validateId(rowId, "rowId");
            if (dataJson == null || dataJson.isBlank()) return "Error: dataJson is required";

            JsonNode dataNode;
            try { dataNode = objectMapper.readTree(dataJson); }
            catch (Exception e) { return "Error: dataJson is not valid JSON — " + e.getMessage(); }

            ObjectNode payload = objectMapper.createObjectNode();
            payload.set("data", dataNode);

            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/tables/" + tableId + "/rows/" + rowId;
            HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(payload), jsonHeaders());
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.PUT, entity, String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_row_update", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_row_update", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error updating table row: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_table_row_delete",
          description = "Deletes a single row from a table by its row ID. This action cannot be undone. "
              + "Requires confirm=true: without it nothing is deleted and the result is a preview of the row. "
              + "Get the user's approval of that preview before calling again with confirm=true.")
    public String deleteTableRow(String tableId, String rowId,
            @ToolParam(required = false, description = "Must be true to delete. Without it nothing is deleted and the result "
                + "is a preview of what would be deleted; get the user's approval of that preview first.") Boolean confirm) {
        logger.info("Deleting row {} from table {}", sanitize(rowId), sanitize(tableId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(tableId, "tableId");
            validateId(rowId, "rowId");
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/tables/" + tableId + "/rows/" + rowId;
            if (!Boolean.TRUE.equals(confirm)) {
                return confirmRequired("delete row " + rowId + " from table " + tableId, url,
                        Map.of("table_id", tableId, "row_id", rowId),
                        List.of("The row is deleted; there is no undo tool.",
                                "Bots whose tabular_data tools read this table no longer find it."));
            }
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.DELETE,
                    new HttpEntity<>(jsonHeaders()), String.class);
            String body = response.getBody();
            return (body != null && !body.isBlank()) ? body : "Row " + rowId + " deleted from table " + tableId + ".";
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_table_row_delete", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_table_row_delete", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error deleting table row: " + e.getMessage(); }
    }

    // ======================== KNOWLEDGE CORPORA ========================

    @Tool(name = "exotel_tools_server_corpus_list",
          description = "Lists all knowledge corpora (document collections) for the tenant. "
              + "Corpora enable RAG-based knowledge retrieval during VoiceBot calls. "
              + "Params: limit, offset, status ('processing'/'ready'/'failed'), fromDate, toDate (ISO-8601).")
    public String listCorpora(String limit, String offset, String status, String fromDate, String toDate) {
        logger.info("Listing corpora — tenant={}", sanitize(getTenantId()));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateNumericParam(limit, "limit");
            validateNumericParam(offset, "offset");
            if (status != null && !status.isBlank()) ExotelHostGuard.requireSafeQueryValue("status", status);
            if (fromDate != null && !fromDate.isBlank()) ExotelHostGuard.requireSafeQueryValue("fromDate", fromDate);
            if (toDate != null && !toDate.isBlank()) ExotelHostGuard.requireSafeQueryValue("toDate", toDate);

            StringBuilder url = new StringBuilder(getBaseUrl())
                    .append("/tools/api/v1/tenants/").append(getTenantId()).append("/knowledge-corpora?");
            if (limit != null && !limit.isBlank()) url.append("limit=").append(limit).append("&");
            if (offset != null && !offset.isBlank()) url.append("offset=").append(offset).append("&");
            if (status != null && !status.isBlank()) url.append("status=").append(status).append("&");
            if (fromDate != null && !fromDate.isBlank()) url.append("from_date=").append(fromDate).append("&");
            if (toDate != null && !toDate.isBlank()) url.append("to_date=").append(toDate).append("&");

            ResponseEntity<String> response = restTemplate.exchange(url.toString(), HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_corpus_list", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_corpus_list", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error listing corpora: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_corpus_get",
          description = "Gets details of a specific knowledge corpus including its document list, processing status, and metadata.")
    public String getCorpus(String corpusId) {
        logger.info("Getting corpus: {}", sanitize(corpusId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(corpusId, "corpusId");
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/knowledge-corpora/" + corpusId;
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET,
                    new HttpEntity<>(jsonHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_corpus_get", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_corpus_get", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error getting corpus: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_corpus_delete",
          description = "Permanently deletes a knowledge corpus and all its documents. This action cannot be undone. "
              + "Requires confirm=true: without it nothing is deleted and the result is a preview of the corpus. "
              + "Always get the user's approval of that preview before calling again with confirm=true.")
    public String deleteCorpus(String corpusId,
            @ToolParam(required = false, description = "Must be true to delete. Without it nothing is deleted and the result "
                + "is a preview of what would be deleted; get the user's approval of that preview first.") Boolean confirm) {
        logger.info("Deleting corpus: {}", sanitize(corpusId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(corpusId, "corpusId");
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/knowledge-corpora/" + corpusId;
            if (!Boolean.TRUE.equals(confirm)) {
                return confirmRequired("permanently delete knowledge corpus " + corpusId + " and all its documents", url,
                        Map.of("corpus_id", corpusId),
                        List.of("The corpus and all its documents are deleted; there is no undo tool.",
                                "Every knowledge_base tool on this corpus stops working. There is no in-use check."));
            }
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.DELETE,
                    new HttpEntity<>(jsonHeaders()), String.class);
            String body = response.getBody();
            return (body != null && !body.isBlank()) ? body : "Corpus " + corpusId + " deleted successfully.";
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_corpus_delete", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_corpus_delete", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error deleting corpus: " + e.getMessage(); }
    }

    // ======================== KNOWLEDGE CORPUS UPLOAD (text documents) ========================

    static final int MAX_DOCS_PER_CALL = 10;
    static final int MAX_DOC_BYTES_PER_CALL = 1024 * 1024;
    private static final Pattern DOC_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._ -]{0,99}\\.(txt|md)$");
    private static final Pattern CORPUS_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_\\- ]{1,255}$");

    /** A text document the caller wrote, ready to send as one multipart file part. */
    record TextDocument(String filename, byte[] content) {}

    /**
     * Parse [{"filename": "faq.md", "content": "..."}]. Text and markdown only: MCP carries no binary files, and
     * base64 PDFs would cost the model far more context than the file is worth.
     */
    static List<TextDocument> parseTextDocuments(String documentsJson, String param) {
        if (documentsJson == null || documentsJson.isBlank()) throw new IllegalArgumentException(param + " is required");
        JsonNode arr;
        try { arr = objectMapper.readTree(documentsJson); }
        catch (Exception e) { throw new IllegalArgumentException(param + " is not valid JSON"); }
        if (!arr.isArray() || arr.isEmpty())
            throw new IllegalArgumentException(param + " must be a non-empty JSON array of {filename, content}");
        if (arr.size() > MAX_DOCS_PER_CALL)
            throw new IllegalArgumentException(param + " may hold at most " + MAX_DOCS_PER_CALL + " documents per call");
        List<TextDocument> docs = new ArrayList<>();
        Set<String> names = new HashSet<>();
        long total = 0;
        for (JsonNode d : arr) {
            String filename = d.path("filename").asText("").trim();
            String content = d.path("content").asText("");
            if (!DOC_NAME_PATTERN.matcher(filename).matches())
                throw new IllegalArgumentException("filename '" + filename + "' must end in .txt or .md and use only letters, digits, space, . _ -");
            if (!names.add(filename)) throw new IllegalArgumentException("duplicate filename '" + filename + "'");
            if (content.isBlank()) throw new IllegalArgumentException("content of '" + filename + "' is empty");
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            total += bytes.length;
            docs.add(new TextDocument(filename, bytes));
        }
        if (total > MAX_DOC_BYTES_PER_CALL)
            throw new IllegalArgumentException("documents total " + total + " bytes; the limit is " + MAX_DOC_BYTES_PER_CALL + " bytes per call. Split them across calls.");
        return docs;
    }

    private void addDocumentParts(MultiValueMap<String, Object> form, String field, List<TextDocument> docs) {
        for (TextDocument doc : docs) {
            HttpHeaders partHeaders = new HttpHeaders();
            partHeaders.setContentType(doc.filename().endsWith(".md")
                    ? MediaType.parseMediaType("text/markdown") : MediaType.TEXT_PLAIN);
            ByteArrayResource body = new ByteArrayResource(doc.content()) {
                @Override public String getFilename() { return doc.filename(); }
            };
            form.add(field, new HttpEntity<>(body, partHeaders));
        }
    }

    private HttpHeaders multipartHeaders() {
        HttpHeaders headers = jsonHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        return headers;
    }

    @Tool(name = "exotel_tools_server_corpus_create",
          description = "Creates a knowledge corpus (for a knowledge_base tool) from text documents the caller writes, such as an FAQ. "
              + "Params: name (letters, digits, space, _ -), description (optional), documentsJson = JSON array "
              + "[{\"filename\":\"faq.md\",\"content\":\"...\"}] with .txt or .md files, at most 10 documents and 1 MB in total per call, "
              + "similarityTopK (optional, 1-100, default 10: chunks returned per query). Processing is asynchronous: poll "
              + "exotel_tools_server_corpus_get until status is ready, then create a knowledge_base tool with "
              + "exotel_tools_server_tool_create. Uploads briefly load the Tools Server, so keep them small and occasional.")
    public String createCorpus(String name, String description, String documentsJson, String similarityTopK) {
        logger.info("Creating corpus: {}", sanitize(name));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            if (name == null || !CORPUS_NAME_PATTERN.matcher(name.trim()).matches())
                return "Error: name is required and may use only letters, digits, space, _ and - (max 255)";
            List<TextDocument> docs = parseTextDocuments(documentsJson, "documentsJson");
            ObjectNode meta = objectMapper.createObjectNode();
            meta.put("name", name.trim());
            if (description != null && !description.isBlank()) meta.put("description", description.trim());
            if (similarityTopK != null && !similarityTopK.isBlank()) {
                int k;
                try { k = Integer.parseInt(similarityTopK.trim()); }
                catch (NumberFormatException e) { return "Error: similarityTopK must be a number from 1 to 100"; }
                if (k < 1 || k > 100) return "Error: similarityTopK must be a number from 1 to 100";
                meta.put("similarity_top_k", k);
            }
            MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
            form.add("metadata", objectMapper.writeValueAsString(meta));
            addDocumentParts(form, "files", docs);
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId() + "/knowledge-corpora";
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST,
                    new HttpEntity<>(form, multipartHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_corpus_create", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_corpus_create", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error creating corpus: " + e.getMessage(); }
    }

    @Tool(name = "exotel_tools_server_corpus_documents_update",
          description = "Adds text documents to a knowledge corpus and/or removes documents from it. Params: corpusId (UUID), "
              + "addDocumentsJson (optional, same shape and limits as exotel_tools_server_corpus_create), deleteDocumentIds "
              + "(optional, comma-separated document UUIDs from exotel_tools_server_corpus_get). At least one is required. "
              + "Asynchronous: the corpus goes to updating, then ready or failed; poll exotel_tools_server_corpus_get. "
              + "Every bot whose knowledge_base tool uses this corpus answers from the new content once it is ready. "
              + "Removing documents requires confirm=true: without it nothing changes and the result is a preview.")
    public String updateCorpusDocuments(String corpusId, String addDocumentsJson, String deleteDocumentIds,
            @ToolParam(required = false, description = "Must be true when deleteDocumentIds is set. Without it the tool "
                + "only returns a preview; get the user's approval of that preview first.") Boolean confirm) {
        logger.info("Updating corpus documents: {}", sanitize(corpusId));
        try {
            String authErr = requireAuth(); if (authErr != null) return authErr;
            validateId(corpusId, "corpusId");
            boolean hasAdd = addDocumentsJson != null && !addDocumentsJson.isBlank();
            boolean hasDelete = deleteDocumentIds != null && !deleteDocumentIds.isBlank();
            if (!hasAdd && !hasDelete) return "Error: provide addDocumentsJson, deleteDocumentIds or both";
            List<TextDocument> adds = hasAdd ? parseTextDocuments(addDocumentsJson, "addDocumentsJson") : List.of();
            List<String> ids = hasDelete ? parseDeleteIds(deleteDocumentIds) : List.of();
            if (hasDelete && ids.isEmpty()) return "Error: deleteDocumentIds holds no ids";
            String gate = deleteGate(corpusId.trim(), ids, adds, confirm);
            if (gate != null) return gate;
            MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
            if (hasAdd) addDocumentParts(form, "add_files", adds);
            if (hasDelete) form.add("delete_document_ids", String.join(",", ids));
            String url = getBaseUrl() + "/tools/api/v1/tenants/" + getTenantId()
                    + "/knowledge-corpora/" + corpusId + "/documents";
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.PATCH,
                    new HttpEntity<>(form, multipartHeaders()), String.class);
            return safeBody(response);
        } catch (HttpClientErrorException e) { return errorMsg("exotel_tools_server_corpus_documents_update", e);
        } catch (HttpServerErrorException e) { return serverError("exotel_tools_server_corpus_documents_update", e);
        } catch (IllegalArgumentException e) { return "Error: " + e.getMessage();
        } catch (Exception e) { return "Error updating corpus documents: " + e.getMessage(); }
    }

    /**
     * The CONFIRM_REQUIRED result for a delete called without confirm=true: reads the resource (GET on the same URL)
     * so the user sees what would go. Nothing is deleted. A failed read (e.g. 404) is returned as that error.
     */
    private String confirmRequired(String action, String url, Map<String, Object> ids, List<String> effects) throws Exception {
        ResponseEntity<String> current = restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(jsonHeaders()), String.class);
        return confirmRequiredJson(action, ids, current.getBody(), effects);
    }

    /** Shared by the delete tools (here and exotel_voicebot_delete): same shape as the other confirm gates. */
    static String confirmRequiredJson(String action, Map<String, Object> ids, String currentBody, List<String> effects) {
        Map<String, Object> preview = new LinkedHashMap<>(ids);
        Object current = null;
        if (currentBody != null && !currentBody.isBlank()) {
            try {
                JsonNode tree = objectMapper.readTree(currentBody);
                if (currentBody.length() > PREVIEW_MAX_CHARS) tree = topLevelScalars(tree); // keep the preview readable
                current = tree;
            } catch (Exception notJson) {
                current = currentBody.length() > PREVIEW_MAX_CHARS ? currentBody.substring(0, PREVIEW_MAX_CHARS) : currentBody;
            }
        }
        preview.put("current", current);
        preview.put("effects", effects);
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(
                    VoiceBotBuilderTools.confirmGate(false, action, preview));
        } catch (Exception e) {
            return "Error: confirm=true is required to " + action + ". Nothing was changed.";
        }
    }

    static final int PREVIEW_MAX_CHARS = 20_000;

    /** A large object reduced to its top-level ids, names and other plain values (nested parts left out). */
    private static JsonNode topLevelScalars(JsonNode tree) {
        JsonNode node = tree.isObject() && tree.has("data") && tree.get("data").isObject() ? tree.get("data") : tree;
        if (!node.isObject()) return objectMapper.getNodeFactory().textNode("(too large to preview)");
        ObjectNode out = objectMapper.createObjectNode();
        node.fields().forEachRemaining(e -> { if (e.getValue().isValueNode()) out.set(e.getKey(), e.getValue()); });
        out.put("preview_note", "Large object: nested fields left out of this preview.");
        return out;
    }

    private List<String> parseDeleteIds(String deleteDocumentIds) {
        List<String> ids = new ArrayList<>();
        for (String id : deleteDocumentIds.split(",")) {
            String t = id.trim();
            if (t.isEmpty()) continue;
            validateId(t, "deleteDocumentIds");
            ids.add(t);
        }
        return ids;
    }

    /**
     * Null when the call may go ahead: no deletes, or confirm=true. Otherwise the same CONFIRM_REQUIRED result
     * (with a preview) that promote, traffic and route update/delete return. Nothing is sent, not even the adds.
     */
    static String deleteGate(String corpusId, List<String> deleteIds, List<TextDocument> adds, Boolean confirm) {
        if (deleteIds.isEmpty() || Boolean.TRUE.equals(confirm)) return null;
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("corpus_id", corpusId);
        preview.put("delete_document_ids", deleteIds);
        preview.put("add_filenames", adds.stream().map(TextDocument::filename).toList());
        preview.put("effects", List.of(
                "The listed documents are removed from the corpus; there is no undo tool.",
                "Every bot whose knowledge_base tool uses this corpus stops answering from them once the corpus is ready again."));
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(VoiceBotBuilderTools.confirmGate(confirm,
                    "remove " + deleteIds.size() + " document(s) from corpus " + corpusId, preview));
        } catch (Exception e) {
            return "Error: confirm=true is required to remove documents. Nothing was changed.";
        }
    }
}
