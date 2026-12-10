package com.anindra.path.domain;

import com.fasterxml.jackson.annotation.JsonCreator;

/** How the gateway authenticates to a remote MCP server. */
public enum McpAuthType {
    /** No credential: an open or network-restricted server. */
    NONE,
    /** {@code Authorization: Bearer <token>}, the common vendor shape. */
    BEARER,
    /** A custom header, e.g. {@code X-API-Key}. */
    HEADER;

    @JsonCreator
    public static McpAuthType from(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase().replace('-', '_');
        for (McpAuthType auth : values()) {
            if (auth.name().equals(value)) {
                return auth;
            }
        }
        return null;
    }
}
