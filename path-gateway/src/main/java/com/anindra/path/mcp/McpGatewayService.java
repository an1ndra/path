package com.anindra.path.mcp;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.ClientKey;
import com.anindra.path.domain.McpServer;
import com.anindra.path.repo.McpServerRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The gateway side of MCP: one JSON-RPC endpoint in front of the connected servers.
 *
 * <p>{@code /mcp/{slug}} passes a single server through under its own tool names;
 * {@code /mcp} aggregates every server the key may use, namespacing tools as
 * {@code slug__tool}. Both check the key's allowlists before any upstream call, so a key
 * that is not allowed a server never causes a request to it — the same rule
 * {@code CreditGuard} applies to models.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class McpGatewayService {

    /** A response for the controller: HTTP status, body ("" for a notification) and a session. */
    public record Outcome(int status, String body, String sessionId) {
    }

    private static final long TOOL_TTL_MS = 60_000;
    private static final int MAX_TOOLS = 500;

    private record CachedTools(List<JsonNode> tools, long fetchedAt) {
    }

    private final McpServerRepository servers;
    private final McpUpstreamClient upstream;
    private final McpCallLogger calls;
    private final ObjectMapper mapper;
    private final Map<Long, CachedTools> toolCache = new ConcurrentHashMap<>();

    public Outcome handle(String pathSlug, ClientKey key, String raw, String requestId) {
        JsonNode request;
        try {
            request = mapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
        } catch (Exception e) {
            return json(error(null, -32700, "Parse error: the body is not JSON."));
        }
        if (request == null || request.isMissingNode() || request.isNull()) {
            return json(error(null, -32600, "Invalid Request."));
        }
        if (request.isArray()) {
            return json(error(null, -32600, "Batch requests are not supported yet."));
        }
        if (!"2.0".equals(request.path("jsonrpc").asText())) {
            return json(error(request.get("id"), -32600, "jsonrpc must be \"2.0\"."));
        }
        String method = request.path("method").asText("");
        JsonNode id = request.has("id") ? request.get("id") : null;
        if (method.isBlank()) {
            return json(error(id, -32600, "Missing method."));
        }
        // Notifications get 202 and no body. Path forwards none of the ones it receives:
        // there is no downstream-to-upstream notification channel to keep open.
        if (method.startsWith("notifications/")) {
            return new Outcome(202, "", null);
        }

        try {
            return switch (method) {
                case "initialize" -> new Outcome(200, text(result(id, initializeResult())), newSession());
                case "ping" -> json(result(id, mapper.createObjectNode()));
                case "tools/list" -> json(result(id, listTools(pathSlug, key)));
                case "tools/call" -> json(callTool(pathSlug, key, id, request.path("params"), requestId));
                default -> json(error(id, -32601, "Method not supported by this gateway: " + method));
            };
        } catch (ApiException e) {
            return json(error(id, -32602, e.getMessage()));
        } catch (McpUpstreamException e) {
            return json(error(id, -32603, e.code() + ": " + e.getMessage()));
        } catch (Exception e) {
            log.warn("MCP {} failed: {}", method, e.getMessage());
            return json(error(id, -32603, "Internal error: " + e.getClass().getSimpleName()));
        }
    }

    // ---------------------------------------------------------------- methods

    private JsonNode initializeResult() {
        ObjectNode result = mapper.createObjectNode();
        result.put("protocolVersion", McpUpstreamClient.PROTOCOL_VERSION);
        ObjectNode capabilities = result.putObject("capabilities");
        capabilities.putObject("tools").put("listChanged", false);
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", "path-gateway");
        info.put("version", version());
        return result;
    }

    private JsonNode listTools(String pathSlug, ClientKey key) {
        List<McpServer> visible = visibleServers(pathSlug, key);
        List<ObjectNode> found = new ArrayList<>();
        for (McpServer server : visible) {
            List<JsonNode> tools;
            try {
                tools = toolsFor(server);
            } catch (McpUpstreamException e) {
                if (pathSlug != null) {
                    throw e;
                }
                // One unreachable server must not empty the aggregate list.
                log.warn("Skipping MCP server {} in tools/list: {}", server.getSlug(), e.getMessage());
                continue;
            }
            for (JsonNode tool : tools) {
                String name = tool.path("name").asText("");
                if (name.isBlank()) {
                    continue;
                }
                if (!McpPolicy.allows(server.getToolAllowlist(), name)) {
                    continue;
                }
                String qualified = pathSlug == null ? McpSlugs.qualify(server.getSlug(), name) : name;
                if (!McpPolicy.allows(key.getAllowedMcpTools(), qualified, name)) {
                    continue;
                }
                ObjectNode entry = tool.deepCopy();
                entry.put("name", qualified);
                found.add(entry);
                if (found.size() >= MAX_TOOLS) {
                    break;
                }
            }
        }
        found.sort(Comparator.comparing(t -> t.path("name").asText("")));
        ObjectNode result = mapper.createObjectNode();
        ArrayNode tools = result.putArray("tools");
        found.forEach(tools::add);
        return result;
    }

    private JsonNode callTool(String pathSlug, ClientKey key, JsonNode id, JsonNode params,
                              String requestId) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return error(id, -32602, "tools/call needs a tool name.");
        }
        String serverSlug;
        String tool;
        if (pathSlug != null) {
            serverSlug = pathSlug;
            String prefix = pathSlug + McpSlugs.SEPARATOR;
            tool = name.startsWith(prefix) ? name.substring(prefix.length()) : name;
        } else {
            String[] parts = McpSlugs.split(name);
            if (parts == null) {
                return error(id, -32602,
                        "On /mcp a tool name is namespaced: use '" + name
                                + "' as '<server>__<tool>', or call /mcp/<server>.");
            }
            serverSlug = parts[0];
            tool = parts[1];
        }
        McpServer server = visibleServers(serverSlug, key).get(0);
        if (!McpPolicy.allows(server.getToolAllowlist(), tool)) {
            return error(id, -32602, "Tool '" + tool + "' is not enabled on " + server.getSlug() + ".");
        }
        if (!McpPolicy.allows(key.getAllowedMcpTools(), name, tool)) {
            return error(id, -32602, "This key may not call tool '" + name + "'.");
        }

        JsonNode arguments = params.get("arguments");
        long start = System.nanoTime();
        int requestBytes = arguments == null ? 0 : arguments.toString().length();
        try {
            String token = upstream.credential(server);
            JsonNode response = upstream.callTool(server, token, tool, arguments);
            long latency = (System.nanoTime() - start) / 1_000_000;
            JsonNode upstreamError = response.get("error");
            if (upstreamError != null) {
                String code = upstreamError.path("data").path("code").asText("upstream_error");
                String message = upstreamError.path("message").asText("Upstream refused the call.");
                calls.record(key, server.getSlug(), tool, false, latency, requestBytes,
                        response.toString().length(), code, message, requestId);
                return error(id, upstreamError.path("code").asInt(-32603), message);
            }
            calls.record(key, server.getSlug(), tool, true, latency, requestBytes,
                    response.toString().length(), null, null, requestId);
            return result(id, response.path("result"));
        } catch (McpUpstreamException e) {
            long latency = (System.nanoTime() - start) / 1_000_000;
            calls.record(key, server.getSlug(), tool, false, latency, requestBytes, 0,
                    e.code(), e.getMessage(), requestId);
            return error(id, -32603, e.code() + ": " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The servers this caller may reach. A slug that is unknown, disabled or outside the
     * key's allowlist is the same answer: never call it, and say so without listing what
     * exists.
     */
    private List<McpServer> visibleServers(String pathSlug, ClientKey key) {
        if (pathSlug != null) {
            McpServer server = servers.findBySlug(pathSlug).orElseThrow(
                    () -> ApiException.notFound("No MCP server with slug '" + pathSlug + "'.",
                            "mcp_server_not_found"));
            if (!server.isEnabled()) {
                throw new ApiException(403, "permission_error", "mcp_server_disabled",
                        "MCP server '" + pathSlug + "' is disabled.");
            }
            if (!McpPolicy.allows(key.getAllowedMcpServers(), server.getSlug())) {
                throw new ApiException(403, "permission_error", "mcp_server_forbidden",
                        "This key may not use MCP server '" + pathSlug + "'.");
            }
            return List.of(server);
        }
        return servers.findByEnabledTrueOrderBySlugAsc().stream()
                .filter(server -> McpPolicy.allows(key.getAllowedMcpServers(), server.getSlug()))
                .toList();
    }

    private List<JsonNode> toolsFor(McpServer server) {
        long now = System.currentTimeMillis();
        CachedTools cached = toolCache.get(server.getId());
        if (cached != null && now - cached.fetchedAt() < TOOL_TTL_MS) {
            return cached.tools();
        }
        List<JsonNode> tools = upstream.listTools(server, upstream.credential(server));
        toolCache.put(server.getId(), new CachedTools(tools, now));
        return tools;
    }

    /** Called when an admin edits a server, so the next list reflects it immediately. */
    public void invalidate(Long serverId) {
        toolCache.remove(serverId);
    }

    private ObjectNode result(JsonNode id, JsonNode result) {
        ObjectNode out = mapper.createObjectNode();
        out.put("jsonrpc", "2.0");
        if (id == null || id.isNull()) {
            out.putNull("id");
        } else {
            out.set("id", id);
        }
        out.set("result", result == null ? mapper.createObjectNode() : result);
        return out;
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode out = mapper.createObjectNode();
        out.put("jsonrpc", "2.0");
        if (id == null || id.isNull()) {
            out.putNull("id");
        } else {
            out.set("id", id);
        }
        ObjectNode error = out.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return out;
    }

    private Outcome json(JsonNode node) {
        return new Outcome(200, text(node), null);
    }

    private String text(JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,"
                    + "\"message\":\"Gateway could not serialise the response.\"}}";
        }
    }

    private static String newSession() {
        return "mcp-" + UUID.randomUUID();
    }

    private static String version() {
        String version = McpGatewayService.class.getPackage().getImplementationVersion();
        return version == null ? "dev" : version;
    }
}
