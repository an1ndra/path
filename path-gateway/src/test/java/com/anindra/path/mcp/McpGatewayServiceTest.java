package com.anindra.path.mcp;

import com.anindra.path.config.GatewayProperties;
import com.anindra.path.domain.ClientKey;
import com.anindra.path.domain.McpAuthType;
import com.anindra.path.domain.McpServer;
import com.anindra.path.repo.McpCallRepository;
import com.anindra.path.repo.McpServerRepository;
import com.anindra.path.secret.SecretCipher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The MCP endpoint end to end against a fake upstream: the handshake, namespaced discovery,
 * allowlists, credential injection and the error shapes a client will actually see.
 */
class McpGatewayServiceTest {

    private record Received(String path, String method, String authorization, String body) {
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<Received> received = new ArrayList<>();

    private HttpServer upstream;
    private McpServerRepository servers;
    private McpCallRepository callRows;
    private McpServer github;
    private McpServer linear;
    private McpServer broken;
    private McpGatewayService gateway;
    private ClientKey key;

    @BeforeEach
    void start() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", this::handle);
        upstream.start();
        String base = "http://127.0.0.1:" + upstream.getAddress().getPort();

        GatewayProperties props = new GatewayProperties();
        props.setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        SecretCipher cipher = new SecretCipher(props);
        McpUpstreamClient client = new McpUpstreamClient(mapper, cipher, new McpSessionStore());

        github = server(1L, "github", base + "/a", cipher);
        linear = server(2L, "linear", base + "/b", cipher);
        broken = server(3L, "broken", base + "/broken", cipher);

        servers = mock(McpServerRepository.class);
        when(servers.findByEnabledTrueOrderBySlugAsc()).thenReturn(List.of(github, linear, broken));
        when(servers.findBySlug("github")).thenReturn(Optional.of(github));
        when(servers.findBySlug("linear")).thenReturn(Optional.of(linear));
        when(servers.findBySlug("broken")).thenReturn(Optional.of(broken));
        when(servers.findBySlug("nope")).thenReturn(Optional.empty());

        callRows = mock(McpCallRepository.class);
        gateway = new McpGatewayService(servers, client, new McpCallLogger(callRows), mapper);

        key = new ClientKey();
        key.setId(9L);
        key.setName("test-key");
    }

    @AfterEach
    void stop() {
        upstream.stop(0);
    }

    private McpServer server(long id, String slug, String url, SecretCipher cipher) {
        McpServer server = new McpServer(slug, slug, url);
        server.setId(id);
        server.setAuthType(McpAuthType.BEARER);
        server.setCredentialCipher(cipher.encrypt(slug + "-token"));
        return server;
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode request = mapper.readTree(body);
        String method = request.path("method").asText("");
        received.add(new Received(path, method,
                exchange.getRequestHeaders().getFirst("Authorization"), body));

        if (path.equals("/broken")) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
        }
        if (method.equals("notifications/initialized")) {
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
            return;
        }
        ObjectNode out = mapper.createObjectNode();
        out.put("jsonrpc", "2.0");
        out.set("id", request.get("id"));
        switch (method) {
            case "initialize" -> {
                out.putObject("result")
                        .put("protocolVersion", "2025-06-18")
                        .putObject("serverInfo").put("name", path.equals("/a") ? "fake-a" : "fake-b");
                exchange.getResponseHeaders().add("Mcp-Session-Id", "sess" + path);
            }
            case "tools/list" -> {
                ArrayNode tools = out.putObject("result").putArray("tools");
                if (path.equals("/a")) {
                    tools.add(tool("list_issues", "List issues"));
                    tools.add(tool("create_issue", "Create an issue"));
                } else {
                    tools.add(tool("list_issues", "List issues"));
                }
            }
            case "tools/call" -> out.putObject("result")
                    .putArray("content")
                    .addObject().put("type", "text")
                    .put("text", "called " + request.path("params").path("name").asText());
            default -> out.putObject("error").put("code", -32601).put("message", "no such method");
        }
        byte[] bytes = mapper.writeValueAsBytes(out);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private ObjectNode tool(String name, String description) {
        ObjectNode tool = mapper.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);
        tool.putObject("inputSchema").put("type", "object");
        return tool;
    }

    private JsonNode call(String slug, String json) {
        McpGatewayService.Outcome outcome = gateway.handle(slug, key, json, "req-1");
        try {
            return mapper.readTree(outcome.body());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> toolNames(JsonNode response) {
        List<String> names = new ArrayList<>();
        response.path("result").path("tools").forEach(tool -> names.add(tool.path("name").asText()));
        return names;
    }

    private static String rpc(String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\""
                + (params == null ? "" : ",\"params\":" + params) + "}";
    }

    // ------------------------------------------------------------------ tests

    @Test
    void initializeAnswersTheProtocolAndIssuesASession() {
        McpGatewayService.Outcome outcome = gateway.handle(null, key, rpc("initialize", "{}"), "req-1");

        JsonNode body = call(null, rpc("initialize", "{}"));
        assertThat(outcome.status()).isEqualTo(200);
        assertThat(outcome.sessionId()).startsWith("mcp-");
        assertThat(body.path("result").path("protocolVersion").asText()).isEqualTo("2025-06-18");
        assertThat(body.path("result").path("serverInfo").path("name").asText()).isEqualTo("path-gateway");
        assertThat(body.path("result").path("capabilities").path("tools").isObject()).isTrue();
    }

    @Test
    void theAggregateNamespaceToolsPerServerAndSkipABrokenOne() {
        List<String> names = toolNames(call(null, rpc("tools/list", "{}")));

        assertThat(names).containsExactly(
                "github__create_issue", "github__list_issues", "linear__list_issues");
        // The unreachable server must not empty the list.
        assertThat(names).noneMatch(name -> name.startsWith("broken__"));
    }

    @Test
    void aKeysServerAllowlistRemovesTheOthers() {
        key.setAllowedMcpServers("linear");

        assertThat(toolNames(call(null, rpc("tools/list", "{}"))))
                .containsExactly("linear__list_issues");
    }

    @Test
    void aKeysToolAllowlistRemovesTheOthers() {
        key.setAllowedMcpTools("github__list_issues");

        assertThat(toolNames(call(null, rpc("tools/list", "{}"))))
                .containsExactly("github__list_issues");
    }

    @Test
    void aServersOwnAllowlistHidesToolsFromEveryone() {
        github.setToolAllowlist("list_*");

        assertThat(toolNames(call(null, rpc("tools/list", "{}"))))
                .containsExactly("github__list_issues", "linear__list_issues");
    }

    @Test
    void aCallIsRoutedAndCarriesTheStoredCredential() {
        JsonNode body = call(null, rpc("tools/call",
                "{\"name\":\"github__create_issue\",\"arguments\":{\"title\":\"hi\"}}"));

        assertThat(body.path("result").path("content").path(0).path("text").asText())
                .isEqualTo("called create_issue");
        assertThat(received).anySatisfy(entry -> {
            assertThat(entry.path()).isEqualTo("/a");
            assertThat(entry.method()).isEqualTo("tools/call");
            assertThat(entry.authorization()).isEqualTo("Bearer github-token");
        });
        verify(callRows, atLeastOnce()).save(any());
    }

    @Test
    void theSingleServerEndpointTakesBareToolNames() {
        JsonNode body = call("linear", rpc("tools/call",
                "{\"name\":\"list_issues\",\"arguments\":{}}"));

        assertThat(body.path("result").path("content").path(0).path("text").asText())
                .isEqualTo("called list_issues");
        assertThat(received).anySatisfy(entry -> assertThat(entry.path()).isEqualTo("/b"));
    }

    @Test
    void anUnnamespacedToolOnTheAggregateIsRejectedWithTheFix() {
        JsonNode body = call(null, rpc("tools/call", "{\"name\":\"list_issues\"}"));

        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32602);
        assertThat(body.path("error").path("message").asText()).contains("namespaced");
    }

    @Test
    void aKeyWithoutTheServerNeverReachesIt() {
        key.setAllowedMcpServers("linear");

        JsonNode body = call(null, rpc("tools/call", "{\"name\":\"github__create_issue\"}"));

        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32602);
        assertThat(received).noneMatch(entry -> entry.path().equals("/a"));
    }

    @Test
    void anUnknownServerIsNotFound() {
        JsonNode body = call("nope", rpc("tools/list", "{}"));

        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32602);
        assertThat(body.path("error").path("message").asText()).contains("nope");
    }

    @Test
    void aNotificationIsAcceptedWithoutABody() {
        McpGatewayService.Outcome outcome = gateway.handle(null, key,
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", "req-1");

        assertThat(outcome.status()).isEqualTo(202);
        assertThat(outcome.body()).isEmpty();
    }

    @Test
    void unsupportedMethodsSaySo() {
        JsonNode body = call(null, rpc("resources/list", "{}"));

        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32601);
    }

    @Test
    void aBrokenServerFailsOnlyItsOwnCall() {
        JsonNode body = call("broken", rpc("tools/list", "{}"));

        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32603);
        assertThat(body.path("error").path("message").asText()).contains("broken");
    }

    @Test
    void garbageInIsParseErrorNotA500() {
        McpGatewayService.Outcome outcome = gateway.handle(null, key, "not json", "req-1");

        assertThat(outcome.status()).isEqualTo(200);
        assertThat(outcome.body()).contains("-32700");
    }

    @Test
    void batchesAreRefusedExplicitly() {
        McpGatewayService.Outcome outcome = gateway.handle(null, key, "[]", "req-1");

        assertThat(outcome.body()).contains("-32600");
        assertThat(outcome.body()).contains("Batch");
    }
}
