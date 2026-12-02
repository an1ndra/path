package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Last-seen metadata for an address that reached the console or the API. */
@Entity
@Table(name = "ip_observations")
@Getter
@Setter
@NoArgsConstructor
public class IpObservation {

    @Id
    @Column(length = 64)
    private String ip;

    @Column(nullable = false, length = 16)
    private String scope;

    @Column(length = 16)
    private String country;

    @Column(length = 255)
    private String userAgent;

    @Column(nullable = false)
    private Instant firstSeen = Instant.now();

    @Column(nullable = false)
    private Instant lastSeen = Instant.now();

    @Column(nullable = false)
    private long requests;
}
