package com.anindra.path.domain;

/** How Path talks to a remote MCP server. */
public enum McpTransport {
    /** One POST endpoint carrying JSON-RPC; Streamable HTTP, the current MCP transport. */
    STREAMABLE_HTTP,
    /** The older HTTP+SSE transport: a GET stream plus a POST messages endpoint. */
    SSE
}
