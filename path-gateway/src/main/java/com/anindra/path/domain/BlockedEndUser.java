package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** An end_user id that may no longer call the API, regardless of its key. */
@Entity
@Table(name = "blocked_end_users")
@Getter
@Setter
@NoArgsConstructor
public class BlockedEndUser {

    @Id
    @Column(name = "end_user", length = 128)
    private String endUser;

    @Column(length = 255)
    private String reason;

    @Column(length = 128)
    private String blockedBy;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();
}
