package com.anindra.path.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Singleton row: the default system prompt prepended to chat requests. */
@Entity
@Table(name = "system_prompt_settings")
@Getter
@Setter
@NoArgsConstructor
public class SystemPromptSettings {

    public static final Long SINGLETON = 1L;

    @Id
    private Long id = SINGLETON;

    private boolean enabled;

    @Column(length = 100000)
    private String text = "";

    private Instant updatedAt;
}
