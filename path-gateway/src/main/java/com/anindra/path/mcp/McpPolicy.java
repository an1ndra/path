package com.anindra.path.mcp;

import java.util.Locale;

/**
 * Allowlists, matched the way {@code allowed_models} is: a comma-separated list of exact
 * values or a trailing {@code *} wildcard. Blank means nothing is restricted, which is the
 * safe default for the server side (the admin chose to connect it) and the unsafe one for
 * keys, so callers always pass the key's allowlist as the last check.
 */
public final class McpPolicy {

    private McpPolicy() {
    }

    public static boolean allows(String allowlist, String... candidates) {
        if (allowlist == null || allowlist.isBlank()) {
            return true;
        }
        String[] patterns = allowlist.split(",");
        for (String raw : patterns) {
            String pattern = raw.trim().toLowerCase(Locale.ROOT);
            if (pattern.isEmpty()) {
                continue;
            }
            for (String candidate : candidates) {
                if (candidate == null) {
                    continue;
                }
                String value = candidate.toLowerCase(Locale.ROOT);
                if (pattern.endsWith("*")) {
                    if (value.startsWith(pattern.substring(0, pattern.length() - 1))) {
                        return true;
                    }
                } else if (value.equals(pattern)) {
                    return true;
                }
            }
        }
        return false;
    }
}
