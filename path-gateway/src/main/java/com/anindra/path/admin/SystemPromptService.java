package com.anindra.path.admin;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.SystemPromptSettings;
import com.anindra.path.domain.SystemPromptTranslation;
import com.anindra.path.repo.SystemPromptSettingsRepository;
import com.anindra.path.repo.SystemPromptTranslationRepository;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Gateway default system prompt, stored in one row and editable from the admin console.
 *
 * <p>The default is prepended as a {@code system} message before the caller's messages, so
 * caller-supplied system prompts survive and reach the provider after it. Injection happens
 * in the controller before sanitising, hashing, moderation, caching and metering: every one
 * of those sees the same prompt the provider receives.
 *
 * <p>A request's {@code Accept-Language} selects a stored translation when one exists; the
 * default text is the fallback. The row and its translations are cached for a few seconds;
 * a save invalidates this node immediately.
 */
@Service
@RequiredArgsConstructor
public class SystemPromptService {

    /** Large enough for a full upstream prompt; the Claude Code core prompt is ~18k. */
    public static final int MAX_CHARS = 100_000;
    private static final Duration CACHE_TTL = Duration.ofSeconds(5);
    private static final Set<String> SUPPORTED = Set.of("en", "hi", "bn", "zh", "ko", "ja");

    private final SystemPromptSettingsRepository repository;
    private final SystemPromptTranslationRepository translations;
    private final ObjectMapper mapper;
    private final AtomicReference<Cached> cache = new AtomicReference<>();

    /** The prompt to inject, or an empty string when the feature is off. */
    public String activeText() {
        return activeText(null);
    }

    /** The best prompt for this Accept-Language header, falling back to the default text. */
    public String activeText(String acceptLanguage) {
        Cached hit = cache.get();
        if (!fresh(hit)) {
            synchronized (this) {
                hit = cache.get();
                if (!fresh(hit)) {
                    hit = load();
                }
            }
        }
        String locale = pickLocale(acceptLanguage);
        if (locale != null) {
            String translated = hit.translations().get(locale);
            if (translated != null && !translated.isBlank()) {
                return translated;
            }
        }
        return hit.text();
    }

    /** Prepends the configured prompt to a chat request body. Invalid bodies are left to the parser. */
    public ObjectNode apply(ObjectNode body) {
        return apply(body, null);
    }

    public ObjectNode apply(ObjectNode body, String acceptLanguage) {
        String text = activeText(acceptLanguage);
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
        Map<String, String> current = new LinkedHashMap<>();
        for (SystemPromptTranslation translation : translations.findAll()) {
            current.put(translation.getLocale(),
                    translation.getText() == null ? "" : translation.getText());
        }
        out.put("translations", current);
        out.put("updated_at", settings == null || settings.getUpdatedAt() == null
                ? null : settings.getUpdatedAt().toString());
        out.put("max_chars", MAX_CHARS);
        return out;
    }

    @Transactional
    public Map<String, Object> save(String text, Boolean enabled) {
        return save(text, enabled, null);
    }

    @Transactional
    public Map<String, Object> save(String text, Boolean enabled, Map<String, String> newTranslations) {
        if (text != null && text.length() > MAX_CHARS) {
            throw ApiException.badRequest(
                    "'text' must be at most " + MAX_CHARS + " characters.", "text");
        }
        if (newTranslations != null) {
            for (Map.Entry<String, String> entry : newTranslations.entrySet()) {
                String locale = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
                if (!SUPPORTED.contains(locale) || locale.equals("en")) {
                    throw ApiException.badRequest(
                            "'translations' supports hi, bn, zh, ko and ja.", "translations");
                }
                if (entry.getValue() != null && entry.getValue().length() > MAX_CHARS) {
                    throw ApiException.badRequest(
                            "Each translation must be at most " + MAX_CHARS + " characters.",
                            "translations");
                }
            }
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

        if (newTranslations != null) {
            for (Map.Entry<String, String> entry : newTranslations.entrySet()) {
                String locale = entry.getKey().trim().toLowerCase(Locale.ROOT);
                String value = entry.getValue();
                if (value == null || value.isBlank()) {
                    translations.findById(locale).ifPresent(translations::delete);
                } else {
                    SystemPromptTranslation translation = translations.findById(locale)
                            .orElseGet(() -> {
                                SystemPromptTranslation created = new SystemPromptTranslation();
                                created.setLocale(locale);
                                return created;
                            });
                    translation.setText(value);
                    translation.setUpdatedAt(Instant.now());
                    translations.save(translation);
                }
            }
        }

        // A request that starts before the commit must not cache the old row afterwards.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cache.set(null);
            }
        });
        return view();
    }

    private Cached load() {
        String text = repository.findById(SystemPromptSettings.SINGLETON)
                .filter(SystemPromptSettings::isEnabled)
                .map(settings -> settings.getText() == null ? "" : settings.getText())
                .orElse("");
        Map<String, String> translated = new LinkedHashMap<>();
        for (SystemPromptTranslation translation : translations.findAll()) {
            translated.put(translation.getLocale(),
                    translation.getText() == null ? "" : translation.getText());
        }
        Cached loaded = new Cached(text, Map.copyOf(translated), Instant.now());
        cache.set(loaded);
        return loaded;
    }

    /** en is the default text; the other supported tags are stored translations. */
    private static String pickLocale(String acceptLanguage) {
        if (acceptLanguage == null || acceptLanguage.isBlank()) {
            return null;
        }
        for (String token : acceptLanguage.split(",")) {
            String tag = token.split(";")[0].trim().toLowerCase(Locale.ROOT);
            if (tag.isEmpty()) {
                continue;
            }
            String base = tag.split("-")[0];
            if (SUPPORTED.contains(base)) {
                return base;
            }
        }
        return null;
    }

    private static boolean fresh(Cached value) {
        return value != null && value.loadedAt().plus(CACHE_TTL).isAfter(Instant.now());
    }

    private record Cached(String text, Map<String, String> translations, Instant loadedAt) {
    }
}
