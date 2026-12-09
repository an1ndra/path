package com.anindra.path.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.anindra.path.api.ApiException;
import com.anindra.path.config.GatewayProperties;
import com.anindra.path.domain.ClientKey;
import com.anindra.path.domain.Provider;
import com.anindra.path.domain.ProviderType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Non-streaming chat completions with route fallback. */
@Service
@Slf4j
public class ChatService {

    public record Result(JsonNode body, String providerSlug, String upstreamModel,
                         BigDecimal costUsd, long latencyMs, String cacheState) {
    }

    private final RouteResolver resolver;
    private final ProviderCredentials credentials;
    private final UpstreamClient upstream;
    private final UsageService usage;
    private final ApiKeyService apiKeys;
    private final EndUserService endUserService;
    private final CreditGuard creditGuard;
    private final ProviderCircuitBreaker breaker;
    private final RoutingMetrics metrics;
    private final ResponseCacheService cache;
    private final SemanticCacheService semantic;
    private final GatewayProperties props;
    private final ObjectMapper mapper;
    private final Map<ProviderType, ProviderAdapter> adapters = new EnumMap<>(ProviderType.class);

    public ChatService(RouteResolver resolver, ProviderCredentials credentials, UpstreamClient upstream,
                       UsageService usage, ApiKeyService apiKeys, EndUserService endUserService,
                       CreditGuard creditGuard,
                       ProviderCircuitBreaker breaker, RoutingMetrics metrics,
                       ResponseCacheService cache, SemanticCacheService semantic,
                       GatewayProperties props, ObjectMapper mapper,
                       List<ProviderAdapter> adapterList) {
        this.resolver = resolver;
        this.credentials = credentials;
        this.upstream = upstream;
        this.usage = usage;
        this.apiKeys = apiKeys;
        this.endUserService = endUserService;
        this.creditGuard = creditGuard;
        this.breaker = breaker;
        this.metrics = metrics;
        this.cache = cache;
        this.semantic = semantic;
        this.props = props;
        this.mapper = mapper;
        adapterList.forEach(a -> adapters.put(a.type(), a));
    }

    public Result complete(ChatRequestSpec spec, ClientKey key) {
        endUserService.assertAllowed(spec.endUser());
        List<RouteResolver.ResolvedRoute> chain = resolver.resolve(spec, key.getId());
        CreditGuard.Reservation reserved = creditGuard.check(key, spec, chain.get(0));
        try {
        List<String> failures = new ArrayList<>();
        ApiException lastError = null;
        long started = System.nanoTime();
        int attempts = 0;
        String fallbackFrom = null;

        boolean cacheEligible = ResponseCacheService.eligible(spec, chain.get(0).route());
        String cacheKey = cacheEligible
                ? cache.key(key.getId(), spec.publicModel(), spec.body().toString()) : null;
        double[] promptVector = null;
        if (cacheKey != null) {
            var hit = cache.lookup(cacheKey);
            if (hit.isPresent()) {
                ResponseCacheService.Entry entry = hit.get();
                usage.recordCacheHit(key, spec, chain.get(0), entry, false, "exact");
                try {
                    return new Result(mapper.readTree(entry.body()), entry.providerSlug(),
                            chain.get(0).route().getUpstreamModelId(), BigDecimal.ZERO,
                            elapsedMs(started), "hit");
                } catch (IOException e) {
                    log.warn("Cached body for {} is unreadable; falling through", spec.publicModel());
                }
            }

            // Second tier: only for routes that opted in, and only after an exact miss.
            if (chain.get(0).route().isSemanticCacheEnabled() && semantic.enabled()) {
                promptVector = semantic.embed(spec.body().toString(), key);
                double threshold = chain.get(0).route().getSemanticThreshold() == null
                        ? 0.95 : chain.get(0).route().getSemanticThreshold().doubleValue();
                var near = semantic.lookup(key.getId(), spec.publicModel(), promptVector, threshold);
                if (near.isPresent()) {
                    ResponseCacheService.Entry entry = entryOf(near.get().entry());
                    usage.recordCacheHit(key, spec, chain.get(0), entry, false, "semantic");
                    try {
                        return new Result(mapper.readTree(entry.body()), entry.providerSlug(),
                                chain.get(0).route().getUpstreamModelId(), BigDecimal.ZERO,
                                elapsedMs(started), "semantic");
                    } catch (IOException e) {
                        log.warn("Cached body for {} is unreadable; falling through", spec.publicModel());
                    }
                }
            }
        }

        long available = chain.stream().filter(r -> !breaker.isParked(r.provider().getId())).count();
        int maxAttempts = Math.min(chain.size(), Math.max(1, props.getBreaker().getMaxAttempts()));

        for (int i = 0; i < chain.size() && attempts < maxAttempts; i++) {
            RouteResolver.ResolvedRoute rr = chain.get(i);
            ProviderAdapter adapter = adapterFor(rr.provider());
            String apiKey = credentials.apiKey(rr.provider());
            Long providerId = rr.provider().getId();

            if (available > 0 && !breaker.isAvailable(providerId)) {
                lastError = new ApiException(503, "upstream_error", "circuit_open",
                        exposeDetail()
                                ? "Provider '" + rr.providerSlug() + "' is temporarily unavailable."
                                : "The provider for this model is temporarily unavailable. Retry shortly.");
                failures.add(rr.providerSlug() + ": circuit open");
                fallbackFrom = fallbackFrom == null ? rr.providerSlug() : fallbackFrom;
                continue;
            }

            attempts++;

            if (apiKey == null) {
                lastError = ApiException.upstream(502,
                        exposeDetail()
                                ? "Provider '" + rr.providerSlug() + "' has no API key configured."
                                : "The gateway is not configured for this model. Contact the gateway operator.",
                        "provider_not_configured");
                failures.add(rr.providerSlug() + ": not configured");
                fallbackFrom = fallbackFrom == null ? rr.providerSlug() : fallbackFrom;
                continue;
            }

            try {
                UpstreamRequest request = adapter.build(spec, rr.route(), rr.provider(), apiKey, false);
                Duration timeout = rr.provider().getRequestTimeoutMs() != null
                        ? Duration.ofMillis(rr.provider().getRequestTimeoutMs())
                        : props.getRequestTimeout();
                UpstreamClient.Response response = upstream.postJson(
                        request.url(), request.headers(), request.body(), timeout);

                if (!response.ok()) {
                    UpstreamException failure = UpstreamClient.mapError(
                            response.status(), response.body(), response.headers());
                    log.warn("Upstream {} -> {}: {}", rr.providerSlug(), failure.status(), failure.getMessage());
                    metrics.recordFailure(rr.providerSlug(), spec.publicModel());
                    if (failure.retryable()) {
                        recordBreakerFailure(providerId, failure);
                    }
                    if (failure.retryable() && i < chain.size() - 1) {
                        failures.add(rr.providerSlug() + ": " + failure.getMessage());
                        lastError = toApiException(failure, exposeDetail());
                        fallbackFrom = fallbackFrom == null ? rr.providerSlug() : fallbackFrom;
                        continue;
                    }
                    lastError = toApiException(failure, exposeDetail());
                    long latency = elapsedMs(started);
                    usage.recordError(key, spec, rr.providerSlug(), rr.route().getUpstreamModelId(),
                            latency, false, attempts, lastError.status(), lastError.code(), lastError.getMessage());
                    throw lastError;
                }

                JsonNode upstreamJson = mapper.readTree(response.body());
                JsonNode normalized = adapter.parseFullResponse(upstreamJson, spec, rr.route());

                TokenUsage tokens = adapter.parseUsage(upstreamJson);
                if (!tokens.reported()) {
                    tokens = estimate(spec, normalized, rr.route().getUpstreamModelId());
                }

                String requestId = firstNonBlank(
                        response.header("x-request-id"),
                        response.header("request-id"),
                        response.header("openai-request-id"),
                        normalized.path("id").asText(null));
                String finishReason = normalized.path("choices").path(0).path("finish_reason").asText(null);

                long latency = elapsedMs(started);
                BigDecimal cost = usage.recordSuccess(key, spec, rr, tokens,
                        UsageService.CallMeta.nonStream(latency, requestId, finishReason, attempts, fallbackFrom));
                breaker.onSuccess(providerId);
                metrics.recordSuccess(rr.providerSlug(), spec.publicModel(), latency);
                if (cacheKey != null) {
                    double[] vector = promptVector;
                    if (vector == null && rr.route().isSemanticCacheEnabled() && semantic.enabled()) {
                        vector = semantic.embed(spec.body().toString(), key);
                    }
                    cache.store(cacheKey, key.getId(), spec.publicModel(), rr.providerSlug(),
                            rr.route(), "application/json", normalized.toString(), tokens, cost,
                            semantic.encode(vector), vector == null ? null : semantic.model());
                    if (vector != null) {
                        // The snapshot was built before this row existed; let the next
                        // near-duplicate see it instead of waiting for the index TTL.
                        semantic.forget(key.getId(), spec.publicModel());
                    }
                }
                return new Result(normalized, rr.providerSlug(), rr.route().getUpstreamModelId(), cost,
                        latency, cacheKey == null ? "off" : "miss");

            } catch (UpstreamException e) {
                // Raised by an adapter itself (for example a failed Vertex token exchange),
                // not by the response check above.
                if (e.retryable()) {
                    recordBreakerFailure(providerId, e);
                }
                metrics.recordFailure(rr.providerSlug(), spec.publicModel());
                log.warn("Upstream {} failed before a response: {} ({})",
                        rr.providerSlug(), e.getMessage(), e.providerCode());
                lastError = toApiException(e, exposeDetail());
                failures.add(rr.providerSlug() + ": " + e.getMessage());
                fallbackFrom = fallbackFrom == null ? rr.providerSlug() : fallbackFrom;
                if (e.retryable() && i < chain.size() - 1) {
                    continue;
                }
                usage.recordError(key, spec, rr.providerSlug(), rr.route().getUpstreamModelId(),
                        elapsedMs(started), false, attempts, lastError.status(), lastError.code(),
                        lastError.getMessage());
                throw lastError;

            } catch (IOException e) {
                breaker.onFailure(providerId);
                metrics.recordFailure(rr.providerSlug(), spec.publicModel());
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                log.warn("Could not reach upstream {}: {}", rr.providerSlug(), reason);
                lastError = networkError(rr.providerSlug(), reason, exposeDetail());
                failures.add(rr.providerSlug() + ": " + reason);
                fallbackFrom = fallbackFrom == null ? rr.providerSlug() : fallbackFrom;
                if (i == chain.size() - 1) {
                    break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw ApiException.upstream(502, "Request interrupted", "upstream_interrupted");
            }
        }

        if (!failures.isEmpty()) {
            log.warn("All routes failed for model {}: {}", spec.publicModel(), String.join("; ", failures));
        }
        if (lastError == null) {
            lastError = ApiException.upstream(502,
                    exposeDetail()
                            ? "All upstream routes failed."
                            : "No provider could serve this request right now. Retry shortly.",
                    "all_providers_failed");
        } else if (exposeDetail() && !failures.isEmpty()) {
            lastError = new ApiException(lastError.status(), lastError.type(), lastError.code(),
                    lastError.getMessage() + " (routes tried: " + String.join("; ", failures) + ")");
        }
        usage.recordError(key, spec, null, null, elapsedMs(started), false, attempts, lastError.status(),
                lastError.code(), lastError.getMessage());
        throw lastError;
        } finally {
            creditGuard.release(key, reserved);
        }
    }

    private static ResponseCacheService.Entry entryOf(
            com.anindra.path.domain.ResponseCacheEntry record) {
        return new ResponseCacheService.Entry(record.getContentType(), record.getBody(),
                record.getProviderSlug(), record.getCostUsd(), record.getPromptTokens(),
                record.getCompletionTokens(), record.getTotalTokens());
    }

    /** Used only when a provider returns no usage block at all. */
    private static TokenUsage estimate(ChatRequestSpec spec, JsonNode normalized, String upstreamModel) {
        int prompt = spec.estimatePromptTokens(upstreamModel);
        JsonNode content = normalized.path("choices").path(0).path("message").path("content");
        int completion = content.isTextual() ? Math.max(1, content.asText().length() / 4) : 0;
        return TokenUsage.estimated(prompt, completion);
    }

    private void recordBreakerFailure(Long providerId, UpstreamException failure) {
        if (failure.status() == 429 && failure.retryAfterSeconds() > 0) {
            breaker.onRateLimited(providerId, java.time.Duration.ofSeconds(failure.retryAfterSeconds()));
        } else {
            breaker.onFailure(providerId);
        }
    }

    private ProviderAdapter adapterFor(Provider provider) {
        ProviderAdapter adapter = adapters.get(provider.getType());
        if (adapter == null) {
            throw ApiException.upstream(500,
                    exposeDetail()
                            ? "No adapter for provider type " + provider.getType()
                            : "This model is not supported by the gateway.",
                    "adapter_missing");
        }
        return adapter;
    }

    private boolean exposeDetail() {
        return props.getErrors().isExposeUpstreamDetail();
    }

    static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /** A connect/read failure that never produced an HTTP status from the provider. */
    static ApiException networkError(String providerSlug, String reason, boolean exposeDetail) {
        return ApiException.upstream(502,
                exposeDetail
                        ? "Could not reach " + providerSlug + ": " + reason
                        : "The selected provider is currently unreachable. Retry shortly.",
                "upstream_network_error");
    }

    /** Client-facing mapping: the gateway's own wording, never the provider's. */
    public static ApiException toApiException(UpstreamException e) {
        return toApiException(e, false);
    }

    public static ApiException toApiException(UpstreamException e, boolean exposeDetail) {
        if (exposeDetail) {
            return toDetailedApiException(e);
        }
        int status = e.status();
        if (status == 400 || status == 422) {
            // This one is about the caller's own body ("context length exceeded",
            // "unsupported role"), so the detail is useful and safe to keep.
            return new ApiException(400, "invalid_request_error", "upstream_invalid_request", e.getMessage());
        }
        if (status == 401 || status == 403) {
            return new ApiException(502, "upstream_error", "provider_auth_error",
                    "The gateway could not authenticate with the selected provider. "
                            + "This is a gateway configuration problem, not a problem with your request.");
        }
        if (status == 404) {
            return ApiException.notFound(
                    "The requested model is not available on the selected provider.", "model_not_found");
        }
        if (status == 429) {
            int retryAfter = e.retryAfterSeconds() > 0 ? e.retryAfterSeconds() : 5;
            return ApiException.rateLimited(
                    "The provider is rate limiting requests. Retry shortly.", retryAfter);
        }
        if (status == 408) {
            return new ApiException(504, "upstream_error", "upstream_timeout",
                    "The provider did not respond in time. Retry shortly.");
        }
        return new ApiException(502, "upstream_error", "upstream_error",
                "The provider returned an error. Retry shortly.");
    }

    /** Opt-in passthrough for operators debugging an integration. */
    private static ApiException toDetailedApiException(UpstreamException e) {
        int status = e.status();
        if (status == 400 || status == 422) {
            return new ApiException(400, "invalid_request_error", "upstream_invalid_request", e.getMessage());
        }
        if (status == 401 || status == 403) {
            return new ApiException(502, "upstream_error", "provider_auth_error",
                    "Upstream rejected the gateway credential: " + e.getMessage());
        }
        if (status == 404) {
            return ApiException.notFound(e.getMessage(), "model_not_found");
        }
        if (status == 429) {
            return ApiException.rateLimited("Upstream rate limit hit: " + e.getMessage(), 5);
        }
        if (status == 408) {
            return new ApiException(504, "upstream_error", "upstream_timeout", e.getMessage());
        }
        return new ApiException(502, "upstream_error", "upstream_error", e.getMessage());
    }

    static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
