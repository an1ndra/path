package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.ClientKey;
import com.anindra.path.domain.ModelRoute;
import com.anindra.path.domain.Provider;
import com.anindra.path.domain.ProviderType;
import com.anindra.path.gateway.ApiKeyService;
import com.anindra.path.gateway.ProviderCredentials;
import com.anindra.path.gateway.ProviderCircuitBreaker;
import com.anindra.path.gateway.UsageService;
import com.anindra.path.repo.BackupDbSettingsRepository;
import com.anindra.path.repo.BackupStorageSettingsRepository;
import com.anindra.path.repo.ClientKeyRepository;
import com.anindra.path.repo.MailSettingsRepository;
import com.anindra.path.repo.ModelRouteRepository;
import com.anindra.path.repo.ProviderRepository;
import com.anindra.path.secret.SecretCipher;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class AdminService {

    private final com.anindra.path.gateway.RoutingMetrics routingMetrics;

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ProviderInput(String slug, @JsonAlias("displayName") String displayName, String type,
                                @JsonAlias("baseUrl") String baseUrl, @JsonAlias("apiKey") String apiKey,
                                @JsonAlias("apiVersion") String apiVersion,
                                @JsonAlias("project") String project,
                                @JsonAlias("location") String location,
                                @JsonAlias("requestTimeoutMs") Integer requestTimeoutMs,
                                @JsonAlias("streamIdleTimeoutMs") Integer streamIdleTimeoutMs,
                                Boolean enabled) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record RouteInput(@JsonAlias("publicModelId") String publicModelId,
                             @JsonAlias("providerId") Long providerId,
                             @JsonAlias("upstreamModelId") String upstreamModelId,
                             @JsonAlias("inputPricePerMillion") BigDecimal inputPricePerMillion,
                             @JsonAlias("outputPricePerMillion") BigDecimal outputPricePerMillion,
                             @JsonAlias("cachedInputPricePerMillion") BigDecimal cachedInputPricePerMillion,
                             @JsonAlias("cacheWritePricePerMillion") BigDecimal cacheWritePricePerMillion,
                             Integer priority,
                             Integer weight,
                             @JsonAlias("cacheEnabled") Boolean cacheEnabled,
                             @JsonAlias("cacheTtlSeconds") Integer cacheTtlSeconds,
                             @JsonAlias("semanticCacheEnabled") Boolean semanticCacheEnabled,
                             @JsonAlias("semanticThreshold") java.math.BigDecimal semanticThreshold,
                             @JsonAlias("contextLength") Integer contextLength,
                             @JsonAlias("supportsStreaming") Boolean supportsStreaming,
                             @JsonAlias("supportsTools") Boolean supportsTools,
                             String strategy,
                             @JsonAlias("latencySloMs") Integer latencySloMs,
                             Boolean enabled, String description) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record KeyInput(String name, @JsonAlias("creditLimitUsd") BigDecimal creditLimitUsd,
                           @JsonAlias("dailyLimitUsd") BigDecimal dailyLimitUsd,
                           @JsonAlias("monthlyLimitUsd") BigDecimal monthlyLimitUsd,
                           @JsonAlias("endUserDailyLimitUsd") BigDecimal endUserDailyLimitUsd,
                           @JsonAlias("maxOutputTokens") Integer maxOutputTokens,
                           @JsonAlias("rpmLimit") Integer rpmLimit,
                           @JsonAlias("maxConcurrentRequests") Integer maxConcurrentRequests,
                           @JsonAlias("allowedModels") String allowedModels,
                           @JsonAlias("allowedMcpServers") String allowedMcpServers,
                           @JsonAlias("allowedMcpTools") String allowedMcpTools,
                           @JsonAlias("allowedIps") String allowedIps,
                           @JsonAlias("projectId") Long projectId,
                           Boolean enabled) {
    }

    private final ProviderRepository providers;
    private final ModelRouteRepository routes;
    private final ClientKeyRepository clientKeys;
    private final SecretCipher cipher;
    private final ProviderCredentials credentials;
    private final ApiKeyService apiKeys;
    private final UsageService usage;
    private final ProviderCircuitBreaker breaker;
    private final DeletedRecordService deletedRecords;
    private final MailSettingsRepository mailSettings;
    private final BackupDbSettingsRepository backupDbSettings;
    private final BackupStorageSettingsRepository backupStorageSettings;

    // -------------------------------------------------------------- providers

    public List<Map<String, Object>> listProviders() {
        List<Map<String, Object>> out = new ArrayList<>();
        providers.findAllByOrderBySlugAsc().forEach(p -> out.add(providerView(p)));
        return out;
    }

    @Transactional
    public Map<String, Object> createProvider(ProviderInput in) {
        if (in.slug() == null || in.slug().isBlank()) {
            throw ApiException.badRequest("slug is required", "slug");
        }
        if (providers.findBySlug(in.slug()).isPresent()) {
            throw new ApiException(409, "invalid_request_error", "provider_exists",
                    "A provider with slug '" + in.slug() + "' already exists.");
        }
        Provider p = new Provider();
        p.setSlug(in.slug().trim().toLowerCase());
        p.setDisplayName(in.displayName() == null || in.displayName().isBlank()
                ? in.slug().trim() : in.displayName().trim());
        p.setType(parseType(in.type()));
        p.setProject(blankToNull(in.project()));
        p.setLocation(blankToNull(in.location()));
        p.setBaseUrl(vertexBaseUrl(p, in.baseUrl()));
        p.setApiVersion(in.apiVersion() == null || in.apiVersion().isBlank() ? null : in.apiVersion().trim());
        p.setEnabled(in.enabled() == null || in.enabled());
        p.setRequestTimeoutMs(in.requestTimeoutMs());
        p.setStreamIdleTimeoutMs(in.streamIdleTimeoutMs());
        if (in.apiKey() != null && !in.apiKey().isBlank()) {
            p.setApiKeyCipher(cipher.encrypt(in.apiKey().trim()));
        }
        providers.save(p);
        return providerView(p);
    }

    @Transactional
    public Map<String, Object> updateProvider(Long id, ProviderInput in) {
        Provider p = providers.findById(id)
                .orElseThrow(() -> ApiException.notFound("No provider with id " + id, "provider_not_found"));
        if (in.displayName() != null && !in.displayName().isBlank()) {
            p.setDisplayName(in.displayName().trim());
        }
        if (in.type() != null && !in.type().isBlank()) {
            p.setType(parseType(in.type()));
        }
        if (in.baseUrl() != null && !in.baseUrl().isBlank()) {
            p.setBaseUrl(requireBaseUrl(in.baseUrl()));
        }
        if (in.project() != null) {
            p.setProject(blankToNull(in.project()));
        }
        if (in.location() != null) {
            p.setLocation(blankToNull(in.location()));
        }
        if (in.apiVersion() != null) {
            // Blank clears it: the provider goes back to the plain OpenAI shape.
            p.setApiVersion(in.apiVersion().isBlank() ? null : in.apiVersion().trim());
        }
        if (in.enabled() != null) {
            p.setEnabled(in.enabled());
        }
        if (in.requestTimeoutMs() != null) {
            p.setRequestTimeoutMs(in.requestTimeoutMs());
        }
        if (in.streamIdleTimeoutMs() != null) {
            p.setStreamIdleTimeoutMs(in.streamIdleTimeoutMs());
        }
        if (in.apiKey() != null) {
            p.setApiKeyCipher(in.apiKey().isBlank() ? null : cipher.encrypt(in.apiKey().trim()));
        }
        providers.save(p);
        return providerView(p);
    }

    @Transactional
    public void deleteProvider(Long id) {
        Provider provider = providers.findById(id)
                .orElseThrow(() -> ApiException.notFound("No provider with id " + id, "provider_not_found"));
        deletedRecords.captureProvider(provider, routes.findByProviderId(id));
        routes.deleteByProviderId(id);
        providers.deleteById(id);
    }

    private Map<String, Object> providerView(Provider p) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", p.getId());
        view.put("slug", p.getSlug());
        view.put("display_name", p.getDisplayName());
        view.put("type", p.getType().name());
        view.put("base_url", p.getBaseUrl());
        view.put("api_version", p.getApiVersion());
        view.put("project", p.getProject());
        view.put("location", p.getLocation());
        view.put("enabled", p.isEnabled());
        view.put("credential_source", credentials.source(p));
        view.put("credential_configured", credentials.apiKey(p) != null);
        view.put("credential_hint", credentials.hint(p));
        view.put("request_timeout_ms", p.getRequestTimeoutMs());
        view.put("stream_idle_timeout_ms", p.getStreamIdleTimeoutMs());
        view.put("circuit_state", breaker.state(p.getId()).name().toLowerCase());
        view.put("circuit_retry_after_seconds", breaker.retryAfterSeconds(p.getId()));
        view.put("created_at", p.getCreatedAt().toString());
        view.put("route_count", routes.findByProviderId(p.getId()).size());
        return view;
    }

    private static ProviderType parseType(String raw) {
        if (raw == null || raw.isBlank()) {
            return ProviderType.OPENAI;
        }
        try {
            return ProviderType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(
                    "type must be OPENAI, ANTHROPIC, GEMINI or VERTEX", "type");
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * Vertex needs a region-derived host. An explicit baseUrl wins (a proxy or a test), so
     * only fill it in when the caller left it blank.
     */
    private static String vertexBaseUrl(Provider p, String requested) {
        if (requested != null && !requested.isBlank()) {
            return requireBaseUrl(requested);
        }
        if (p.getType() == ProviderType.VERTEX) {
            if (p.getLocation() == null) {
                throw ApiException.badRequest(
                        "location is required for a VERTEX provider, e.g. us-central1", "location");
            }
            return "https://" + p.getLocation().toLowerCase() + "-aiplatform.googleapis.com";
        }
        throw ApiException.badRequest("base_url is required", "base_url");
    }

    private static String requireBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw ApiException.badRequest("baseUrl is required", "baseUrl");
        }
        String trimmed = baseUrl.trim();
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            throw ApiException.badRequest("baseUrl must start with http:// or https://", "baseUrl");
        }
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    // ------------------------------------------------------------ master key

    /**
     * Re-encrypts every stored provider credential under a new master key. All
     * ciphertexts are written before the key is swapped, so a failure leaves the old
     * key valid.
     */
    @Transactional
    public Map<String, Object> rotateMasterKey(String newKeyBase64) {
        byte[] newKey;
        try {
            newKey = SecretCipher.parseKey(newKeyBase64 == null ? "" : newKeyBase64);
        } catch (Exception e) {
            throw ApiException.badRequest(
                    "new_key must be a base64 encoded 32-byte key (openssl rand -base64 32).",
                    "new_key");
        }

        java.util.List<Provider> all = providers.findAll();
        java.util.Map<Long, String> reencrypted = new java.util.LinkedHashMap<>();
        for (Provider provider : all) {
            if (provider.getApiKeyCipher() == null || provider.getApiKeyCipher().isBlank()) {
                continue;
            }
            String plaintext = cipher.decrypt(provider.getApiKeyCipher());
            reencrypted.put(provider.getId(), SecretCipher.encryptWith(newKey, plaintext));
        }

        for (var entry : reencrypted.entrySet()) {
            providers.findById(entry.getKey()).ifPresent(p -> p.setApiKeyCipher(entry.getValue()));
        }
        providers.flush();

        // Settings ciphers ride the same master key: mail password, backup-DB
        // password and both S3 keys must rotate with it or they would decrypt
        // to garbage after the swap. All new ciphertexts are computed before
        // any of them is applied, exactly like the provider pass above.
        int settingsRotated = 0;
        for (var mail : mailSettings.findAll()) {
            if (mail.getPasswordCipher() != null && !mail.getPasswordCipher().isBlank()) {
                mail.setPasswordCipher(SecretCipher.encryptWith(newKey, cipher.decrypt(mail.getPasswordCipher())));
                mailSettings.save(mail);
                settingsRotated++;
            }
        }
        for (var bd : backupDbSettings.findAll()) {
            if (bd.getPasswordCipher() != null && !bd.getPasswordCipher().isBlank()) {
                bd.setPasswordCipher(SecretCipher.encryptWith(newKey, cipher.decrypt(bd.getPasswordCipher())));
                backupDbSettings.save(bd);
                settingsRotated++;
            }
        }
        for (var bs : backupStorageSettings.findAll()) {
            if (bs.getAccessKeyCipher() != null && !bs.getAccessKeyCipher().isBlank()) {
                bs.setAccessKeyCipher(SecretCipher.encryptWith(newKey, cipher.decrypt(bs.getAccessKeyCipher())));
                settingsRotated++;
            }
            if (bs.getSecretKeyCipher() != null && !bs.getSecretKeyCipher().isBlank()) {
                bs.setSecretKeyCipher(SecretCipher.encryptWith(newKey, cipher.decrypt(bs.getSecretKeyCipher())));
                settingsRotated++;
            }
            backupStorageSettings.save(bs);
        }
        cipher.rotate(newKey);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rotated", reencrypted.size());
        out.put("settings_rotated", settingsRotated);
        out.put("providers", all.size());
        out.put("note", "Update GATEWAY_MASTER_KEY before the next restart.");
        return out;
    }

    // ----------------------------------------------------------------- routes

    public List<Map<String, Object>> listRoutes(String publicModelId) {
        List<ModelRoute> found = publicModelId == null || publicModelId.isBlank()
                ? routes.findByEnabledTrueOrderByPublicModelIdAscPriorityAsc()
                : routes.findByPublicModelIdOrderByPriorityAsc(publicModelId);
        Map<Long, String> slugs = new LinkedHashMap<>();
        providers.findAll().forEach(p -> slugs.put(p.getId(), p.getSlug()));
        List<Map<String, Object>> out = new ArrayList<>();
        found.forEach(r -> out.add(routeView(r, slugs.get(r.getProviderId()))));
        return out;
    }

    @Transactional
    public Map<String, Object> createRoute(RouteInput in) {
        if (in.publicModelId() == null || in.publicModelId().isBlank()) {
            throw ApiException.badRequest("publicModelId is required", "publicModelId");
        }
        if (in.providerId() == null) {
            throw ApiException.badRequest("providerId is required", "providerId");
        }
        if (in.upstreamModelId() == null || in.upstreamModelId().isBlank()) {
            throw ApiException.badRequest("upstreamModelId is required", "upstreamModelId");
        }
        Provider provider = providers.findById(in.providerId())
                .orElseThrow(() -> ApiException.notFound(
                        "No provider with id " + in.providerId(), "provider_not_found"));

        ModelRoute route = new ModelRoute(in.publicModelId().trim(), provider.getId(),
                in.upstreamModelId().trim(), in.inputPricePerMillion(), in.outputPricePerMillion(),
                in.priority() == null ? 10 : in.priority());
        route.setCachedInputPricePerMillion(in.cachedInputPricePerMillion());
        route.setCacheWritePricePerMillion(in.cacheWritePricePerMillion());
        applyOptionals(route, in);
        try {
            routes.save(route);
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(409, "invalid_request_error", "route_exists",
                    "That public model / provider / upstream model route already exists.");
        }
        return routeView(route, provider.getSlug());
    }

    @Transactional
    public Map<String, Object> updateRoute(Long id, RouteInput in) {
        ModelRoute route = routes.findById(id)
                .orElseThrow(() -> ApiException.notFound("No route with id " + id, "route_not_found"));
        if (in.publicModelId() != null && !in.publicModelId().isBlank()) {
            route.setPublicModelId(in.publicModelId().trim());
        }
        if (in.upstreamModelId() != null && !in.upstreamModelId().isBlank()) {
            route.setUpstreamModelId(in.upstreamModelId().trim());
        }
        if (in.providerId() != null) {
            if (!providers.existsById(in.providerId())) {
                throw ApiException.notFound("No provider with id " + in.providerId(), "provider_not_found");
            }
            route.setProviderId(in.providerId());
        }
        if (in.inputPricePerMillion() != null) {
            route.setInputPricePerMillion(in.inputPricePerMillion());
        }
        if (in.outputPricePerMillion() != null) {
            route.setOutputPricePerMillion(in.outputPricePerMillion());
        }
        if (in.cachedInputPricePerMillion() != null) {
            route.setCachedInputPricePerMillion(in.cachedInputPricePerMillion());
        }
        if (in.cacheWritePricePerMillion() != null) {
            route.setCacheWritePricePerMillion(in.cacheWritePricePerMillion());
        }
        applyOptionals(route, in);
        routes.save(route);
        String slug = providers.findById(route.getProviderId()).map(Provider::getSlug).orElse(null);
        return routeView(route, slug);
    }

    /** Unknown strategies are a 400, not a silent fallback to priority. */
    private static String validateStrategy(String strategy) {
        String value = strategy.trim().toLowerCase();
        if (!java.util.Set.of("priority", "fastest", "cheapest-viable").contains(value)) {
            throw ApiException.badRequest(
                    "'strategy' must be one of priority, fastest, cheapest-viable.", "strategy");
        }
        return value;
    }

    private static void applyOptionals(ModelRoute route, RouteInput in) {
        if (in.priority() != null) {
            route.setPriority(in.priority());
        }
        if (in.weight() != null) {
            route.setWeight(in.weight());
        }
        if (in.strategy() != null) {
            route.setStrategy(validateStrategy(in.strategy()));
        }
        if (in.latencySloMs() != null) {
            route.setLatencySloMs(in.latencySloMs());
        }
        if (in.cacheEnabled() != null) {
            route.setCacheEnabled(in.cacheEnabled());
        }
        if (in.cacheTtlSeconds() != null) {
            route.setCacheTtlSeconds(in.cacheTtlSeconds());
        }
        if (in.semanticCacheEnabled() != null) {
            route.setSemanticCacheEnabled(in.semanticCacheEnabled());
        }
        if (in.semanticThreshold() != null) {
            double threshold = in.semanticThreshold().doubleValue();
            if (threshold < 0.5 || threshold > 1.0) {
                throw ApiException.badRequest(
                        "'semantic_threshold' must be between 0.5 and 1.0.", "semantic_threshold");
            }
            route.setSemanticThreshold(in.semanticThreshold());
        }
        if (in.contextLength() != null) {
            route.setContextLength(in.contextLength());
        }
        if (in.supportsStreaming() != null) {
            route.setSupportsStreaming(in.supportsStreaming());
        }
        if (in.supportsTools() != null) {
            route.setSupportsTools(in.supportsTools());
        }
        if (in.enabled() != null) {
            route.setEnabled(in.enabled());
        }
        if (in.description() != null) {
            route.setDescription(in.description());
        }
    }

    @Transactional
    public void deleteRoute(Long id) {
        ModelRoute route = routes.findById(id)
                .orElseThrow(() -> ApiException.notFound("No route with id " + id, "route_not_found"));
        String providerSlug = providers.findById(route.getProviderId())
                .map(Provider::getSlug).orElse(null);
        deletedRecords.captureRoute(route, providerSlug);
        routes.deleteById(id);
    }

    private Map<String, Object> routeView(ModelRoute r, String providerSlug) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", r.getId());
        view.put("public_model_id", r.getPublicModelId());
        view.put("provider_id", r.getProviderId());
        view.put("provider", providerSlug);
        view.put("upstream_model_id", r.getUpstreamModelId());
        view.put("input_price_per_million", r.getInputPricePerMillion());
        view.put("output_price_per_million", r.getOutputPricePerMillion());
        view.put("cached_input_price_per_million", r.getCachedInputPricePerMillion());
        view.put("cache_write_price_per_million", r.getCacheWritePricePerMillion());
        view.put("priority", r.getPriority());
        view.put("context_length", r.getContextLength());
        view.put("supports_streaming", r.isSupportsStreaming());
        view.put("supports_tools", r.isSupportsTools());
        view.put("enabled", r.isEnabled());
        view.put("weight", r.getWeight());
        view.put("semantic_cache_enabled", r.isSemanticCacheEnabled());
        view.put("semantic_threshold", r.getSemanticThreshold());
        view.put("strategy", r.getStrategy());
        double ewma = routingMetrics.latencyMs(providerSlug, r.getPublicModelId());
        view.put("ewma_latency_ms", Double.isNaN(ewma) ? null : Math.round(ewma));
        view.put("ewma_error_rate", routingMetrics.errorRate(providerSlug, r.getPublicModelId()));
        view.put("latency_slo_ms", r.getLatencySloMs());
        view.put("cache_enabled", r.isCacheEnabled());
        view.put("cache_ttl_seconds", r.getCacheTtlSeconds());
        view.put("description", r.getDescription());
        return view;
    }

    // ------------------------------------------------------------------- keys

    public List<Map<String, Object>> listKeys(Long projectId) {
        List<Map<String, Object>> out = new ArrayList<>();
        var found = projectId == null
                ? clientKeys.findAllByOrderByCreatedAtDesc()
                : clientKeys.findByProjectIdOrderByCreatedAtDesc(projectId);
        found.forEach(k -> out.add(keyView(k)));
        return out;
    }

    @Transactional
    public Map<String, Object> createKey(KeyInput in) {
        ApiKeyService.CreatedKey created = apiKeys.create(in.name(), in.creditLimitUsd(), in.rpmLimit());
        if (in.maxConcurrentRequests() != null) {
            created.key().setMaxConcurrentRequests(in.maxConcurrentRequests());
        }
        created.key().setDailyLimitUsd(in.dailyLimitUsd());
        created.key().setMonthlyLimitUsd(in.monthlyLimitUsd());
        created.key().setMaxOutputTokens(in.maxOutputTokens());
        created.key().setAllowedModels(in.allowedModels());
        created.key().setAllowedMcpServers(in.allowedMcpServers());
        created.key().setAllowedMcpTools(in.allowedMcpTools());
        created.key().setAllowedIps(in.allowedIps());
        created.key().setEndUserDailyLimitUsd(in.endUserDailyLimitUsd());
        created.key().setProjectId(in.projectId());
        clientKeys.save(created.key());
        Map<String, Object> view = keyView(created.key());
        view.put("key", created.plaintext());
        view.put("warning", "Store this key now. It is not shown again.");
        return view;
    }

    @Transactional
    public Map<String, Object> updateKey(Long id, KeyInput in) {
        ClientKey key = clientKeys.findById(id)
                .orElseThrow(() -> ApiException.notFound("No key with id " + id, "key_not_found"));
        if (in.name() != null && !in.name().isBlank()) {
            key.setName(in.name().trim());
        }
        if (in.creditLimitUsd() != null) {
            key.setCreditLimitUsd(in.creditLimitUsd());
        }
        if (in.rpmLimit() != null) {
            if (in.rpmLimit() < 1) {
                throw ApiException.badRequest("rpmLimit must be at least 1", "rpmLimit");
            }
            key.setRpmLimit(in.rpmLimit());
        }
        if (in.maxConcurrentRequests() != null) {
            if (in.maxConcurrentRequests() < 0) {
                throw ApiException.badRequest("maxConcurrentRequests cannot be negative", "maxConcurrentRequests");
            }
            key.setMaxConcurrentRequests(in.maxConcurrentRequests());
        }
        if (in.dailyLimitUsd() != null) {
            key.setDailyLimitUsd(in.dailyLimitUsd());
        }
        if (in.monthlyLimitUsd() != null) {
            key.setMonthlyLimitUsd(in.monthlyLimitUsd());
        }
        if (in.endUserDailyLimitUsd() != null) {
            key.setEndUserDailyLimitUsd(in.endUserDailyLimitUsd());
        }
        if (in.maxOutputTokens() != null) {
            key.setMaxOutputTokens(in.maxOutputTokens());
        }
        if (in.allowedModels() != null) {
            key.setAllowedModels(in.allowedModels());
        }
        if (in.allowedMcpServers() != null) {
            key.setAllowedMcpServers(in.allowedMcpServers());
        }
        if (in.allowedMcpTools() != null) {
            key.setAllowedMcpTools(in.allowedMcpTools());
        }
        if (in.allowedIps() != null) {
            key.setAllowedIps(in.allowedIps());
        }
        if (in.projectId() != null) {
            key.setProjectId(in.projectId());
        }
        if (in.enabled() != null) {
            key.setEnabled(in.enabled());
        }
        clientKeys.save(key);
        return keyView(key);
    }

    @Transactional
    public Map<String, Object> revokeKey(Long id) {
        ClientKey key = clientKeys.findById(id)
                .orElseThrow(() -> ApiException.notFound("No key with id " + id, "key_not_found"));
        if (key.getRevokedAt() == null) {
            deletedRecords.captureKey(key);
        }
        key.setEnabled(false);
        key.setRevokedAt(Instant.now());
        clientKeys.save(key);
        return keyView(key);
    }

    @Transactional
    public Map<String, Object> topUpKey(Long id, BigDecimal amountUsd) {
        ClientKey key = clientKeys.findById(id)
                .orElseThrow(() -> ApiException.notFound("No key with id " + id, "key_not_found"));
        if (amountUsd == null || amountUsd.signum() <= 0) {
            throw ApiException.badRequest("amountUsd must be positive", "amountUsd");
        }
        BigDecimal limit = key.getCreditLimitUsd() == null ? BigDecimal.ZERO : key.getCreditLimitUsd();
        key.setCreditLimitUsd(limit.add(amountUsd));
        clientKeys.save(key);
        return keyView(key);
    }

    private Map<String, Object> keyView(ClientKey k) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", k.getId());
        view.put("name", k.getName());
        view.put("key_prefix", k.getKeyPrefix());
        view.put("key_suffix", k.getKeySuffix());
        view.put("masked_key", k.getKeyPrefix() + "..." + k.getKeySuffix());
        view.put("enabled", k.isEnabled());
        view.put("rpm_limit", k.getRpmLimit());
        view.put("max_concurrent_requests", k.getMaxConcurrentRequests());
        view.put("daily_limit_usd", k.getDailyLimitUsd());
        view.put("monthly_limit_usd", k.getMonthlyLimitUsd());
        view.put("end_user_daily_limit_usd", k.getEndUserDailyLimitUsd());
        view.put("max_output_tokens", k.getMaxOutputTokens());
        view.put("allowed_models", k.getAllowedModels());
        view.put("allowed_mcp_servers", k.getAllowedMcpServers());
        view.put("allowed_mcp_tools", k.getAllowedMcpTools());
        view.put("allowed_ips", k.getAllowedIps());
        view.put("project_id", k.getProjectId());
        view.put("credit_limit_usd", k.getCreditLimitUsd());
        view.put("used_usd", k.getUsedUsd());
        view.put("created_at", k.getCreatedAt().toString());
        view.put("last_used_at", k.getLastUsedAt() == null ? null : k.getLastUsedAt().toString());
        view.put("revoked_at", k.getRevokedAt() == null ? null : k.getRevokedAt().toString());
        return view;
    }

    // ------------------------------------------------------------------ stats

    public Map<String, Object> stats(Duration window) {
        Map<String, Object> out = new LinkedHashMap<>(usage.adminStats(window));
        out.put("active_keys", clientKeys.countByEnabledTrue());
        out.put("providers", providers.count());
        out.put("routes", routes.count());
        return out;
    }
}
