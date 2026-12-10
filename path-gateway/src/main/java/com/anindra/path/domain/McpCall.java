package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * One {@code tools/call} through the gateway. Kept apart from {@code usage_records} so MCP
 * traffic never distorts token and spend reporting.
 */
@Entity
@Table(name = "mcp_calls")
@Getter
@Setter
@NoArgsConstructor
public class McpCall {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    private Long keyId;

    @Column(length = 128)
    private String keyName;

    @Column(length = 64)
    private String serverSlug;

    @Column(length = 128)
    private String tool;

    @Column(nullable = false)
    private boolean ok;

    private Integer latencyMs;

    private Integer requestBytes;

    private Integer responseBytes;

    @Column(length = 64)
    private String errorCode;

    @Column(length = 512)
    private String errorMessage;

    @Column(length = 64)
    private String requestId;
}
