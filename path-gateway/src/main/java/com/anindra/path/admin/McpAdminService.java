package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.McpAuthType;
import com.anindra.path.domain.McpServer;
import com.anindra.path.domain.McpTransport;
import com.anindra.path.mcp.McpCatalogueEntry;
import com.anindra.path.mcp.McpCatalogueService;
import com.anindra.path.mcp.McpGatewayService;
import com.anindra.path.mcp.McpUpstreamClient;
import com.anindra.path.repo.McpCallRepository;
import com.anindra.path.repo.McpCatalogueRepository;
import com.anindra.path.repo.McpServerRepository;
import com.anindra.path.secret.SecretCipher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The admin side of the MCP gateway: a catalogue of known servers, the ones this
 * installation connected, their credentials, and the calls made through them.
 *
 * <p>Credential handling is deliberately identical to provider keys: AES-GCM at rest, a
 * hint of the last four characters in every listing, and no response that ever echoes the
 * value. Rotating is its own endpoint so it is easy to find in the audit trail.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class McpAdminService {

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ServerInput(String catalogueSlug,
                              String slug, String name, String category, String docsUrl,
                              String url, String transport, String authType, String authHeader,
                              String token, String toolAllowlist, Integer maxResponseBytes,
                              Integer timeoutMs, Boolean enabled) {
    }

    private final McpServerRepository servers;
    private final McpCallRepository calls;
    private final McpCatalogueService catalogue;
    private final McpUpstreamClient upstream;
    private final McpGatewayService gateway;
    private final SecretCipher cipher;
    private final ObjectMapper mapper;
    private final DeletedRecordService deletedRecords;
    private final McpCatalogueRepository catalogueRows;

    // ------------------------------------------------------------- catalogue

    // ------------------------------------------------------------- catalogue

    /** The catalogue with an {@code installed} flag, for the console's install grid. */
    public List<Map<String, Object>> catalogue() {
        List<String> installed = servers.findAllByOrderBySlugAsc().stream()
                .map(McpServer::getSlug).toList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (McpCatalogueEntry entry : catalogue.entries()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("slug", entry.slug());
            row.put("name", entry.name());
            row.put("category", entry.category());
            row.put("docs", entry.docs());
            row.put("url", entry.url());
            row.put("transport", entry.transport().name().toLowerCase());
            row.put("auth_type", entry.auth().name().toLowerCase());
            row.put("auth_header", entry.header());
            row.put("token_label", entry.tokenLabel());
            row.put("notes", entry.notes());
            row.put("tool_allowlist", entry.toolAllowlist());
            row.put("installed", installed.contains(entry.slug()));
            out.add(row);
        }
        return out;
    }

    /** Adds a template to the database catalogue; the console's grid picks it up at once. */
    public Map<String, Object> createCatalogue(McpCatalogueService.Input in) {
        return catalogueView(catalogue.create(in));
    }

    public Map<String, Object> updateCatalogue(String slug, McpCatalogueService.Input in) {
        return catalogueView(catalogue.update(slug, in));
    }

    public void deleteCatalogue(String slug) {
        catalogueRows.findBySlug(slug).ifPresent(deletedRecords::captureMcpCatalogue);
        catalogue.delete(slug);
    }

    private Map<String, Object> catalogueView(McpCatalogueEntry entry) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("slug", entry.slug());
        row.put("name", entry.name());
        row.put("category", entry.category());
        row.put("docs", entry.docs());
        row.put("url", entry.url());
        row.put("transport", entry.transport().name().toLowerCase());
        row.put("auth_type", entry.auth().name().toLowerCase());
        row.put("auth_header", entry.header());
        row.put("token_label", entry.tokenLabel());
        row.put("notes", entry.notes());
        row.put("tool_allowlist", entry.toolAllowlist());
        row.put("installed", servers.findBySlug(entry.slug()).isPresent());
        return row;
    }

    // --------------------------------------------------------------- servers

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        servers.findAllByOrderBySlugAsc().forEach(s -> out.add(view(s)));
        return out;
    }

    @Transactional
    public Map<String, Object> create(ServerInput in) {
        McpCatalogueEntry entry = null;
        if (in.catalogueSlug() != null && !in.catalogueSlug().isBlank()) {
            entry = catalogue.find(in.catalogueSlug().trim()).orElseThrow(() ->
                    ApiException.badRequest("Unknown catalogue entry '" + in.catalogueSlug() + "'.",
                            "catalogue_slug"));
        }
        String slug = pick(in.slug(), entry == null ? null : entry.slug());
        if (slug == null || slug.isBlank()) {
            throw ApiException.badRequest("slug is required (or catalogue_slug).", "slug");
        }
        slug = slug.trim().toLowerCase(Locale.ROOT);
        if (!slug.matches("[a-z0-9][a-z0-9-]{0,63}")) {
            throw ApiException.badRequest(
                    "slug must be lower-case letters, digits and dashes (it prefixes every tool).",
                    "slug");
        }
        if (servers.findBySlug(slug).isPresent()) {
            throw new ApiException(409, "invalid_request_error", "mcp_server_exists",
                    "An MCP server with slug '" + slug + "' already exists.");
        }

        McpServer server = new McpServer();
        server.setSlug(slug);
        server.setName(pick(in.name(), entry == null ? null : entry.name(), slug));
        server.setCategory(pick(in.category(), entry == null ? null : entry.category()));
        server.setDocsUrl(pick(in.docsUrl(), entry == null ? null : entry.docs()));
        server.setUrl(requireUrl(pick(in.url(), entry == null ? null : entry.url()),
                entry == null ? null : entry.url()));
        server.setTransport(parseTransport(pick(in.transport(),
                entry == null ? null : entry.transport().name())));
        server.setAuthType(parseAuth(pick(in.authType(),
                entry == null ? null : entry.auth().name())));
        server.setAuthHeader(pick(in.authHeader(), entry == null ? null : entry.header()));
        server.setToolAllowlist(pick(in.toolAllowlist(), entry == null ? null : entry.toolAllowlist()));
        server.setMaxResponseBytes(in.maxResponseBytes());
        server.setTimeoutMs(in.timeoutMs());
        server.setEnabled(in.enabled() == null || in.enabled());
        if (in.token() != null && !in.token().isBlank()) {
            server.setCredentialCipher(cipher.encrypt(in.token().trim()));
        } else if (server.getAuthType() != McpAuthType.NONE && server.isEnabled()) {
            // A disabled server may be installed ahead of its token — the catalogue can be
            // connected in one pass and credentials filled in later — but an enabled one
            // without a credential would only fail every call.
            throw ApiException.badRequest(
                    "A token is required for authType " + server.getAuthType().name().toLowerCase()
                            + " on an enabled server (or install it disabled and rotate later).",
                    "token");
        }
        servers.save(server);
        gateway.invalidate(server.getId());
        return view(server);
    }

    @Transactional
    public Map<String, Object> update(Long id, ServerInput in) {
        McpServer server = require(id);
        if (in.name() != null && !in.name().isBlank()) {
            server.setName(in.name().trim());
        }
        if (in.category() != null) {
            server.setCategory(blankToNull(in.category()));
        }
        if (in.docsUrl() != null) {
            server.setDocsUrl(blankToNull(in.docsUrl()));
        }
        if (in.url() != null && !in.url().isBlank()) {
            server.setUrl(requireUrl(in.url(), server.getUrl()));
        }
        if (in.transport() != null && !in.transport().isBlank()) {
            server.setTransport(parseTransport(in.transport()));
        }
        if (in.authType() != null && !in.authType().isBlank()) {
            server.setAuthType(parseAuth(in.authType()));
        }
        if (in.authHeader() != null) {
            server.setAuthHeader(blankToNull(in.authHeader()));
        }
        if (in.toolAllowlist() != null) {
            server.setToolAllowlist(blankToNull(in.toolAllowlist()));
        }
        if (in.maxResponseBytes() != null) {
            server.setMaxResponseBytes(in.maxResponseBytes());
        }
        if (in.timeoutMs() != null) {
            server.setTimeoutMs(in.timeoutMs());
        }
        if (in.enabled() != null) {
            server.setEnabled(in.enabled());
        }
        if (in.token() != null) {
            server.setCredentialCipher(in.token().isBlank() ? null : cipher.encrypt(in.token().trim()));
        }
        server.setUpdatedAt(Instant.now());
        servers.save(server);
        gateway.invalidate(server.getId());
        return view(server);
    }

    @Transactional
    public void delete(Long id) {
        McpServer server = require(id);
        deletedRecords.captureMcpServer(server);
        servers.deleteById(id);
        gateway.invalidate(id);
    }

    @Transactional
    public Map<String, Object> rotate(Long id, String token) {
        McpServer server = require(id);
        if (token == null || token.isBlank()) {
            throw ApiException.badRequest("token is required.", "token");
        }
        server.setCredentialCipher(cipher.encrypt(token.trim()));
        server.setUpdatedAt(Instant.now());
        servers.save(server);
        gateway.invalidate(id);
        return view(server);
    }

    /** Live check: initialise, list tools, report what the token can actually reach. */
    public Map<String, Object> probe(Long id) {
        McpServer server = require(id);
        McpUpstreamClient.Probe probe;
        try {
            probe = upstream.probe(server, upstream.credential(server));
        } catch (Exception e) {
            probe = new McpUpstreamClient.Probe(false, 502, 0, 0,
                    e.getClass().getSimpleName() + ": " + e.getMessage(), null, List.of());
        }
        gateway.invalidate(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("server", server.getSlug());
        out.put("ok", probe.ok());
        out.put("status", probe.status());
        out.put("latency_ms", probe.latencyMs());
        out.put("tool_count", probe.toolCount());
        out.put("server_name", probe.serverName());
        out.put("tools", probe.tools());
        if (probe.error() != null) {
            out.put("error", probe.error());
        }
        return out;
    }

    /** Every tool of every enabled server, with whether the server's own allowlist exposes it. */
    public List<Map<String, Object>> tools() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (McpServer server : servers.findByEnabledTrueOrderBySlugAsc()) {
            List<JsonNode> tools;
            try {
                tools = upstream.listTools(server, upstream.credential(server));
            } catch (Exception e) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("server", server.getSlug());
                row.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
                out.add(row);
                continue;
            }
            for (JsonNode tool : tools) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("server", server.getSlug());
                row.put("name", tool.path("name").asText(""));
                row.put("qualified", server.getSlug() + "__" + tool.path("name").asText(""));
                row.put("description", abbreviate(tool.path("description").asText(""), 300));
                row.put("exposed", com.anindra.path.mcp.McpPolicy.allows(
                        server.getToolAllowlist(), tool.path("name").asText("")));
                out.add(row);
            }
        }
        return out;
    }

    public Map<String, Object> callRows(String server, int limit, int page) {
        int size = Math.max(1, Math.min(limit, 500));
        PageRequest request = PageRequest.of(Math.max(0, page), size);
        var rows = server == null || server.isBlank()
                ? calls.findAllByOrderByCreatedAtDesc(request)
                : calls.findByServerSlugOrderByCreatedAtDesc(server, request);
        List<Map<String, Object>> data = new ArrayList<>();
        for (var row : rows) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("at", row.getCreatedAt().toString());
            view.put("key_name", row.getKeyName());
            view.put("server", row.getServerSlug());
            view.put("tool", row.getTool());
            view.put("ok", row.isOk());
            view.put("latency_ms", row.getLatencyMs());
            view.put("request_bytes", row.getRequestBytes());
            view.put("response_bytes", row.getResponseBytes());
            view.put("error_code", row.getErrorCode());
            view.put("error_message", row.getErrorMessage());
            view.put("request_id", row.getRequestId());
            data.add(view);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", data.size());
        out.put("page", page);
        out.put("limit", size);
        out.put("data", data);
        return out;
    }

    /**
     * Windowed analytics for the console charts: totals, a zero-filled bucketed series, and
     * per-server / per-tool breakdowns. Bucketed in Java over one bounded read, exactly like
     * the usage series in {@code AdminReportingService}, so H2 and Postgres agree.
     */
    public Map<String, Object> stats(String window, String server) {
        java.time.Duration parsed = com.anindra.path.api.Durations.cap(
                com.anindra.path.api.Durations.parse(window, java.time.Duration.ofHours(24)),
                java.time.Duration.ofDays(90));
        if (parsed.isZero() || parsed.isNegative()) {
            throw ApiException.badRequest("window must be positive.", "window");
        }
        long width = bucketWidthSeconds(parsed);
        long nowSeconds = Instant.now().getEpochSecond();
        long end = (nowSeconds / width + 1) * width;
        int points = (int) Math.min(500, Math.max(1, (parsed.getSeconds() + width - 1) / width));
        long start = end - (long) points * width;

        List<com.anindra.path.domain.McpCall> rows = server == null || server.isBlank()
                ? calls.findByCreatedAtGreaterThanEqualOrderByCreatedAtAsc(
                        Instant.ofEpochSecond(start))
                : calls.findByServerSlugAndCreatedAtGreaterThanEqualOrderByCreatedAtAsc(
                        server, Instant.ofEpochSecond(start));

        long[] requests = new long[points];
        long[] failures = new long[points];
        List<List<Long>> latencies = new ArrayList<>(points);
        for (int i = 0; i < points; i++) {
            latencies.add(new ArrayList<>());
        }
        long ok = 0;
        long requestBytes = 0;
        long responseBytes = 0;
        Map<String, long[]> byServer = new java.util.TreeMap<>();
        Map<String, long[]> byTool = new java.util.LinkedHashMap<>();

        for (var row : rows) {
            int index = (int) ((row.getCreatedAt().getEpochSecond() - start) / width);
            if (index < 0 || index >= points) {
                continue;
            }
            requests[index]++;
            if (row.isOk()) {
                ok++;
                if (row.getLatencyMs() != null) {
                    latencies.get(index).add(row.getLatencyMs().longValue());
                }
            } else {
                failures[index]++;
            }
            if (row.getRequestBytes() != null) {
                requestBytes += row.getRequestBytes();
            }
            if (row.getResponseBytes() != null) {
                responseBytes += row.getResponseBytes();
            }
            long[] serverCounts = byServer.computeIfAbsent(row.getServerSlug(), k -> new long[2]);
            serverCounts[0]++;
            if (!row.isOk()) {
                serverCounts[1]++;
            }
            String toolKey = (row.getServerSlug() == null ? "?" : row.getServerSlug()) + "__"
                    + (row.getTool() == null ? "?" : row.getTool());
            long[] toolCounts = byTool.computeIfAbsent(toolKey, k -> new long[2]);
            toolCounts[0]++;
            if (!row.isOk()) {
                toolCounts[1]++;
            }
        }

        long total = rows.size();
        List<Map<String, Object>> series = new ArrayList<>(points);
        List<Long> allLatencies = new ArrayList<>();
        for (int i = 0; i < points; i++) {
            List<Long> bucket = latencies.get(i);
            bucket.sort(null);
            allLatencies.addAll(bucket);
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("from", Instant.ofEpochSecond(start + (long) i * width).toString());
            point.put("requests", requests[i]);
            point.put("failures", failures[i]);
            point.put("p95_latency_ms", percentile(bucket, 0.95));
            series.add(point);
        }
        allLatencies.sort(null);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("window", window == null || window.isBlank() ? "24h" : window);
        out.put("bucket_seconds", width);
        out.put("requests", total);
        out.put("ok", ok);
        out.put("errors", total - ok);
        out.put("error_rate", total == 0 ? 0 : (double) (total - ok) / total);
        out.put("p50_latency_ms", percentile(allLatencies, 0.5));
        out.put("p95_latency_ms", percentile(allLatencies, 0.95));
        out.put("request_bytes", requestBytes);
        out.put("response_bytes", responseBytes);
        out.put("series", series);

        List<Map<String, Object>> serverRows = new ArrayList<>();
        byServer.forEach((slug, counts) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("server", slug);
            row.put("requests", counts[0]);
            row.put("errors", counts[1]);
            serverRows.add(row);
        });
        serverRows.sort((a, b) -> Long.compare((Long) b.get("requests"), (Long) a.get("requests")));
        out.put("by_server", serverRows);

        List<Map<String, Object>> toolRows = new ArrayList<>();
        byTool.forEach((tool, counts) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tool", tool);
            row.put("requests", counts[0]);
            row.put("errors", counts[1]);
            toolRows.add(row);
        });
        toolRows.sort((a, b) -> Long.compare((Long) b.get("requests"), (Long) a.get("requests")));
        out.put("by_tool", toolRows.subList(0, Math.min(10, toolRows.size())));
        return out;
    }

    /** Roughly two dozen bars for any window: 24h by the hour, weeks by the eighth day. */
    private static long bucketWidthSeconds(java.time.Duration window) {
        long seconds = window.getSeconds();
        if (seconds <= 26 * 3600L) {
            return 3600L;
        }
        if (seconds <= 4 * 86400L) {
            return 3 * 3600L;
        }
        if (seconds <= 14 * 86400L) {
            return 6 * 3600L;
        }
        return 86400L;
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int index = (int) Math.min(sorted.size() - 1, Math.ceil(p * sorted.size()) - 1);
        return sorted.get(Math.max(0, index));
    }

    // ---------------------------------------------------------------- helpers

    private McpServer require(Long id) {
        return servers.findById(id).orElseThrow(() ->
                ApiException.notFound("No MCP server with id " + id, "mcp_server_not_found"));
    }

    private Map<String, Object> view(McpServer server) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", server.getId());
        view.put("slug", server.getSlug());
        view.put("name", server.getName());
        view.put("category", server.getCategory());
        view.put("docs_url", server.getDocsUrl());
        view.put("url", server.getUrl());
        view.put("transport", server.getTransport().name().toLowerCase());
        view.put("auth_type", server.getAuthType().name().toLowerCase());
        view.put("auth_header", server.getAuthHeader());
        view.put("credential_configured",
                server.getCredentialCipher() != null && !server.getCredentialCipher().isBlank());
        view.put("credential_hint", hint(server));
        view.put("tool_allowlist", server.getToolAllowlist());
        view.put("max_response_bytes", server.getMaxResponseBytes());
        view.put("timeout_ms", server.getTimeoutMs());
        view.put("enabled", server.isEnabled());
        view.put("tool_endpoint", "/mcp/" + server.getSlug());
        view.put("created_at", server.getCreatedAt().toString());
        view.put("updated_at", server.getUpdatedAt() == null ? null : server.getUpdatedAt().toString());
        return view;
    }

    /** Last four characters only, and never at the cost of failing the listing. */
    private String hint(McpServer server) {
        try {
            String token = upstream.credential(server);
            if (token == null) {
                return null;
            }
            return token.length() <= 8 ? "****" : "****" + token.substring(token.length() - 4);
        } catch (Exception e) {
            log.warn("Cannot read the credential for MCP server {}: {}", server.getSlug(), e.getMessage());
            return null;
        }
    }

    /**
     * https anywhere, http only on loopback. A plaintext token to a remote host is a
     * credential leak, and link-local/metadata addresses are never a legitimate MCP server.
     */
    private static String requireUrl(String url, String previous) {
        if (url == null || url.isBlank()) {
            throw ApiException.badRequest("url is required.", "url");
        }
        String trimmed = url.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (Exception e) {
            throw ApiException.badRequest("url is not a valid URI.", "url");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw ApiException.badRequest("url must start with https:// (http:// only on loopback).", "url");
        }
        boolean loopback = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1")
                || host.equals("[::1]");
        if (scheme.equals("http") && !loopback) {
            throw ApiException.badRequest(
                    "url must use https; http is accepted only for a loopback address.", "url");
        }
        if (host.equals("169.254.169.254") || host.startsWith("169.254.") || host.startsWith("fe80:")) {
            throw ApiException.badRequest("url points at a link-local address.", "url");
        }
        return trimmed.endsWith("/") && trimmed.length() > 8
                ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private static McpTransport parseTransport(String raw) {
        if (raw == null || raw.isBlank()) {
            return McpTransport.STREAMABLE_HTTP;
        }
        try {
            return McpTransport.valueOf(raw.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("transport must be streamable_http or sse.", "transport");
        }
    }

    private static McpAuthType parseAuth(String raw) {
        if (raw == null || raw.isBlank()) {
            return McpAuthType.BEARER;
        }
        try {
            return McpAuthType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("auth_type must be none, bearer or header.", "auth_type");
        }
    }

    /** First non-blank value, so a catalogue entry fills whatever the admin left out. */
    private static String pick(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String abbreviate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }
}
