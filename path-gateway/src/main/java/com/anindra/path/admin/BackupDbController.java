package com.anindra.path.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The backup-database settings behind the recycle bin: where deleted-record
 * snapshots are stored instead of the primary table. The password is write-only
 * (blank keeps the stored one, "-" clears it) and never returned.
 */
@RestController
@RequestMapping("/admin/backup-db")
@RequiredArgsConstructor
public class BackupDbController {

    private final BackupDbService backupDb;
    private final AuditService audit;

    @GetMapping
    public Map<String, Object> get() {
        return backupDb.view();
    }

    @PutMapping
    public Map<String, Object> save(@RequestBody BackupDbService.BackupDbInput in) {
        Map<String, Object> saved = backupDb.save(in);
        audit.record("backup_db.update", "backup_db:1", Map.of(
                "host", String.valueOf(saved.get("host")),
                "database", String.valueOf(saved.get("database")),
                "enabled", saved.get("enabled")));
        return saved;
    }

    /** Validates a draft (or the stored) configuration and provisions the archive table. */
    @PostMapping("/test")
    public Map<String, Object> test(@RequestBody(required = false) BackupDbService.BackupDbInput in) {
        return backupDb.test(in);
    }
}
