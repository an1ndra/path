package com.anindra.path.domain;

/** How the gateway authenticates to a remote MCP server. */
public enum McpAuthType {
    /** No credential: an open or network-restricted server. */
    NONE,
    /** {@code Authorization: Bearer <token>}, the common vendor shape. */
    BEARER,
    /** A custom header, e.g. {@code X-API-Key}. */
    HEADER
}
