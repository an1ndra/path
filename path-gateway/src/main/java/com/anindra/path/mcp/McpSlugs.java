package com.anindra.path.mcp;

import java.util.regex.Pattern;

/**
 * Tool naming for the aggregate endpoint.
 *
 * <p>Two servers may both offer {@code list_issues}, so aggregated tools carry the server
 * slug as a prefix: {@code github__list_issues}. The separator is {@code __}, which the
 * slug grammar forbids, so splitting on the first occurrence is unambiguous.
 */
final class McpSlugs {

    static final String SEPARATOR = "__";
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");

    private McpSlugs() {
    }

    static boolean isValid(String slug) {
        return slug != null && SLUG.matcher(slug).matches();
    }

    static String qualify(String serverSlug, String tool) {
        return serverSlug + SEPARATOR + tool;
    }

    /** @return {serverSlug, tool}, or null when the name carries no namespace. */
    static String[] split(String qualified) {
        if (qualified == null) {
            return null;
        }
        int at = qualified.indexOf(SEPARATOR);
        if (at <= 0 || at + SEPARATOR.length() >= qualified.length()) {
            return null;
        }
        return new String[]{qualified.substring(0, at), qualified.substring(at + SEPARATOR.length())};
    }
}
