package com.anindra.path.domain;

import com.fasterxml.jackson.annotation.JsonCreator;

/** How Path talks to a remote MCP server. */
public enum McpTransport {
    /** One POST endpoint carrying JSON-RPC; Streamable HTTP, the current MCP transport. */
    STREAMABLE_HTTP,
    /** The older HTTP+SSE transport: a GET stream plus a POST messages endpoint. */
    SSE;

    @JsonCreator
    public static McpTransport from(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase().replace('-', '_');
        for (McpTransport transport : values()) {
            if (transport.name().equals(value)) {
                return transport;
            }
        }
        return null;
    }
}
