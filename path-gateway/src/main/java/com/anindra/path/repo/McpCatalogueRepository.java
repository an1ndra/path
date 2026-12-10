package com.anindra.path.repo;

import com.anindra.path.domain.McpCatalogue;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface McpCatalogueRepository extends JpaRepository<McpCatalogue, Long> {

    Optional<McpCatalogue> findBySlug(String slug);

    List<McpCatalogue> findAllByOrderByNameAsc();

    boolean existsBySlug(String slug);
}
