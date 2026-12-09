package com.example.mcp_api.service;

import com.example.mcp_api.auth.AuthContext;
import com.example.mcp_api.auth.AuthCredentials;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactoryBuilder;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import javax.net.ssl.SSLContext;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The VoiceBot and Tools Server tools that this server takes from the MCP endpoints of the services that own
 * the APIs. The endpoints list and run them; this server calls them with the caller's own VoiceBot key (CV-3871).
 * Two sources:
 * <ul>
 *   <li>voicebot: {@code {voicebot base}/api/v1/accounts/{account}/mcp}</li>
 *   <li>tools-server: {@code {tools server base}/tools/api/v1/tenants/{tenant}/mcp}</li>
 * </ul>
 * A source is on while its base URL is set: VOICEBOT_BASE_URL or TOOLS_SERVER_BASE_URL set empty switches
 * it off.
 *
 * By default every tool an endpoint lists is offered, minus the names in that source's {@code deny.tools}; which
 * write tools a stamp serves is the service's own setting. With {@code allow.read-only} set, only tools the
 * endpoint marks read-only are offered, plus the names in {@code allow.tools}. A built-in tool with the same
 * name always wins. A source that fails is skipped; the others and the built-in tools still work.
 */
@Service
public class RemoteVoicebotTools {

    private static final Logger logger = LoggerFactory.getLogger(RemoteVoicebotTools.class);
    private static final Pattern ACCOUNT_ID = Pattern.compile("^[a-zA-Z0-9_\\-]{1,64}$");
    private static final Pattern TOOL_NAME = Pattern.compile("^[a-zA-Z0-9_]{1,64}$");
    private static final ParameterizedTypeReference<Map<String, Object>> JSON_OBJECT = new ParameterizedTypeReference<>() {};
    /** How long a failed tools/list is remembered, so a broken upstream does not slow every listing. */
    private static final long FAILURE_CACHE_MILLIS = 15_000;
    /** {@link #FAILURE_CACHE_MILLIS}; a field so a test can use a short time. */
    long failureCacheMillis = FAILURE_CACHE_MILLIS;

    @Value("${exotel.remote.voicebot.prefix:exotel_voicebot_}")
    String prefix;

    /**
     * False (the default) passes through every tool the services list: which write tools a stamp offers is
     * that service's own setting. True offers only tools marked read-only, plus the names in allow.tools.
     */
    @Value("${exotel.remote.voicebot.allow.read-only:false}")
    boolean readOnly;

    @Value("${exotel.remote.voicebot.allow.tools:}")
    String allowTools;

    @Value("${exotel.remote.voicebot.deny.tools:}")
    String denyTools;

    @Value("${exotel.remote.voicebot.refresh-seconds:60}")
    long refreshSeconds;

    @Value("${exotel.remote.tools-server.allow.tools:}")
    String toolsServerAllowTools;

    @Value("${exotel.remote.tools-server.deny.tools:}")
    String toolsServerDenyTools;

    @Value("${exotel.tools.server.base.url:https://tools-server-prod.mum1.exotel.com}")
    String toolsServerDefaultBaseUrl;

    @Value("${exotel.voicebot.base.url:https://voicebot.in.exotel.com/voicebot/api/v2}")
    String defaultBaseUrl;

    @Value("${exotel.voicebot.ssl.verify:true}")
    boolean sslVerify;

    /** Upstream connections open at once to one service host; a call beyond it waits for a free one. */
    @Value("${exotel.remote.max-connections-per-host:50}")
    int maxConnectionsPerHost = DEFAULT_MAX_CONNECTIONS_PER_HOST;

    /** Upstream connections open at once, all hosts together. */
    @Value("${exotel.remote.max-connections:100}")
    int maxConnections = DEFAULT_MAX_CONNECTIONS;

    /**
     * How long an endpoint's tools/list may take before it counts as failed. Short, because tools/list is the one
     * list for every product: an endpoint that does not answer must not hold every caller's list for the 30 s a
     * tool call may take.
     */
    @Value("${exotel.remote.list-timeout-millis:5000}")
    int listTimeoutMillis = DEFAULT_LIST_TIMEOUT_MILLIS;

    static final int DEFAULT_MAX_CONNECTIONS_PER_HOST = 50;
    static final int DEFAULT_MAX_CONNECTIONS = 100;
    static final int DEFAULT_LIST_TIMEOUT_MILLIS = 5_000;
    /** How long a tool call may take to answer. */
    static final int CALL_READ_TIMEOUT_MILLIS = 30_000;
    static final int CALL_CONNECT_TIMEOUT_MILLIS = 10_000;
    static final int TLS_HANDSHAKE_TIMEOUT_MILLIS = 10_000;
    /** How long a call waits for a free upstream connection before it fails, instead of queueing without end. */
    static final int POOL_WAIT_MILLIS = 5_000;

    /** Tool calls. */
    private RestTemplate restTemplate;
    /** tools/list, on the same connection pool with {@link #listTimeoutMillis} as its read timeout. */
    private RestTemplate listRestTemplate;
    /** Listings by {@link #cacheKey}: endpoint and a hash of the caller's credential. */
    private final Map<String, CachedList> cache = new ConcurrentHashMap<>();
    /** Reads in progress, by the same key: concurrent callers wait for one read instead of starting their own. */
    private final Map<String, CompletableFuture<CachedList>> inFlight = new ConcurrentHashMap<>();
    /** Runs tools/list reads, so a caller's wait can end at its deadline while a slow read goes on. */
    private static final ExecutorService LIST_EXECUTOR = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "remote-tools-list");
        thread.setDaemon(true);
        return thread;
    });
    /** Time a caller waits for a listing beyond the list timeout. */
    static final long LIST_WAIT_MARGIN_MILLIS = 500;
    /** Same-name tools already reported, so the warning is written once per name. */
    private final Set<String> warnedDuplicates = ConcurrentHashMap.newKeySet();

    /** {@code failure} is set when the list could not be read and no earlier list was kept. */
    private record CachedList(List<Map<String, Object>> tools, long expiresAtMillis, String failure) {
    }

    /** The last list each endpoint answered, served while a refresh fails (a 429 or a restart). */
    private final Map<String, List<Map<String, Object>>> lastGood = new ConcurrentHashMap<>();

    /**
     * One service that serves tools: where its endpoint is for this caller and what this server offers of it.
     * {@code account} is the account or tenant the endpoint acts for, for the usage line only.
     */
    private record Source(String key, String prefix, String allowTools, String denyTools, String account,
                          java.util.function.Supplier<String> endpoint, java.util.function.Supplier<String> basicToken) {
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /** The sources that are switched on, in listing order. */
    private List<Source> sources() {
        List<Source> sources = new ArrayList<>();
        AuthCredentials creds = AuthContext.current();
        if (!blank(defaultBaseUrl) && creds.hasVoicebotCredentials()) {
            sources.add(new Source("voicebot", prefix, allowTools, denyTools, creds.getVoicebotAccountId(),
                    () -> accountEndpoint(creds.effectiveVoicebotBaseUrl(defaultBaseUrl)
                            .replaceFirst("/api/v\\d+/?$", ""), creds.getVoicebotAccountId()),
                    creds::voicebotBasicToken));
        }
        if (!blank(toolsServerDefaultBaseUrl) && (creds.hasVoicebotCredentials() || creds.hasToolsServerCredentials())) {
            String tenant = creds.getToolsServerTenantId() != null
                    ? creds.getToolsServerTenantId() : creds.getVoicebotAccountId();
            sources.add(new Source("tools-server", prefix, toolsServerAllowTools, toolsServerDenyTools, tenant,
                    () -> {
                        return creds.effectiveToolsServerBaseUrl(toolsServerDefaultBaseUrl).replaceAll("/+$", "")
                                + "/tools/api/v1/tenants/" + safeId(tenant) + "/mcp";
                    },
                    () -> {
                        // Same rule as the login check: tools_server_* fields, else the VoiceBot key.
                        String key = creds.getToolsServerApiKey() != null ? creds.getToolsServerApiKey() : creds.getVoicebotApiKey();
                        String token = creds.getToolsServerApiToken() != null ? creds.getToolsServerApiToken() : creds.getVoicebotApiToken();
                        return java.util.Base64.getEncoder().encodeToString(
                                (key + ":" + (token == null ? "" : token)).getBytes(StandardCharsets.UTF_8));
                    }));
        }
        return sources;
    }

    private static String accountEndpoint(String root, String account) {
        return root + "/api/v1/accounts/" + safeId(account) + "/mcp";
    }

    private static String safeId(String id) {
        if (id == null || !ACCOUNT_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("account id is not valid");
        }
        return URLEncoder.encode(id, StandardCharsets.UTF_8);
    }

    @jakarta.annotation.PostConstruct
    void init() {
        var httpClient = createHttpClient(sslVerify, maxConnectionsPerHost, maxConnections);
        this.restTemplate = restTemplate(httpClient, CALL_CONNECT_TIMEOUT_MILLIS, POOL_WAIT_MILLIS, CALL_READ_TIMEOUT_MILLIS);
        // tools/list: connect, pool wait and read are each bounded by the list timeout.
        this.listRestTemplate = restTemplate(httpClient, listTimeoutMillis, Math.min(POOL_WAIT_MILLIS, listTimeoutMillis),
                listTimeoutMillis);
    }

    /** Never follows a redirect: a 3xx becomes an error, as in every other upstream client (UpstreamRedirectGuard). */
    static RestTemplate createRestTemplate(boolean verifySsl) {
        return createRestTemplate(verifySsl, DEFAULT_MAX_CONNECTIONS_PER_HOST, DEFAULT_MAX_CONNECTIONS);
    }

    static RestTemplate createRestTemplate(boolean verifySsl, int maxPerHost, int maxTotal) {
        return restTemplate(createHttpClient(verifySsl, maxPerHost, maxTotal), CALL_CONNECT_TIMEOUT_MILLIS,
                POOL_WAIT_MILLIS, CALL_READ_TIMEOUT_MILLIS);
    }

    /**
     * The client for the service endpoints. The pool sizes are set here: the HttpClient defaults (5 per host,
     * 25 in all) would cap each service at a few dozen calls a second. A request is sent once: the HttpClient
     * default would send a POST again after a 503 or a 429, and a tool call that creates something must not run
     * twice.
     */
    static org.apache.hc.client5.http.impl.classic.CloseableHttpClient createHttpClient(boolean verifySsl,
                                                                                         int maxPerHost, int maxTotal) {
        try {
            return HttpClients.custom().setConnectionManager(connectionManager(verifySsl, maxPerHost, maxTotal))
                    .disableRedirectHandling()
                    .disableAutomaticRetries()
                    .addResponseInterceptorFirst(UpstreamRedirectGuard.apacheInterceptor())
                    .build();
        } catch (Exception e) {
            throw new RuntimeException("Failed to create the upstream HTTP client", e);
        }
    }

    /**
     * A RestTemplate on {@code httpClient} with its own timeouts. A call that finds the pool full waits at most
     * {@code poolWaitMillis} and then fails with an error, so a stuck upstream cannot queue every request behind it.
     */
    static RestTemplate restTemplate(org.apache.hc.client5.http.classic.HttpClient httpClient, int connectTimeoutMillis,
                                     int poolWaitMillis, int readTimeoutMillis) {
        var factory = new HttpComponentsClientHttpRequestFactory(httpClient);
        factory.setConnectTimeout(connectTimeoutMillis);
        factory.setConnectionRequestTimeout(poolWaitMillis);
        factory.setReadTimeout(readTimeoutMillis);
        return new RestTemplate(factory);
    }

    static PoolingHttpClientConnectionManager connectionManager(boolean verifySsl, int maxPerHost, int maxTotal)
            throws Exception {
        if (maxPerHost < 1 || maxTotal < maxPerHost) {
            throw new IllegalArgumentException("upstream pool: max-connections-per-host must be at least 1 and "
                    + "max-connections at least max-connections-per-host");
        }
        var connMgrBuilder = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnPerRoute(maxPerHost)
                .setMaxConnTotal(maxTotal)
                // Defaults under the per-request timeouts, so no step of a request is left without a limit: a TLS
                // handshake with a host that accepts the connection and then says nothing ends here too.
                .setDefaultConnectionConfig(org.apache.hc.client5.http.config.ConnectionConfig.custom()
                        .setConnectTimeout(org.apache.hc.core5.util.Timeout.ofMilliseconds(CALL_CONNECT_TIMEOUT_MILLIS))
                        .setSocketTimeout(org.apache.hc.core5.util.Timeout.ofMilliseconds(CALL_READ_TIMEOUT_MILLIS))
                        .build())
                .setDefaultTlsConfig(org.apache.hc.client5.http.config.TlsConfig.custom()
                        .setHandshakeTimeout(org.apache.hc.core5.util.Timeout.ofMilliseconds(TLS_HANDSHAKE_TIMEOUT_MILLIS))
                        .build());
        if (!verifySsl) {
            SSLContext sslCtx = SSLContextBuilder.create()
                    .loadTrustMaterial(null, (chain, authType) -> true)
                    .build();
            connMgrBuilder.setSSLSocketFactory(SSLConnectionSocketFactoryBuilder.create()
                    .setSslContext(sslCtx)
                    .setHostnameVerifier(NoopHostnameVerifier.INSTANCE)
                    .build());
        }
        return connMgrBuilder.build();
    }

    /**
     * The remote tools this caller may use. Every source's tools carry the same prefix: to a caller the
     * Tools Server is part of VoiceBot. If two sources serve the same name, the earlier source keeps it,
     * here and in {@link #callTool}. A failing source adds nothing.
     */
    public List<Map<String, Object>> listTools() {
        return snapshot().tools();
    }

    /**
     * What the endpoints offer this caller, read once: each source's tools ({@code bySource}, in listing order,
     * empty for a source that offers nothing or failed) and the merged list a caller sees ({@code tools}).
     */
    public record Listing(Map<String, List<Map<String, Object>>> bySource, List<Map<String, Object>> tools) {

        /** True when the source offers this caller at least one tool. */
        public boolean serves(String sourceKey) {
            List<Map<String, Object>> tools = bySource.get(sourceKey);
            return tools != null && !tools.isEmpty();
        }

        /** The sources that offer this caller at least one tool. */
        public Set<String> servedSources() {
            Set<String> served = new java.util.HashSet<>();
            bySource.forEach((key, tools) -> {
                if (!tools.isEmpty()) served.add(key);
            });
            return served;
        }

        /** The names, with the prefix, of the tools one source offers. */
        public Set<String> namesFrom(String sourceKey) {
            Set<String> names = new java.util.HashSet<>();
            bySource.getOrDefault(sourceKey, List.of()).forEach(tool -> names.add(String.valueOf(tool.get("name"))));
            return names;
        }
    }

    /**
     * Each source's list, read once for this request. A tools/list answer takes everything it needs from one
     * snapshot, so a failing endpoint is asked at most once per request, however long its failure takes.
     */
    public Listing snapshot() {
        Map<String, List<Map<String, Object>>> bySource = new LinkedHashMap<>();
        Map<Object, Map<String, Object>> byName = new LinkedHashMap<>();
        // Both sources are asked at once, and the wait for both ends at one deadline: an endpoint that does not
        // answer costs one list timeout, not one per source.
        List<Source> sources = sources();
        List<Pending> pending = new ArrayList<>();
        for (Source source : sources) {
            pending.add(startListing(source));
        }
        long deadline = System.currentTimeMillis() + listWaitMillis();
        for (int i = 0; i < sources.size(); i++) {
            Source source = sources.get(i);
            List<Map<String, Object>> tools = await(source, pending.get(i), deadline).tools();
            bySource.put(source.key(), tools);
            for (Map<String, Object> tool : tools) {
                if (byName.putIfAbsent(tool.get("name"), tool) != null
                        && warnedDuplicates.add(source.key() + " " + tool.get("name"))) {
                    logger.warn("Remote {} tool {} is not offered: an earlier source serves the same name",
                            source.key(), tool.get("name"));
                }
            }
        }
        return new Listing(bySource, new ArrayList<>(byName.values()));
    }

    /**
     * True when the source ("voicebot" or "tools-server") offers this caller at least one tool now. The built-in
     * tools it replaces are hidden only then, so a caller whose endpoint is switched off, failing or unreachable
     * keeps the built-in tools.
     */
    public boolean serves(String sourceKey) {
        for (Source source : sources()) {
            if (source.key().equals(sourceKey)) {
                return !listTools(source).isEmpty();
            }
        }
        return false;
    }

    /** The names, with the prefix, of the tools the source ("voicebot" or "tools-server") offers this caller now. */
    public Set<String> namesFrom(String sourceKey) {
        Set<String> names = new java.util.HashSet<>();
        for (Source source : sources()) {
            if (source.key().equals(sourceKey)) {
                listTools(source).forEach(tool -> names.add(String.valueOf(tool.get("name"))));
            }
        }
        return names;
    }

    /** The prefix every endpoint tool carries on this server. */
    public String prefix() {
        return prefix;
    }

    private List<Map<String, Object>> listTools(Source source) {
        return listing(source).tools();
    }

    private CachedList listing(Source source) {
        return await(source, startListing(source), System.currentTimeMillis() + listWaitMillis());
    }

    /** How long a caller waits for a listing: the list timeout plus a margin, whatever the HTTP client does. */
    private long listWaitMillis() {
        return listTimeoutMillis + LIST_WAIT_MARGIN_MILLIS;
    }

    /**
     * The source's list, cached or being read. The cache is per endpoint and per credential (a hash of it), so one
     * caller's list or failure is never served to another caller of the same tenant. Concurrent callers with the
     * same endpoint and credential share one read.
     */
    /** A listing being read, and its cache key (null when there is nothing to read). */
    private record Pending(String key, CompletableFuture<CachedList> listing) {
    }

    private Pending startListing(Source source) {
        String endpoint;
        String token;
        try {
            endpoint = source.endpoint().get();
            token = source.basicToken().get();
        } catch (IllegalArgumentException e) {
            return new Pending(null, CompletableFuture.completedFuture(new CachedList(List.of(), Long.MAX_VALUE, null)));
        }
        String key = cacheKey(endpoint, token);
        CachedList cached = cache.get(key);
        if (cached != null && cached.expiresAtMillis() > System.currentTimeMillis()) {
            return new Pending(key, CompletableFuture.completedFuture(cached));
        }
        return new Pending(key, inFlight.computeIfAbsent(key, k -> CompletableFuture.supplyAsync(
                () -> readListing(source, endpoint, token, k), LIST_EXECUTOR)));
    }

    /**
     * Waits for a listing until {@code deadlineMillis}. A read still running then counts as failed, and the failure
     * is cached as any other is, so the next callers do not wait for the same read again. The read goes on and
     * replaces that entry with what it gets.
     */
    private CachedList await(Source source, Pending pending, long deadlineMillis) {
        try {
            return pending.listing().get(Math.max(0, deadlineMillis - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            logger.warn("Remote {} tools/list for {} not answered within {} ms", source.key(), source.account(),
                    listTimeoutMillis);
            String failure = "no answer within " + listTimeoutMillis + " ms";
            if (pending.key() == null) {
                return new CachedList(List.of(), 0, failure);
            }
            List<Map<String, Object>> kept = lastGood.get(pending.key());
            long retryAt = System.currentTimeMillis() + failureCacheMillis;
            CachedList timedOut = kept == null ? new CachedList(List.of(), retryAt, failure) : new CachedList(kept, retryAt, null);
            // Not over a fresher entry the read itself has stored in the meantime.
            return cache.compute(pending.key(), (k, current) ->
                    current != null && current.expiresAtMillis() > System.currentTimeMillis() ? current : timedOut);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CachedList(List.of(), 0, "interrupted");
        } catch (java.util.concurrent.ExecutionException e) {
            return new CachedList(List.of(), 0, describe(e.getCause()));
        }
    }

    /** One tools/list read, run on {@link #LIST_EXECUTOR}; stores what it gets in the cache. */
    private CachedList readListing(Source source, String endpoint, String token, String key) {
        // Each expiry counts from when the answer or the failure came back, not from when the request started:
        // a failure slower than failureCacheMillis would otherwise be stored already expired, and every lookup
        // would call the failing endpoint again.
        try {
            Map<String, Object> result = rpc(listRestTemplate, endpoint, token, "tools/list", Map.of());
            List<Map<String, Object>> offered = filterAndPrefix(source, result.get("tools"));
            CachedList fresh = new CachedList(offered, System.currentTimeMillis() + refreshSeconds * 1000, null);
            cache.put(key, fresh);
            lastGood.put(key, offered);
            return fresh;
        } catch (Exception e) {
            // A failed refresh keeps the last list: a rate limit or a restart must not turn every tool into
            // "unknown tool". With no earlier list the failure is kept, so a call says why it cannot run.
            List<Map<String, Object>> kept = lastGood.get(key);
            logger.warn("Remote {} tools/list for {} failed: {}{}", source.key(), source.account(), describe(e),
                    kept == null ? "" : "; serving the last list");
            long retryAt = System.currentTimeMillis() + failureCacheMillis;
            CachedList listing = kept == null
                    ? new CachedList(List.of(), retryAt, describe(e))
                    : new CachedList(kept, retryAt, null);
            cache.put(key, listing);
            return listing;
        } finally {
            inFlight.remove(key);
        }
    }

    /** Endpoint plus a SHA-256 of the credential: the credential itself is never kept as a key. */
    static String cacheKey(String endpoint, String basicToken) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(String.valueOf(basicToken).getBytes(StandardCharsets.UTF_8));
            return endpoint + "#" + java.util.HexFormat.of().formatHex(digest, 0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * Runs a remote tool. Returns null when the name is not a remote tool offered to this caller, so the
     * caller of this method can answer "unknown tool"; otherwise the MCP result object ({@code content},
     * {@code isError}).
     */
    public Map<String, Object> callTool(String prefixedName, Map<String, Object> arguments) {
        if (prefixedName == null) {
            return null;
        }
        for (Source source : sources()) {
            if (!prefixedName.startsWith(source.prefix())
                    || listTools(source).stream().noneMatch(tool -> prefixedName.equals(tool.get("name")))) {
                continue;
            }
            String remoteName = prefixedName.substring(source.prefix().length());
            long started = System.nanoTime();
            try {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("name", remoteName);
                params.put("arguments", arguments == null ? Map.of() : arguments);
                Map<String, Object> result = rpc(restTemplate, source.endpoint().get(), source.basicToken().get(), "tools/call", params);
                logUsage(source, remoteName, httpStatus(result), Boolean.TRUE.equals(result.get("isError")), started);
                return result;
            } catch (Exception e) {
                logger.warn("Remote {} tool {} for {} failed: {}", source.key(), remoteName, source.account(), describe(e));
                logUsage(source, remoteName, e instanceof HttpStatusCodeException status
                        ? String.valueOf(status.getStatusCode().value()) : "failed", true, started);
                // The endpoint's own refusal (a JSON-RPC error such as invalid arguments) is its answer to this
                // caller, as a tool result is, so the caller gets its message; the log above keeps the code only.
                String reason = e instanceof RpcError rpcError && rpcError.callerText() != null
                        ? rpcError.callerText() : describe(e);
                return Map.of(
                        "content", List.of(Map.of("type", "text", "text", prefixedName + " failed: " + reason)),
                        "isError", true);
            }
        }
        // Not offered. If a source with this prefix could not list its tools, say so instead of "unknown tool".
        for (Source source : sources()) {
            String failure = prefixedName.startsWith(source.prefix()) ? listing(source).failure() : null;
            if (failure != null) {
                return Map.of(
                        "content", List.of(Map.of("type", "text", "text", prefixedName + " is not available right now: the "
                                + source.key() + " tools could not be listed (" + failure + "). Try again in a few seconds.")),
                        "isError", true);
            }
        }
        return null;
    }

    /**
     * One line per remote tool call: the gateway side of the usage record. The endpoints write their own line
     * for the same call (`[MCP] tool_call` on the voicebot application, `builder_mcp.tool_call` on the Tools
     * Server), joined on account and tool. Status is the route's HTTP status when the endpoint reports it.
     */
    private static void logUsage(Source source, String tool, String status, boolean isError, long startedNanos) {
        logger.info("[MCP] remote_tool_call source={} tool={} account={} status={} is_error={} duration_ms={}",
                source.key(), tool, source.account(), status, isError, (System.nanoTime() - startedNanos) / 1_000_000);
    }

    /** The {@code exotel/http_status} the endpoint puts in the result's {@code _meta}, or "ok". */
    private static String httpStatus(Map<String, Object> result) {
        if (result.get("_meta") instanceof Map<?, ?> meta && meta.get("exotel/http_status") != null) {
            return String.valueOf(meta.get("exotel/http_status"));
        }
        return "ok";
    }

    private List<Map<String, Object>> filterAndPrefix(Source source, Object remoteTools) {
        Set<String> allowed = names(source.allowTools());
        Set<String> denied = names(source.denyTools());
        List<Map<String, Object>> offered = new ArrayList<>();
        if (!(remoteTools instanceof List<?> list)) {
            return offered;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> remote) || !(remote.get("name") instanceof String name)
                    || !TOOL_NAME.matcher(name).matches()) {
                continue;
            }
            if (denied.contains(name)) {
                continue;
            }
            if (readOnly && !isReadOnly(remote) && !allowed.contains(name)) {
                continue;
            }
            Map<String, Object> tool = new LinkedHashMap<>();
            remote.forEach((key, value) -> tool.put(String.valueOf(key), value));
            tool.put("name", source.prefix() + name);
            offered.add(tool);
        }
        return List.copyOf(offered);
    }

    /** Read-only only when the endpoint says so; a tool with no hint counts as a write. */
    private static boolean isReadOnly(Map<?, ?> tool) {
        return tool.get("annotations") instanceof Map<?, ?> annotations
                && Boolean.TRUE.equals(annotations.get("readOnlyHint"));
    }

    private static Set<String> names(String commaSeparated) {
        return Arrays.stream(commaSeparated.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> rpc(RestTemplate client, String endpoint, String basicToken, String method,
                                    Map<String, Object> params) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.set(HttpHeaders.AUTHORIZATION, "Basic " + basicToken);

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", method);
        request.put("params", params);

        ResponseEntity<Map<String, Object>> response =
                client.exchange(endpoint, HttpMethod.POST, new HttpEntity<>(request, headers), JSON_OBJECT);
        Map<String, Object> body = response.getBody();
        if (body == null) {
            throw new IllegalStateException("empty answer");
        }
        if (body.get("error") instanceof Map<?, ?> error) {
            throw new RpcError(error.get("code"), error.get("message"));
        }
        if (!(body.get("result") instanceof Map<?, ?> result)) {
            throw new IllegalStateException("answer has no result");
        }
        return (Map<String, Object>) result;
    }

    /**
     * A JSON-RPC error answer from an endpoint. {@link #getMessage()} (logs, cached listings) carries the code only;
     * {@link #callerText()} is the endpoint's message, returned only to the caller of that tool call.
     */
    static final class RpcError extends RuntimeException {
        private final String callerText;

        RpcError(Object code, Object message) {
            super("JSON-RPC error " + (code instanceof Number number ? number.intValue() : "without a code"));
            String text = message == null ? null : String.valueOf(message);
            this.callerText = text == null || text.isBlank() ? null : text.length() > 1000 ? text.substring(0, 1000) : text;
        }

        String callerText() {
            return callerText;
        }
    }

    /**
     * What went wrong, for the log, the cached listing and the caller: an HTTP status, a JSON-RPC error code, one of
     * this class's own messages, or the kind of I/O failure. Never a URL, header or upstream body. (A tool call's
     * JSON-RPC refusal is the one upstream text a caller gets, see {@link #callTool}.)
     */
    static String describe(Throwable e) {
        if (e instanceof HttpStatusCodeException status) {
            return "HTTP " + status.getStatusCode().value();
        }
        if (e instanceof RpcError || e instanceof IllegalStateException || e instanceof IllegalArgumentException) {
            return e.getMessage();
        }
        // RestTemplate wraps every I/O failure in ResourceAccessException: name the cause instead.
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            String name = cause.getClass().getSimpleName();
            if (name.equals("ConnectionRequestTimeoutException") || name.equals("DeadlineTimeoutException")) {
                return "no free upstream connection in time";
            }
            if (name.equals("ConnectTimeoutException")) return "connect timeout";
            if (cause instanceof java.net.SocketTimeoutException) return "read timeout";
            if (cause instanceof java.net.UnknownHostException) return "DNS lookup failed";
            if (cause instanceof javax.net.ssl.SSLException) return "TLS failure";
            if (cause instanceof java.net.ConnectException || name.equals("HttpHostConnectException")) {
                return "connection refused";
            }
            if (cause.getCause() == null) return name;
        }
        return e.getClass().getSimpleName();
    }
}
