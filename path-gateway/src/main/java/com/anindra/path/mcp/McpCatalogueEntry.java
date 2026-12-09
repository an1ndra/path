package com.anindra.path.mcp;

import com.anindra.path.domain.McpAuthType;
import com.anindra.path.domain.McpTransport;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * One known remote MCP server, shipped with the jar so an admin installs a vendor instead
 * of typing a URL. Everything here is a starting point: the URL and auth mode move as
 * vendors revise their offering, which is what the probe is for.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record McpCatalogueEntry(
        String slug,
        String name,
        String category,
        String docs,
        String url,
        McpTransport transport,
        McpAuthType auth,
        String header,
        String tokenLabel,
        String notes,
        String toolAllowlist) {

    public McpCatalogueEntry {
        if (transport == null) {
            transport = McpTransport.STREAMABLE_HTTP;
        }
        if (auth == null) {
            auth = McpAuthType.BEARER;
        }
    }
}
