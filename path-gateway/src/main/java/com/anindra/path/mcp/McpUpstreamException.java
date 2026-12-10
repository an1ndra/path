package com.anindra.path.mcp;

/** A failure talking to an upstream MCP server, carrying enough detail to log honestly. */
public class McpUpstreamException extends RuntimeException {

    private final int status;
    private final String code;

    public McpUpstreamException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
