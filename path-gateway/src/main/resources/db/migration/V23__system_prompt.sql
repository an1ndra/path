-- Gateway default system prompt, editable from the admin console.
-- One row. Text is kept when the prompt is disabled so it can be switched back on.

create table system_prompt_settings (
    id bigint not null,
    enabled boolean not null default false,
    text varchar(16000) not null default '',
    updated_at timestamp(6) with time zone,
    primary key (id)
);
