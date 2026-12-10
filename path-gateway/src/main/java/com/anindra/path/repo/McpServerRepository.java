package com.anindra.path.repo;

import com.anindra.path.domain.McpServer;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface McpServerRepository extends JpaRepository<McpServer, Long> {

    Optional<McpServer> findBySlug(String slug);

    List<McpServer> findAllByOrderBySlugAsc();

    List<McpServer> findByEnabledTrueOrderBySlugAsc();
}
