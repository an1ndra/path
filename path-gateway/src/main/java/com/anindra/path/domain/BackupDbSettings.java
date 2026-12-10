package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * The optional backup database that receives deleted-record snapshots instead of
 * the primary table. Always a singleton row (id 1), edited from the console like
 * the mail settings. The password is AES-GCM encrypted and never returned.
 */
@Entity
@Table(name = "backup_db_settings")
@Getter
@Setter
@NoArgsConstructor
public class BackupDbSettings {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(length = 255)
    private String host;

    private Integer port;

    @Column(length = 128)
    private String databaseName;

    @Column(length = 128)
    private String username;

    /** Advanced override: a full JDBC URL (used by tests and non-Postgres backups). */
    @Column(length = 1024)
    private String jdbcUrl;

    /** AES-GCM encrypted backup-database password. Null when unset or cleared. */
    @Column(length = 4096)
    private String passwordCipher;

    private Instant updatedAt;

    /** The JDBC URL this configuration resolves to, or null when incomplete. */
    public String resolvedJdbcUrl() {
        if (jdbcUrl != null && !jdbcUrl.isBlank()) {
            return jdbcUrl.trim();
        }
        if (host == null || host.isBlank() || databaseName == null || databaseName.isBlank()) {
            return null;
        }
        int p = port == null || port <= 0 ? 5432 : port;
        return "jdbc:postgresql://" + host.trim() + ":" + p + "/" + databaseName.trim();
    }
}
