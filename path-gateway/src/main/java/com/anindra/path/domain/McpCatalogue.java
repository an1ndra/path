package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * One installable MCP server template. Seeded from the catalogue files shipped in the jar,
 * then owned by the database: an admin can correct a vendor's endpoint or add a template
 * without a redeploy. Installing copies these fields onto {@link McpServer}, so later edits
 * here never silently change a connected server.
 */
@Entity
@Table(name = "mcp_catalogue")
@Getter
@Setter
@NoArgsConstructor
public class McpCatalogue {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String slug;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(length = 64)
    private String category;

    @Column(length = 512)
    private String docsUrl;

    @Column(nullable = false, length = 512)
    private String url;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 32)
    private McpTransport transport = McpTransport.STREAMABLE_HTTP;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private McpAuthType authType = McpAuthType.BEARER;

    @Column(length = 64)
    private String authHeader;

    @Column(length = 255)
    private String tokenLabel;

    @Column(length = 1024)
    private String notes;

    @Column(length = 2048)
    private String toolAllowlist;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    private Instant updatedAt;

    public McpCatalogue(String slug, String name, String url) {
        this.slug = slug;
        this.name = name;
        this.url = url;
    }
}
