package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** An allow or deny rule for a CIDR, scoped to the console, the API, or both. */
@Entity
@Table(name = "ip_rules")
@Getter
@Setter
@NoArgsConstructor
public class IpRule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** IPv4/IPv6 address or CIDR. */
    @Column(nullable = false, length = 64)
    private String cidr;

    /** admin, api or all. */
    @Column(nullable = false, length = 16)
    private String scope;

    /** allow or deny. Deny wins when both match. */
    @Column(nullable = false, length = 8)
    private String action;

    @Column(length = 255)
    private String note;

    @Column(nullable = false)
    private boolean enabled = true;

    private Instant expiresAt;

    @Column(length = 128)
    private String createdBy;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();
}
