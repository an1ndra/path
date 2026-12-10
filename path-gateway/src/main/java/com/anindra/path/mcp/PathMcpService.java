package com.anindra.path.mcp;

import com.anindra.path.admin.AdminReportingService;
import com.anindra.path.admin.AdminService;
import com.anindra.path.admin.DeletedRecordService;
import com.anindra.path.admin.AuditService;
import com.anindra.path.admin.McpAdminService;
import com.anindra.path.admin.ModelSyncService;
import com.anindra.path.admin.ProviderModelsService;
import com.anindra.path.admin.ProviderProbeService;
import com.anindra.path.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Path itself as an MCP server: the admin API as tools, so an operator's agent can inspect
 * and configure this gateway over MCP instead of curl.
 *
 * <p>Deliberately separate from {@link McpGatewayService}: that one proxies other people's
 * servers for client keys. This one serves this gateway's own administration and is
 * authenticated by the admin token/session, because its tools can create providers, mint
 * client keys and rotate MCP credentials. Read-only tokens see and call only the read
 * tools; deletes demand an explicit {@code confirm: true}; every mutation lands in the
 * audit trail through the same {@link AuditService} the REST endpoints use.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PathMcpService {

    record Tool(String name, String description, boolean write, ObjectNode schema) {
    }

    private final AdminService admin;
    private final AdminReportingService reporting;
    private final ProviderProbeService probes;
    private final ProviderModelsService providerModels;
    private final McpAdminService mcpAdmin;
    private final ModelSyncService modelSync;
    private final DeletedRecordService deletedRecords;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public McpGatewayService.Outcome handle(String raw, boolean canWrite, String requestId) {
        JsonNode request;
        try {
            request = mapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
        } catch (Exception e) {
            return json(error(null, -32700, "Parse error: the body is not JSON."));
        }
        if (request == null || request.isMissingNode() || request.isNull() || request.isArray()) {
            return json(error(null, -32600, "Invalid Request."));
        }
        if (!"2.0".equals(request.path("jsonrpc").asText())) {
            return json(error(request.get("id"), -32600, "jsonrpc must be \"2.0\"."));
        }
        String method = request.path("method").asText("");
        JsonNode id = request.has("id") ? request.get("id") : null;
        if (method.isBlank()) {
            return json(error(id, -32600, "Missing method."));
        }
        if (method.startsWith("notifications/")) {
            return new McpGatewayService.Outcome(202, "", null);
        }
        try {
            return switch (method) {
                case "initialize" -> new McpGatewayService.Outcome(200,
                        textOf(result(id, initializeResult())), "path-" + UUID.randomUUID());
                case "ping" -> json(result(id, mapper.createObjectNode()));
                case "tools/list" -> json(result(id, listTools(canWrite)));
                case "tools/call" -> json(callTool(request.path("params"), canWrite, id, requestId));
                default -> json(error(id, -32601, "Method not supported by this server: " + method));
            };
        } catch (Exception e) {
            log.warn("Path MCP {} failed: {}", method, e.getMessage());
            return json(error(id, -32603, "Internal error: " + e.getClass().getSimpleName()));
        }
    }

    // ------------------------------------------------------------------ tools

    private JsonNode listTools(boolean canWrite) {
        ObjectNode result = mapper.createObjectNode();
        ArrayNode tools = result.putArray("tools");
        for (Tool tool : TOOLS) {
            if (tool.write() && !canWrite) {
                continue;
            }
            ObjectNode entry = tools.addObject();
            entry.put("name", tool.name());
            entry.put("description", tool.description());
            entry.set("inputSchema", tool.schema());
        }
        return result;
    }

    private JsonNode callTool(JsonNode params, boolean canWrite, JsonNode id, String requestId) {
        String name = params.path("name").asText("");
        JsonNode args = params.path("arguments");
        if (args.isMissingNode() || args.isNull()) {
            args = mapper.createObjectNode();
        }
        Tool tool = TOOLS.stream().filter(t -> t.name().equals(name)).findFirst().orElse(null);
        if (tool == null) {
            return error(id, -32602, "Unknown tool '" + name + "'. Call tools/list.");
        }
        if (tool.write() && !canWrite) {
            return toolError(id, "This admin token is read-only; '" + name + "' needs write scope.");
        }
        try {
            Object value = dispatch(tool, args);
            audit(tool, args, value);
            return toolResult(id, value);
        } catch (ApiException e) {
            return toolError(id, e.code() + ": " + e.getMessage());
        } catch (IllegalArgumentException e) {
            return toolError(id, "Invalid arguments: " + e.getMessage());
        } catch (Exception e) {
            log.warn("Path MCP tool {} failed: {}", name, e.getMessage());
            return toolError(id, "Internal error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Object dispatch(Tool tool, JsonNode args) {
        return switch (tool.name()) {
            case "path__stats" -> reporting.stats(text(args, "window", "24h"), null, null);
            case "path__usage" -> reporting.usage(
                    longOrNull(args, "keyId"), longOrNull(args, "projectId"),
                    textOrNull(args, "endUser"), text(args, "window", "24h"),
                    intOr(args, "limit", 100), 0);
            case "path__list_providers" -> admin.listProviders();
            case "path__probe_provider" -> probes.probe(requiredId(args, "providerId"));
            case "path__provider_models" -> providerModels.list(requiredId(args, "providerId"));
            case "path__list_routes" -> admin.listRoutes(textOrNull(args, "model"));
            case "path__list_keys" -> admin.listKeys(longOrNull(args, "projectId"));
            case "path__list_mcp_servers" -> mcpAdmin.list();
            case "path__list_mcp_catalogue" -> mcpAdmin.catalogue();
            case "path__list_mcp_tools" -> mcpAdmin.tools();
            case "path__probe_mcp_server" -> mcpAdmin.probe(requiredId(args, "id"));
            case "path__list_recycle_bin" -> deletedRecords.list(
                    textOrNull(args, "entity_type"), false, intOr(args, "limit", 100));
            case "path__create_provider" -> admin.createProvider(convert(args, AdminService.ProviderInput.class));
            case "path__update_provider" -> admin.updateProvider(requiredId(args, "id"),
                    convert(without(args, "id"), AdminService.ProviderInput.class));
            case "path__delete_provider" -> {
                requireConfirm(args);
                admin.deleteProvider(requiredId(args, "id"));
                yield Map.of("deleted", true, "id", requiredId(args, "id"));
            }
            case "path__create_route" -> admin.createRoute(convert(args, AdminService.RouteInput.class));
            case "path__update_route" -> admin.updateRoute(requiredId(args, "id"),
                    convert(without(args, "id"), AdminService.RouteInput.class));
            case "path__delete_route" -> {
                requireConfirm(args);
                admin.deleteRoute(requiredId(args, "id"));
                yield Map.of("deleted", true, "id", requiredId(args, "id"));
            }
            case "path__create_key" -> admin.createKey(convert(args, AdminService.KeyInput.class));
            case "path__topup_key" -> admin.topUpKey(requiredId(args, "id"),
                    args.path("amount_usd").isNumber()
                            ? args.path("amount_usd").decimalValue()
                            : new BigDecimal(args.path("amount_usd").asText("0")));
            case "path__revoke_key" -> {
                requireConfirm(args);
                yield admin.revokeKey(requiredId(args, "id"));
            }
            case "path__install_mcp_server" -> mcpAdmin.create(convert(args, McpAdminService.ServerInput.class));
            case "path__rotate_mcp_token" -> mcpAdmin.rotate(requiredId(args, "id"), args.path("token").asText(null));
            case "path__delete_mcp_server" -> {
                requireConfirm(args);
                mcpAdmin.delete(requiredId(args, "id"));
                yield Map.of("deleted", true, "id", requiredId(args, "id"));
            }
            case "path__sync_models" -> modelSync.sync();
            case "path__restore_deleted" -> {
                requireConfirm(args);
                yield deletedRecords.restore(requiredId(args, "id"));
            }
            default -> throw new IllegalArgumentException("Unknown tool " + tool.name());
        };
    }

    private void audit(Tool tool, JsonNode args, Object value) {
        if (!tool.write()) {
            return;
        }
        String target = args.hasNonNull("id") ? args.path("id").asText()
                : args.hasNonNull("slug") ? args.path("slug").asText()
                : args.hasNonNull("name") ? args.path("name").asText() : tool.name();
        audit.record("mcp." + tool.name(), target, args);
    }

    // ---------------------------------------------------------------- helpers

    private JsonNode initializeResult() {
        ObjectNode result = mapper.createObjectNode();
        result.put("protocolVersion", McpUpstreamClient.PROTOCOL_VERSION);
        result.putObject("capabilities").putObject("tools").put("listChanged", false);
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", "path-admin");
        info.put("version", version());
        return result;
    }

    private JsonNode toolResult(JsonNode id, Object value) {
        ObjectNode result = mapper.createObjectNode();
        JsonNode structured = mapper.valueToTree(value);
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text").put("text", textOf(structured));
        if (structured.isObject() || structured.isArray()) {
            result.set("structuredContent", structured);
        }
        return result(id, result);
    }

    private JsonNode toolError(JsonNode id, String message) {
        ObjectNode result = mapper.createObjectNode();
        result.putArray("content").addObject().put("type", "text").put("text", message);
        result.put("isError", true);
        return result(id, result);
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
        ObjectNode err = out.putObject("error");
        err.put("code", code);
        err.put("message", message);
        return out;
    }

    private McpGatewayService.Outcome json(JsonNode node) {
        return new McpGatewayService.Outcome(200, textOf(node), null);
    }

    private String textOf(JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":\"encode failed\"}}";
        }
    }

    private <T> T convert(JsonNode args, Class<T> type) {
        return mapper.convertValue(args, type);
    }

    private JsonNode without(JsonNode args, String field) {
        if (!args.isObject()) {
            return args;
        }
        ObjectNode copy = ((ObjectNode) args).deepCopy();
        copy.remove(field);
        return copy;
    }

    private static void requireConfirm(JsonNode args) {
        if (!args.path("confirm").asBoolean(false)) {
            throw new IllegalArgumentException("confirm:true is required for destructive tools.");
        }
    }

    private static long requiredId(JsonNode args, String field) {
        JsonNode value = args.path(field);
        if (value.isMissingNode() || value.isNull() || !value.isNumber()) {
            throw new IllegalArgumentException(field + " (number) is required.");
        }
        return value.asLong();
    }

    private static Long longOrNull(JsonNode args, String field) {
        JsonNode value = args.path(field);
        return value.isNumber() ? value.asLong() : null;
    }

    private static int intOr(JsonNode args, String field, int fallback) {
        JsonNode value = args.path(field);
        return value.isNumber() ? value.asInt() : fallback;
    }

    private static String text(JsonNode args, String field, String fallback) {
        String value = args.path(field).asText(null);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String textOrNull(JsonNode args, String field) {
        String value = args.path(field).asText(null);
        return value == null || value.isBlank() ? null : value;
    }

    private static String version() {
        String v = PathMcpService.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    // ------------------------------------------------------------- definitions

    private static final List<Tool> TOOLS = buildTools();

    private static List<Tool> buildTools() {
        List<Tool> tools = new ArrayList<>();
        tools.add(new Tool("path__stats", "Aggregate gateway stats for a window (requests, spend, cache, latency, by model/provider).",
                false, schema(Map.of("window", "string"), List.of())));
        tools.add(new Tool("path__usage", "Recent usage rows for a window, optionally filtered by key or end user.",
                false, schema(Map.of("window", "string", "limit", "integer", "keyId", "integer", "endUser", "string"), List.of())));
        tools.add(new Tool("path__list_providers", "List configured upstream providers (credentials shown only as a hint).",
                false, schema(Map.of(), List.of())));
        tools.add(new Tool("path__probe_provider", "Probe one provider's /models endpoint: reachability, latency, model count.",
                false, schema(Map.of("providerId", "integer"), List.of("providerId"))));
        tools.add(new Tool("path__provider_models", "List one provider's live models from its own /models endpoint, read-only.",
                false, schema(Map.of("providerId", "integer"), List.of("providerId"))));
        tools.add(new Tool("path__list_routes", "List model routes, optionally filtered by public model id.",
                false, schema(Map.of("model", "string"), List.of())));
        tools.add(new Tool("path__list_keys", "List client keys (masked; plaintext is never returned here).",
                false, schema(Map.of("projectId", "integer"), List.of())));
        tools.add(new Tool("path__list_mcp_servers", "List MCP servers connected to this gateway.",
                false, schema(Map.of(), List.of())));
        tools.add(new Tool("path__list_mcp_catalogue", "List the installable MCP catalogue templates and whether each is installed.",
                false, schema(Map.of(), List.of())));
        tools.add(new Tool("path__list_mcp_tools", "List every tool of every enabled MCP server, with whether the server's allowlist exposes it.",
                false, schema(Map.of(), List.of())));
        tools.add(new Tool("path__probe_mcp_server", "Probe one connected MCP server: initialise it and list the tools its token can reach.",
                false, schema(Map.of("id", "integer"), List.of("id"))));
        tools.add(new Tool("path__list_recycle_bin", "List the recycle bin: records deleted or revoked through the admin API, awaiting restore. Optional entity_type filter (provider, route, key, token, project, alias, ip_rule, mcp_server, mcp_catalogue, admin_user).",
                false, schema(Map.of("entity_type", "string", "limit", "integer"), List.of())));
        tools.add(new Tool("path__create_provider", "Create a provider. Fields mirror POST /admin/providers (slug, display_name, type, base_url, api_key, ...).",
                true, schema(Map.of("slug", "string", "display_name", "string", "type", "string", "base_url", "string", "api_key", "string"), List.of("slug", "base_url"))));
        tools.add(new Tool("path__update_provider", "Update a provider by id. Blank fields keep stored values; api_key rotates the credential.",
                true, schema(Map.of("id", "integer", "display_name", "string", "base_url", "string", "api_key", "string", "enabled", "boolean"), List.of("id"))));
        tools.add(new Tool("path__delete_provider", "Delete a provider and its routes. Requires confirm:true.",
                true, schema(Map.of("id", "integer", "confirm", "boolean"), List.of("id", "confirm"))));
        tools.add(new Tool("path__create_route", "Create a model route (public_model_id, provider_id, upstream_model_id, prices, priority).",
                true, schema(Map.of("public_model_id", "string", "provider_id", "integer", "upstream_model_id", "string", "input_price_per_million", "number", "output_price_per_million", "number", "priority", "integer"), List.of("public_model_id", "provider_id", "upstream_model_id"))));
        tools.add(new Tool("path__update_route", "Update a route by id.",
                true, schema(Map.of("id", "integer", "public_model_id", "string", "upstream_model_id", "string", "provider_id", "integer", "enabled", "boolean"), List.of("id"))));
        tools.add(new Tool("path__delete_route", "Delete one route. Requires confirm:true.",
                true, schema(Map.of("id", "integer", "confirm", "boolean"), List.of("id", "confirm"))));
        tools.add(new Tool("path__create_key", "Create a client key. The plaintext secret is returned once in this result — store it immediately.",
                true, schema(Map.of("name", "string", "credit_limit_usd", "number", "rpm_limit", "integer", "allowed_models", "string", "allowed_mcp_servers", "string", "allowed_mcp_tools", "string"), List.of("name"))));
        tools.add(new Tool("path__topup_key", "Add credit to a client key (amount_usd).",
                true, schema(Map.of("id", "integer", "amount_usd", "number"), List.of("id", "amount_usd"))));
        tools.add(new Tool("path__revoke_key", "Revoke a client key permanently. Requires confirm:true.",
                true, schema(Map.of("id", "integer", "confirm", "boolean"), List.of("id", "confirm"))));
        tools.add(new Tool("path__install_mcp_server", "Install an MCP server from the catalogue (catalogue_slug + token) or by URL (slug, url, auth_type). A blank token installs it disabled.",
                true, schema(Map.of("catalogue_slug", "string", "slug", "string", "name", "string", "url", "string", "auth_type", "string", "token", "string", "tool_allowlist", "string", "enabled", "boolean"), List.of())));
        tools.add(new Tool("path__rotate_mcp_token", "Replace an MCP server's stored vendor token.",
                true, schema(Map.of("id", "integer", "token", "string"), List.of("id", "token"))));
        tools.add(new Tool("path__delete_mcp_server", "Remove a connected MCP server and its credential. Requires confirm:true.",
                true, schema(Map.of("id", "integer", "confirm", "boolean"), List.of("id", "confirm"))));
        tools.add(new Tool("path__sync_models", "Import every provider's model list as routes (unknown models land disabled at 0.00 until priced).",
                true, schema(Map.of(), List.of())));
        tools.add(new Tool("path__restore_deleted", "Restore a deleted or revoked record from the recycle bin by its deleted-record id. Providers come back with their routes. Requires confirm:true.",
                true, schema(Map.of("id", "integer", "confirm", "boolean"), List.of("id", "confirm"))));
        return List.copyOf(tools);
    }

    private static ObjectNode schema(Map<String, String> properties, List<String> required) {
        // Built with a throwaway mapper only for literal construction below via Jackson nodes.
        com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
        ObjectNode schema = m.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        Map<String, String> sorted = new TreeMap<>(properties);
        sorted.forEach((name, type) -> props.putObject(name).put("type", type));
        if (!required.isEmpty()) {
            ArrayNode req = schema.putArray("required");
            required.forEach(req::add);
        }
        schema.put("additionalProperties", true);
        return schema;
    }
}
