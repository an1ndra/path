package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.AdminToken;
import com.anindra.path.domain.AdminUser;
import com.anindra.path.domain.ClientKey;
import com.anindra.path.domain.DeletedRecord;
import com.anindra.path.domain.IpRule;
import com.anindra.path.domain.McpAuthType;
import com.anindra.path.domain.McpCatalogue;
import com.anindra.path.domain.McpServer;
import com.anindra.path.domain.McpTransport;
import com.anindra.path.domain.ModelAlias;
import com.anindra.path.domain.ModelRoute;
import com.anindra.path.domain.Project;
import com.anindra.path.domain.Provider;
import com.anindra.path.domain.ProviderType;
import com.anindra.path.repo.AdminTokenRepository;
import com.anindra.path.repo.AdminUserRepository;
import com.anindra.path.repo.ClientKeyRepository;
import com.anindra.path.repo.DeletedRecordRepository;
import com.anindra.path.repo.IpRuleRepository;
import com.anindra.path.repo.McpCatalogueRepository;
import com.anindra.path.repo.McpServerRepository;
import com.anindra.path.repo.ModelAliasRepository;
import com.anindra.path.repo.ModelRouteRepository;
import com.anindra.path.repo.ProjectRepository;
import com.anindra.path.repo.ProviderRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The recycle bin. Every admin delete or revoke captures a full snapshot here
 * <em>before</em> the record is removed, in the same transaction for the primary
 * store, so an accidental deletion — from the console, the API, or an agent over
 * the admin MCP — can be restored instead of recreated by hand. Payloads live in
 * the primary table by default, or in the configured backup database (see
 * {@link BackupDbService}); this row is always the registry either way.
 * Credentials inside payloads stay ciphertext (provider/MCP tokens) or hashes
 * (client keys are never stored in plaintext anywhere, admin passwords are
 * PBKDF2), exactly as in the primary tables.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DeletedRecordService {

    private final DeletedRecordRepository deleted;
    private final BackupDbService backupDb;
    private final ProviderRepository providers;
    private final ModelRouteRepository routes;
    private final ClientKeyRepository clientKeys;
    private final AdminTokenRepository tokens;
    private final ProjectRepository projects;
    private final ModelAliasRepository aliases;
    private final IpRuleRepository ipRules;
    private final McpServerRepository mcpServers;
    private final McpCatalogueRepository mcpCatalogue;
    private final AdminUserRepository adminUsers;
    private final ObjectMapper mapper;

    // ---------------------------------------------------------------- capture

    public void captureProvider(Provider p, List<ModelRoute> providerRoutes) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("slug", p.getSlug());
        payload.put("display_name", p.getDisplayName());
        payload.put("type", p.getType().name());
        payload.put("base_url", p.getBaseUrl());
        payload.put("api_version", p.getApiVersion());
        payload.put("project", p.getProject());
        payload.put("location", p.getLocation());
        payload.put("enabled", p.isEnabled());
        payload.put("request_timeout_ms", p.getRequestTimeoutMs());
        payload.put("stream_idle_timeout_ms", p.getStreamIdleTimeoutMs());
        payload.put("api_key_cipher", p.getApiKeyCipher());
        List<Map<String, Object>> routePayloads = new ArrayList<>();
        for (ModelRoute r : providerRoutes) {
            routePayloads.add(routePayload(r, p.getSlug()));
        }
        payload.put("routes", routePayloads);
        capture("provider", String.valueOf(p.getId()), p.getSlug(), payload);
    }

    public void captureRoute(ModelRoute r, String providerSlug) {
        capture("route", String.valueOf(r.getId()),
                r.getPublicModelId() + " (" + r.getUpstreamModelId() + ")", routePayload(r, providerSlug));
    }

    public void captureKey(ClientKey k) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", k.getId());
        payload.put("name", k.getName());
        payload.put("key_prefix", k.getKeyPrefix());
        payload.put("key_suffix", k.getKeySuffix());
        payload.put("revoked_at", k.getRevokedAt() == null ? null : k.getRevokedAt().toString());
        capture("key", String.valueOf(k.getId()), k.getName(), payload);
    }

    public void captureToken(AdminToken t) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", t.getId());
        payload.put("name", t.getName());
        payload.put("token_prefix", t.getTokenPrefix());
        payload.put("token_suffix", t.getTokenSuffix());
        payload.put("scopes", t.getScopes());
        payload.put("role", t.getRole());
        payload.put("expires_at", t.getExpiresAt() == null ? null : t.getExpiresAt().toString());
        capture("token", String.valueOf(t.getId()), t.getName(), payload);
    }

    public void captureProject(Project p) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("slug", p.getSlug());
        payload.put("name", p.getName());
        payload.put("credit_limit_usd", p.getCreditLimitUsd());
        payload.put("daily_limit_usd", p.getDailyLimitUsd());
        payload.put("monthly_limit_usd", p.getMonthlyLimitUsd());
        payload.put("rpm_limit", p.getRpmLimit());
        payload.put("max_concurrent_requests", p.getMaxConcurrentRequests());
        capture("project", String.valueOf(p.getId()), p.getSlug(), payload);
    }

    public void captureAlias(ModelAlias a) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("alias", a.getAlias());
        payload.put("models", a.getModels());
        payload.put("description", a.getDescription());
        capture("alias", a.getAlias(), a.getAlias(), payload);
    }

    public void captureIpRule(IpRule r) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("cidr", r.getCidr());
        payload.put("scope", r.getScope());
        payload.put("action", r.getAction());
        payload.put("note", r.getNote());
        payload.put("enabled", r.isEnabled());
        payload.put("expires_at", r.getExpiresAt() == null ? null : r.getExpiresAt().toString());
        payload.put("created_by", r.getCreatedBy());
        capture("ip_rule", String.valueOf(r.getId()), r.getCidr(), payload);
    }

    public void captureMcpServer(McpServer s) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("slug", s.getSlug());
        payload.put("name", s.getName());
        payload.put("category", s.getCategory());
        payload.put("docs_url", s.getDocsUrl());
        payload.put("url", s.getUrl());
        payload.put("transport", s.getTransport().name());
        payload.put("auth_type", s.getAuthType().name());
        payload.put("auth_header", s.getAuthHeader());
        payload.put("credential_cipher", s.getCredentialCipher());
        payload.put("tool_allowlist", s.getToolAllowlist());
        payload.put("max_response_bytes", s.getMaxResponseBytes());
        payload.put("timeout_ms", s.getTimeoutMs());
        payload.put("enabled", s.isEnabled());
        capture("mcp_server", String.valueOf(s.getId()), s.getSlug(), payload);
    }

    public void captureMcpCatalogue(McpCatalogue c) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("slug", c.getSlug());
        payload.put("name", c.getName());
        payload.put("category", c.getCategory());
        payload.put("docs_url", c.getDocsUrl());
        payload.put("url", c.getUrl());
        payload.put("transport", c.getTransport().name());
        payload.put("auth_type", c.getAuthType().name());
        payload.put("auth_header", c.getAuthHeader());
        payload.put("token_label", c.getTokenLabel());
        payload.put("notes", c.getNotes());
        payload.put("tool_allowlist", c.getToolAllowlist());
        capture("mcp_catalogue", c.getSlug(), c.getSlug(), payload);
    }

    public void captureAdminUser(AdminUser u) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("username", u.getUsername());
        payload.put("password_hash", u.getPasswordHash());
        payload.put("role", u.getRole());
        payload.put("email", u.getEmail());
        payload.put("github_login", u.getGithubLogin());
        payload.put("github_id", u.getGithubId());
        payload.put("enabled", u.isEnabled());
        capture("admin_user", String.valueOf(u.getId()), u.getUsername(), payload);
    }

    private Map<String, Object> routePayload(ModelRoute r, String providerSlug) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("public_model_id", r.getPublicModelId());
        payload.put("provider_slug", providerSlug);
        payload.put("upstream_model_id", r.getUpstreamModelId());
        payload.put("input_price_per_million", r.getInputPricePerMillion());
        payload.put("output_price_per_million", r.getOutputPricePerMillion());
        payload.put("cached_input_price_per_million", r.getCachedInputPricePerMillion());
        payload.put("cache_write_price_per_million", r.getCacheWritePricePerMillion());
        payload.put("priority", r.getPriority());
        payload.put("context_length", r.getContextLength());
        payload.put("supports_streaming", r.isSupportsStreaming());
        payload.put("supports_tools", r.isSupportsTools());
        payload.put("enabled", r.isEnabled());
        payload.put("weight", r.getWeight());
        payload.put("semantic_cache_enabled", r.isSemanticCacheEnabled());
        payload.put("semantic_threshold", r.getSemanticThreshold());
        payload.put("strategy", r.getStrategy());
        payload.put("latency_slo_ms", r.getLatencySloMs());
        payload.put("cache_enabled", r.isCacheEnabled());
        payload.put("cache_ttl_seconds", r.getCacheTtlSeconds());
        payload.put("description", r.getDescription());
        return payload;
    }

    private void capture(String type, String entityId, String label, Map<String, Object> payload) {
        String json;
        try {
            json = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("could not serialise deleted-record snapshot", e);
        }
        String actor = AuditService.currentActor();
        String source = sourceOf();
        Instant now = Instant.now();
        DeletedRecord record = new DeletedRecord();
        record.setEntityType(type);
        record.setEntityId(entityId);
        record.setEntityLabel(label);
        record.setActor(actor);
        record.setSource(source);
        record.setDeletedAt(now);
        if (backupDb.configured()) {
            try {
                long backupId = backupDb.insertArchive(type, entityId, label, json, actor, source, now);
                record.setStorage("backup");
                record.setBackupId(backupId);
                record.setPayload(null);
            } catch (Exception e) {
                // The delete must not become unrecoverable because the backup DB is
                // down: fall back to the primary archive table and say so in the log.
                log.warn("Backup database capture failed for {} {} ({}); storing in primary archive",
                        type, entityId, e.getMessage());
                record.setStorage("primary");
                record.setPayload(json);
            }
        } else {
            record.setStorage("primary");
            record.setPayload(json);
        }
        deleted.save(record);
    }

    private static String sourceOf() {
        try {
            var attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if (attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet) {
                String uri = servlet.getRequest().getRequestURI();
                if (uri != null && uri.contains("/admin/mcp")) {
                    return "mcp";
                }
            }
        } catch (Exception ignored) {
            // outside a request: fall through
        }
        return "api";
    }

    // ------------------------------------------------------------ list / view

    public List<Map<String, Object>> list(String entityType, boolean includeRestored, int limit) {
        int capped = Math.max(1, Math.min(limit <= 0 ? 100 : limit, 500));
        List<DeletedRecord> found;
        if (entityType != null && !entityType.isBlank()) {
            found = includeRestored
                    ? deleted.findByEntityTypeOrderByDeletedAtDesc(entityType)
                    : deleted.findByEntityTypeAndRestoredAtIsNullOrderByDeletedAtDesc(entityType);
        } else {
            found = includeRestored
                    ? deleted.findAllByOrderByDeletedAtDesc()
                    : deleted.findByRestoredAtIsNullOrderByDeletedAtDesc();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (DeletedRecord r : found) {
            if (out.size() >= capped) {
                break;
            }
            out.add(view(r, false));
        }
        return out;
    }

    public Map<String, Object> get(long id) {
        DeletedRecord r = require(id);
        Map<String, Object> out = view(r, true);
        String payload = loadPayload(r);
        try {
            out.put("payload", payload == null ? null : AuditService.sanitise(mapper.readTree(payload)));
        } catch (Exception e) {
            out.put("payload", null);
        }
        return out;
    }

    private Map<String, Object> view(DeletedRecord r, boolean withPayloadBytes) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.getId());
        out.put("entity_type", r.getEntityType());
        out.put("entity_id", r.getEntityId());
        out.put("entity_label", r.getEntityLabel());
        out.put("actor", r.getActor());
        out.put("source", r.getSource());
        out.put("storage", r.getStorage());
        out.put("deleted_at", r.getDeletedAt().toString());
        out.put("restored_at", r.getRestoredAt() == null ? null : r.getRestoredAt().toString());
        out.put("restored_entity_id", r.getRestoredEntityId());
        if (withPayloadBytes) {
            out.put("payload_bytes", r.getPayload() == null ? null : r.getPayload().length());
        }
        return out;
    }

    // ----------------------------------------------------------------- restore

    @Transactional
    public Map<String, Object> restore(long id) {
        DeletedRecord record = require(id);
        if (record.getRestoredAt() != null) {
            throw conflict("already_restored", "This record was already restored at " + record.getRestoredAt() + ".");
        }
        String payload = loadPayload(record);
        if (payload == null) {
            throw new ApiException(503, "api_error", "backup_unavailable",
                    "The snapshot payload is no longer available in the " + record.getStorage() + " store.");
        }
        JsonNode node;
        try {
            node = mapper.readTree(payload);
        } catch (Exception e) {
            throw conflict("restore_failed", "Stored snapshot is not valid JSON.");
        }
        String restoredId;
        int skippedRoutes = 0;
        switch (record.getEntityType()) {
            case "provider" -> {
                Provider created = restoreProvider(node);
                restoredId = String.valueOf(created.getId());
                skippedRoutes = restoreProviderRoutes(node, created.getId());
            }
            case "route" -> restoredId = String.valueOf(restoreRoute(node));
            case "key" -> restoredId = restoreKey(record, node);
            case "token" -> restoredId = restoreToken(record);
            case "project" -> restoredId = String.valueOf(restoreProject(node).getId());
            case "alias" -> restoredId = String.valueOf(restoreAlias(node).getId());
            case "ip_rule" -> restoredId = String.valueOf(restoreIpRule(node).getId());
            case "mcp_server" -> restoredId = String.valueOf(restoreMcpServer(node).getId());
            case "mcp_catalogue" -> restoredId = restoreMcpCatalogue(node).getSlug();
            case "admin_user" -> restoredId = String.valueOf(restoreAdminUser(node).getId());
            default -> throw conflict("restore_unsupported", "Unknown deleted-record type '" + record.getEntityType() + "'.");
        }
        record.setRestoredAt(Instant.now());
        record.setRestoredEntityId(restoredId);
        deleted.save(record);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("restored", true);
        out.put("entity_type", record.getEntityType());
        out.put("entity_id", record.getEntityId());
        out.put("restored_entity_id", restoredId);
        if (skippedRoutes > 0) {
            out.put("skipped_routes", skippedRoutes);
        }
        return out;
    }

    @Transactional
    public Map<String, Object> purge(long id) {
        DeletedRecord record = require(id);
        Map<String, Object> before = view(record, false);
        if ("backup".equals(record.getStorage()) && record.getBackupId() != null) {
            try {
                backupDb.deleteArchive(record.getBackupId());
            } catch (Exception e) {
                log.warn("Could not purge backup archive row {}: {}", record.getBackupId(), e.getMessage());
            }
        }
        deleted.delete(record);
        return before;
    }

    private Provider restoreProvider(JsonNode node) {
        String slug = text(node, "slug");
        if (providers.findBySlug(slug).isPresent()) {
            throw conflict("provider_exists", "A provider with slug '" + slug + "' already exists; restore would clash.");
        }
        Provider p = new Provider();
        p.setSlug(slug);
        p.setDisplayName(textOr(node, "display_name", slug));
        p.setType(ProviderType.valueOf(textOr(node, "type", "OPENAI")));
        p.setBaseUrl(text(node, "base_url"));
        p.setApiVersion(textOrNull(node, "api_version"));
        p.setProject(textOrNull(node, "project"));
        p.setLocation(textOrNull(node, "location"));
        p.setEnabled(boolOr(node, "enabled", true));
        p.setRequestTimeoutMs(intOrNull(node, "request_timeout_ms"));
        p.setStreamIdleTimeoutMs(intOrNull(node, "stream_idle_timeout_ms"));
        p.setApiKeyCipher(textOrNull(node, "api_key_cipher"));
        return providers.save(p);
    }

    private int restoreProviderRoutes(JsonNode providerNode, Long providerId) {
        int skipped = 0;
        JsonNode rs = providerNode.path("routes");
        if (rs.isArray()) {
            for (JsonNode rn : rs) {
                try {
                    createRouteFrom(rn, providerId);
                } catch (ApiException e) {
                    skipped++;
                }
            }
        }
        return skipped;
    }

    private ModelRoute restoreRoute(JsonNode node) {
        String slug = textOrNull(node, "provider_slug");
        Provider provider = slug == null ? null : providers.findBySlug(slug).orElse(null);
        if (provider == null) {
            throw conflict("provider_missing",
                    "The route's provider (" + slug + ") no longer exists. Restore the provider first.");
        }
        return createRouteFrom(node, provider.getId());
    }

    private ModelRoute createRouteFrom(JsonNode node, Long providerId) {
        String pub = text(node, "public_model_id");
        String upstream = text(node, "upstream_model_id");
        if (routes.findByPublicModelIdAndProviderIdAndUpstreamModelId(pub, providerId, upstream).isPresent()) {
            throw conflict("route_exists", "That public model / provider / upstream route already exists.");
        }
        ModelRoute r = new ModelRoute(pub, providerId, upstream,
                decimal(node, "input_price_per_million"), decimal(node, "output_price_per_million"),
                intOr(node, "priority", 10));
        r.setCachedInputPricePerMillion(decimal(node, "cached_input_price_per_million"));
        r.setCacheWritePricePerMillion(decimal(node, "cache_write_price_per_million"));
        r.setContextLength(intOrNull(node, "context_length"));
        r.setSupportsStreaming(boolOr(node, "supports_streaming", true));
        r.setSupportsTools(boolOr(node, "supports_tools", true));
        r.setEnabled(boolOr(node, "enabled", true));
        r.setWeight(intOr(node, "weight", 100));
        r.setSemanticCacheEnabled(boolOr(node, "semantic_cache_enabled", false));
        BigDecimal threshold = decimal(node, "semantic_threshold");
        if (threshold != null) {
            r.setSemanticThreshold(threshold);
        }
        String strategy = textOrNull(node, "strategy");
        if (strategy != null && !strategy.isBlank()) {
            r.setStrategy(strategy);
        }
        r.setLatencySloMs(intOrNull(node, "latency_slo_ms"));
        r.setCacheEnabled(boolOr(node, "cache_enabled", false));
        r.setCacheTtlSeconds(intOr(node, "cache_ttl_seconds", 3600));
        r.setDescription(textOrNull(node, "description"));
        return routes.save(r);
    }

    private String restoreKey(DeletedRecord record, JsonNode node) {
        long keyId = parseId(record.getEntityId());
        ClientKey key = clientKeys.findById(keyId).orElseThrow(() ->
                conflict("restore_failed", "The revoked key row no longer exists."));
        if (key.getRevokedAt() == null && key.isEnabled()) {
            throw conflict("not_revoked", "This key is not revoked; there is nothing to restore.");
        }
        key.setRevokedAt(null);
        key.setEnabled(true);
        clientKeys.save(key);
        return String.valueOf(keyId);
    }

    private String restoreToken(DeletedRecord record) {
        long tokenId = parseId(record.getEntityId());
        AdminToken token = tokens.findById(tokenId).orElseThrow(() ->
                conflict("restore_failed", "The revoked token row no longer exists."));
        if (token.isEnabled()) {
            throw conflict("not_revoked", "This token is not revoked; there is nothing to restore.");
        }
        token.setEnabled(true);
        tokens.save(token);
        return String.valueOf(tokenId);
    }

    private Project restoreProject(JsonNode node) {
        String slug = text(node, "slug");
        if (projects.findBySlug(slug).isPresent()) {
            throw conflict("project_exists", "A project with slug '" + slug + "' already exists.");
        }
        Project p = new Project(slug, textOr(node, "name", slug));
        p.setCreditLimitUsd(decimal(node, "credit_limit_usd"));
        p.setDailyLimitUsd(decimal(node, "daily_limit_usd"));
        p.setMonthlyLimitUsd(decimal(node, "monthly_limit_usd"));
        p.setRpmLimit(intOrNull(node, "rpm_limit"));
        p.setMaxConcurrentRequests(intOrNull(node, "max_concurrent_requests"));
        return projects.save(p);
    }

    private ModelAlias restoreAlias(JsonNode node) {
        String alias = text(node, "alias");
        if (aliases.findByAlias(alias).isPresent()) {
            throw conflict("alias_exists", "An alias named '" + alias + "' already exists.");
        }
        ModelAlias a = new ModelAlias();
        a.setAlias(alias);
        a.setModels(textOr(node, "models", ""));
        a.setDescription(textOrNull(node, "description"));
        return aliases.save(a);
    }

    private IpRule restoreIpRule(JsonNode node) {
        IpRule r = new IpRule();
        r.setCidr(text(node, "cidr"));
        r.setScope(textOr(node, "scope", "all"));
        r.setAction(textOr(node, "action", "deny"));
        r.setNote(textOrNull(node, "note"));
        r.setEnabled(boolOr(node, "enabled", true));
        r.setExpiresAt(instant(node, "expires_at"));
        r.setCreatedBy(textOrNull(node, "created_by"));
        return ipRules.save(r);
    }

    private McpServer restoreMcpServer(JsonNode node) {
        String slug = text(node, "slug");
        if (mcpServers.findBySlug(slug).isPresent()) {
            throw conflict("mcp_server_exists", "An MCP server with slug '" + slug + "' already exists.");
        }
        McpServer s = new McpServer();
        s.setSlug(slug);
        s.setName(textOr(node, "name", slug));
        s.setCategory(textOrNull(node, "category"));
        s.setDocsUrl(textOrNull(node, "docs_url"));
        s.setUrl(text(node, "url"));
        s.setTransport(enumVal(node, "transport", McpTransport.class, McpTransport.STREAMABLE_HTTP));
        s.setAuthType(enumVal(node, "auth_type", McpAuthType.class, McpAuthType.NONE));
        s.setAuthHeader(textOrNull(node, "auth_header"));
        s.setCredentialCipher(textOrNull(node, "credential_cipher"));
        s.setToolAllowlist(textOrNull(node, "tool_allowlist"));
        s.setMaxResponseBytes(intOrNull(node, "max_response_bytes"));
        s.setTimeoutMs(intOrNull(node, "timeout_ms"));
        s.setEnabled(boolOr(node, "enabled", true));
        return mcpServers.save(s);
    }

    private McpCatalogue restoreMcpCatalogue(JsonNode node) {
        String slug = text(node, "slug");
        if (mcpCatalogue.findBySlug(slug).isPresent()) {
            throw conflict("mcp_catalogue_exists", "A catalogue entry with slug '" + slug + "' already exists.");
        }
        McpCatalogue c = new McpCatalogue();
        c.setSlug(slug);
        c.setName(textOr(node, "name", slug));
        c.setCategory(textOrNull(node, "category"));
        c.setDocsUrl(textOrNull(node, "docs_url"));
        c.setUrl(text(node, "url"));
        c.setTransport(enumVal(node, "transport", McpTransport.class, McpTransport.STREAMABLE_HTTP));
        c.setAuthType(enumVal(node, "auth_type", McpAuthType.class, McpAuthType.BEARER));
        c.setAuthHeader(textOrNull(node, "auth_header"));
        c.setTokenLabel(textOrNull(node, "token_label"));
        c.setNotes(textOrNull(node, "notes"));
        c.setToolAllowlist(textOrNull(node, "tool_allowlist"));
        return mcpCatalogue.save(c);
    }

    private AdminUser restoreAdminUser(JsonNode node) {
        String username = text(node, "username");
        if (adminUsers.findByUsernameIgnoreCase(username).isPresent()) {
            throw conflict("user_exists", "A user named '" + username + "' already exists.");
        }
        String githubLogin = textOrNull(node, "github_login");
        if (githubLogin != null && adminUsers.findByGithubLoginIgnoreCase(githubLogin).isPresent()) {
            throw conflict("user_exists", "A user with GitHub login '" + githubLogin + "' already exists.");
        }
        AdminUser u = new AdminUser();
        u.setUsername(username);
        u.setPasswordHash(textOrNull(node, "password_hash"));
        u.setRole(textOr(node, "role", "viewer"));
        u.setEmail(textOrNull(node, "email"));
        u.setGithubLogin(githubLogin);
        u.setGithubId(textOrNull(node, "github_id"));
        u.setEnabled(boolOr(node, "enabled", true));
        return adminUsers.save(u);
    }

    // ----------------------------------------------------------------- helpers

    private DeletedRecord require(long id) {
        return deleted.findById(id).orElseThrow(() ->
                ApiException.notFound("No deleted record with id " + id, "deleted_record_not_found"));
    }

    private String loadPayload(DeletedRecord record) {
        if ("backup".equals(record.getStorage())) {
            if (record.getBackupId() == null) {
                return null;
            }
            return backupDb.loadPayload(record.getBackupId());
        }
        return record.getPayload();
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(409, "invalid_request_error", code, message);
    }

    private static long parseId(String entityId) {
        try {
            return Long.parseLong(entityId);
        } catch (Exception e) {
            throw conflict("restore_failed", "Stored entity id '" + entityId + "' is not numeric.");
        }
    }

    private static String text(JsonNode node, String field) {
        String v = textOrNull(node, field);
        if (v == null) {
            throw conflict("restore_failed", "Stored snapshot is missing '" + field + "'.");
        }
        return v;
    }

    private static String textOr(JsonNode node, String field, String fallback) {
        String v = textOrNull(node, field);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asText(null);
    }

    private static boolean boolOr(JsonNode node, String field, boolean fallback) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? fallback : v.asBoolean(fallback);
    }

    private static Integer intOrNull(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isNumber() ? v.asInt() : null;
    }

    private static int intOr(JsonNode node, String field, int fallback) {
        Integer v = intOrNull(node, field);
        return v == null ? fallback : v;
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        try {
            return v.isNumber() ? v.decimalValue() : new BigDecimal(v.asText());
        } catch (Exception e) {
            return null;
        }
    }

    private static Instant instant(JsonNode node, String field) {
        String v = textOrNull(node, field);
        if (v == null) {
            return null;
        }
        try {
            return Instant.parse(v);
        } catch (Exception e) {
            return null;
        }
    }

    private static <E extends Enum<E>> E enumVal(JsonNode node, String field, Class<E> type, E fallback) {
        String v = textOrNull(node, field);
        if (v == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, v);
        } catch (Exception e) {
            return fallback;
        }
    }
}
