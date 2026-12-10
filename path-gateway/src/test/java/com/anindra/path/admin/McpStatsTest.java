package com.anindra.path.admin;

import com.anindra.path.config.GatewayProperties;
import com.anindra.path.domain.McpCall;
import com.anindra.path.mcp.McpCatalogueService;
import com.anindra.path.mcp.McpGatewayService;
import com.anindra.path.mcp.McpSessionStore;
import com.anindra.path.mcp.McpUpstreamClient;
import com.anindra.path.repo.McpCallRepository;
import com.anindra.path.repo.McpCatalogueRepository;
import com.anindra.path.repo.McpServerRepository;
import com.anindra.path.secret.SecretCipher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The analytics behind the console charts. Rows are placed relative to now so the bucket
 * alignment (which is anchored on the current hour) cannot flake.
 */
class McpStatsTest {

    private McpCall call(String server, String tool, boolean ok, long latencyMs, Instant at) {
        McpCall row = new McpCall();
        row.setServerSlug(server);
        row.setTool(tool);
        row.setOk(ok);
        row.setLatencyMs((int) latencyMs);
        row.setCreatedAt(at);
        row.setRequestBytes(10);
        row.setResponseBytes(20);
        return row;
    }

    @SuppressWarnings("unchecked")
    @Test
    void aggregatesTotalsSeriesAndBreakdowns() {
        Instant now = Instant.now();
        McpCallRepository calls = mock(McpCallRepository.class);
        when(calls.findByCreatedAtGreaterThanEqualOrderByCreatedAtAsc(any())).thenReturn(List.of(
                call("github", "echo", true, 100, now.minusSeconds(30 * 60)),
                call("github", "echo", false, 0, now.minusSeconds(31 * 60)),
                call("linear", "list_issues", true, 300, now.minusSeconds(2 * 3600))));

        GatewayProperties props = new GatewayProperties();
        props.setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        SecretCipher cipher = new SecretCipher(props);
        ObjectMapper mapper = new ObjectMapper();
        McpCatalogueRepository catalogueRepo = mock(McpCatalogueRepository.class);
        when(catalogueRepo.existsBySlug(any())).thenReturn(true);
        when(catalogueRepo.findAllByOrderByNameAsc())
                .thenReturn(List.of());
        McpAdminService admin = new McpAdminService(mock(McpServerRepository.class), calls,
                new McpCatalogueService(catalogueRepo, mapper),
                new McpUpstreamClient(mapper, cipher, new McpSessionStore()),
                mock(McpGatewayService.class), cipher, mapper,
                mock(DeletedRecordService.class), catalogueRepo);

        Map<String, Object> stats = admin.stats("24h", null);

        assertThat(stats.get("requests")).isEqualTo(3L);
        assertThat(stats.get("ok")).isEqualTo(2L);
        assertThat(stats.get("errors")).isEqualTo(1L);
        assertThat(stats.get("bucket_seconds")).isEqualTo(3600L);
        assertThat((Long) stats.get("request_bytes")).isEqualTo(30L);
        assertThat((Long) stats.get("response_bytes")).isEqualTo(60L);

        List<Map<String, Object>> series = (List<Map<String, Object>>) stats.get("series");
        assertThat(series).hasSize(24);
        assertThat(series.stream().mapToLong(p -> (Long) p.get("requests")).sum()).isEqualTo(3L);
        assertThat(series.stream().mapToLong(p -> (Long) p.get("failures")).sum()).isEqualTo(1L);
        // Every bucket is present and zero-filled, including the newest.
        assertThat(series.get(23).get("from")).isNotNull();

        List<Map<String, Object>> byServer = (List<Map<String, Object>>) stats.get("by_server");
        assertThat(byServer).hasSize(2);
        assertThat(byServer.get(0).get("server")).isEqualTo("github");
        assertThat(byServer.get(0).get("requests")).isEqualTo(2L);
        assertThat(byServer.get(0).get("errors")).isEqualTo(1L);

        List<Map<String, Object>> byTool = (List<Map<String, Object>>) stats.get("by_tool");
        assertThat(byTool.get(0).get("tool")).isEqualTo("github__echo");
        assertThat(byTool.get(0).get("requests")).isEqualTo(2L);
    }

    @Test
    void emptyWindowIsZeroesNotErrors() {
        GatewayProperties props = new GatewayProperties();
        props.setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        SecretCipher cipher = new SecretCipher(props);
        ObjectMapper mapper = new ObjectMapper();
        McpCallRepository calls = mock(McpCallRepository.class);
        when(calls.findByServerSlugAndCreatedAtGreaterThanEqualOrderByCreatedAtAsc(any(), any()))
                .thenReturn(List.of());
        McpCatalogueRepository catalogueRepo = mock(McpCatalogueRepository.class);
        when(catalogueRepo.existsBySlug(any())).thenReturn(true);
        when(catalogueRepo.findAllByOrderByNameAsc()).thenReturn(List.of());
        McpAdminService admin = new McpAdminService(mock(McpServerRepository.class), calls,
                new McpCatalogueService(catalogueRepo, mapper),
                new McpUpstreamClient(mapper, cipher, new McpSessionStore()),
                mock(McpGatewayService.class), cipher, mapper,
                mock(DeletedRecordService.class), catalogueRepo);

        Map<String, Object> stats = admin.stats("3d", "github");

        assertThat(stats.get("requests")).isEqualTo(0L);
        assertThat(stats.get("error_rate")).isEqualTo(0.0);
        assertThat((List<?>) stats.get("series")).hasSize(24);
        assertThat((List<?>) stats.get("by_server")).isEmpty();
    }
}
