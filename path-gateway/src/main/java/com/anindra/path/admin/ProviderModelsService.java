package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.ModelRoute;
import com.anindra.path.domain.Provider;
import com.anindra.path.domain.ProviderType;
import com.anindra.path.gateway.ProviderCredentials;
import com.anindra.path.gateway.ProviderUrls;
import com.anindra.path.gateway.UpstreamClient;
import com.anindra.path.repo.ModelRouteRepository;
import com.anindra.path.repo.ProviderRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The provider's live model list, read-only, for the console's route picker.
 *
 * <p>This is the read half of {@link ModelSyncService}: it never writes a route, so
 * opening the Add model dialog cannot change the catalogue. Both call
 * {@link #fetchModelIds} so the URL, headers and response shapes stay in one place.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProviderModelsService {

    private final ProviderRepository providers;
    private final ModelRouteRepository routes;
    private final ProviderCredentials credentials;
    private final UpstreamClient upstream;
    private final ObjectMapper mapper;

    public Map<String, Object> list(Long providerId) {
        Provider provider = providers.findById(providerId)
                .orElseThrow(() -> ApiException.notFound(
                        "No provider with id " + providerId, "provider_not_found"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", provider.getSlug());
        out.put("type", provider.getType().name().toLowerCase());
        List<Map<String, Object>> models = new ArrayList<>();
        out.put("models", models);
        out.put("count", 0);

        if (provider.getType() == ProviderType.VERTEX) {
            out.put("note", "Vertex publishes no model list; type the deployment name by hand.");
            return out;
        }
        String apiKey = credentials.apiKey(provider);
        if (apiKey == null) {
            out.put("note", "No credential configured for this provider, so its model list "
                    + "cannot be read. Add the key, or type the model id by hand.");
            return out;
        }

        List<String> ids;
        try {
            ModelList fetched = read(provider, apiKey);
            if (fetched.note() != null) {
                out.put("note", fetched.note());
            }
            ids = fetched.ids();
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(502, "upstream_error", "models_fetch_failed",
                    provider.getSlug() + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        Set<String> routed = new HashSet<>();
        for (ModelRoute route : routes.findByProviderId(provider.getId())) {
            routed.add(route.getUpstreamModelId());
        }
        for (String id : ids) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            // Already routed means the id is in the catalogue: the console greys it out.
            row.put("routed", routed.contains(id));
            // Embedding and image ids are listed by the provider but cannot serve chat.
            row.put("chat", isChatModel(id));
            models.add(row);
        }
        out.put("count", models.size());
        if (ProviderUrls.isAzure(provider)) {
            out.put("note", "Azure routes to deployment names. This list is the resource's "
                    + "model catalogue, so check the name against the deployment before saving.");
        }
        return out;
    }

    /**
     * One provider's model ids, plus a note when the answer is a configuration problem
     * rather than a failure: an expired key is something the operator can fix, and it
     * belongs on the field, not in an error banner the console cannot read.
     */
    public record ModelList(List<String> ids, String note) {
    }

    /**
     * Reads one provider's model ids. Throws {@link ApiException} with status 502 when the
     * provider fails: a provider-side 401 must not reach the console as a 401, or the
     * operator would be signed out for the provider's key being wrong.
     */
    public ModelList read(Provider provider, String apiKey) throws Exception {
        if (provider.getType() == ProviderType.VERTEX) {
            // No model-listing endpoint, and the credential is a service account, not a key.
            throw new ApiException(400, "invalid_request_error", "models_unsupported",
                    "Vertex does not publish a model list; add routes by hand.");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (provider.getType() == ProviderType.ANTHROPIC) {
            headers.put("x-api-key", apiKey);
            headers.put("anthropic-version", "2023-06-01");
        } else if (provider.getType() == ProviderType.GEMINI) {
            headers.put("x-goog-api-key", apiKey);
        } else {
            // Handles the Azure case: api-key header, not Bearer.
            headers.putAll(ProviderUrls.headers(provider, apiKey, false));
        }

        UpstreamClient.Response response = upstream.get(ProviderUrls.models(provider), headers);
        if (response.status() == 401 || response.status() == 403) {
            String code = rejectionCode(response.body());
            return new ModelList(List.of(), provider.getSlug() + " rejected the stored credential (HTTP "
                    + response.status() + (code == null ? "" : ", " + code)
                    + "). Update the key on the Providers page to list its models.");
        }
        if (response.status() >= 400) {
            throw new ApiException(502, "upstream_error", "models_fetch_failed",
                    provider.getSlug() + " answered HTTP " + response.status() + ": "
                            + abbreviate(response.body()));
        }
        JsonNode root = mapper.readTree(response.body());
        List<String> ids = new ArrayList<>();
        JsonNode data = root.path("data");
        if (data.isArray()) {
            for (JsonNode node : data) {
                if (node.hasNonNull("id")) {
                    ids.add(node.get("id").asText());
                }
            }
        }
        // Gemini lists {models:[{name:"models/gemini-2.5-pro", ...}]}; the id is the tail.
        JsonNode gemini = root.path("models");
        if (gemini.isArray()) {
            for (JsonNode node : gemini) {
                String name = node.path("name").asText("");
                if (!name.isBlank()) {
                    ids.add(name.startsWith("models/") ? name.substring("models/".length()) : name);
                }
            }
        }
        return new ModelList(ids, null);
    }

    /**
     * The provider's own error code, which is more specific than the generic type
     * (`api_key_expired` rather than `authentication_error`). Null when the body is not
     * the usual OpenAI-shaped envelope.
     */
    private String rejectionCode(String body) {
        try {
            JsonNode error = mapper.readTree(body).path("error");
            for (String field : List.of("code", "type")) {
                if (error.hasNonNull(field)) {
                    return error.get(field).asText();
                }
            }
        } catch (Exception ignored) {
            // a non-JSON body is not worth failing over; the status says enough
        }
        return null;
    }

    /**
     * Ids that cannot serve chat-completions. Shared with the sync so the picker never
     * offers a model the importer would refuse.
     */
    public static boolean isChatModel(String id) {
        String lower = id.toLowerCase();
        return NON_CHAT_MARKERS.stream().noneMatch(lower::contains);
    }

    private static final List<String> NON_CHAT_MARKERS = List.of(
            "embedding", "embed", "tts", "whisper", "dall-e", "moderation", "transcribe",
            "rerank", "realtime", "image", "audio", "speech", "guard", "safety");

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}
