package com.anindra.path.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** A translated variant of the gateway default system prompt. */
@Entity
@Table(name = "system_prompt_translations")
@Getter
@Setter
@NoArgsConstructor
public class SystemPromptTranslation {

    @Id
    @Column(length = 16)
    private String locale;

    @Column(nullable = false, length = 100000)
    private String text = "";

    private Instant updatedAt;
}
