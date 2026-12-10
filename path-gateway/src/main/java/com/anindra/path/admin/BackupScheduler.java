package com.anindra.path.admin;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * due-check tick for scheduled off-site backups. The schedule itself lives in
 * the settings row (console-editable cron), so this only polls once a minute
 * and lets {@link S3BackupService#tick()} decide whether a run is due.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BackupScheduler {

    private final S3BackupService backups;

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void tick() {
        try {
            backups.tick();
        } catch (Exception e) {
            log.warn("Backup scheduler tick failed: {}", e.getMessage());
        }
    }
}
