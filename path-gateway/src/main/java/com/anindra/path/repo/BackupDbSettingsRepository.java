package com.anindra.path.repo;

import com.anindra.path.domain.BackupDbSettings;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BackupDbSettingsRepository extends JpaRepository<BackupDbSettings, Long> {
}
