package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * One snapshot in the recycle bin: a record that was deleted (or revoked) through
 * the admin API, captured before removal so it can be restored. This row is the
 * registry/index; the payload lives in this table ({@code storage = "primary"})
 * or in the configured backup database ({@code storage = "backup"}, payload null
 * and {@code backupId} pointing at the archive row there).
 */
@Entity
@Table(name = "deleted_records", indexes = @Index(name = "ix_deleted_type_at", columnList = "entityType, deletedAt"))
@Getter
@Setter
@NoArgsConstructor
public class DeletedRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** provider | route | key | token | project | alias | ip_rule | mcp_server | mcp_catalogue | admin_user */
    @Column(nullable = false, length = 32)
    private String entityType;

    /** Primary id as a string, or the slug for catalogue/alias records. */
    @Column(nullable = false, length = 64)
    private String entityId;

    @Column(length = 255)
    private String entityLabel;

    /** Snapshot JSON; null when the payload lives in the backup database. */
    @Column(columnDefinition = "text")
    private String payload;

    /** primary | backup */
    @Column(nullable = false, length = 16)
    private String storage = "primary";

    private Long backupId;

    @Column(length = 255)
    private String actor;

    /** console/API caller kind: api | mcp */
    @Column(nullable = false, length = 32)
    private String source = "api";

    @Column(nullable = false)
    private Instant deletedAt = Instant.now();

    private Instant restoredAt;

    @Column(length = 64)
    private String restoredEntityId;
}
