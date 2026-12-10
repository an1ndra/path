package com.anindra.path.repo;

import com.anindra.path.domain.BackupStorageSettings;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BackupStorageSettingsRepository extends JpaRepository<BackupStorageSettings, Long> {
}
