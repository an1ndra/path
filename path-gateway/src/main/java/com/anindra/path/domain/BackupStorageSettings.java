package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Where scheduled off-site backups go: an S3-compatible bucket (AWS S3,
 * Cloudflare R2, MinIO) configured in the console. Singleton row (id 1);
 * both credentials are AES-GCM encrypted and never returned by the API.
 */
@Entity
@Table(name = "backup_storage_settings")
@Getter
@Setter
@NoArgsConstructor
public class BackupStorageSettings {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private boolean enabled = true;

    /** Base endpoint, e.g. https://<account>.r2.cloudflarestorage.com or https://s3.<region>.amazonaws.com */
    @Column(length = 512)
    private String endpoint;

    @Column(length = 64)
    private String region = "auto";

    @Column(length = 255)
    private String bucket;

    @Column(length = 255)
    private String prefix = "path-backups";

    @Column(length = 4096)
    private String accessKeyCipher;

    @Column(length = 4096)
    private String secretKeyCipher;

    /** Spring cron expression; null/blank means manual runs only. */
    @Column(length = 128)
    private String scheduleCron;

    /** Backups older than this are deleted on each run; null keeps everything. */
    private Integer retentionDays;

    private Instant updatedAt;
}
