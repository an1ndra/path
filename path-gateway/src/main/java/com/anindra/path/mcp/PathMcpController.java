package com.anindra.path.mcp;

import com.anindra.path.config.AuthFilter;
import com.anindra.path.config.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Path itself as an MCP server, under /admin/mcp so the admin token/session auth (and its
 * read/write scopes) applies unchanged. Deliberately separate from the client-facing
 * {@code /mcp} proxy: those tools spend other people's credentials, these spend the
 * operator's authority, and a leaked client key must never mint admin access.
 */
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
@io.swagger.v3.oas.annotations.tags.Tag(name = "MCP admin",
        description = "This gateway exposed as an MCP server for agent-driven administration")
public class PathMcpController {

    private final PathMcpService service;

    @PostMapping(value = "/mcp", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> post(@RequestBody(required = false) String body,
                                       HttpServletRequest request) {
        var principal = request.getAttribute(AuthFilter.ADMIN_PRINCIPAL_ATTR)
                instanceof com.anindra.path.admin.TenancyService.Principal p ? p : null;
        boolean canWrite = principal != null && principal.canWrite();
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        McpGatewayService.Outcome outcome = service.handle(body, canWrite, requestId);

        ResponseEntity.BodyBuilder builder = ResponseEntity.status(outcome.status());
        if (outcome.sessionId() != null) {
            builder.header("Mcp-Session-Id", outcome.sessionId());
        }
        if (outcome.body() == null || outcome.body().isEmpty()) {
            return builder.build();
        }
        return builder.contentType(MediaType.APPLICATION_JSON).body(outcome.body());
    }

    @GetMapping("/mcp")
    public ResponseEntity<String> stream() {
        return ResponseEntity.status(405)
                .header("Allow", "POST, DELETE")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32601,"
                        + "\"message\":\"This server does not open a server-to-client stream.\"}}");
    }

    /** Session termination. This server is stateless, so there is nothing to close. */
    @DeleteMapping("/mcp")
    public ResponseEntity<Void> terminate() {
        return ResponseEntity.ok().build();
    }
}
