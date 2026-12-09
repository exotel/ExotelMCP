package com.example.mcp_api.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * VO-6436 C1: checks a URL that a caller hands this server and that an Exotel backend will later fetch or call
 * (tools-server OpenAPI servers, Tools Extension Camel endpoints, CQA audio/transcript/file URLs, assistant
 * mcp_servers, bot webhooks). Several of those backends return the fetched body to the caller, so an internal
 * address here is a read-back SSRF.
 *
 * <p>The check is deterministic and never resolves a name: it rejects non-https schemes (http only where a caller
 * passes allowHttp), user info, hosts that are private, loopback, link-local, unique-local, CGNAT, multicast or
 * otherwise non-public IP literals (including the short and numeric IPv4 forms such as 127.1 and 2130706433), and
 * names that only exist inside a network (localhost, *.localhost, *.local, *.internal such as
 * metadata.google.internal, and single-label names). A public name that RESOLVES to a private address (DNS
 * rebinding) still passes: the backends' own egress controls remain required.
 */
public final class OutboundUrlGuard {

    static final int MAX_URL_CHARS = 2048;

    private static final Pattern DOTTED_QUAD = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    /** Any host made only of digits, dots and hex notation: an IPv4 address in one of the legacy forms. */
    private static final Pattern NUMERIC_HOST = Pattern.compile("^(0x[0-9a-f]*|[0-9]+)(\\.(0x[0-9a-f]*|[0-9]*))*$");
    private static final Pattern HOST_NAME = Pattern.compile("^[a-z0-9_]([a-z0-9_-]{0,62})(\\.[a-z0-9_]([a-z0-9_-]{0,62}))*$");

    private OutboundUrlGuard() {
    }

    /** Throws IllegalArgumentException naming {@code field} unless {@code url} is a public https URL. */
    public static void requirePublicHttps(String field, String url) {
        String problem = problem(field, url, false);
        if (problem != null) throw new IllegalArgumentException(problem);
    }

    /**
     * Null when {@code url} is acceptable, else a message naming {@code field}. {@code allowHttp} also accepts
     * http:// (used only for bot webhooks, whose documented contract allows it).
     */
    public static String problem(String field, String url, boolean allowHttp) {
        String scheme = allowHttp ? "an http(s)" : "an https";
        if (url == null || url.isBlank()) return field + " is empty";
        String u = url.trim();
        if (u.length() > MAX_URL_CHARS) return field + " is longer than " + MAX_URL_CHARS + " characters";
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '\\') return field + " must not contain spaces, control characters or backslashes";
        }
        URI uri;
        try {
            uri = new URI(u);
        } catch (URISyntaxException e) {
            return field + " is not a valid URL";
        }
        String s = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(s.equals("https") || (allowHttp && s.equals("http"))) || uri.isOpaque()) {
            return field + " must be " + scheme + ":// URL" + (allowHttp ? "" : " (http and other schemes are not accepted)");
        }
        String authority = uri.getRawAuthority();
        if (authority == null || authority.isEmpty()) return field + " must be " + scheme + ":// URL with a host";
        if (authority.contains("@") || uri.getRawUserInfo() != null) {
            return field + " must not contain user info (user:password@)";
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty()) return field + " has no valid host name";
        String reason = hostProblem(host);
        return reason == null ? null : field + " points at " + reason + " (" + host + "); use a public host name";
    }

    /** Null when the host is a public name or a public IP literal, else a short description of what it is. */
    static String hostProblem(String rawHost) {
        String host = rawHost.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            return ipv6Problem(host.substring(1, host.length() - 1));
        }
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty()) return "an empty host";
        if (NUMERIC_HOST.matcher(host).matches()) {
            if (!DOTTED_QUAD.matcher(host).matches()) return "a numeric IP address in a non-standard form";
            String[] parts = host.split("\\.");
            byte[] b = new byte[4];
            for (int i = 0; i < 4; i++) {
                int v = Integer.parseInt(parts[i]);
                if (v > 255 || (parts[i].length() > 1 && parts[i].startsWith("0"))) {
                    return "a numeric IP address in a non-standard form";
                }
                b[i] = (byte) v;
            }
            return ipv4Problem(b);
        }
        if (!HOST_NAME.matcher(host).matches()) return "an invalid host name";
        if (host.equals("localhost") || host.endsWith(".localhost")) return "the local machine";
        if (host.endsWith(".internal") || host.equals("internal")) return "an internal-only name";
        if (host.endsWith(".local") || host.endsWith(".localdomain") || host.endsWith(".home.arpa")) {
            return "a local-network name";
        }
        if (!host.contains(".")) return "a single-label (internal) host name";
        return null;
    }

    private static String ipv6Problem(String literal) {
        if (literal.contains("%")) return "an IPv6 address with a zone id";
        if (!literal.matches("[0-9a-f:.]+")) return "an invalid IPv6 address";
        InetAddress address;
        try {
            address = InetAddress.getByName(literal); // a literal: parsed, never looked up
        } catch (Exception e) {
            return "an invalid IPv6 address";
        }
        byte[] b = address.getAddress();
        if (b.length == 4) return ipv4Problem(b); // ::ffff:a.b.c.d comes back as IPv4
        boolean allZeroPrefix = true;
        for (int i = 0; i < 12; i++) allZeroPrefix &= b[i] == 0;
        if (allZeroPrefix) {
            // :: and ::1, and the deprecated IPv4-compatible ::a.b.c.d
            if (b[12] == 0 && b[13] == 0 && b[14] == 0 && (b[15] == 0 || b[15] == 1)) return "a loopback or unspecified address";
            return ipv4Problem(new byte[] {b[12], b[13], b[14], b[15]}) == null ? null : "an IPv4-compatible private address";
        }
        boolean zero8 = true;
        for (int i = 0; i < 8; i++) zero8 &= b[i] == 0;
        if (zero8 && (b[8] & 0xff) == 0xff && (b[9] & 0xff) == 0xff && b[10] == 0 && b[11] == 0) {
            // ::ffff:0:a.b.c.d (IPv4-translated, RFC 2765)
            return ipv4Problem(new byte[] {b[12], b[13], b[14], b[15]}) == null ? null : "an IPv4-translated private address";
        }
        int first = b[0] & 0xff;
        if (first == 0x20 && b[1] == 0x01 && b[2] == 0 && b[3] == 0) return "a Teredo tunnel address";
        if (first == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
                && b[4] == 0 && b[5] == 0x01) {
            return "a local-use NAT64 address (64:ff9b:1::/48)"; // RFC 8215: never globally routed
        }
        if ((first & 0xfe) == 0xfc) return "a unique-local address";
        if (first == 0xfe && (b[1] & 0xc0) == 0x80) return "a link-local address";
        if (first == 0xfe && (b[1] & 0xc0) == 0xc0) return "a site-local address";
        if (first == 0xff) return "a multicast address";
        // 64:ff9b::/96 (NAT64) and 2002::/16 (6to4) embed an IPv4 address that a gateway may reach.
        if (first == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b) {
            return ipv4Problem(new byte[] {b[12], b[13], b[14], b[15]}) == null ? null : "a NAT64 address of a private IPv4";
        }
        if (first == 0x20 && (b[1] & 0xff) == 0x02) {
            return ipv4Problem(new byte[] {b[2], b[3], b[4], b[5]}) == null ? null : "a 6to4 address of a private IPv4";
        }
        return null;
    }

    private static String ipv4Problem(byte[] b) {
        int a0 = b[0] & 0xff, a1 = b[1] & 0xff, a2 = b[2] & 0xff;
        if (a0 == 0) return "the unspecified or 'this network' address";
        if (a0 == 127) return "a loopback address";
        if (a0 == 10 || (a0 == 172 && (a1 & 0xf0) == 16) || (a0 == 192 && a1 == 168)) return "a private address";
        if (a0 == 169 && a1 == 254) return "a link-local or cloud metadata address";
        if (a0 == 100 && (a1 & 0xc0) == 64) return "a carrier-grade NAT address";
        if (a0 == 192 && a1 == 0 && a2 == 0) return "an IETF protocol address";
        if (a0 == 198 && (a1 & 0xfe) == 18) return "a benchmarking address";
        if (a0 >= 224) return "a multicast or reserved address";
        return null;
    }

    // ======================= STRUCTURED PAYLOADS =======================

    static final int MAX_PROBLEMS = 20;
    private static final int MAX_DEPTH = 64;

    /**
     * Every server URL of an OpenAPI (or Swagger 2) tool definition: servers[].url at the root, on path items and on
     * operations (any "servers" array anywhere), plus a Swagger 2 host. Server variables may sit in the path but
     * not in the scheme or host. Every paths key must be a plain path ("/..." with one leading slash, no "@", "\\"
     * or scheme), and server URL + path key must keep the server's host. Empty when all are public https URLs.
     */
    public static List<String> openApiServerProblems(JsonNode definition) {
        List<String> out = new ArrayList<>();
        if (definition == null) return out;
        List<String> servers = new ArrayList<>();
        if (definition.path("host").isTextual()) {
            String base = "https://" + definition.get("host").asText().trim() + "/";
            check("definitionJson.host", base, false, out);
            servers.add(base);
        }
        if (definition.has("basePath")) {
            String bp = definition.path("basePath").asText("");
            if (!bp.matches("/[^@\\\\\\s?#]*")) out.add("definitionJson.basePath must be a plain path starting with '/'");
        }
        remoteRefs(definition, "definitionJson", out, 0);
        collectServers(definition, "definitionJson", out, servers, 0);
        JsonNode paths = definition.get("paths");
        if (paths != null && paths.isObject()) {
            for (Map.Entry<String, JsonNode> e : paths.properties()) {
                if (out.size() >= MAX_PROBLEMS) break;
                String pathProblem = openApiPathProblem(e.getKey(), servers);
                if (pathProblem != null) out.add("definitionJson.paths key '" + snippet(e.getKey()) + "' " + pathProblem);
            }
        }
        return out;
    }

    /** Any $ref that is not local (#/...) would be fetched by the Tools Server's OpenAPI parser. */
    private static void remoteRefs(JsonNode node, String where, List<String> out, int depth) {
        if (node == null || depth > MAX_DEPTH || out.size() >= MAX_PROBLEMS) return;
        if (node.isObject()) {
            JsonNode ref = node.get("$ref");
            if (ref != null && ref.isTextual() && !ref.asText().startsWith("#")) {
                out.add(where + ".$ref must be a local reference (#/...), not '" + snippet(ref.asText()) + "'");
            }
            for (Map.Entry<String, JsonNode> e : node.properties()) remoteRefs(e.getValue(), where + "." + e.getKey(), out, depth + 1);
        } else if (node.isArray()) {
            for (JsonNode n : node) remoteRefs(n, where, out, depth + 1);
        }
    }

    /** Null when {@code key} is a plain path that keeps every server's host when appended to it. */
    private static String openApiPathProblem(String key, List<String> servers) {
        if (!key.startsWith("/") || key.startsWith("//")) return "must start with exactly one /";
        if (key.contains("@") || key.contains("\\") || key.contains("://")) return "must not contain @, \\ or a scheme";
        for (int i = 0; i < key.length(); i++) {
            if (key.charAt(i) <= 0x20 || key.charAt(i) == 0x7f) return "must not contain spaces or control characters";
        }
        String path = key.replaceAll("\\{[^}/]*}", "x");
        for (String server : servers) {
            try {
                String host = new URI(server).getHost();
                String trimmed = server.endsWith("/") ? server.substring(0, server.length() - 1) : server;
                String joined = new URI(trimmed + path).getHost();
                if (host == null || !host.equalsIgnoreCase(String.valueOf(joined))) {
                    return "changes the host of server " + snippet(server) + " when appended to it";
                }
            } catch (URISyntaxException ex) {
                return "does not form a valid URL with server " + snippet(server);
            }
        }
        return null;
    }

    private static void collectServers(JsonNode node, String path, List<String> out, List<String> servers, int depth) {
        if (node == null || depth > MAX_DEPTH || out.size() >= MAX_PROBLEMS) return;
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                String child = path + "." + e.getKey();
                if ("servers".equals(e.getKey()) && e.getValue().isArray()) {
                    JsonNode list = e.getValue();
                    for (int i = 0; i < list.size(); i++) {
                        JsonNode url = list.get(i).get("url");
                        String field = child + "[" + i + "].url";
                        if (url == null || !url.isTextual()) out.add(field + " is missing");
                        else serverUrl(field, url.asText(), out, servers);
                    }
                }
                collectServers(e.getValue(), child, out, servers, depth + 1);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) collectServers(node.get(i), path + "[" + i + "]", out, servers, depth + 1);
        }
    }

    /** An OpenAPI server URL: {variables} are allowed in the path only, never in the scheme or host. */
    private static void serverUrl(String field, String url, List<String> out, List<String> servers) {
        String u = url.trim();
        int hostStart = u.indexOf("://");
        int hostEnd = hostStart < 0 ? -1 : indexOfAny(u, hostStart + 3, "/?#");
        String head = hostEnd < 0 ? u : u.substring(0, hostEnd);
        if (head.contains("{")) {
            if (out.size() < MAX_PROBLEMS) out.add(field + " takes its scheme or host from a server variable; write them literally");
            return;
        }
        String literal = u.replaceAll("\\{[^}/]*}", "x");
        int before = out.size();
        check(field, literal, false, out);
        if (out.size() == before) servers.add(literal);
    }

    private static int indexOfAny(String s, int from, String chars) {
        for (int i = from; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) return i;
        }
        return s.length();
    }

    /**
     * Bot or assistant config: every mcp_servers[].url (https only) and every URL under a webhook_config (http or
     * https: the documented webhook contract accepts both; the webhook's answer is not returned to the caller).
     */
    public static List<String> configUrlProblems(JsonNode root) {
        List<String> out = new ArrayList<>();
        collectConfigUrls(root, "", false, out, 0);
        return out;
    }

    private static void collectConfigUrls(JsonNode node, String path, boolean inWebhook, List<String> out, int depth) {
        if (node == null || depth > MAX_DEPTH || out.size() >= MAX_PROBLEMS) return;
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                String key = e.getKey();
                String child = path.isEmpty() ? key : path + "." + key;
                JsonNode value = e.getValue();
                if ("mcp_servers".equals(key) && value.isArray()) {
                    for (int i = 0; i < value.size(); i++) {
                        JsonNode url = value.get(i).get("url");
                        if (url != null && url.isTextual() && !url.asText().isBlank()) {
                            check(child + "[" + i + "].url", url.asText(), false, out);
                        }
                    }
                }
                boolean webhook = inWebhook || "webhook_config".equals(key);
                if (webhook && value.isTextual() && isUrlField(key, value.asText())) {
                    check(child, value.asText(), true, out);
                }
                collectConfigUrls(value, child, webhook, out, depth + 1);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) collectConfigUrls(node.get(i), path + "[" + i + "]", inWebhook, out, depth + 1);
        }
    }

    private static boolean isUrlField(String key, String value) {
        String k = key.toLowerCase(Locale.ROOT);
        return k.equals("url") || k.endsWith("_url") || k.equals("endpoint") || value.contains("://");
    }

    private static void check(String field, String url, boolean allowHttp, List<String> out) {
        if (out.size() >= MAX_PROBLEMS) return;
        String problem = problem(field, url, allowHttp);
        if (problem != null) out.add(problem);
    }

    // ======================= TOOLS EXTENSION (CAMEL YAML) =======================

    /**
     * Keys whose value is an endpoint (a URI string, or a map with a uri). Any other key ending in "uri"
     * (deadLetterUri, saga compensation.uri ...) is treated as an endpoint too.
     */
    static final Set<String> CAMEL_ENDPOINT_STEPS = Set.of(
            "to", "toD", "enrich", "pollEnrich", "wireTap", "from", "poll", "interceptSendToEndpoint");
    /** Steps that compute their endpoint at runtime from an expression. */
    static String camelCase(String key) {
        return Pattern.compile("-([a-zA-Z])").matcher(key).replaceAll(m -> m.group(1).toUpperCase(Locale.ROOT));
    }

    static final Set<String> CAMEL_DYNAMIC_STEPS = Set.of("recipientList", "routingSlip", "dynamicRouter", "serviceCall");
    /**
     * Keys that run code, load classes or beans, or define new endpoints: scripting languages, bean/method/ref
     * calls, processors, bean definitions, route templates, kamelets, the REST DSL, XPath/XQuery (which can read
     * documents by URL) and Jackson options that pick the class to build.
     */
    static final Set<String> CAMEL_CODE_KEYS = Set.of(
            "groovy", "js", "javascript", "python", "joor", "java", "jsh", "kotlin", "mvel", "ognl", "spel", "wasm",
            "language", "bean", "beans", "beantype", "method", "ref", "class", "classname", "script", "process",
            "xpath", "xquery", "routetemplate", "templatedroute", "kamelet", "rest", "restconfiguration",
            "unmarshaltype", "unmarshaltypename", "allowunmarshalltype", "objectmapper", "moduleclassnames", "modulerefs");
    private static final Pattern PROXY_OPTION = Pattern.compile("(?i)(^|[?&])[a-z]*proxy[a-z]*=");
    /** Endpoint options that replace the target URL, set a client configurer or reference a bean (#name, #class:...). */
    private static final Pattern UNSAFE_OPTION = Pattern.compile(
            "(?i)((^|[?&])(httpuri|[a-z]*configurer|[a-z.]*redirect[a-z]*)=|=(#|%23))");
    /** Simple-language functions that reach the Camel context, beans, classes, properties or the environment. */
    private static final Pattern UNSAFE_SIMPLE = Pattern.compile(
            "(?i)\\$\\{\\s*(camelContext|camelId|exchange(?![a-z])|bean:|ref:|type:|properties(Exist)?:|sys[.:]|sysenv[.:]|env[.:])"
                    + "|getClass|\\.class\\b|forName|classLoader|newInstance|\\bRuntime\\b|ProcessBuilder");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{[^{}]*}}");

    /**
     * Problems with a Tools Extension route (Camel YAML), empty when it is safe. This is an allowlist: every endpoint
     * (to, toD, enrich, pollEnrich, wireTap, poll, from, and any key ending in "uri") must be a literal public
     * https:// URL, a log: endpoint, or direct: as the route's from. Rejected besides: endpoint parameters maps next
     * to an https endpoint, hosts built from expressions, property placeholders, proxy/configurer/bean options,
     * CamelHttpUri, steps that compute endpoints (recipientList, routingSlip, dynamicRouter, serviceCall), scripting
     * and bean steps, and Simple functions that reach beans, classes, properties or the environment. The YAML is
     * parsed (safe constructor) so quoted or escaped strings are checked as Camel will read them.
     */
    public static List<String> camelYamlProblems(String yaml) {
        List<String> out = new ArrayList<>();
        Object doc;
        try {
            doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        } catch (RuntimeException e) {
            out.add("yaml is not valid YAML");
            return out;
        }
        walkCamel(doc, out, 0);
        return out;
    }

    private static void walkCamel(Object node, List<String> out, int depth) {
        if (node == null || out.size() >= MAX_PROBLEMS) return;
        if (depth > MAX_DEPTH) {
            out.add("yaml is nested too deeply");
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                // Camel's YAML DSL also accepts kebab-case (to-d, poll-enrich, recipient-list ...): check the camelCase form.
                String k = camelCase(String.valueOf(e.getKey()));
                String lower = k.toLowerCase(Locale.ROOT);
                Object v = e.getValue();
                camelText(k, out);
                if (CAMEL_DYNAMIC_STEPS.contains(k)) {
                    out.add("yaml uses " + k + ", which picks its endpoints at runtime; call fixed https:// URLs with to");
                    continue;
                }
                if (CAMEL_CODE_KEYS.contains(lower) || (lower.endsWith("ref") && lower.length() > 3)) {
                    out.add("yaml uses '" + k + "', which runs code or looks up beans; use the documented steps "
                            + "(setBody, setHeader, setProperty with constant or simple, choice, marshal/unmarshal, to)");
                    continue;
                }
                if (CAMEL_ENDPOINT_STEPS.contains(k)) {
                    camelEndpointStep(k, v, out, depth);
                    continue;
                }
                if (lower.endsWith("uri") && !(v instanceof Map) && !(v instanceof Collection)) {
                    camelEndpoint(k, v == null ? "" : String.valueOf(v), map.get("parameters"), out);
                    continue;
                }
                walkCamel(v, out, depth + 1);
            }
        } else if (node instanceof Collection<?> list) {
            for (Object item : list) walkCamel(item, out, depth + 1);
        } else if (node instanceof String s) {
            camelText(s, out);
        }
    }

    /** to: "uri", to: {uri, parameters}, enrich: {constant | expression: {constant}}, from: {uri, steps}. */
    private static void camelEndpointStep(String key, Object value, List<String> out, int depth) {
        if (value instanceof String s) {
            camelEndpoint(key, s, null, out);
            return;
        }
        if (!(value instanceof Map<?, ?> map)) {
            out.add("yaml " + key + " has no literal endpoint uri");
            return;
        }
        Object literal = map.get("uri");
        if (literal == null && (key.equals("enrich") || key.equals("pollEnrich"))) {
            literal = map.get("constant");
            if (literal == null && map.get("expression") instanceof Map<?, ?> expr && expr.size() == 1) literal = expr.get("constant");
        }
        if (!(literal instanceof String uri)) {
            out.add("yaml " + key + " has no literal endpoint uri (an endpoint computed from an expression is not accepted); "
                    + "write uri: https://host/...");
            return;
        }
        camelEndpoint(key, uri, map.get("parameters"), out);
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String k = String.valueOf(e.getKey());
            if (k.equals("uri") || k.equals("constant") || k.equals("expression")) continue;
            walkCamel(Map.of(k, e.getValue() == null ? "" : e.getValue()), out, depth + 1);
        }
    }

    /**
     * One endpoint value. A bare component name ("http") is read the same way as "http:..." (Camel accepts the
     * component name alone plus a parameters map).
     */
    private static void camelEndpoint(String key, String raw, Object parameters, List<String> out) {
        if (out.size() >= MAX_PROBLEMS) return;
        String t = raw.trim();
        camelText(t, out);
        int colon = t.indexOf(':');
        String component = (colon < 0 ? t : t.substring(0, colon)).trim().toLowerCase(Locale.ROOT);
        if (component.equals("https")) {
            if (parameters != null) {
                out.add("yaml " + key + " endpoint '" + snippet(t) + "' has a parameters map; write options in the URL query");
            }
            camelHttpsUrl(t, out);
            return;
        }
        // Internal components: log anywhere, direct only as the route's own from (never to another route).
        boolean internal = component.equals("log") || (component.equals("direct") && key.equals("from"));
        if (!internal) {
            out.add("yaml " + key + " endpoint '" + snippet(t) + "' uses the '" + component + "' component; only literal "
                    + "https:// URLs to public hosts are accepted (plus log:, and direct: as the route's from)");
            return;
        }
        if (t.contains("$") || t.contains("{")) {
            out.add("yaml " + key + " endpoint '" + snippet(t) + "' is built from an expression; write it literally");
        }
    }

    /** Checks on any text in the route (keys, values, endpoint strings). */
    private static void camelText(String s, List<String> out) {
        if (out.size() >= MAX_PROBLEMS) return;
        if (s.toLowerCase(Locale.ROOT).contains("camelhttpuri")) {
            out.add("yaml sets CamelHttpUri, which replaces the endpoint URL at runtime; put the https:// URL in to.uri");
        }
        if (PLACEHOLDER.matcher(s).find()) {
            out.add("yaml uses a property placeholder '" + snippet(s) + "'; write the value literally");
        }
        if (s.contains("${") && UNSAFE_SIMPLE.matcher(s).find()) {
            out.add("yaml expression '" + snippet(s) + "' reaches beans, classes, properties or the environment; "
                    + "use body, header, exchangeProperty and string functions only");
        }
    }

    private static void camelHttpsUrl(String text, List<String> out) {
        int end = 0;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end)) && "\"'<>`".indexOf(text.charAt(end)) < 0) end++;
        String url = text.substring(0, end);
        if (!url.regionMatches(true, 0, "https://", 0, 8)) {
            out.add("yaml endpoint '" + snippet(url) + "' must be written as https://host/...");
            return;
        }
        String rest = url.substring(8);
        int cut = rest.length();
        for (char c : new char[] {'/', '?', '#'}) {
            int i = rest.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        String authority = rest.substring(0, cut);
        if (authority.contains("$") || authority.contains("{")) {
            out.add("yaml endpoint '" + snippet(url) + "' builds its host from an expression or placeholder; write the host literally");
            return;
        }
        check("yaml endpoint " + snippet(url), "https://" + authority + "/", false, out);
        // toD resolves its evaluated text as an endpoint URI: data in it (a caller's words via ${body}) could add
        // endpoint options (followRedirects, proxy) or rewrite the target. Dynamic parts go in CamelHttpPath / CamelHttpQuery.
        if (url.contains("${") || url.contains("$simple{")) {
            out.add("yaml endpoint '" + snippet(url) + "' builds its URI from an expression; write the URI literally and set "
                    + "the dynamic part with setHeader CamelHttpPath / CamelHttpQuery");
            return;
        }
        int q = rest.indexOf('?');
        if (q >= 0 && PROXY_OPTION.matcher(rest.substring(q)).find()) {
            out.add("yaml endpoint '" + snippet(url) + "' sets a proxy option; remove it");
        } else if (q >= 0 && UNSAFE_OPTION.matcher(rest.substring(q)).find()) {
            out.add("yaml endpoint '" + snippet(url) + "' sets httpUri, a configurer or a bean reference; remove it");
        }
    }

    private static String snippet(String s) {
        return s.length() <= 120 ? s : s.substring(0, 120) + "...";
    }
}
