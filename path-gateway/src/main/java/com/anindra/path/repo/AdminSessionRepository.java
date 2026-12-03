package com.anindra.path.repo;

import com.anindra.path.domain.AdminSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface AdminSessionRepository extends JpaRepository<AdminSession, String> {

    List<AdminSession> findByUserId(Long userId);

    long deleteByExpiresAtBefore(Instant cutoff);
}
