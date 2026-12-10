package com.anindra.path.api;

import com.anindra.path.config.AuthFilter;
import com.anindra.path.config.RequestIdFilter;
import com.anindra.path.domain.ClientKey;
import com.anindra.path.mcp.McpGatewayService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * The MCP endpoint clients connect to.
 *
 * <p>{@code POST /mcp} is the aggregate: every server the key may use, tools namespaced as
 * {@code slug__tool}. {@code POST /mcp/{slug}} is one server with its own tool names, for
 * clients that only want one vendor. Both authenticate with the same {@code sk-gw-...} key
 * the chat API uses; the vendor credential never leaves the server.
 *
 * <p>Both RPC methods and notifications share the endpoint, so the response is a plain
 * JSON body rather than a typed object: a notification must return 202 with no content.
 */
@RestController
@RequestMapping
@RequiredArgsConstructor
@io.swagger.v3.oas.annotations.tags.Tag(name = "MCP",
        description = "Remote MCP servers connected by the administrator")
public class McpController {

    private final McpGatewayService gateway;

    @PostMapping(value = {"/mcp", "/mcp/{slug}"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> post(@PathVariable(required = false) String slug,
                                       @RequestBody(required = false) String body,
                                       HttpServletRequest request,
                                       HttpServletResponse response) {
        ClientKey key = (ClientKey) request.getAttribute(AuthFilter.CLIENT_KEY_ATTR);
        if (key == null) {
            // AuthFilter authenticates this path; reaching here without a key is a wiring
            // bug, and answering like an unauthenticated client is the safe failure.
            throw ApiException.unauthorized(
                    "Invalid or missing API key. Send a current key as 'Authorization: Bearer sk-gw-...'.",
                    "invalid_api_key");
        }
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        McpGatewayService.Outcome outcome = gateway.handle(slug, key, body, requestId);

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(outcome.status());
        if (outcome.sessionId() != null) {
            builder.header("Mcp-Session-Id", outcome.sessionId());
        }
        if (outcome.body() == null || outcome.body().isEmpty()) {
            return builder.build();
        }
        return builder.contentType(MediaType.APPLICATION_JSON).body(outcome.body());
    }

    /**
     * The optional server-to-client SSE stream. Path does not relay server-initiated
     * requests (sampling, elicitation), so there is nothing to stream: say so with the
     * status the spec reserves for an unsupported method rather than holding a connection
     * open that never carries a message.
     */
    @GetMapping(value = {"/mcp", "/mcp/{slug}"})
    public ResponseEntity<String> stream() {
        return ResponseEntity.status(405)
                .header(HttpHeaders.ALLOW, "POST, DELETE")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32601,"
                        + "\"message\":\"This gateway does not open a server-to-client stream.\"}}");
    }

    /** Session termination. Path keeps no per-client session state, so this is a no-op. */
    @DeleteMapping(value = {"/mcp", "/mcp/{slug}"})
    public ResponseEntity<Void> terminate() {
        return ResponseEntity.ok().build();
    }
}
