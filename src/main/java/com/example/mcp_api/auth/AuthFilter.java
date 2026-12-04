package com.example.mcp_api.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.util.Locale;
import java.util.Map;

/**
 * Servlet filter that authenticates every request carrying caller credentials, parses the
 * Authorization header once and stores the resulting AuthCredentials as a request attribute.
 *
 * Rejected at the edge, with no credential fallback:
 *  - missing / unparseable header (401)
 *  - empty or sample-placeholder values, and values that fail ExotelHostGuard (hosts not on
 *    exotel.com, unsafe ids) (400)
 *  - incomplete credential sets and headers where no set could be verified by a real probe (401; the
 *    message names the set, never a value), and sets that Exotel rejects (401 with a generic message, so
 *    the server is no oracle for which set is valid; the set is logged)
 *  - if Exotel cannot be reached to verify a set (503, generic message)
 *  - too many live credential checks from one client or in total, or in one request (429 with
 *    Retry-After); see ExotelCredentialVerifier and {@link #clientKey} (MSG-2807)
 *
 * Requests whose raw path contains traversal or ambiguity markers (.., ;, //, \\, %2e, %2f, %5c) are
 * rejected with 400 before anything else. There are no public callback paths (MSG-2804, VO-6235:
 * call and SMS status are read live from Exotel); only CORS preflights are skipped.
 */
@Component
@Order(1)
public class AuthFilter implements Filter {

    private static final Logger logger = LoggerFactory.getLogger(AuthFilter.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Requests one account may have in flight at once when nothing else is configured. */
    static final int DEFAULT_MAX_IN_FLIGHT_PER_ACCOUNT = 10;

    private final ExotelCredentialVerifier verifier;
    private final InFlightLimiter inFlight;

    public AuthFilter(ExotelCredentialVerifier verifier) {
        this(verifier, DEFAULT_MAX_IN_FLIGHT_PER_ACCOUNT);
    }

    @Autowired
    public AuthFilter(ExotelCredentialVerifier verifier,
                      @Value("${exotel.mcp.max-in-flight-per-account:" + DEFAULT_MAX_IN_FLIGHT_PER_ACCOUNT + "}") int maxInFlightPerAccount) {
        this.verifier = verifier;
        this.inFlight = new InFlightLimiter(maxInFlightPerAccount);
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {

        if (request instanceof HttpServletRequest httpRequest
                && response instanceof HttpServletResponse httpResponse) {
            if (hasAmbiguousPath(httpRequest.getRequestURI())) {
                reject(httpRequest, httpResponse, HttpServletResponse.SC_BAD_REQUEST,
                        "bad_request", "Request path is not allowed");
                return;
            }

            if (isPublic(httpRequest) || isWellKnownProbe(httpRequest)) {
                chain.doFilter(request, response);
                return;
            }

            String authHeader = httpRequest.getHeader("Authorization");

            if (authHeader == null || authHeader.isBlank()) {
                reject(httpRequest, httpResponse, HttpServletResponse.SC_UNAUTHORIZED,
                        "unauthorized", "Authorization header is required");
                return;
            }

            AuthCredentials credentials = AuthCredentials.parse(authHeader);
            if (!credentials.isParsed()) {
                reject(httpRequest, httpResponse, HttpServletResponse.SC_UNAUTHORIZED,
                        "unauthorized", "Authorization header is invalid");
                return;
            }

            try {
                credentials.validateFields();
            } catch (ExotelHostGuard.InvalidCredentialException e) {
                reject(httpRequest, httpResponse, HttpServletResponse.SC_BAD_REQUEST,
                        "invalid_credentials", e.getMessage());
                return;
            }

            ExotelCredentialVerifier.Result result;
            try {
                result = verifier.verify(credentials, clientKey(httpRequest));
            } catch (ExotelHostGuard.InvalidCredentialException e) {
                reject(httpRequest, httpResponse, HttpServletResponse.SC_BAD_REQUEST,
                        "invalid_credentials", e.getMessage());
                return;
            }
            if (result.outcome() == ExotelCredentialVerifier.Outcome.REJECTED) {
                reject(httpRequest, httpResponse, HttpServletResponse.SC_UNAUTHORIZED,
                        "unauthorized", result.message());
                return;
            }
            if (result.outcome() == ExotelCredentialVerifier.Outcome.THROTTLED) {
                httpResponse.setHeader("Retry-After", Long.toString(Math.max(1, result.retryAfterSeconds())));
                reject(httpRequest, httpResponse, 429, "too_many_requests", result.message());
                return;
            }
            if (result.outcome() == ExotelCredentialVerifier.Outcome.UNAVAILABLE) {
                httpResponse.setHeader("Retry-After", "5");
                reject(httpRequest, httpResponse, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                        "verification_unavailable", result.message());
                return;
            }

            httpRequest.setAttribute(AuthCredentials.REQUEST_ATTRIBUTE, credentials);
            logger.debug("Auth verified — products configured: {}", credentials.configuredProductsSummary());

            // CV-3871: at most N calls (POSTs) of one account run at once; the next is told to retry. A GET is a
            // long-lived event stream and would hold its slot for as long as the client keeps it open.
            if (!"POST".equalsIgnoreCase(httpRequest.getMethod())) {
                chain.doFilter(request, response);
                return;
            }
            String account = inFlightKey(credentials, httpRequest);
            if (!inFlight.tryAcquire(account)) {
                httpResponse.setHeader("Retry-After", "1");
                reject(httpRequest, httpResponse, 429, "too_many_concurrent_requests",
                        "This account already has " + inFlight.maxPerAccount()
                                + " requests in progress. Retry when one finishes.");
                return;
            }
            try {
                chain.doFilter(request, response);
            } finally {
                inFlight.release(account);
            }
            return;
        }

        chain.doFilter(request, response);
    }

    /**
     * Whose budget a request uses: the account the credentials name, else (credentials for products without an
     * account id) the client address the verification buckets use.
     */
    private String inFlightKey(AuthCredentials credentials, HttpServletRequest request) {
        for (String id : new String[] {credentials.getVoicebotAccountId(), credentials.getAccountSid(),
                credentials.effectiveCallsAccountId()}) {
            if (id != null && !id.isBlank()) {
                return "account:" + id;
            }
        }
        return "client:" + clientKey(request);
    }

    /**
     * The key for the per-client verification bucket (MSG-2807). The server sits behind mcp-alb, which appends
     * the address it saw to X-Forwarded-For, so only the LAST entry is trusted, and only when the TCP peer is
     * a private or loopback address (the ALB inside the VPC). Earlier entries are whatever the caller sent.
     * A request from a public peer (no ALB in front) is keyed on the peer itself and its X-Forwarded-For is
     * ignored. Several X-Forwarded-For header lines are read as one list, so a caller cannot hide its own
     * line in front of the ALB's. Spring's forward-headers-strategy is not used, because it would also
     * rewrite scheme and host for every controller.
     */
    static String clientKey(HttpServletRequest request) {
        String peer = request.getRemoteAddr();
        if (!isPrivatePeer(peer)) return peer;
        String last = "";
        java.util.Enumeration<String> lines = request.getHeaders("X-Forwarded-For");
        while (lines != null && lines.hasMoreElements()) {
            String line = lines.nextElement();
            if (line == null) continue;
            for (String hop : line.split(",")) {
                if (!hop.isBlank()) last = hop.trim();
            }
        }
        return last.isEmpty() ? peer : last;
    }

    /**
     * Private IP literal: RFC 1918 (site-local), loopback, shared address space 100.64.0.0/10 and IPv6
     * unique-local fc00::/7. Never resolves a name: only IP literals are accepted.
     */
    private static boolean isPrivatePeer(String peer) {
        if (peer == null || peer.isBlank() || !peer.matches("[0-9a-fA-F:.]+")) return false;
        try {
            InetAddress address = InetAddress.getByName(peer);
            byte[] b = address.getAddress();
            boolean sharedSpace = b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
            boolean uniqueLocal = b.length == 16 && (b[0] & 0xfe) == 0xfc;
            return address.isSiteLocalAddress() || address.isLoopbackAddress() || sharedSpace || uniqueLocal;
        } catch (Exception e) {
            return false;
        }
    }

    /** True if the raw request path could be resolved differently by us and by the dispatcher. */
    static boolean hasAmbiguousPath(String rawUri) {
        if (rawUri == null) return false;
        String lower = rawUri.toLowerCase(Locale.ROOT);
        return lower.contains("..") || lower.contains(";") || lower.contains("//") || lower.contains("\\")
                || lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c");
    }

    /** Unauthenticated discovery probes (OAuth metadata etc.) fall through to a plain 404. */
    private static boolean isWellKnownProbe(HttpServletRequest request) {
        String method = request.getMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) return false;
        String servletPath = request.getServletPath() == null ? "" : request.getServletPath();
        String pathInfo = request.getPathInfo() == null ? "" : request.getPathInfo();
        return (servletPath + pathInfo).startsWith("/.well-known/");
    }

    // MSG-2804 removed the last public callback (SMS status is read live from Exotel); only CORS preflights skip auth.
    private static boolean isPublic(HttpServletRequest request) {
        return "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    private static void reject(HttpServletRequest request, HttpServletResponse response,
                               int status, String error, String message) throws IOException {
        logger.warn("Rejected {} {} — {} ({})", request.getMethod(), request.getRequestURI(), error, status);
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write(MAPPER.writeValueAsString(Map.of("error", error, "message", message)));
    }
}
