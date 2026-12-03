-- Localised gateway default system prompts, selected by Accept-Language.

create table system_prompt_translations (
    locale varchar(16) not null,
    text varchar(100000) not null default '',
    updated_at timestamp(6) with time zone,
    primary key (locale)
);
