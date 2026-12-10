package com.anindra.path.repo;

import com.anindra.path.domain.McpCall;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface McpCallRepository extends JpaRepository<McpCall, Long> {

    List<McpCall> findAllByOrderByCreatedAtDesc(Pageable page);

    List<McpCall> findByServerSlugOrderByCreatedAtDesc(String serverSlug, Pageable page);

    List<McpCall> findByCreatedAtGreaterThanEqualOrderByCreatedAtAsc(java.time.Instant from);

    List<McpCall> findByServerSlugAndCreatedAtGreaterThanEqualOrderByCreatedAtAsc(
            String serverSlug, java.time.Instant from);

    long countByOkFalse();
}
