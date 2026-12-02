-- A full upstream prompt does not fit in 16k. The Claude Code core prompt is
-- ~18k characters; 100k leaves room for a longer system prompt without turning
-- the row into an unbounded document store.
alter table system_prompt_settings
    alter column text set data type varchar(100000);
