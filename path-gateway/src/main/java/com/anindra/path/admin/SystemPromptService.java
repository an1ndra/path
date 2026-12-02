package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.SystemPromptSettings;
import com.anindra.path.repo.SystemPromptSettingsRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Gateway default system prompt, stored in one row and editable from the admin console.
 *
 * <p>The default is prepended as a {@code system} message before the caller's messages, so
 * caller-supplied system prompts survive and reach the provider after it. Injection happens
 * in the controller before sanitising, hashing, moderation, caching and metering: every one
 * of those sees the same prompt the provider receives.
 *
 * <p>The row is cached for a few seconds to avoid a database read on every chat call. A save
 * invalidates this node immediately; other replicas pick up the change within the TTL.
 */
@Service
@RequiredArgsConstructor
public class SystemPromptService {

    /** Large enough for a full upstream prompt; the Claude Code core prompt is ~18k. */
    public static final int MAX_CHARS = 100_000;
    private static final Duration CACHE_TTL = Duration.ofSeconds(5);

    private final SystemPromptSettingsRepository repository;
    private final ObjectMapper mapper;
    private final AtomicReference<Cached> cache = new AtomicReference<>();

    /** The prompt to inject, or an empty string when the feature is off. */
    public String activeText() {
        Cached hit = cache.get();
        if (fresh(hit)) {
            return hit.text();
        }
        synchronized (this) {
            hit = cache.get();
            if (fresh(hit)) {
                return hit.text();
            }
            String text = repository.findById(SystemPromptSettings.SINGLETON)
                    .filter(SystemPromptSettings::isEnabled)
                    .map(settings -> settings.getText() == null ? "" : settings.getText())
                    .orElse("");
            cache.set(new Cached(text, Instant.now()));
            return text;
        }
    }

    /** Prepends the configured prompt to a chat request body. Invalid bodies are left to the parser. */
    public ObjectNode apply(ObjectNode body) {
        String text = activeText();
        if (text.isBlank()) {
            return body;
        }
        JsonNode messages = body.get("messages");
        if (!(messages instanceof ArrayNode array)) {
            return body;
        }
        // First position keeps the gateway policy ahead of the caller's own system messages.
        array.insert(0, mapper.createObjectNode()
                .put("role", "system")
                .put("content", text));
        return body;
    }

    public Map<String, Object> view() {
        SystemPromptSettings settings = repository.findById(SystemPromptSettings.SINGLETON)
                .orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", settings != null && settings.isEnabled());
        out.put("text", settings == null || settings.getText() == null ? "" : settings.getText());
        out.put("updated_at", settings == null || settings.getUpdatedAt() == null
                ? null : settings.getUpdatedAt().toString());
        out.put("max_chars", MAX_CHARS);
        return out;
    }

    @Transactional
    public Map<String, Object> save(String text, Boolean enabled) {
        if (text != null && text.length() > MAX_CHARS) {
            throw ApiException.badRequest(
                    "'text' must be at most " + MAX_CHARS + " characters.", "text");
        }
        SystemPromptSettings settings = repository.findById(SystemPromptSettings.SINGLETON)
                .orElseGet(() -> {
                    SystemPromptSettings created = new SystemPromptSettings();
                    created.setId(SystemPromptSettings.SINGLETON);
                    return created;
                });

        boolean turnOn = enabled == null ? true : enabled;
        String nextText = text == null ? settings.getText() : text;
        if (turnOn && (nextText == null || nextText.isBlank())) {
            throw ApiException.badRequest(
                    "'text' is required when the default system prompt is enabled.", "text");
        }

        settings.setText(nextText == null ? "" : nextText);
        settings.setEnabled(turnOn);
        settings.setUpdatedAt(Instant.now());
        repository.save(settings);
        // A request that starts before the commit must not cache the old row afterwards.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cache.set(null);
            }
        });
        return view();
    }

    private static boolean fresh(Cached value) {
        return value != null && value.savedAt().plus(CACHE_TTL).isAfter(Instant.now());
    }

    private record Cached(String text, Instant savedAt) {
    }
}
