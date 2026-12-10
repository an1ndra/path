package com.anindra.path.mcp;

import com.anindra.path.admin.AdminReportingService;
import com.anindra.path.admin.AdminService;
import com.anindra.path.admin.AuditService;
import com.anindra.path.admin.McpAdminService;
import com.anindra.path.admin.ModelSyncService;
import com.anindra.path.admin.ProviderModelsService;
import com.anindra.path.admin.ProviderProbeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Path-as-MCP-server: the tool catalogue, the read/write scope split, confirm-before-delete,
 * and dispatch into the same admin services the REST API uses.
 */
class PathMcpServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private AdminService admin;
    private McpAdminService mcpAdmin;
    private AuditService audit;
    private PathMcpService service;

    @BeforeEach
    void setUp() {
        admin = mock(AdminService.class);
        mcpAdmin = mock(McpAdminService.class);
        audit = mock(AuditService.class);
        AdminReportingService reporting = mock(AdminReportingService.class);
        when(reporting.stats(any(), eq(null), eq(null)))
                .thenReturn(Map.of("requests", 3));
        service = new PathMcpService(admin, reporting, mock(ProviderProbeService.class),
                mock(ProviderModelsService.class), mcpAdmin, mock(ModelSyncService.class),
                mock(com.anindra.path.admin.DeletedRecordService.class), audit, mapper);
    }

    private JsonNode call(String raw, boolean canWrite) {
        McpGatewayService.Outcome outcome = service.handle(raw, canWrite, "req-1");
        try {
            return mapper.readTree(outcome.body());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String rpc(String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\""
                + (params == null ? "" : ",\"params\":" + params) + "}";
    }

    private List<String> toolNames(JsonNode response) {
        List<String> names = new java.util.ArrayList<>();
        response.path("result").path("tools").forEach(t -> names.add(t.path("name").asText()));
        return names;
    }

    @Test
    void initializeAnswersAsPathAdmin() {
        JsonNode body = call(rpc("initialize", "{}"), true);

        assertThat(body.path("result").path("serverInfo").path("name").asText()).isEqualTo("path-admin");
        assertThat(body.path("result").path("protocolVersion").asText()).isEqualTo("2025-06-18");
    }

    @Test
    void readOnlyTokensSeeOnlyReadTools() {
        List<String> names = toolNames(call(rpc("tools/list", "{}"), false));

        assertThat(names).contains("path__stats", "path__list_providers", "path__list_mcp_catalogue");
        assertThat(names).noneMatch(n -> n.contains("create") || n.contains("delete") || n.contains("rotate"));
    }

    @Test
    void writeTokensSeeEverything() {
        List<String> names = toolNames(call(rpc("tools/list", "{}"), true));

        assertThat(names).contains("path__create_provider", "path__create_key",
                "path__install_mcp_server", "path__sync_models", "path__delete_route");
    }

    @Test
    void aWriteToolRefusesAReadOnlyToken() {
        JsonNode body = call(rpc("tools/call",
                "{\"name\":\"path__create_key\",\"arguments\":{\"name\":\"x\"}}"), false);

        assertThat(body.path("result").path("isError").asBoolean()).isTrue();
        assertThat(body.path("result").path("content").path(0).path("text").asText())
                .contains("read-only");
        verify(admin, never()).createKey(any());
    }

    @Test
    void createProviderDispatchesSnakeCaseToTheRecord() {
        when(admin.createProvider(any())).thenAnswer(invocation -> {
            AdminService.ProviderInput in = invocation.getArgument(0);
            assertThat(in.slug()).isEqualTo("acme");
            assertThat(in.baseUrl()).isEqualTo("https://api.acme.example/v1");
            assertThat(in.apiKey()).isEqualTo("sk-acme");
            return Map.of("id", 9, "slug", "acme");
        });

        JsonNode body = call(rpc("tools/call",
                "{\"name\":\"path__create_provider\",\"arguments\":{"
                        + "\"slug\":\"acme\",\"display_name\":\"Acme\",\"type\":\"openai\","
                        + "\"base_url\":\"https://api.acme.example/v1\",\"api_key\":\"sk-acme\"}}"), true);

        assertThat(body.path("result").path("structuredContent").path("slug").asText()).isEqualTo("acme");
        verify(audit).record(eq("mcp.path__create_provider"), eq("acme"), any());
    }

    @Test
    void deletesRequireConfirm() {
        JsonNode refused = call(rpc("tools/call",
                "{\"name\":\"path__delete_provider\",\"arguments\":{\"id\":9}}"), true);

        assertThat(refused.path("result").path("isError").asBoolean()).isTrue();
        assertThat(refused.path("result").path("content").path(0).path("text").asText())
                .contains("confirm");
        verify(admin, never()).deleteProvider(any());

        JsonNode ok = call(rpc("tools/call",
                "{\"name\":\"path__delete_provider\",\"arguments\":{\"id\":9,\"confirm\":true}}"), true);
        assertThat(ok.path("result").path("structuredContent").path("deleted").asBoolean()).isTrue();
        verify(admin).deleteProvider(9L);
    }

    @Test
    void statsPassesTheWindowThrough() {
        JsonNode body = call(rpc("tools/call",
                "{\"name\":\"path__stats\",\"arguments\":{\"window\":\"7d\"}}"), false);

        assertThat(body.path("result").path("structuredContent").path("requests").asInt()).isEqualTo(3);
    }

    @Test
    void installMcpServerDispatches() {
        when(mcpAdmin.create(any())).thenReturn(Map.of("slug", "github", "enabled", false));

        JsonNode body = call(rpc("tools/call",
                "{\"name\":\"path__install_mcp_server\",\"arguments\":{"
                        + "\"catalogue_slug\":\"github\",\"enabled\":false}}"), true);

        assertThat(body.path("result").path("structuredContent").path("slug").asText()).isEqualTo("github");
        verify(audit).record(eq("mcp.path__install_mcp_server"), eq("path__install_mcp_server"), any());
    }

    @Test
    void unknownToolIsAnErrorNotACrash() {
        JsonNode body = call(rpc("tools/call", "{\"name\":\"path__nope\",\"arguments\":{}}"), true);

        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32602);
    }

    @Test
    void createKeyReturnsThePlaintextOnce() {
        when(admin.createKey(any())).thenReturn(Map.of("id", 4, "key", "sk-gw-once"));

        JsonNode body = call(rpc("tools/call",
                "{\"name\":\"path__create_key\",\"arguments\":{\"name\":\"agent-1\"}}"), true);

        assertThat(body.path("result").path("structuredContent").path("key").asText()).isEqualTo("sk-gw-once");
        // Audited with the arguments (no secret in them), never the returned plaintext.
        verify(audit).record(eq("mcp.path__create_key"), eq("agent-1"), any());
    }

    @Test
    void topupParsesTheAmount() {
        when(admin.topUpKey(eq(7L), org.mockito.ArgumentMatchers.argThat(
                amount -> amount != null && amount.compareTo(new BigDecimal("2.50")) == 0)))
                .thenReturn(Map.of("id", 7));

        JsonNode body = call(rpc("tools/call",
                "{\"name\":\"path__topup_key\",\"arguments\":{\"id\":7,\"amount_usd\":2.50}}"), true);

        assertThat(body.path("result").path("structuredContent").path("id").asInt()).isEqualTo(7);
    }
}
