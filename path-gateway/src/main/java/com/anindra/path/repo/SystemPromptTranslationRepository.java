package com.anindra.path.repo;

import com.anindra.path.domain.SystemPromptTranslation;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SystemPromptTranslationRepository
        extends JpaRepository<SystemPromptTranslation, String> {
}
