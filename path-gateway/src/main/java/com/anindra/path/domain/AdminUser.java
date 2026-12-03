package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A person who can sign in to the admin console. */
@Entity
@Table(name = "admin_users")
@Getter
@Setter
@NoArgsConstructor
public class AdminUser {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String username;

    /** PBKDF2; null for a GitHub-only user until a password is set. */
    @Column(length = 255)
    private String passwordHash;

    /** owner, admin or viewer. */
    @Column(nullable = false, length = 16)
    private String role = "viewer";

    @Column(length = 255)
    private String email;

    @Column(unique = true, length = 128)
    private String githubLogin;

    @Column(length = 64)
    private String githubId;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    private Instant updatedAt;

    private Instant lastLoginAt;
}
