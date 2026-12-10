package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * A remote MCP server the admin connected. Path holds the credential; clients never see it
 * and never talk to the vendor directly.
 */
@Entity
@Table(name = "mcp_servers")
@Getter
@Setter
@NoArgsConstructor
public class McpServer {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Also the namespace prefix in the aggregate endpoint: {@code github__create_issue}. */
    @Column(nullable = false, unique = true, length = 64)
    private String slug;

    @Column(nullable = false, length = 128)
    private String name;

    /** Free-form grouping for the console catalogue, e.g. "source-control". */
    @Column(length = 64)
    private String category;

    @Column(length = 512)
    private String docsUrl;

    /** The MCP endpoint. Must be https unless it is a loopback address. */
    @Column(nullable = false, length = 512)
    private String url;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 32)
    private McpTransport transport = McpTransport.STREAMABLE_HTTP;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private McpAuthType authType = McpAuthType.NONE;

    /** Header name for {@link McpAuthType#HEADER}; null means Authorization. */
    @Column(length = 64)
    private String authHeader;

    /** AES-GCM encrypted vendor token, never returned by the admin API. */
    @Column(length = 4096)
    private String credentialCipher;

    /** Comma-separated globs limiting which tools of this server are exposed; blank = all. */
    @Column(length = 2048)
    private String toolAllowlist;

    /** Null falls back to the gateway default. */
    private Integer maxResponseBytes;

    /** Null falls back to the gateway default. */
    private Integer timeoutMs;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    private Instant updatedAt;

    public McpServer(String slug, String name, String url) {
        this.slug = slug;
        this.name = name;
        this.url = url;
    }
}
