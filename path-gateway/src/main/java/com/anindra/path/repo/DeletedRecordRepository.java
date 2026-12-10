package com.anindra.path.repo;

import com.anindra.path.domain.DeletedRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DeletedRecordRepository extends JpaRepository<DeletedRecord, Long> {

    List<DeletedRecord> findAllByOrderByDeletedAtDesc();

    List<DeletedRecord> findByRestoredAtIsNullOrderByDeletedAtDesc();

    List<DeletedRecord> findByEntityTypeOrderByDeletedAtDesc(String entityType);

    List<DeletedRecord> findByEntityTypeAndRestoredAtIsNullOrderByDeletedAtDesc(String entityType);
}
