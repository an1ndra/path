package com.anindra.path.mcp;

import com.anindra.path.domain.McpAuthType;
import com.anindra.path.domain.McpServer;
import com.anindra.path.domain.McpTransport;
import com.anindra.path.secret.SecretCipher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * JSON-RPC over the MCP Streamable HTTP transport, written by hand.
 *
 * <p>The same reasoning that keeps provider wire formats out of an AI SDK applies here: an
 * SDK owns the message model, drops fields it does not know and retries behind your back,
 * all of which corrupt a proxy. The surface needed is small — POST a JSON-RPC message,
 * read one back, remember the session header — so it stays readable.
 *
 * <p>Redirects are never followed. An admin-supplied URL that 302s to a metadata endpoint
 * would turn this into an SSRF primitive, and no MCP server needs a redirect.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class McpUpstreamClient {

    /** Current MCP revision this gateway speaks. Any client version is answered with it. */
    static final String PROTOCOL_VERSION = "2025-06-18";
    private static final int DEFAULT_TIMEOUT_MS = 20_000;
    private static final int DEFAULT_MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_TOOL_PAGES = 10;

    private final ObjectMapper mapper;
    private final SecretCipher cipher;
    private final McpSessionStore sessions;
    private final AtomicLong ids = new AtomicLong(1);
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    /** What a probe found, so the console can say more than "ok". */
    public record Probe(boolean ok, int status, int toolCount, long latencyMs,
                        String error, String serverName, List<String> tools) {
    }

    private record HttpResult(int status, String body, Map<String, String> headers) {
        boolean ok() {
            return status >= 200 && status < 300;
        }

        String header(String name) {
            return headers.get(name.toLowerCase());
        }
    }

    // ------------------------------------------------------------------ public

    /** {@code initialize} + {@code notifications/initialized} against one server. */
    public JsonNode initialize(McpServer server, String token) {
        ObjectNode params = mapper.createObjectNode();
        params.put("protocolVersion", PROTOCOL_VERSION);
        params.putObject("capabilities").putObject("tools").put("listChanged", false);
        params.putObject("clientInfo").put("name", "path-gateway").put("version", "1");

        ObjectNode request = request("initialize", params);
        HttpResult result = attempt(server, token, request, null, false);
        JsonNode root = parse(result, "initialize", server.getSlug());
        JsonNode error = root.get("error");
        if (error != null) {
            throw new McpUpstreamException(result.status(), "initialize_failed",
                    server.getSlug() + " refused initialize: " + error.path("message").asText(""));
        }
        String sessionId = result.header("Mcp-Session-Id");
        String version = root.path("result").path("protocolVersion").asText(PROTOCOL_VERSION);
        sessions.put(server.getId(), sessionId, version);

        ObjectNode initialized = mapper.createObjectNode();
        initialized.put("jsonrpc", "2.0");
        initialized.put("method", "notifications/initialized");
        try {
            post(server, token, initialized.toString(), sessionId, defaultTimeout(server),
                    maxBytes(server));
        } catch (Exception e) {
            // Some servers ignore the notification; a failure here must not fail the call.
            log.debug("MCP initialized notification to {} failed: {}", server.getSlug(), e.getMessage());
        }
        return root.get("result");
    }

    /** Every tool the server lists, following pagination cursors. */
    public List<JsonNode> listTools(McpServer server, String token) {
        List<JsonNode> tools = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_TOOL_PAGES; page++) {
            ObjectNode params = mapper.createObjectNode();
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            JsonNode root = rpc(server, token, "tools/list", params, true);
            JsonNode error = root.get("error");
            if (error != null) {
                throw new McpUpstreamException(502, "tools_list_failed",
                        server.getSlug() + " refused tools/list: " + error.path("message").asText(""));
            }
            JsonNode result = root.path("result");
            JsonNode list = result.path("tools");
            if (list.isArray()) {
                list.forEach(tools::add);
            }
            cursor = result.path("nextCursor").asText(null);
            if (cursor == null || cursor.isBlank()) {
                break;
            }
        }
        return tools;
    }

    /** One {@code tools/call}; the JSON-RPC response is returned as-is for pass-through. */
    public JsonNode callTool(McpServer server, String token, String tool, JsonNode arguments) {
        ObjectNode params = mapper.createObjectNode();
        params.put("name", tool);
        params.set("arguments", arguments == null || arguments.isNull()
                ? mapper.createObjectNode() : arguments);
        return rpc(server, token, "tools/call", params, true);
    }

    public Probe probe(McpServer server, String token) {
        long start = System.nanoTime();
        try {
            sessions.forget(server.getId());
            JsonNode init = initialize(server, token);
            List<JsonNode> tools = listTools(server, token);
            List<String> names = tools.stream()
                    .map(t -> t.path("name").asText(""))
                    .filter(name -> !name.isBlank())
                    .toList();
            return new Probe(true, 200, names.size(), millis(start), null,
                    init.path("serverInfo").path("name").asText(null), names);
        } catch (McpUpstreamException e) {
            return new Probe(false, e.status(), 0, millis(start),
                    e.code() + ": " + e.getMessage(), null, List.of());
        } catch (Exception e) {
            return new Probe(false, 502, 0, millis(start),
                    e.getClass().getSimpleName() + ": " + e.getMessage(), null, List.of());
        } finally {
            sessions.forget(server.getId());
        }
    }

    // ----------------------------------------------------------------- internal

    private JsonNode rpc(McpServer server, String token, String method, ObjectNode params,
                         boolean retryOnLostSession) {
        Optional<McpSessionStore.Session> session = sessions.get(server.getId());
        if (session.isEmpty()) {
            initialize(server, token);
            session = sessions.get(server.getId());
        }
        ObjectNode request = request(method, params);
        HttpResult result = attempt(server, token, request, session.map(McpSessionStore.Session::id)
                .orElse(null), retryOnLostSession);
        if (result.status() == 404 && retryOnLostSession) {
            // The server forgot the session (restart, expiry). One re-initialise, one retry.
            sessions.forget(server.getId());
            initialize(server, token);
            String fresh = sessions.get(server.getId()).map(McpSessionStore.Session::id).orElse(null);
            result = attempt(server, token, request(method, params), fresh, false);
        }
        return parse(result, method, server.getSlug());
    }

    private HttpResult attempt(McpServer server, String token, ObjectNode request,
                               String sessionId, boolean retry) {
        try {
            return post(server, token, request.toString(), sessionId, defaultTimeout(server),
                    maxBytes(server));
        } catch (McpUpstreamException e) {
            throw e;
        } catch (Exception e) {
            throw new McpUpstreamException(502, "upstream_unreachable",
                    server.getSlug() + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private HttpResult post(McpServer server, String token, String body, String sessionId,
                            Duration timeout, int maxBytes) throws Exception {
        if (server.getTransport() == McpTransport.SSE) {
            throw new McpUpstreamException(501, "transport_unsupported",
                    "The legacy HTTP+SSE transport is not supported yet; use a Streamable HTTP endpoint.");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(server.getUrl()))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("User-Agent", "path-gateway")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        auth(server, token).forEach(builder::header);
        if (sessionId != null && !sessionId.isBlank()) {
            builder.header("Mcp-Session-Id", sessionId);
        }
        HttpResponse<InputStream> response =
                http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        String text;
        try (InputStream in = response.body()) {
            text = readBounded(in, maxBytes, server);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        response.headers().map().forEach((name, values) -> {
            if (!values.isEmpty()) {
                headers.put(name.toLowerCase(), values.get(0));
            }
        });
        String contentType = headers.getOrDefault("content-type", "");
        if (contentType.startsWith("text/event-stream")) {
            text = firstEvent(text, server);
        }
        return new HttpResult(response.statusCode(), text, headers);
    }

    private static String readBounded(InputStream in, int limit, McpServer server) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) > 0) {
            total += read;
            if (total > limit) {
                throw new McpUpstreamException(502, "response_too_large",
                        server.getSlug() + " returned more than " + limit + " bytes");
            }
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** Picks the JSON-RPC message out of an SSE body; the first data frame carrying one. */
    private String firstEvent(String body, McpServer server) {
        StringBuilder data = new StringBuilder();
        for (String line : body.split("\n")) {
            String trimmed = line.stripTrailing();
            if (trimmed.startsWith("data:")) {
                if (data.length() > 0) {
                    return data.toString();
                }
                data.append(trimmed.substring(5).trim());
            } else if (trimmed.isEmpty() && data.length() > 0) {
                return data.toString();
            }
        }
        if (data.length() > 0) {
            return data.toString();
        }
        throw new McpUpstreamException(502, "empty_stream",
                server.getSlug() + " answered with an event stream and no data frame");
    }

    private JsonNode parse(HttpResult result, String method, String serverSlug) {
        if (result.body() == null || result.body().isBlank()) {
            if (result.ok()) {
                return mapper.createObjectNode();
            }
            throw new McpUpstreamException(result.status(), "http_" + result.status(),
                    serverSlug + " answered " + method + " with HTTP " + result.status());
        }
        try {
            return mapper.readTree(result.body());
        } catch (Exception e) {
            throw new McpUpstreamException(502, "invalid_json",
                    serverSlug + " answered " + method + " with non-JSON: "
                            + result.body().substring(0, Math.min(120, result.body().length())));
        }
    }

    private ObjectNode request(String method, ObjectNode params) {
        ObjectNode request = mapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", ids.getAndIncrement());
        request.put("method", method);
        if (params != null) {
            request.set("params", params);
        }
        return request;
    }

    private Map<String, String> auth(McpServer server, String token) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (server.getAuthType() == McpAuthType.NONE || token == null || token.isBlank()) {
            return headers;
        }
        if (server.getAuthType() == McpAuthType.HEADER) {
            String name = server.getAuthHeader() == null || server.getAuthHeader().isBlank()
                    ? "X-API-Key" : server.getAuthHeader().trim();
            headers.put(name, token);
        } else {
            headers.put("Authorization", "Bearer " + token);
        }
        return headers;
    }

    /** The stored credential, decrypted only for the duration of one call. */
    public String credential(McpServer server) {
        if (server.getCredentialCipher() == null || server.getCredentialCipher().isBlank()) {
            return null;
        }
        return cipher.decrypt(server.getCredentialCipher());
    }

    private static Duration defaultTimeout(McpServer server) {
        int ms = server.getTimeoutMs() == null || server.getTimeoutMs() <= 0
                ? DEFAULT_TIMEOUT_MS : server.getTimeoutMs();
        return Duration.ofMillis(Math.min(ms, 120_000));
    }

    private static int maxBytes(McpServer server) {
        int bytes = server.getMaxResponseBytes() == null || server.getMaxResponseBytes() <= 0
                ? DEFAULT_MAX_BYTES : server.getMaxResponseBytes();
        return Math.min(bytes, 32 * 1024 * 1024);
    }

    private static long millis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
