-- Record which bucket each backup run wrote to, so run history stays accurate
-- even if the configured bucket later changes.
alter table backup_runs add column bucket varchar(255);
