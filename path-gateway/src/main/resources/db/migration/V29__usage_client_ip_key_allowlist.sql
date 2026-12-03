-- Per-request attribution and per-key IP allowlists.

alter table usage_records add column client_ip varchar(64);
alter table usage_records add column user_agent varchar(255);

alter table client_keys add column allowed_ips varchar(1024);
