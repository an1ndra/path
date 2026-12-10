package com.anindra.path.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Off-site backup settings and runs: where scheduled snapshots go (any
 * S3-compatible bucket), the run history, manual runs, and presigned
 * downloads for restore. Credentials are write-only and never returned.
 */
@RestController
@RequestMapping("/admin/backup")
@RequiredArgsConstructor
public class BackupStorageController {

    private final S3BackupService backups;
    private final AuditService audit;

    @GetMapping("/settings")
    public Map<String, Object> settings() {
        return backups.view();
    }

    @PutMapping("/settings")
    public Map<String, Object> save(@RequestBody S3BackupService.BackupStorageInput in) {
        Map<String, Object> saved = backups.save(in);
        audit.record("backup.update", "backup:settings", Map.of(
                "endpoint", String.valueOf(saved.get("endpoint")),
                "bucket", String.valueOf(saved.get("bucket")),
                "enabled", saved.get("enabled")));
        return saved;
    }

    @PostMapping("/settings/test")
    public Map<String, Object> test(@RequestBody(required = false) S3BackupService.BackupStorageInput in) {
        return backups.test(in);
    }

    @PostMapping("/run")
    public Map<String, Object> run() {
        return backups.runBackup("manual");
    }

    @GetMapping("/runs")
    public List<Map<String, Object>> runs(@RequestParam(defaultValue = "20") int limit) {
        return backups.listRuns(limit);
    }

    @GetMapping("/runs/{id}/download")
    public ResponseEntity<InputStreamResource> download(@PathVariable long id) throws Exception {
        var dl = backups.download(id);
        audit.record("backup.download", "run:" + id, null);
        String filename = dl.objectKey().substring(dl.objectKey().lastIndexOf('/') + 1);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"");
        if (dl.contentLength() >= 0) {
            builder.contentLength(dl.contentLength());
        }
        return builder.body(new InputStreamResource(dl.body()));
    }
}
