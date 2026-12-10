package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** One off-site backup attempt: its object in the bucket and how it ended. */
@Entity
@Table(name = "backup_runs", indexes = @Index(name = "ix_backup_runs_started", columnList = "startedAt"))
@Getter
@Setter
@NoArgsConstructor
public class BackupRun {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Instant startedAt = Instant.now();

    private Instant finishedAt;

    /** running | success | failed */
    @Column(nullable = false, length = 16)
    private String status = "running";

    @Column(length = 512)
    private String objectKey;

    @Column(length = 255)
    private String bucket;

    private Long sizeBytes;

    private Integer tableCount;

    private Long rowCount;

    @Column(length = 1024)
    private String error;
}
