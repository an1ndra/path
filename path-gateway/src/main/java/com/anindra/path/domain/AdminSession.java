package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A console login session; the raw token is only in the browser. */
@Entity
@Table(name = "admin_sessions")
@Getter
@Setter
@NoArgsConstructor
public class AdminSession {

    @Id
    @Column(length = 64)
    private String tokenHash;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    @Column(nullable = false)
    private Instant expiresAt;

    @Column(nullable = false)
    private Instant lastSeenAt = Instant.now();

    @Column(length = 64)
    private String ip;

    @Column(length = 255)
    private String userAgent;
}
